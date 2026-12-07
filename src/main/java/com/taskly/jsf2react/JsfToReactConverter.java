package com.taskly.jsf2react;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JSF / PrimeFaces to React (TypeScript + Vite) converter.
 *
 * <p>Run it from IntelliJ (open {@code JsfToReactConverter.java} and press
 * Run) or from a terminal with {@code mvn exec:java}. Point it at a folder
 * containing {@code .xhtml} pages and Java managed beans, and it writes a
 * runnable React + TypeScript Vite project to the output folder.</p>
 *
 * <p>Design notes, kept deliberately simple so it runs offline:</p>
 * <ul>
 *   <li>Plain Java only - no external dependencies, no XML parser.
 *       Real-world XHTML is often not well-formed XML (unclosed tags,
 *       JSF namespaces, EL in attributes), so the converter works with
 *       regular expressions and string processing instead.</li>
 *   <li>JSF Expression Language {@code #{bean.property}} becomes React
 *       state ({@code {property}}), and {@code #{bean.action}} becomes an
 *       {@code onClick} handler that calls a generated API stub.</li>
 *   <li>Enums become TypeScript union types, button handlers become
 *       async functions, and a controller's {@code @Inject}ed service
 *       becomes a generated {@code src/api/*Service.ts} module - the
 *       service itself is never turned into React state.</li>
 *   <li>Everything it cannot map is listed in
 *       {@code CONVERSION-REPORT.md} in the output, never silently dropped.</li>
 * </ul>
 *
 * <p>There is also a graphical launcher,
 * {@code JsfToReactGui}, which opens a window with folder pickers and a
 * log area. It calls {@link #convertProject(Path, Path)} below, so the
 * GUI and the command line share exactly the same conversion code.</p>
 */
public class JsfToReactConverter {

    // ------------------------------------------------------------------
    // Small data holders
    // ------------------------------------------------------------------

    /** One method parameter, e.g. {@code Task task}. */
    static class Param {
        String javaType;
        String name;
        Param(String javaType, String name) { this.javaType = javaType; this.name = name; }
    }

    /** One field of a Java class. */
    static class FieldInfo {
        String name;
        String javaType;
        boolean injected;      // annotated @Inject
        boolean isService;     // injected, or type ends in "Service"
        FieldInfo(String name, String javaType, boolean injected) {
            this.name = name; this.javaType = javaType; this.injected = injected;
            this.isService = injected || javaType.endsWith("Service");
        }
    }

    /** One method of a Java class. */
    static class MethodInfo {
        String name;
        String returnJava;
        List<Param> params = new ArrayList<>();
        // REST endpoint extraction (see analyzeMethodEndpoints). Never invented:
        // endpointPath is null when no real endpoint could be found in the Java code.
        String body = "";
        int lineNumber = 0;
        String httpMethod = null;      // GET / POST / PUT / DELETE / PATCH, when found
        String endpointPath = null;    // e.g. "/api/tasks/{id}" (path only, no host)
        boolean endpointFound = false;
        String endpointSource = "";    // e.g. "@GET + @Path" / "HttpClient URL literal" / "via TaskService.save()"
        String serviceCallTarget = null; // e.g. "TaskService" when this method calls a service
        String serviceCallMethod = null;
        List<String> serviceCallArgs = new ArrayList<>();
        Map<String, String> uiAssignments = new LinkedHashMap<>(); // this.showDialog = true -> showDialog=true
        MethodInfo(String name, String returnJava) { this.name = name; this.returnJava = returnJava; }
        boolean isGetter() {
            return params.isEmpty() && (name.startsWith("get") || name.startsWith("is"));
        }
        boolean isSetter() {
            return params.size() == 1 && name.startsWith("set");
        }
        /** Parameters a React/TS caller can actually pass (JSF ActionEvent has no React equivalent). */
        List<Param> callableParams() {
            return params.stream()
                    .filter(p -> !p.javaType.contains("ActionEvent"))
                    .collect(Collectors.toList());
        }
    }

    /** A parsed Java file: bean, controller, service, entity/model, or enum. */
    static class BeanInfo {
        String className;
        String beanName;                 // decapitalised class name, or @Named("...") value
        String kind = "BEAN";            // BEAN | CONTROLLER | SERVICE | MODEL | ENUM
        List<FieldInfo> fields = new ArrayList<>();
        List<MethodInfo> methods = new ArrayList<>();
        List<String> enumValues = new ArrayList<>();
        List<String> annotations = new ArrayList<>();
        String classPath = null;              // class-level @Path, e.g. "/api/tasks"
        String authSnippet = null;            // line using an Authorization header, if any
        boolean hasAuthHeader = false;
        Map<String, String> stringConstants = new LinkedHashMap<>(); // BASE_URL -> "http://.../api/tasks" 

        FieldInfo field(String name) {
            return fields.stream().filter(f -> f.name.equals(name)).findFirst().orElse(null);
        }
        MethodInfo method(String name) {
            return methods.stream().filter(m -> m.name.equals(name)).findFirst().orElse(null);
        }
        /** Service class names injected into this class (controller -> service mapping). */
        List<String> injectedServices() {
            return fields.stream().filter(f -> f.isService)
                    .map(f -> f.javaType).collect(Collectors.toList());
        }
        boolean isService() { return "SERVICE".equals(kind); }
    }

    /** One piece of React state, derived from a #{bean.property} binding. */
    static class StateVar {
        String name;          // e.g. "username"
        String tsType;        // e.g. "string"
        String initial;       // e.g. "\"\""
        String beanClass;     // e.g. "LoginBean"
        StateVar(String name, String tsType, String initial, String beanClass) {
            this.name = name; this.tsType = tsType; this.initial = initial; this.beanClass = beanClass;
        }
    }

    /** One button action, e.g. #{dashboardBean.save} or #{taskController.deleteTask(task)}. */
    static class ActionInfo {
        String beanName;      // "dashboardBean"
        String beanClass;     // "DashboardBean"
        String method;        // "save"
        String argExpr;       // "task", or "" when there is no argument
        String argType;       // "Task", or "" when there is no argument
        String handlerName;   // "handleSave"
        ActionInfo(String beanName, String beanClass, String method, String argExpr) {
            this.beanName = beanName; this.beanClass = beanClass; this.method = method; this.argExpr = argExpr;
        }
    }

    /** Everything known about one converted .xhtml page. */
    static class PageInfo {
        String baseName;                  // "dashboard"
        String componentName;             // "Dashboard"
        Path source;
        List<String> elExpressions = new ArrayList<>();
        Set<String> unmappedTags = new TreeSet<>();
        Map<String, StateVar> states = new LinkedHashMap<>();
        List<ActionInfo> actions = new ArrayList<>();
        Map<String, String> varTypes = new LinkedHashMap<>(); // dataTable/repeat var -> element type
        List<DataTableInfo> dataTables = new ArrayList<>();
        List<ComponentInfo> components = new ArrayList<>();
        boolean useTasksHook = false;
        String bodyJsx = "";
    }

    // ------------------------------------------------------------------
    // Registries (filled by parsing the Java files first)
    // ------------------------------------------------------------------

    private final Map<String, BeanInfo> beansByName = new LinkedHashMap<>();   // "dashboardBean" -> BeanInfo
    private final Map<String, BeanInfo> beansByClass = new LinkedHashMap<>();  // "DashboardBean" -> BeanInfo
    private final Map<String, BeanInfo> enumsByName = new LinkedHashMap<>();   // "TaskStatus" -> BeanInfo

    private final List<String> reportLines = new ArrayList<>();
    private final List<String> convertedFiles = new ArrayList<>();
    private final List<String> apiFiles = new ArrayList<>();

    // Tags the converter knows how to map. Anything else is recorded as unmapped.
    private static final Set<String> MAPPED_TAGS = Set.of(
            "form", "inputText", "inputTextarea", "inputSecret", "outputText", "outputLabel",
            "commandButton", "commandLink", "selectOneMenu", "selectBooleanCheckbox",
            "dataTable", "column", "panelGrid", "panelGroup", "message", "messages",
            "head", "body", "button", "input", "select", "calendar", "dialog",
            "composition", "define", "repeat", "include", "selectItem", "selectItems",
            "facet", "if", "forEach", "param", "attribute", "view", "verbatim");

    // ------------------------------------------------------------------
    // Entry point / CLI
    // ------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        new JsfToReactConverter().run(args);
    }

    /**
     * Programmatic entry point, used by the GUI launcher
     * ({@code JsfToReactGui}) and by the packaged .exe.
     *
     * <p>Unlike {@link #main(String[])}, this never prompts on stdin and
     * never calls {@code System.exit} — it throws
     * {@code IllegalArgumentException} if the input folder is not a
     * directory, so a GUI can show the error in a dialog instead.
     * A fresh converter instance is used for every call, so calling it
     * twice in one process is safe.</p>
     *
     * @param inputDir  folder containing the .xhtml pages and Java beans
     * @param outputDir folder the React project is written to (created if needed)
     * @throws IOException if reading the input or writing the output fails
     */
    public static void convertProject(Path inputDir, Path outputDir) throws IOException {
        if (inputDir == null || !Files.isDirectory(inputDir)) {
            throw new IllegalArgumentException(
                    "Input folder does not exist or is not a directory: "
                            + (inputDir == null ? "null" : inputDir.toAbsolutePath())
                            + ". It should be the folder containing your .xhtml files and Java beans.");
        }
        if (outputDir == null) {
            throw new IllegalArgumentException("Output folder is required.");
        }
        new JsfToReactConverter().convert(inputDir, outputDir);
    }

    private void run(String[] args) throws Exception {
        String input = null;
        String output = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--input" -> { if (i + 1 < args.length) input = args[++i]; }
                case "--output" -> { if (i + 1 < args.length) output = args[++i]; }
                case "--help", "-h" -> { printHelp(); return; }
                default -> System.out.println("Ignoring unknown argument: " + args[i]);
            }
        }

        if (input == null || output == null) {
            // Interactive mode: prompt on stdin (this is what IntelliJ Run shows).
            Scanner scanner = new Scanner(System.in);
            if (input == null) {
                System.out.print("Enter input JSF project folder: ");
                input = scanner.nextLine().trim();
            }
            if (output == null) {
                System.out.print("Enter output React folder: ");
                output = scanner.nextLine().trim();
            }
        }
        if (input == null || input.isBlank() || output == null || output.isBlank()) {
            System.err.println("Error: both an input folder and an output folder are required.");
            printHelp();
            System.exit(1);
        }

        Path inputDir = Paths.get(input);
        Path outputDir = Paths.get(output);
        if (!Files.isDirectory(inputDir)) {
            System.err.println("Error: input folder does not exist or is not a directory: " + inputDir.toAbsolutePath());
            System.err.println("Check the path and try again - it should be the folder containing your .xhtml files and Java beans.");
            System.exit(1);
        }

        System.out.println("JSF -> React converter");
        System.out.println("  Input:  " + inputDir.toAbsolutePath());
        System.out.println("  Output: " + outputDir.toAbsolutePath());
        convert(inputDir, outputDir);
        System.out.println();
        System.out.println("Done. Next steps are in " + outputDir.resolve("CONVERSION-REPORT.md"));
        System.out.println("To run the React app: cd " + outputDir.toAbsolutePath()
                + " && npm install && npm run dev");
    }

    private void printHelp() {
        System.out.println("Usage: JsfToReactConverter [--input <dir>] [--output <dir>]");
        System.out.println("  With no arguments you will be prompted for the folders.");
        System.out.println("  Example: mvn exec:java -Dexec.args=\"--input /path/to/jsf --output /path/to/react\"");
    }

    // ------------------------------------------------------------------
    // Top-level conversion
    // ------------------------------------------------------------------

    private void convert(Path inputDir, Path outputDir) throws IOException {
        List<Path> xhtmlFiles = new ArrayList<>();
        List<Path> javaFiles = new ArrayList<>();
        List<Path> testFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(inputDir)) {
            walk.filter(Files::isRegularFile).sorted().forEach(p -> {
                String name = p.getFileName().toString();
                String lower = name.toLowerCase();
                if (lower.endsWith(".xhtml")) xhtmlFiles.add(p);
                else if (lower.endsWith(".java")) {
                    if (name.endsWith("Test.java") || name.endsWith("Tests.java")) testFiles.add(p);
                    else javaFiles.add(p);
                }
            });
        }
        System.out.println("Found " + xhtmlFiles.size() + " .xhtml file(s), "
                + javaFiles.size() + " .java file(s) and " + testFiles.size() + " test file(s).");

        // Parse Java first: beans, enums and services tell the XHTML
        // converter what type every #{bean.property} is.
        for (Path javaFile : javaFiles) {
            BeanInfo bean = parseJavaFile(javaFile);
            if (bean != null) {
                beansByClass.put(bean.className, bean);
                if ("ENUM".equals(bean.kind)) {
                    enumsByName.put(bean.className, bean);
                } else {
                    beansByName.put(bean.beanName, bean);
                    if (bean.className.endsWith("Service")) bean.kind = "SERVICE";
                    else if (bean.className.endsWith("Controller")) bean.kind = "CONTROLLER";
                }
                System.out.println("  Parsed Java: " + bean.className + " (" + bean.kind + ")");
            }
        }
        for (BeanInfo bean : beansByClass.values()) {
            for (FieldInfo f : bean.fields) {
                if (beansByClass.containsKey(f.javaType) && beansByClass.get(f.javaType).isService()) {
                    f.isService = true;
                }
            }
        }
        resolveDelegatedEndpoints();
        // Linked JUnit tests are parsed separately - they are NOT beans.
        for (Path testFile : testFiles) {
            TestInfo test = parseTestFile(testFile);
            if (test != null) {
                parsedTests.add(test);
                System.out.println("  Parsed test: " + test.className + " -> " + test.targetClass
                        + " (" + test.methods.size() + " test method(s))");
            }
        }

        Files.createDirectories(outputDir.resolve("src/pages"));
        Files.createDirectories(outputDir.resolve("src/api"));
        Files.createDirectories(outputDir.resolve("src/types"));
        Files.createDirectories(outputDir.resolve("src/components"));
        Files.createDirectories(outputDir.resolve("src/hooks"));
        Files.createDirectories(outputDir.resolve("public"));

        List<PageInfo> pages = new ArrayList<>();
        Set<String> usedComponentNames = new TreeSet<>();
        for (Path xhtml : xhtmlFiles) {
            PageInfo page = convertXhtml(xhtml);
            String name = page.componentName;
            if (usedComponentNames.contains(name)) {
                String parent = xhtml.getParent() != null
                        ? toPascalCase(xhtml.getParent().getFileName().toString()) : "";
                name = parent + name;
                page.componentName = name;
            }
            usedComponentNames.add(name);
            pages.add(page);
            System.out.println("  Converted " + inputDir.relativize(xhtml) + " -> src/pages/" + name + ".tsx");
            convertedFiles.add(inputDir.relativize(xhtml) + " -> src/pages/" + name + ".tsx");
        }

        // Types: enums and models/beans/controllers get an interface in src/types/.
        // API stubs: beans, controllers and services get fetch functions in src/api/.
        for (BeanInfo bean : beansByClass.values()) {
            if ("ENUM".equals(bean.kind)) {
                writeFile(outputDir.resolve("src/types/" + bean.className + ".ts"), generateEnumTs(bean));
                apiFiles.add("src/types/" + bean.className + ".ts");
            } else if ("MODEL".equals(bean.kind)) {
                writeFile(outputDir.resolve("src/types/" + bean.className + ".ts"), generateTypesTs(bean));
                apiFiles.add("src/types/" + bean.className + ".ts");
            } else if ("SERVICE".equals(bean.kind)) {
                writeFile(outputDir.resolve("src/api/" + bean.className + ".ts"), generateApiTs(bean));
                apiFiles.add("src/api/" + bean.className + ".ts");
            } else {
                writeFile(outputDir.resolve("src/types/" + bean.className + ".ts"), generateTypesTs(bean));
                apiFiles.add("src/types/" + bean.className + ".ts");
                writeFile(outputDir.resolve("src/api/" + bean.className + ".ts"), generateApiTs(bean));
                apiFiles.add("src/api/" + bean.className + ".ts");
            }
        }
        System.out.println("  Generated " + apiFiles.size() + " API/type file(s).");

        for (PageInfo page : pages) {
            writeFile(outputDir.resolve("src/pages/" + page.componentName + ".tsx"),
                    generatePageTsx(page));
        }

        generateScaffold(outputDir, pages);
        generateReport(outputDir, pages, xhtmlFiles, javaFiles);
        System.out.println("  Wrote React Vite scaffold, App.tsx and CONVERSION-REPORT.md");
        System.out.println("Summary: " + pages.size() + " page(s), " + apiFiles.size()
                + " API/type file(s), " + testFilesGenerated.size() + " test file(s).");
    }

    // ------------------------------------------------------------------
    // Java parsing (regex-based; the samples are input data, not compiled code)
    // ------------------------------------------------------------------

    private BeanInfo parseJavaFile(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        BeanInfo bean = new BeanInfo();

        Matcher enumMatcher = Pattern.compile("public\\s+enum\\s+(\\w+)").matcher(text);
        if (enumMatcher.find()) {
            bean.className = enumMatcher.group(1);
            bean.beanName = decapitalize(bean.className);
            bean.kind = "ENUM";
            int open = text.indexOf('{', enumMatcher.end());
            int close = text.indexOf('}', open);
            if (open >= 0 && close > open) {
                String body = text.substring(open + 1, close);
                // Constants are the comma-separated words before any method/field.
                String head = body.split(";")[0];
                for (String part : head.split(",")) {
                    String constant = part.trim().split("[\\s(]")[0].trim();
                    if (!constant.isEmpty() && constant.matches("[A-Z][A-Z0-9_]*")) {
                        bean.enumValues.add(constant);
                    }
                }
            }
            return bean;
        }

        // "public class X" only - a plain "class" match would also match the
        // word "class" inside a comment (e.g. "this class links to ...").
        Matcher classMatcher = Pattern.compile("public\\s+(?:final\\s+)?class\\s+(\\w+)").matcher(text);
        if (!classMatcher.find()) return null;
        bean.className = classMatcher.group(1);
        bean.beanName = decapitalize(bean.className);

        // @Named("loginBean") overrides the default bean name.
        Matcher named = Pattern.compile("@Named\\s*\\(\\s*\"([^\"]+)\"\\s*\\)").matcher(text);
        if (named.find()) bean.beanName = named.group(1);

        // Class-level annotations, for kind detection.
        Matcher ann = Pattern.compile("@(\\w+)").matcher(text.substring(0, classMatcher.start()));
        while (ann.find()) bean.annotations.add(ann.group(1));
        if (bean.annotations.contains("ApplicationScoped") || bean.annotations.contains("Stateless")
                || bean.annotations.contains("Singleton") || bean.className.endsWith("Service")) {
            bean.kind = "SERVICE";
        } else if (bean.className.endsWith("Controller")) {
            bean.kind = "CONTROLLER";
        } else if (!bean.annotations.contains("Named") && !bean.annotations.contains("ManagedBean")) {
            bean.kind = "MODEL"; // plain entity / model class, e.g. Task
        }

        // Walk line by line, remembering annotations that precede a field/method.
        List<String> pendingAnnotations = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("@")) {
                pendingAnnotations.add(line.replaceAll("\\(.*\\)", "").replace("@", "").trim());
                continue;
            }
            if (line.isEmpty() || line.startsWith("package ") || line.startsWith("import ")
                    || line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")) {
                if (!line.startsWith("@")) pendingAnnotations.clear();
                continue;
            }
            boolean injected = pendingAnnotations.contains("Inject");
            // Field: "private TaskStatus status;" / "private List<Task> tasks = new ...;"
            Matcher field = Pattern.compile(
                    "^(?:private|protected|public)\\s+(?:static\\s+|final\\s+|transient\\s+|volatile\\s+)*"
                    + "([\\w<>, .?\\[\\]]+?)\\s+(\\w+)\\s*(?:=.*?)?;\\s*$").matcher(line);
            if (field.matches()) {
                bean.fields.add(new FieldInfo(field.group(2), field.group(1).trim(), injected));
                pendingAnnotations.clear();
                continue;
            }
            // Method: "public String save()" / "public void deleteTask(Task task)"
            // Params may contain annotations with parentheses, e.g. @PathParam("id"),
            // so find the matching close-paren by counting instead of [^)]*.
            MethodInfo parsedMethod = parseMethodSignature(line, bean.className);
            if (parsedMethod != null) {
                bean.methods.add(parsedMethod);
            }
            pendingAnnotations.clear();
        }
        analyzeMethodEndpoints(bean, text);
        return bean;
    }


    /** Parse one method signature line, tolerating @PathParam("id") style annotations in the params. */
    private MethodInfo parseMethodSignature(String line, String className) {
        String t = line.trim();
        if (!t.startsWith("public ")) return null;
        int open = t.indexOf('(');
        if (open < 0) return null;
        // Method name is the word just before '('.
        int nameEnd = open;
        int nameStart = nameEnd - 1;
        while (nameStart >= 0 && (Character.isLetterOrDigit(t.charAt(nameStart)) || t.charAt(nameStart) == '_')) nameStart--;
        String name = t.substring(nameStart + 1, nameEnd);
        if (name.isEmpty() || name.equals(className)) return null;
        // Return type is the words between "public [static] " and the method name.
        String before = t.substring("public ".length(), nameStart + 1).trim().replace("static", "").trim();
        String[] rt = before.split("\\s+");
        String returnJava = rt.length == 0 ? "void" : rt[rt.length - 1];
        if (returnJava.isEmpty()) return null;
        // Find the matching close paren.
        int depth = 0; int close = -1;
        for (int i = open; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '(') depth++;
            if (c == ')') { depth--; if (depth == 0) { close = i; break; } }
        }
        if (close < 0) return null;
        MethodInfo m = new MethodInfo(name, returnJava);
        String params = t.substring(open + 1, close).trim();
        if (!params.isEmpty()) {
            for (String p : splitTopLevel(params)) {
                // Strip annotations like @PathParam("id") (which contain parens).
                String cleaned = p.trim().replaceAll("@\\w+(\\([^)]*\\))?\\s*", "").trim();
                String[] parts = cleaned.split("\\s+");
                if (parts.length >= 2) m.params.add(new Param(parts[parts.length - 2], parts[parts.length - 1]));
                else if (parts.length == 1) m.params.add(new Param(parts[0], "arg"));
            }
        }
        return m;
    }

    /**
     * Extract REAL REST endpoints from a Java class. The backend is NOT changed
     * and endpoints are NEVER invented: a method only gets an endpoint when the
     * Java code itself shows one - a JAX-RS annotation (@Path/@GET/@POST/...),
     * a URL string literal ("/api/tasks", "http://.../api/tasks"), a
     * HttpClient / REST Client / WebTarget call, or a call to an @Inject-ed
     * service whose method has such an endpoint. Otherwise endpointFound stays
     * false and the generated API function is a clearly-marked TODO stub.
     */
    private void analyzeMethodEndpoints(BeanInfo bean, String text) {
        // Class-level @Path, e.g. @Path("/api/tasks") above the class.
        Matcher cp = Pattern.compile("@Path\\s*\\(\\s*\"([^\"]+)\"\\s*\\)").matcher(text);
        // Take the @Path that appears before the class declaration, if any.
        Matcher cm = Pattern.compile("class\s+" + bean.className).matcher(text);
        if (cm.find()) {
            String before = text.substring(0, cm.start());
            Matcher last = Pattern.compile("@Path\\s*\\(\\s*\"([^\"]+)\"\\s*\\)").matcher(before);
            String found = null;
            while (last.find()) found = last.group(1);
            bean.classPath = found;
        }
        // String constants, e.g. private static final String BASE_URL = "http://localhost:8080/api/tasks";
        Matcher con = Pattern.compile("String\\s+(\\w+)\\s*=\\s*\"([^\"]+)\"").matcher(text);
        while (con.find()) bean.stringConstants.put(con.group(1), con.group(2));
        // Auth header, e.g. .header("Authorization", "Bearer " + token)
        if (text.contains("Authorization")) {
            bean.hasAuthHeader = true;
            for (String line : text.split("\\R")) {
                if (line.contains(".header(\"Authorization\"")) { bean.authSnippet = line.trim(); break; }
            }
            if (bean.authSnippet == null) {
                for (String line : text.split("\\R")) {
                    if (line.contains("Authorization")) { bean.authSnippet = line.trim(); break; }
                }
            }
        }
        for (MethodInfo m : bean.methods) {
            // Find the method signature, then capture its body by brace counting.
            Matcher sig = Pattern.compile("public\\s+(?:static\\s+)?[\\w<>, .?\\[\\]]+?\\s+" + m.name + "\\s*\\(").matcher(text);
            if (!sig.find()) continue;
            m.lineNumber = text.substring(0, sig.start()).split("\\R", -1).length;
            int open = text.indexOf('{', sig.end());
            if (open < 0) continue;
            int depth = 0; int end = -1;
            for (int i = open; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '{') depth++;
                if (c == '}') { depth--; if (depth == 0) { end = i; break; } }
            }
            if (end < 0) continue;
            m.body = text.substring(open + 1, end);
            // UI assignments, e.g. this.showDialog = true; -> setShowDialog(true) in React.
            // Only for simple bodies (no if/return): a conditional assignment such as
            // LoginBean.login() setting message only on failure must not run unconditionally.
            if (!m.body.contains("if") && !m.body.contains("return")) {
                Matcher assign = Pattern.compile("(?:this\\.)?(\\w+)\\s*=\\s*(true|false|\"[^\"]*\"|[0-9]+)\\s*;").matcher(m.body);
                while (assign.find()) m.uiAssignments.put(assign.group(1), assign.group(2));
            }
            // Annotations directly above the method (look back a few lines).
            String beforeMethod = text.substring(0, sig.start());
            String[] blines = beforeMethod.split("\\R");
            StringBuilder ann = new StringBuilder();
            for (int i = Math.max(0, blines.length - 6); i < blines.length; i++) ann.append(blines[i]).append("\n");
            String annText = ann.toString();
            String methodPath = null;
            Matcher mp = Pattern.compile("@Path\\s*\\(\\s*\"([^\"]+)\"\\s*\\)").matcher(annText);
            if (mp.find()) methodPath = mp.group(1);
            String http = null;
            for (String verb : new String[]{"GET", "POST", "PUT", "DELETE", "PATCH"}) {
                if (Pattern.compile("@"+verb+"\\b").matcher(annText).find()) { http = verb; break; }
            }
            // URL literals in the body, e.g. URI.create(BASE_URL + "/" + id) or "/api/tasks"
            String urlPath = extractUrlPath(m.body, bean.stringConstants);
            if (methodPath != null || bean.classPath != null) {
                String combined = (bean.classPath != null ? bean.classPath : "")
                        + (methodPath != null ? methodPath : "");
                if (!combined.isEmpty()) {
                    m.endpointPath = combined;
                    m.endpointFound = true;
                    m.endpointSource = "@Path" + (http != null ? " + @" + http : "");
                }
            }
            if (!m.endpointFound && urlPath != null) {
                m.endpointPath = urlPath;
                m.endpointFound = true;
                m.endpointSource = "URL literal / HttpClient in " + bean.className + ".java";
            }
            if (http != null) m.httpMethod = http;
            if (m.httpMethod == null && m.endpointFound) {
                m.httpMethod = httpMethodFromBodyOrName(m);
            }
            if (m.httpMethod == null) m.httpMethod = httpMethodFromBodyOrName(m);
            // Service call, e.g. taskService.findAll() / taskService.delete(task.getId())
            for (FieldInfo f : bean.fields) {
                if (!f.isService) continue;
                // Find the field name: it is the field whose type is the service class.
                // Field names are not stored with types here, so match any "<word>.method("
                // and resolve the target class from the field list below.
            }
            // Generic service-call scan: <field>.<method>(args) where <field> is an injected field name.
            // Field names are recovered from the source text for injected fields.
            Matcher svc = Pattern.compile("(\\w+)\\.(\\w+)\\s*\\(").matcher(m.body);
            while (svc.find()) {
                String fieldName = svc.group(1);
                // Record the call if the field is declared in this class, even if
                // the service class has not been parsed yet - resolveDelegatedEndpoints
                // (called after all beans are parsed) checks it is a real service.
                Matcher fd = Pattern.compile("(?:private|protected)\\s+(\\w+)\\s+" + fieldName + "\\s*;").matcher(text);
                if (fd.find()) {
                    m.serviceCallTarget = fd.group(1);
                    m.serviceCallMethod = svc.group(2);
                    m.serviceCallArgs = splitTopLevel(balancedParenContent(m.body, svc.end() - 1));
                    break;
                }
            }
            // Convert {id} placeholders in a @Path to ${id} style later, in generateApiTs.
        }
    }


    /** Content inside the parens starting at the '(' at index open (balanced, so nested calls work). */
    private static String balancedParenContent(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            if (c == ')') { depth--; if (depth == 0) return text.substring(open + 1, i); }
        }
        return "";
    }

    private String httpMethodFromBodyOrName(MethodInfo m) {
        String b = m.body == null ? "" : m.body;
        if (b.contains(".GET()") || b.contains("HttpRequest") && b.contains(".GET")) return "GET";
        if (b.contains(".POST(")) return "POST";
        if (b.contains(".PUT(")) return "PUT";
        if (b.contains(".DELETE()")) return "DELETE";
        String n = m.name.toLowerCase();
        if (n.startsWith("find") || n.startsWith("get") || n.startsWith("load") || n.startsWith("list")) return "GET";
        if (n.startsWith("delete") || n.startsWith("remove")) return "DELETE";
        if (n.startsWith("update") || n.startsWith("put")) return "PUT";
        if (n.startsWith("save") || n.startsWith("create") || n.startsWith("add")) return "POST";
        return "POST";
    }

    /** Extract a path like "/api/tasks" or "/api/tasks/${id}" from a method body, or null. */
    private String extractUrlPath(String body, Map<String, String> constants) {
        if (body == null) return null;
        // BASE_URL + "/" + id  (BASE_URL is a constant holding e.g. http://host/api/tasks)
        for (Map.Entry<String, String> e : constants.entrySet()) {
            String basePath = stripHost(e.getValue());
            Matcher concat = Pattern.compile(Pattern.quote(e.getKey()) + "\\s*\\+\\s*\"/\"\\s*\\+\\s*([\\w.()]+)").matcher(body);
            if (concat.find()) {
                String arg = concat.group(1).replaceAll("\\.get([A-Z]\\w*)\\(\\)", ".$1");
                // task.getId() -> task.id
                arg = replaceGetter(arg, "get");
                return basePath + "/${" + arg + "}";
            }
            Matcher concat2 = Pattern.compile(Pattern.quote(e.getKey()) + "\\s*\\+\\s*\"([^\"]+)\"").matcher(body);
            if (concat2.find()) return basePath + concat2.group(1);
            if (body.contains(e.getKey()) && body.contains(".GET") || body.contains(e.getKey()) && body.contains("HttpRequest")) {
                return basePath;
            }
        }
        // Plain string literal containing /api/
        Matcher lit = Pattern.compile("\"([^\"]*(/api/[^\"]*))\"").matcher(body);
        if (lit.find()) {
            String v = lit.group(1);
            return stripHost(v);
        }
        return null;
    }

    private static String stripHost(String url) {
        if (url == null) return null;
        // http://localhost:8080/api/tasks -> /api/tasks ; /api/tasks stays as-is
        Matcher m = Pattern.compile("^https?://[^/]+(/.*)$").matcher(url.trim());
        if (m.find()) return m.group(1);
        return url.trim();
    }

    /**
     * Resolve delegated endpoints: a controller/bean method that calls a service
     * (e.g. TaskController.deleteTask() -> taskService.delete(task.getId()))
     * reuses that service method's real endpoint, with path parameters mapped
     * from the service call arguments. Called after all beans are parsed.
     */
    private void resolveDelegatedEndpoints() {
        for (BeanInfo bean : beansByClass.values()) {
            for (MethodInfo m : bean.methods) {
                if (m.serviceCallTarget == null || m.endpointFound) continue;
                BeanInfo svc = beansByClass.get(m.serviceCallTarget);
                if (svc == null) continue;
                MethodInfo sm = svc.method(m.serviceCallMethod);
                if (sm == null || !sm.endpointFound) continue;
                m.httpMethod = sm.httpMethod;
                m.endpointSource = "via " + svc.className + "." + sm.name + "() -> "
                        + sm.httpMethod + " " + sm.endpointPath;
                // Map {id} in the service path to the call argument, e.g. task.getId() -> task.id
                String path = sm.endpointPath;
                if (path != null && path.contains("{")) {
                    // Service params in order; call args in order.
                    List<Param> sparams = sm.callableParams();
                    for (int i = 0; i < sparams.size() && i < m.serviceCallArgs.size(); i++) {
                        String pname = sparams.get(i).name;
                        String argTs = replaceGetter(m.serviceCallArgs.get(i).trim(), "get");
                        path = path.replace("{" + pname + "}", "${" + argTs + "}");
                    }
                } else if (path != null && path.contains("${")) {
                    // Service path already in ${...} form (from a URL literal); map its param.
                    List<Param> sparams = sm.callableParams();
                    Matcher pm = Pattern.compile("\\$\\{([^}]+)\\}").matcher(path);
                    StringBuffer sb = new StringBuffer();
                    while (pm.find()) {
                        String expr = pm.group(1);
                        String replacement = expr;
                        for (int i = 0; i < sparams.size() && i < m.serviceCallArgs.size(); i++) {
                            if (sparams.get(i).name.equals(expr)) {
                                replacement = replaceGetter(m.serviceCallArgs.get(i).trim(), "get");
                            }
                        }
                        pm.appendReplacement(sb, Matcher.quoteReplacement("${" + replacement + "}"));
                    }
                    pm.appendTail(sb);
                    path = sb.toString();
                }
                m.endpointPath = path;
                m.endpointFound = true;
            }
        }
    }

    // ------------------------------------------------------------------
    // Java -> TypeScript type mapping
    // ------------------------------------------------------------------

    /** Map a Java type to its TypeScript equivalent. Unknown types are kept as-is (a model/enum name). */
    private String javaTypeToTs(String javaType) {
        if (javaType == null) return "string";
        String t = javaType.trim().replace("?", "").replace("final ", "").trim();
        Matcher list = Pattern.compile("^(?:List|Set|Collection|ArrayList)<\\s*(.+?)\\s*>$").matcher(t);
        if (list.matches()) return javaTypeToTs(list.group(1)) + "[]";
        Matcher map = Pattern.compile("^Map<\\s*(.+?)\\s*,\\s*(.+?)\\s*>$").matcher(t);
        if (map.matches()) return "Record<string, " + javaTypeToTs(map.group(2)) + ">";
        if (t.endsWith("[]")) return javaTypeToTs(t.substring(0, t.length() - 2)) + "[]";
        return switch (t) {
            case "String", "char", "Character" -> "string";
            case "int", "Integer", "long", "Long", "short", "Short", "byte", "Byte",
                 "double", "Double", "float", "Float", "BigDecimal", "BigInteger", "Number" -> "number";
            case "boolean", "Boolean" -> "boolean";
            case "void" -> "void";
            case "LocalDate", "LocalDateTime", "LocalTime", "Date", "Instant" -> "string";
            case "Object" -> "any";
            default -> t; // enum, model or bean name - generated as a TS type of the same name
        };
    }

    private String initialValueFor(String tsType, String javaType) {
        if (javaType != null && enumsByName.containsKey(javaType.trim())) {
            List<String> values = enumsByName.get(javaType.trim()).enumValues;
            return values.isEmpty() ? "\"\"" : "\"" + values.get(0) + "\"";
        }
        if (tsType.endsWith("[]")) return "[]";
        if ("string".equals(tsType)) {
            if (javaType != null && enumsByName.containsKey(javaType.trim())) {
                List<String> values = enumsByName.get(javaType.trim()).enumValues;
                return values.isEmpty() ? "\"\"" : "\"" + values.get(0) + "\"";
            }
            return "\"\"";
        }
        if ("number".equals(tsType)) return "0";
        if ("boolean".equals(tsType)) return "false";
        if (tsType.startsWith("Record<")) return "{}";
        return "null"; // object / model type
    }

    // ------------------------------------------------------------------
    // Small string helpers
    // ------------------------------------------------------------------

    private static String capitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String decapitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String toPascalCase(String s) {
        StringBuilder out = new StringBuilder();
        for (String part : s.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) out.append(capitalize(part));
        }
        if (out.length() == 0) out.append("Page");
        return out.toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void writeFile(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    /** Parse attributes like {@code id="x" value="#{bean.prop}"} into an ordered map. */
    private static Map<String, String> parseAttrs(String attrText) {
        Map<String, String> attrs = new LinkedHashMap<>();
        if (attrText == null) return attrs;
        Matcher m = Pattern.compile("([\\w:.-]+)\\s*=\\s*\"([^\"]*)\"|([\\w:.-]+)\\s*=\\s*'([^']*)'").matcher(attrText);
        while (m.find()) {
            if (m.group(1) != null) attrs.put(m.group(1), m.group(2));
            else attrs.put(m.group(3), m.group(4));
        }
        return attrs;
    }

    /** "#{dashboardBean.title}" -> "dashboardBean", "#{task.title}" -> "task". */
    private static String elBean(String el) {
        String inner = el.trim();
        if (inner.contains(".")) return inner.substring(0, inner.indexOf('.'));
        return inner;
    }

    /** "#{dashboardBean.title}" -> "title"; "#{task.title}" -> "title". */
    private static String elProp(String el) {
        String inner = el.trim();
        int dot = inner.indexOf('.');
        if (dot < 0) return inner;
        String rest = inner.substring(dot + 1);
        int paren = rest.indexOf('(');
        if (paren >= 0) rest = rest.substring(0, paren);
        return rest;
    }


    // ------------------------------------------------------------------
    // XHTML -> React page
    // ------------------------------------------------------------------

    private PageInfo convertXhtml(Path xhtml) throws IOException {
        String text = Files.readString(xhtml, StandardCharsets.UTF_8);
        PageInfo page = new PageInfo();
        page.source = xhtml;
        String fileName = xhtml.getFileName().toString();
        page.baseName = fileName.replaceFirst("(?i)\\.xhtml$", "");
        page.componentName = toPascalCase(page.baseName);

        // 1. Record every EL expression and every JSF tag used.
        Matcher elMatcher = Pattern.compile("#\\{([^}]+)\\}").matcher(text);
        while (elMatcher.find()) page.elExpressions.add("#{" + elMatcher.group(1) + "}");
        Matcher tagMatcher = Pattern.compile("<(h|p|ui|f|c):([A-Za-z]+)").matcher(text);
        while (tagMatcher.find()) {
            String tag = tagMatcher.group(2);
            if (!MAPPED_TAGS.contains(tag)) page.unmappedTags.add(tagMatcher.group(1) + ":" + tag);
        }

        // 2. Work out the dataTable / repeat variable types first (e.g. var="task" is a Task).
        Matcher varMatcher = Pattern.compile(
                "<(?:h|p):dataTable\\b[^>]*value=\"#\\{([^}]+)\\}\"[^>]*var=\"(\\w+)\"").matcher(text);
        while (varMatcher.find()) {
            String listEl = varMatcher.group(1);
            String elementType = elementTypeOfListEl(listEl);
            if (elementType != null) page.varTypes.put(varMatcher.group(2), elementType);
        }
        Matcher repeatMatcher = Pattern.compile(
                "<(?:ui:repeat|c:forEach)\\b[^>]*(?:value|items)=\"#\\{([^}]+)\\}\"[^>]*var=\"(\\w+)\"").matcher(text);
        while (repeatMatcher.find()) {
            String elementType = elementTypeOfListEl(repeatMatcher.group(1));
            if (elementType != null) page.varTypes.put(repeatMatcher.group(2), elementType);
        }

        // 3. Collect state (#{bean.property}) and actions (action="#{bean.method}").
        collectStatesAndActions(text, page);

        // 4. Extract the page body: inside ui:composition / h:body / body when present.
        String body = extractBody(text);
        page.bodyJsx = convertBody(body, page);
        postProcessPage(page);
        return page;
    }

    /** "dashboardBean.items" where items is List<Task> -> "Task". */
    private String elementTypeOfListEl(String el) {
        String beanName = elBean(el);
        String prop = elProp(el);
        BeanInfo bean = beansByName.get(beanName);
        if (bean == null) return null;
        FieldInfo field = bean.field(prop);
        if (field == null) return null;
        Matcher list = Pattern.compile("^(?:List|Set|Collection)<\\s*(\\w+)\\s*>$").matcher(field.javaType.trim());
        return list.matches() ? list.group(1) : null;
    }

    private void collectStatesAndActions(String text, PageInfo page) {
        // Actions first: action="..." and actionListener="..." attributes.
        Matcher actionMatcher = Pattern.compile(
                "action(?:Listener)?\\s*=\\s*\"#\\{([^}]+)\\}\"").matcher(text);
        while (actionMatcher.find()) {
            String el = actionMatcher.group(1).trim();
            String beanName = elBean(el);
            String rest = el.contains(".") ? el.substring(el.indexOf('.') + 1) : el;
            String method = rest.contains("(") ? rest.substring(0, rest.indexOf('(')) : rest;
            String arg = "";
            if (rest.contains("(") && rest.contains(")")) {
                arg = rest.substring(rest.indexOf('(') + 1, rest.lastIndexOf(')')).trim();
            }
            BeanInfo bean = beansByName.get(beanName);
            String beanClass = bean != null ? bean.className : capitalize(beanName);
            ActionInfo action = new ActionInfo(beanName, beanClass, method, arg);
            if (!arg.isEmpty()) {
                if (page.varTypes.containsKey(arg)) action.argType = page.varTypes.get(arg);
                else if (beansByName.containsKey(arg)) action.argType = capitalize(arg);
                else action.argType = "string";
            }
            if (page.actions.stream().noneMatch(a -> a.beanClass.equals(action.beanClass)
                    && a.method.equals(action.method) && a.argExpr.equals(action.argExpr))) {
                page.actions.add(action);
            }
        }
        // Handler names: handleSave when unique, otherwise handleDashboardBeanSave.
        Map<String, Long> methodCounts = page.actions.stream()
                .collect(Collectors.groupingBy(a -> a.method, Collectors.counting()));
        for (ActionInfo a : page.actions) {
            a.handlerName = methodCounts.getOrDefault(a.method, 0L) > 1
                    ? "handle" + capitalize(a.beanClass) + capitalize(a.method)
                    : "handle" + capitalize(a.method);
        }

        // State: every #{bean.property} that is not a method call and not a loop variable.
        Matcher elMatcher = Pattern.compile("#\\{([^}]+)\\}").matcher(text);
        while (elMatcher.find()) {
            String el = elMatcher.group(1).trim();
            if (el.contains("(")) continue; // method call - handled as an action
            String beanName = elBean(el);
            if (page.varTypes.containsKey(beanName)) continue; // loop var, e.g. #{task.title}
            BeanInfo bean = beansByName.get(beanName);
            if (bean == null) continue;
            String propPath = elProp(el);
            String prop = propPath.contains(".") ? propPath.substring(0, propPath.indexOf('.')) : propPath;
            if (prop.isEmpty() || page.states.containsKey(prop)) continue;
            if (bean.method(prop) != null) continue; // #{bean.save} is an action, not state
            FieldInfo field = bean.field(prop);
            if (field != null && field.isService) continue; // never turn an @Inject service into state
            String javaType = field != null ? field.javaType : "String";
            String tsType = javaTypeToTs(javaType);
            page.states.put(prop, new StateVar(prop, tsType, initialValueFor(tsType, javaType), bean.className));
        }
    }

    /** Take the content inside ui:composition / h:body / body, or the whole file. */
    private String extractBody(String text) {
        String body = text;
        Matcher comp = Pattern.compile("<ui:composition\\b[^>]*>(.*)</ui:composition>",
                Pattern.DOTALL).matcher(text);
        if (comp.find()) body = comp.group(1);
        else {
            Matcher hbody = Pattern.compile("<h:body\\b[^>]*>(.*)</h:body>", Pattern.DOTALL).matcher(text);
            if (hbody.find()) body = hbody.group(1);
            else {
                Matcher htmlBody = Pattern.compile("<body\\b[^>]*>(.*)</body>", Pattern.DOTALL).matcher(text);
                if (htmlBody.find()) body = htmlBody.group(1);
            }
        }
        // ui:define wrappers only group content - drop the tags, keep the inside.
        body = body.replaceAll("<ui:define\\b[^>]*>", "").replaceAll("</ui:define>", "");
        body = body.replaceAll("<!--.*?-->", "");
        return body;
    }

    /**
     * Convert a chunk of XHTML body to JSX. Complex blocks (dataTable,
     * repeat, dialog, select, c:if) are converted first and held in
     * placeholders, so their inner tags are not double-converted.
     */
    private String convertBody(String body, PageInfo page) {
        List<String> blocks = new ArrayList<>();
        String out = body;

        out = convertDataTables(out, page, blocks);
        out = convertRepeats(out, page, blocks);
        out = convertIfs(out, page, blocks);
        out = convertDialogs(out, page, blocks);
        out = convertSelects(out, page, blocks);
        out = convertSimpleTags(out, page);
        out = convertRemainingEl(out, page);
        out = convertPlainHtmlAttrs(out);

        // Restore the complex blocks.
        for (int i = 0; i < blocks.size(); i++) {
            out = out.replace("__BLOCK_" + i + "__", blocks.get(i));
        }
        // Tidy up: drop leftover xmlns / JSF namespace attributes and empty lines.
        out = out.replaceAll("\\s+xmlns(?::\\w+)?=\"[^\"]*\"", "");
        out = out.replaceAll("(?m)^[ \\t]*\\r?\\n", "");
        return out.trim();
    }

    private String convertDataTables(String text, PageInfo page, List<String> blocks) {
        Pattern p = Pattern.compile("<(?:h|p):dataTable\\b([^>]*)>(.*?)</(?:h|p):dataTable>",
                Pattern.DOTALL);
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String var = attrs.getOrDefault("var", "item");
            String listExpr = elFromAttr(attrs.get("value"));
            String listName = listExpr.isEmpty() ? "items" : elProp(listExpr);
            // If the value was #{taskController.tasks}, the state is "tasks".
            StringBuilder jsx = new StringBuilder();
            jsx.append("<table className=\"data-table\">\n<thead><tr>");
            List<String> headers = new ArrayList<>();
            List<String> cells = new ArrayList<>();
            Matcher col = Pattern.compile("<(?:h|p):column\\b[^>]*>(.*?)</(?:h|p):column>",
                    Pattern.DOTALL).matcher(m.group(2));
            while (col.find()) {
                String colBody = col.group(1);
                String header = "Column";
                Matcher facet = Pattern.compile(
                        "<f:facet\\s+name=\"header\">(.*?)</f:facet>", Pattern.DOTALL).matcher(colBody);
                if (facet.find()) header = facet.group(1).trim();
                headers.add(header);
                String cell = facet.replaceAll("").trim();
                cell = convertSimpleTags(cell, page);
                cell = convertRemainingEl(cell, page);
                // A button inside a column keeps its handler, with the row variable as argument.
                cells.add(cell.isEmpty() ? "" : cell);
            }
            DataTableInfo info = new DataTableInfo();
            info.listName = listName; info.var = var;
            info.elementType = elementTypeOfListEl(listExpr);
            info.headers = headers; info.cells = cells;
            // A delete button inside a column wires to that action's handler.
            for (ActionInfo a : page.actions) {
                if (m.group(2).contains(a.method)) info.deleteHandler = a.handlerName;
            }
            page.dataTables.add(info);
            for (String h : headers) jsx.append("<th>").append(h).append("</th>");
            jsx.append("</tr></thead>\n<tbody>\n{").append(listName).append(".map((")
               .append(var).append(", index) => (\n<tr key={index}>");
            for (String cell : cells) jsx.append("<td>").append(cell).append("</td>");
            jsx.append("</tr>\n))}\n</tbody>\n</table>");
            blocks.add(jsx.toString());
            m.appendReplacement(sb, Matcher.quoteReplacement("__BLOCK_" + (blocks.size() - 1) + "__"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertRepeats(String text, PageInfo page, List<String> blocks) {
        Pattern p = Pattern.compile("<(?:ui:repeat|c:forEach)\\b([^>]*)>(.*?)</(?:ui:repeat|c:forEach)>",
                Pattern.DOTALL);
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String var = attrs.getOrDefault("var", "item");
            String listExpr = elFromAttr(attrs.getOrDefault("value", attrs.get("items")));
            String listName = listExpr.isEmpty() ? "items" : elProp(listExpr);
            String inner = convertSimpleTags(m.group(2), page);
            inner = convertRemainingEl(inner, page);
            String jsx = "{" + listName + ".map((" + var + ", index) => (\n<div key={index}>"
                    + inner.trim() + "</div>\n))}";
            blocks.add(jsx);
            m.appendReplacement(sb, Matcher.quoteReplacement("__BLOCK_" + (blocks.size() - 1) + "__"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertIfs(String text, PageInfo page, List<String> blocks) {
        Pattern p = Pattern.compile("<c:if\\b([^>]*)>(.*?)</c:if>", Pattern.DOTALL);
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String cond = elToJsxExpr(attrs.getOrDefault("test", "true"), page);
            String inner = convertSimpleTags(m.group(2), page);
            inner = convertRemainingEl(inner, page);
            String jsx = "{" + cond + " && (<>\n" + inner.trim() + "\n</>)}";
            blocks.add(jsx);
            m.appendReplacement(sb, Matcher.quoteReplacement("__BLOCK_" + (blocks.size() - 1) + "__"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertDialogs(String text, PageInfo page, List<String> blocks) {
        Pattern p = Pattern.compile("<p:dialog\\b([^>]*)>(.*?)</p:dialog>", Pattern.DOTALL);
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String header = attrs.getOrDefault("header", "Dialog");
            String visible = elFromAttr(attrs.get("visible"));
            String cond = visible.isEmpty() ? "true" : elProp(visible);
            String inner = convertSimpleTags(m.group(2), page);
            inner = convertRemainingEl(inner, page);
            String jsx = "{" + cond + " && (\n<div className=\"modal\" role=\"dialog\">\n"
                    + "<div className=\"modal-content\">\n<h2>" + header + "</h2>\n"
                    + inner.trim() + "\n</div>\n</div>\n)}";
            blocks.add(jsx);
            m.appendReplacement(sb, Matcher.quoteReplacement("__BLOCK_" + (blocks.size() - 1) + "__"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertSelects(String text, PageInfo page, List<String> blocks) {
        Pattern p = Pattern.compile("<(?:h|p):selectOneMenu\\b([^>]*)>(.*?)</(?:h|p):selectOneMenu>",
                Pattern.DOTALL);
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String valueExpr = elFromAttr(attrs.get("value"));
            String state = valueExpr.isEmpty() ? "" : elProp(valueExpr);
            String setter = "set" + capitalize(state);
            StringBuilder options = new StringBuilder();
            Matcher item = Pattern.compile("<f:selectItem\\b([^>]*)/?>").matcher(m.group(2));
            boolean foundItem = false;
            while (item.find()) {
                foundItem = true;
                Map<String, String> ia = parseAttrs(item.group(1));
                String v = ia.getOrDefault("itemValue", ia.getOrDefault("value", ""));
                String label = ia.getOrDefault("itemLabel", ia.getOrDefault("label", v));
                options.append("<option value=\"").append(v).append("\">").append(label).append("</option>\n");
            }
            if (!foundItem) {
                // No explicit items: if the bound field is an enum, offer its values.
                String enumType = enumTypeOfState(page, state);
                if (enumType != null && enumsByName.containsKey(enumType)) {
                    for (String v : enumsByName.get(enumType).enumValues) {
                        options.append("<option value=\"").append(v).append("\">").append(v).append("</option>\n");
                    }
                } else {
                    options.append("<option value=\"\">-- select --</option>\n");
                }
            }
            String cast = "";
            String enumType = enumTypeOfState(page, state);
            if (enumType != null) cast = " as " + enumType;
            String jsx = "<select id=\"" + attrs.getOrDefault("id", state) + "\" value={" + state + "} "
                    + "onChange={(e) => " + setter + "(e.target.value" + cast + ")}>\n"
                    + options + "</select>";
            blocks.add(jsx);
            m.appendReplacement(sb, Matcher.quoteReplacement("__BLOCK_" + (blocks.size() - 1) + "__"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Java type of the field behind a state variable, when it is an enum. */
    private String enumTypeOfState(PageInfo page, String state) {
        StateVar sv = page.states.get(state);
        if (sv == null) return null;
        BeanInfo bean = beansByClass.get(sv.beanClass);
        if (bean == null) return null;
        FieldInfo f = bean.field(state);
        if (f == null) return null;
        return enumsByName.containsKey(f.javaType.trim()) ? f.javaType.trim() : null;
    }

    /** Strip "#{...}" to the inside, or return "" for a missing attribute. */
    private static String elFromAttr(String attr) {
        if (attr == null) return "";
        Matcher m = Pattern.compile("#\\{([^}]+)\\}").matcher(attr.trim());
        return m.find() ? m.group(1).trim() : attr.trim();
    }

    /** "#{dashboardBean.showDialog}" -> "showDialog"; "#{task.title}" -> "task.title". */
    private String elToJsxExpr(String expr, PageInfo page) {
        String inner = elFromAttr(expr);
        if (inner.isEmpty()) return "true";
        // Keep loop variables (task.title) intact, strip known bean prefixes.
        String bean = elBean(inner);
        if (page.varTypes.containsKey(bean)) return inner; // loop var, e.g. #{task.title}
        if (beansByName.containsKey(bean)) {
            String rest = inner.substring(inner.indexOf('.') + 1);
            // Very simple comparison support: #{bean.flag == true}
            return rest.replace("==", "===").replace("!=", "!==");
        }
        return inner;
    }


    // ------------------------------------------------------------------
    // Simple (single-tag) conversions
    // ------------------------------------------------------------------

    private String convertSimpleTags(String text, PageInfo page) {
        String out = text;

        // Forms and layout containers.
        out = out.replaceAll("<(?:h|p):form\\b[^>]*>", "<form onSubmit={(e) => e.preventDefault()}>");
        out = out.replaceAll("</(?:h|p):form>", "</form>");
        out = out.replaceAll("<h:panelGrid\\b[^>]*columns=\"(\\d+)\"[^>]*>",
                "<div className=\"grid grid-cols-$1 gap-4\">");
        out = out.replaceAll("<h:panelGrid\\b[^>]*>", "<div className=\"grid gap-4\">");
        out = out.replaceAll("</h:panelGrid>", "</div>");
        out = out.replaceAll("<h:panelGroup\\b[^>]*>", "<div>");
        out = out.replaceAll("</h:panelGroup>", "</div>");
        out = out.replaceAll("<h:head\\b[^>]*>", "").replaceAll("</h:head>", "");
        out = out.replaceAll("<h:body\\b[^>]*>", "<div>").replaceAll("</h:body>", "</div>");

        out = convertInputs(out, page);
        out = convertOutputs(out, page);
        out = convertButtons(out, page);
        out = convertCalendar(out, page);
        out = convertCheckbox(out, page);

        // Messages.
        out = out.replaceAll("<(?:h|p):messages?\\b[^>]*/>", "<div className=\"message\"></div>");
        out = out.replaceAll("<(?:h|p):messages?\\b[^>]*>.*?</(?:h|p):messages?>",
                "<div className=\"message\"></div>");

        // Anything left with a JSF/PrimeFaces prefix could not be mapped cleanly.
        // Keep its inner content inside a plain div and record it as unmapped.
        Matcher left = Pattern.compile("<(h|p|ui|f|c):([A-Za-z]+)\\b[^>]*/>").matcher(out);
        StringBuffer sb = new StringBuffer();
        while (left.find()) {
            String tag = left.group(1) + ":" + left.group(2);
            if (!MAPPED_TAGS.contains(left.group(2))) page.unmappedTags.add(tag);
            left.appendReplacement(sb, Matcher.quoteReplacement(
                    "<div data-unmapped=\"" + tag + "\"></div>"));
        }
        left.appendTail(sb);
        out = sb.toString();
        out = out.replaceAll("<(h|p|ui|f|c):[A-Za-z]+\\b[^>]*>", "<div>");
        out = out.replaceAll("</(h|p|ui|f|c):[A-Za-z]+>", "</div>");
        return out;
    }

    private String convertInputs(String text, PageInfo page) {
        String out = text;
        // h:inputText / p:inputText and h:inputSecret -> <input>
        for (String kind : new String[]{"inputText", "inputSecret"}) {
            String type = "inputSecret".equals(kind) ? "password" : "text";
            Pattern p = Pattern.compile("<(?:h|p):" + kind + "\\b([^>]*?)/?>");
            Matcher m = p.matcher(out);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                Map<String, String> attrs = parseAttrs(m.group(1));
                String state = stateFromValue(attrs.get("value"));
                String id = attrs.getOrDefault("id", state);
                String jsx = state.isEmpty()
                        ? "<input type=\"" + type + "\" id=\"" + id + "\" />"
                        : "<input type=\"" + type + "\" id=\"" + id + "\" value={" + state + "} "
                        + "onChange={(e) => set" + capitalize(state) + "(e.target.value)} />";
                m.appendReplacement(sb, Matcher.quoteReplacement(jsx));
            }
            m.appendTail(sb);
            out = sb.toString();
        }
        // h:inputTextarea -> <textarea>
        Pattern ta = Pattern.compile("<h:inputTextarea\\b([^>]*?)(?:/>|>(.*?)</h:inputTextarea>)",
                Pattern.DOTALL);
        Matcher tm = ta.matcher(out);
        StringBuffer tsb = new StringBuffer();
        while (tm.find()) {
            Map<String, String> attrs = parseAttrs(tm.group(1));
            String state = stateFromValue(attrs.get("value"));
            String id = attrs.getOrDefault("id", state);
            String jsx = state.isEmpty()
                    ? "<textarea id=\"" + id + "\"></textarea>"
                    : "<textarea id=\"" + id + "\" value={" + state + "} "
                    + "onChange={(e) => set" + capitalize(state) + "(e.target.value)}></textarea>";
            tm.appendReplacement(tsb, Matcher.quoteReplacement(jsx));
        }
        tm.appendTail(tsb);
        return tsb.toString();
    }

    private String convertOutputs(String text, PageInfo page) {
        String out = text;
        // h:outputLabel -> <label htmlFor>
        Pattern label = Pattern.compile("<h:outputLabel\\b([^>]*?)(?:/>|>(.*?)</h:outputLabel>)",
                Pattern.DOTALL);
        Matcher lm = label.matcher(out);
        StringBuffer lsb = new StringBuffer();
        while (lm.find()) {
            Map<String, String> attrs = parseAttrs(lm.group(1));
            String forAttr = attrs.getOrDefault("for", "");
            String value = attrs.get("value");
            String content = value != null ? elOrText(value, page) : (lm.group(2) != null ? lm.group(2) : "");
            lm.appendReplacement(lsb, Matcher.quoteReplacement(
                    "<label htmlFor=\"" + forAttr + "\">" + content + "</label>"));
        }
        lm.appendTail(lsb);
        out = lsb.toString();

        // h:outputText -> <span>
        Pattern ot = Pattern.compile("<h:outputText\\b([^>]*?)(?:/>|>(.*?)</h:outputText>)",
                Pattern.DOTALL);
        Matcher om = ot.matcher(out);
        StringBuffer osb = new StringBuffer();
        while (om.find()) {
            Map<String, String> attrs = parseAttrs(om.group(1));
            String value = attrs.get("value");
            String content = value != null ? elOrText(value, page)
                    : (om.group(2) != null ? convertRemainingEl(om.group(2), page) : "");
            om.appendReplacement(osb, Matcher.quoteReplacement("<span>" + content + "</span>"));
        }
        om.appendTail(osb);
        return osb.toString();
    }

    /** A value attribute that is EL becomes "{prop}", a literal stays as plain text. */
    private String elOrText(String value, PageInfo page) {
        if (value == null) return "";
        Matcher m = Pattern.compile("#\\{([^}]+)\\}").matcher(value.trim());
        if (m.find()) return "{" + elToJsxExpr(m.group(1), page) + "}";
        return value;
    }

    /** "#{bean.prop}" -> "prop"; a literal value -> "" (no state). */
    private String stateFromValue(String valueAttr) {
        if (valueAttr == null) return "";
        String inner = elFromAttr(valueAttr);
        if (inner.isEmpty() || !valueAttr.contains("#{")) return "";
        return elProp(inner);
    }

    private String convertButtons(String text, PageInfo page) {
        String out = text;
        Pattern p = Pattern.compile(
                "<(?:h|p):(?:commandButton|commandLink|button)\\b([^>]*?)(?:/>|>(.*?)</(?:h|p):(?:commandButton|commandLink|button)>)",
                Pattern.DOTALL);
        Matcher m = p.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String label = attrs.getOrDefault("value", m.group(2) != null ? m.group(2).trim() : "Submit");
            List<String> handlers = new ArrayList<>();
            for (String key : new String[]{"action", "actionListener"}) {
                String el = elFromAttr(attrs.get(key));
                if (!el.isEmpty()) {
                    ActionInfo a = findAction(page, el);
                    if (a != null) {
                        if (a.argExpr.isEmpty()) handlers.add(a.handlerName + "()");
                        else handlers.add(a.handlerName + "(" + a.argExpr + ")");
                    }
                }
            }
            String onClick = "";
            if (handlers.size() == 1) onClick = " onClick={() => " + handlers.get(0) + "}";
            else if (handlers.size() > 1) {
                onClick = " onClick={() => { " + handlers.stream()
                        .map(h -> h + ";").collect(Collectors.joining(" ")) + " }}";
            }
            // commandLink renders as a link, everything else as a button.
            String jsx = m.group(0).contains("commandLink")
                    ? "<a href=\"#\"" + onClick + ">" + label + "</a>"
                    : "<button type=\"button\"" + onClick + ">" + label + "</button>";
            m.appendReplacement(sb, Matcher.quoteReplacement(jsx));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private ActionInfo findAction(PageInfo page, String el) {
        String beanName = elBean(el);
        String rest = el.contains(".") ? el.substring(el.indexOf('.') + 1) : el;
        String method = rest.contains("(") ? rest.substring(0, rest.indexOf('(')) : rest;
        return page.actions.stream()
                .filter(a -> a.beanName.equals(beanName) && a.method.equals(method))
                .findFirst().orElse(null);
    }

    private String convertCalendar(String text, PageInfo page) {
        Pattern p = Pattern.compile("<p:calendar\\b([^>]*?)/?>");
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String state = stateFromValue(attrs.get("value"));
            String id = attrs.getOrDefault("id", state);
            String jsx = state.isEmpty()
                    ? "<input type=\"date\" id=\"" + id + "\" />"
                    : "<input type=\"date\" id=\"" + id + "\" value={" + state + "} "
                    + "onChange={(e) => set" + capitalize(state) + "(e.target.value)} />";
            m.appendReplacement(sb, Matcher.quoteReplacement(jsx));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertCheckbox(String text, PageInfo page) {
        Pattern p = Pattern.compile("<h:selectBooleanCheckbox\\b([^>]*?)/?>");
        Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String state = stateFromValue(attrs.get("value"));
            String id = attrs.getOrDefault("id", state);
            String jsx = state.isEmpty()
                    ? "<input type=\"checkbox\" id=\"" + id + "\" />"
                    : "<input type=\"checkbox\" id=\"" + id + "\" checked={" + state + "} "
                    + "onChange={(e) => set" + capitalize(state) + "(e.target.checked)} />";
            m.appendReplacement(sb, Matcher.quoteReplacement(jsx));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Any EL left in plain text becomes {expression} with the bean prefix stripped. */
    private String convertRemainingEl(String text, PageInfo page) {
        Matcher m = Pattern.compile("#\\{([^}]+)\\}").matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String expr = m.group(1).trim();
            String replacement;
            if (expr.contains("(")) {
                ActionInfo a = findAction(page, expr);
                replacement = a != null ? "{" + a.handlerName + "}" : "{/* TODO: JSF2REACT: " + expr + " */}";
            } else {
                replacement = "{" + elToJsxExpr(expr, page) + "}";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String convertPlainHtmlAttrs(String text) {
        return text.replaceAll("\\sstyleClass=\"([^\"]*)\"", " className=\"$1\"")
                .replaceAll("(?m)(<label[^>]*?)\\sfor=\"([^\"]*)\"", "$1 htmlFor=\"$2\"");
    }


    // ------------------------------------------------------------------
    // React page generation
    // ------------------------------------------------------------------

    /** One dataTable found in a page, kept so a reusable TaskList component can be built from it. */
    static class DataTableInfo {
        String listName; String var; String elementType;
        List<String> headers = new ArrayList<>(); List<String> cells = new ArrayList<>();
        String deleteHandler; // e.g. "handleDeleteTask", or "" when there is no delete button
    }

    /** One reusable component extracted from a page, e.g. TaskList or TaskForm. */
    static class ComponentInfo {
        String name; String fileName; String content;
        ComponentInfo(String name, String fileName, String content) {
            this.name = name; this.fileName = fileName; this.content = content;
        }
    }

    private String generatePageTsx(PageInfo page) {
        StringBuilder out = new StringBuilder();
        out.append("// Generated from ").append(page.source.getFileName())
           .append(" by the Taskly JSF-to-React converter.\n")
           .append("// TODO: JSF2REACT: review the TODOs in this file and in CONVERSION-REPORT.md, then\n")
           .append("// wire the API stubs in src/api/ to your real backend.\n");
        out.append("import { useState } from 'react';\n");

        // API imports: one namespace import per bean referenced on this page.
        Set<String> apiBeans = new TreeSet<>();
        for (StateVar s : page.states.values()) apiBeans.add(s.beanClass);
        for (ActionInfo a : page.actions) apiBeans.add(a.beanClass);
        for (String beanClass : apiBeans) {
            if (beansByClass.containsKey(beanClass) && !"MODEL".equals(beansByClass.get(beanClass).kind)
                    && !"ENUM".equals(beansByClass.get(beanClass).kind)) {
                out.append("import * as ").append(beanClass).append("Api from '../api/")
                   .append(beanClass).append("';\n");
            }
        }
        // Service API import, used by the useTasks hook / task loading.
        if (page.useTasksHook && beansByClass.containsKey("TaskService")) {
            // The hook imports the service itself; the page only needs the hook.
        }
        if (page.useTasksHook) out.append("import { useTasks } from '../hooks/useTasks';\n");
        // Type imports: enums and models used by state / handlers.
        Set<String> typeImports = new TreeSet<>();
        for (StateVar s : page.states.values()) {
            if (enumsByName.containsKey(s.tsType.replace("[]", ""))) typeImports.add(s.tsType.replace("[]", ""));
            BeanInfo b = beansByClass.get(s.beanClass);
            if (b != null && b.field(s.name) != null) {
                String jt = b.field(s.name).javaType;
                if (jt != null && jt.contains("<")) {
                    Matcher em = Pattern.compile("<\\s*(\\w+)\\s*>").matcher(jt);
                    if (em.find() && beansByClass.containsKey(em.group(1))) typeImports.add(em.group(1));
                } else if (jt != null && beansByClass.containsKey(jt.trim())) {
                    typeImports.add(jt.trim());
                }
            }
        }
        for (ActionInfo a : page.actions) {
            if (a.argType != null && !a.argType.isEmpty() && beansByClass.containsKey(a.argType)) {
                typeImports.add(a.argType);
            }
        }
        for (String t : typeImports) {
            if (enumsByName.containsKey(t)) {
                out.append("import type { ").append(t).append(" } from '../types/").append(t).append("';\n");
            } else if (beansByClass.containsKey(t)) {
                out.append("import type { ").append(t).append(" } from '../types/").append(t).append("';\n");
            }
        }
        // Component imports.
        for (ComponentInfo c : page.components) {
            out.append("import { ").append(c.name).append(" } from '../components/").append(c.name).append("';\n");
        }
        out.append("\n");
        out.append("export default function ").append(page.componentName).append("() {\n");

        // State. The "tasks" list comes from the useTasks hook when one was generated.
        for (StateVar s : page.states.values()) {
            if (page.useTasksHook && "tasks".equals(s.name)) continue;
            String typeAnn = "null".equals(s.initial) ? s.tsType + " | null" : s.tsType;
            out.append("  const [").append(s.name).append(", set").append(capitalize(s.name))
               .append("] = useState<").append(typeAnn).append(">(").append(s.initial).append(");\n");
        }
        if (page.useTasksHook) {
            out.append("  const { tasks, loading: tasksLoading, reloadTasks } = useTasks();\n");
        }

        // Button handlers: each one calls the matching generated API stub.
        for (ActionInfo a : page.actions) {
            String apiNs = a.beanClass + "Api";
            String paramList = "";
            String callArgs = "";
            if (a.argExpr != null && !a.argExpr.isEmpty() && a.argType != null && !a.argType.isEmpty()) {
                paramList = a.argExpr + ": " + a.argType;
                callArgs = a.argExpr;
            }
            out.append("\n  // TODO: JSF2REACT: was #{").append(a.beanName).append(".").append(a.method)
               .append("} in JSF - wire ").append(apiNs).append(".").append(a.method)
               .append(" to your real backend API (see src/api/").append(a.beanClass).append(".ts).\n");
            out.append("  const ").append(a.handlerName).append(" = async (")
               .append(paramList).append(") => {\n");
            out.append("    await ").append(apiNs).append(".").append(a.method)
               .append("(").append(callArgs).append(");\n");
            BeanInfo actionBean = beansByClass.get(a.beanClass);
            if (actionBean != null && actionBean.method(a.method) != null) {
                for (Map.Entry<String, String> assign : actionBean.method(a.method).uiAssignments.entrySet()) {
                    out.append("    set").append(capitalize(assign.getKey())).append("(")
                       .append(assign.getValue()).append(");\n");
                }
            }
            if (page.useTasksHook && a.method.toLowerCase().contains("delete")) {
                out.append("    reloadTasks();\n");
            }
            out.append("  };\n");
        }

        out.append("\n  return (\n    <div className=\"page\">\n");
        out.append("      <h1>").append(page.componentName).append("</h1>\n");
        String indented = page.bodyJsx.lines()
                .map(l -> "      " + l).collect(Collectors.joining("\n"));
        out.append(indented).append("\n    </div>\n  );\n}\n");
        return out.toString();
    }

    // ------------------------------------------------------------------
    // TypeScript types (src/types/) and API stubs (src/api/)
    // ------------------------------------------------------------------

    /** Interface for a bean / controller / model, e.g. src/types/Task.ts. */
    private String generateTypesTs(BeanInfo bean) {
        StringBuilder out = new StringBuilder();
        out.append("// Generated from ").append(bean.className).append(".java by the Taskly JSF-to-React converter.\n");
        Set<String> imports = new TreeSet<>();
        for (FieldInfo f : bean.fields) {
            if (f.isService) continue;
            String base = f.javaType.replaceAll("<.*>", "").trim();
            if (enumsByName.containsKey(base)) imports.add(base);
            else if (beansByClass.containsKey(base) && !base.equals(bean.className)) imports.add(base);
            Matcher em = Pattern.compile("<\\s*(\\w+)\\s*>").matcher(f.javaType);
            while (em.find()) {
                if (enumsByName.containsKey(em.group(1)) || beansByClass.containsKey(em.group(1))) {
                    imports.add(em.group(1));
                }
            }
        }
        for (String imp : imports) {
            out.append("import type { ").append(imp).append(" } from './").append(imp).append("';\n");
        }
        if (!imports.isEmpty()) out.append("\n");
        out.append("export interface ").append(bean.className).append(" {\n");
        for (FieldInfo f : bean.fields) {
            if (f.isService) continue; // @Inject services are not data - see src/api/ instead
            out.append("  ").append(f.name).append(": ").append(javaTypeToTs(f.javaType)).append(";\n");
        }
        out.append("}\n");
        return out.toString();
    }

    /** Enum as a TypeScript union type, e.g. src/types/TaskStatus.ts. */
    private String generateEnumTs(BeanInfo bean) {
        StringBuilder out = new StringBuilder();
        out.append("// Generated from ").append(bean.className).append(".java by the Taskly JSF-to-React converter.\n");
        out.append("export type ").append(bean.className).append(" = ");
        out.append(bean.enumValues.stream().map(v -> "'" + v + "'").collect(Collectors.joining(" | ")));
        out.append(";\n\n");
        out.append("export const ").append(bean.className).append("Values: ")
           .append(bean.className).append("[] = [");
        out.append(bean.enumValues.stream().map(v -> "'" + v + "'").collect(Collectors.joining(", ")));
        out.append("];\n");
        return out.toString();
    }

    /**
     * API functions for a bean / controller / service, e.g. src/api/TaskService.ts.
     *
     * <p><b>The backend is NOT changed.</b> Endpoints come ONLY from the Java code
     * (see analyzeMethodEndpoints): JAX-RS annotations, URL literals, HttpClient
     * calls, or a delegated service call. A method with a real endpoint gets a
     * fetch() to that exact path, with the base URL from
     * {@code VITE_API_BASE_URL} (see .env.example / src/api/http.ts). A method
     * with no endpoint gets a clearly-marked TODO stub with its Java file/line
     * and NO invented URL.</p>
     */
    /** TypeScript-safe name for a Java method: 'delete' is reserved in TS, so it becomes 'deleteById'. */
    private static String tsMethodName(String javaName, List<Param> params) {
        if ("delete".equals(javaName)) return "deleteById";
        if ("new".equals(javaName) || "class".equals(javaName) || "function".equals(javaName)) return javaName + "Item";
        return javaName;
    }

    private String generateApiTs(BeanInfo bean) {
        StringBuilder out = new StringBuilder();
        out.append("// Generated from ").append(bean.className).append(".java by the Taskly JSF-to-React converter.\n")
           .append("// The backend is UNCHANGED: this file talks to the same REST API the\n")
           .append("// Java service already used. Base URL: VITE_API_BASE_URL (see .env.example).\n");
        if (bean.hasAuthHeader) {
            out.append("// Auth: this Java class sent an Authorization header")
               .append(bean.authSnippet != null ? " (" + bean.authSnippet + ")" : "")
               .append(" - carried over via authHeaders() in ./http.\n");
        }
        Set<String> imports = new TreeSet<>();
        for (MethodInfo m : bean.methods) {
            if (m.isGetter() || m.isSetter()) continue;
            for (Param par : m.callableParams()) {
                String base = par.javaType.replaceAll("<.*>", "").trim();
                if (enumsByName.containsKey(base) || beansByClass.containsKey(base)) imports.add(base);
                Matcher em = Pattern.compile("<\\s*(\\w+)\\s*>").matcher(par.javaType);
                while (em.find()) {
                    if (enumsByName.containsKey(em.group(1)) || beansByClass.containsKey(em.group(1))) imports.add(em.group(1));
                }
            }
            String ret = m.returnJava.replaceAll("<.*>", "").trim();
            if (enumsByName.containsKey(ret) || beansByClass.containsKey(ret)) imports.add(ret);
            Matcher em = Pattern.compile("<\\s*(\\w+)\\s*>").matcher(m.returnJava);
            while (em.find()) {
                if (enumsByName.containsKey(em.group(1)) || beansByClass.containsKey(em.group(1))) imports.add(em.group(1));
            }
        }
        boolean anyRealEndpoint = bean.methods.stream().anyMatch(m -> !m.isGetter() && !m.isSetter() && m.endpointFound);
        if (anyRealEndpoint) {
            out.append("import { apiUrl, authHeaders } from './http';\n");
        }
        for (String imp : imports) {
            out.append("import type { ").append(imp).append(" } from '../types/").append(imp).append("';\n");
        }
        if (!imports.isEmpty() || anyRealEndpoint) out.append("\n");

        for (MethodInfo m : bean.methods) {
            if (m.isGetter() || m.isSetter()) continue;
            List<Param> params = m.callableParams();
            String returnTs = javaTypeToTs(m.returnJava);
            String paramsTs = params.stream()
                    .map(par -> par.name + ": " + javaTypeToTs(par.javaType))
                    .collect(Collectors.joining(", "));
            out.append("\n/**\n * Was ").append(bean.className).append(".").append(m.name)
               .append("() in JSF");
            if (m.lineNumber > 0) out.append(" (").append(bean.className).append(".java:").append(m.lineNumber).append(")");
            out.append(".\n");
            if (m.endpointFound) {
                out.append(" * Real endpoint (extracted from the Java code, not invented): ")
                   .append(m.httpMethod).append(" ").append(m.endpointPath)
                   .append(" - ").append(m.endpointSource).append(".\n");
            } else {
                out.append(" * TODO: JSF2REACT: no REST endpoint could be found for this method in the Java code.\n")
                   .append(" * Do NOT invent a URL - find the endpoint this method used and add a fetch() here.\n");
            }
            out.append(" */\n");
            out.append("export async function ").append(tsMethodName(m.name, params)).append("(").append(paramsTs)
               .append("): Promise<").append(returnTs).append("> {\n");
            if (!m.endpointFound) {
                out.append("  // TODO: JSF2REACT: no REST endpoint found for ").append(bean.className)
                   .append(".").append(m.name).append("() - see the comment above. This stub does nothing yet.\n");
                if ("void".equals(returnTs)) out.append("  return;\n");
                else if (returnTs.endsWith("[]")) out.append("  return [];\n");
                else if ("string".equals(returnTs)) out.append("  return \"\";\n");
                else if ("number".equals(returnTs)) out.append("  return 0;\n");
                else if ("boolean".equals(returnTs)) out.append("  return false;\n");
                else out.append("  return null as unknown as ").append(returnTs).append(";\n");
                out.append("}\n");
                continue;
            }
            // Real endpoint: build the fetch() call.
            String pathTs = endpointPathToTs(m);
            String httpMethod = m.httpMethod != null ? m.httpMethod : "POST";
            // Body: the first model/DTO parameter (e.g. Task), not the id in the path.
            String bodyParam = null;
            for (Param par : params) {
                String t = par.javaType.trim();
                if (beansByClass.containsKey(t) || enumsByName.containsKey(t)
                        || t.contains("Task") || (!"Long".equals(t) && !"long".equals(t)
                        && !"int".equals(t) && !"Integer".equals(t) && !"String".equals(t))) {
                    bodyParam = par.name; break;
                }
            }
            boolean hasBody = bodyParam != null && ("POST".equals(httpMethod) || "PUT".equals(httpMethod) || "PATCH".equals(httpMethod));
            out.append("  const response = await fetch(apiUrl(`").append(pathTs).append("`), {\n");
            out.append("    method: '").append(httpMethod).append("',\n");
            out.append("    headers: { ...authHeaders()");
            if (hasBody) out.append(", 'Content-Type': 'application/json'");
            out.append(" },\n");
            if (hasBody) out.append("    body: JSON.stringify(").append(bodyParam).append("),\n");
            out.append("  });\n");
            out.append("  if (!response.ok) {\n    throw new Error('")
               .append(m.name).append(" failed: ' + response.status);\n  }\n");
            if ("void".equals(returnTs)) out.append("  return;\n");
            else out.append("  return (await response.json()) as ").append(returnTs).append(";\n");
            out.append("}\n");
        }
        if (bean.methods.stream().noneMatch(m -> !m.isGetter() && !m.isSetter())) {
            out.append("\n// No action methods on this class - it is data only (see src/types/")
               .append(bean.className).append(".ts).\n");
        }
        return out.toString();
    }

    /** "/api/tasks/{id}" -> "/api/tasks/${id}"; "/api/tasks/${task.id}" stays as-is. */
    private String endpointPathToTs(MethodInfo m) {
        String path = m.endpointPath;
        if (path == null) return "";
        return path.replaceAll("(?<!\\$)\\{([^}]+)\\}", "\\${$1}");
    }


    // ------------------------------------------------------------------
    // Reusable components + hooks extracted from pages
    // ------------------------------------------------------------------

    private final List<String> hooksGenerated = new ArrayList<>();

    /** Replace an inline dataTable / form with a reusable component, when one can be built. */
    private void postProcessPage(PageInfo page) {
        // --- TaskList from a dataTable whose rows are a model type (e.g. Task) ---
        if (!page.dataTables.isEmpty()) {
            DataTableInfo table = page.dataTables.get(0);
            if (table.elementType != null && beansByClass.containsKey(table.elementType)) {
                String listName = table.listName;
                StringBuilder comp = new StringBuilder();
                comp.append("// Generated from a h:dataTable in ").append(page.source.getFileName())
                    .append(".\n// Reusable list component - like a JSF composite component / ui:include.\n");
                comp.append("import type { ").append(table.elementType)
                    .append(" } from '../types/").append(table.elementType).append("';\n\n");
                comp.append("export interface TaskListProps {\n  ").append(listName).append(": ")
                    .append(table.elementType).append("[];\n");
                if (table.deleteHandler != null && !table.deleteHandler.isEmpty()) {
                    comp.append("  onDelete?: (").append(table.var).append(": ").append(table.elementType)
                        .append(") => void;\n");
                }
                comp.append("}\n\n");
                comp.append("export function TaskList({ ").append(listName);
                if (table.deleteHandler != null && !table.deleteHandler.isEmpty()) comp.append(", onDelete");
                comp.append(" }: TaskListProps) {\n  return (\n    <table className=\"data-table\">\n");
                comp.append("      <thead><tr>");
                for (String h : table.headers) comp.append("<th>").append(h).append("</th>");
                comp.append("</tr></thead>\n      <tbody>\n        {").append(listName)
                    .append(".map((").append(table.var).append(", index) => (\n          <tr key={index}>");
                for (String cell : table.cells) {
                    String c = cell;
                    if (table.deleteHandler != null && !table.deleteHandler.isEmpty()) {
                        c = c.replace(table.deleteHandler + "(" + table.var + ")", "onDelete?.(" + table.var + ")");
                    }
                    comp.append("<td>").append(c).append("</td>");
                }
                comp.append("</tr>\n        ))}\n      </tbody>\n    </table>\n  );\n}\n");
                page.components.add(new ComponentInfo("TaskList", "TaskList.tsx", comp.toString()));
                // Use the component in the page instead of the inline table.
                page.bodyJsx = page.bodyJsx.replaceFirst("(?s)<table className=\"data-table\">.*?</table>",
                        Matcher.quoteReplacement("<TaskList " + listName + "={" + listName + "}"
                                + (table.deleteHandler != null && !table.deleteHandler.isEmpty()
                                        ? " onDelete={" + table.deleteHandler + "}" : "") + " />"));
            }
        }

        // --- TaskForm / LoginForm from an h:form with at least two inputs ---
        Matcher formMatcher = Pattern.compile("(?s)<form onSubmit=\\{[^}]*\\}[^>]*>(.*?)</form>").matcher(page.bodyJsx);
        if (formMatcher.find()) {
            String formInner = formMatcher.group(1);
            String formName = page.componentName.equals("Dashboard") ? "TaskForm"
                    : page.componentName + "Form";
            List<String> propNames = new ArrayList<>();
            StringBuilder props = new StringBuilder();
            StringBuilder usage = new StringBuilder();
            for (StateVar s : page.states.values()) {
                if (formInner.contains("{" + s.name + "}") || formInner.contains("set" + capitalize(s.name))) {
                    props.append("  ").append(s.name).append(": ").append(s.tsType).append(";\n");
                    props.append("  set").append(capitalize(s.name)).append(": (value: ")
                         .append(s.tsType).append(") => void;\n");
                    usage.append(" ").append(s.name).append("={").append(s.name).append("}")
                         .append(" set").append(capitalize(s.name)).append("={set").append(capitalize(s.name)).append("}");
                    propNames.add(s.name);
                }
            }
            List<String> handlerProps = new ArrayList<>();
            for (ActionInfo a : page.actions) {
                if (formInner.contains(a.handlerName)) {
                    String sig = a.argType != null && !a.argType.isEmpty()
                            ? "(" + a.argExpr + ": " + a.argType + ") => Promise<void>"
                            : "() => Promise<void>";
                    props.append("  ").append(a.handlerName).append(": ").append(sig).append(";\n");
                    usage.append(" ").append(a.handlerName).append("={").append(a.handlerName).append("}");
                    handlerProps.add(a.handlerName);
                }
            }
            if (!propNames.isEmpty()) {
                StringBuilder comp = new StringBuilder();
                comp.append("// Generated from the h:form in ").append(page.source.getFileName()).append(".\n")
                    .append("// Reusable form component - like a JSF composite component / ui:include.\n")
                    .append("// TODO: JSF2REACT: check the field order, labels and validation here - JSF\n")
                    .append("// required/validator rules are NOT auto-converted (see CONVERSION-REPORT.md).\n");
                Set<String> typeImps = new TreeSet<>();
                for (StateVar s : page.states.values()) {
                    if (propNames.contains(s.name) && enumsByName.containsKey(s.tsType)) typeImps.add(s.tsType);
                }
                for (String t : typeImps) comp.append("import type { ").append(t).append(" } from '../types/").append(t).append("';\n");
                comp.append("\nexport interface ").append(formName).append("Props {\n").append(props).append("}\n\n");
                comp.append("export function ").append(formName).append("({ ");
                List<String> allProps = new ArrayList<>();
                for (String n : propNames) { allProps.add(n); allProps.add("set" + capitalize(n)); }
                allProps.addAll(handlerProps);
                comp.append(String.join(", ", allProps)).append(" }: ").append(formName).append("Props) {\n");
                comp.append("  return (\n    <form onSubmit={(e) => e.preventDefault()}>\n");
                comp.append(formInner.lines().map(l -> "      " + l).collect(Collectors.joining("\n")));
                comp.append("\n    </form>\n  );\n}\n");
                page.components.add(new ComponentInfo(formName, formName + ".tsx", comp.toString()));
                page.bodyJsx = formMatcher.replaceFirst(Matcher.quoteReplacement(
                        "<" + formName + usage + " />"));
            }
        }

        // --- useTasks hook when a page lists tasks loaded from a service ---
        if (page.states.containsKey("tasks") && beansByClass.containsKey("TaskService")) {
            page.useTasksHook = true;
            if (!hooksGenerated.contains("useTasks")) hooksGenerated.add("useTasks");
        }
    }

    private String generateUseTasksHook() {
        return "// Generated hook - shared logic for loading tasks, like a JSF bean method\n"
                + "// that several pages call. Only generated because a page lists tasks.\n"
                + "import { useCallback, useEffect, useState } from 'react';\n"
                + "import * as TaskServiceApi from '../api/TaskService';\n"
                + "import type { Task } from '../types/Task';\n\n"
                + "export function useTasks() {\n"
                + "  const [tasks, setTasks] = useState<Task[]>([]);\n"
                + "  const [loading, setLoading] = useState(false);\n\n"
                + "  const reloadTasks = useCallback(async () => {\n"
                + "    setLoading(true);\n"
                + "    try {\n"
                + "      // TaskService.findAll() calls the real endpoint GET /api/tasks\n"
                + "      // (extracted from TaskService.java) at VITE_API_BASE_URL.\n"
                + "      setTasks(await TaskServiceApi.findAll());\n"
                + "    } finally {\n"
                + "      setLoading(false);\n"
                + "    }\n"
                + "  }, []);\n\n"
                + "  useEffect(() => { void reloadTasks(); }, [reloadTasks]);\n\n"
                + "  return { tasks, setTasks, loading, reloadTasks };\n"
                + "}\n";
    }

    // ------------------------------------------------------------------
    // Linked JUnit tests -> Vitest / React Testing Library tests
    // ------------------------------------------------------------------

    /** One @Test method inside a *Test.java file. */
    static class TestMethod {
        String javaName; String readableName; String body;
        List<String> assertions = new ArrayList<>(); // converted TS expect(...) lines, or TODO comments
        boolean mappable = false;
    }

    /** One parsed *Test.java file, linked to the class it tests. */
    static class TestInfo {
        String className; String targetClass; Path source;
        List<TestMethod> methods = new ArrayList<>();
    }

    private final List<TestInfo> parsedTests = new ArrayList<>();
    private final List<String> convertedTests = new ArrayList<>();
    private final List<String> unconvertedTests = new ArrayList<>();
    private final List<String> testFilesGenerated = new ArrayList<>();

    private TestInfo parseTestFile(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Matcher cm = Pattern.compile("class\\s+(\\w+)").matcher(text);
        if (!cm.find()) return null;
        TestInfo info = new TestInfo();
        info.className = cm.group(1);
        info.source = file;
        info.targetClass = info.className.replaceAll("(Test|Tests)$", "");
        // Field names used in the test, e.g. "taskService" -> TaskService, for expression translation.
        Map<String, String> fieldTypes = new LinkedHashMap<>();
        Matcher fm = Pattern.compile("(?:private|protected)\\s+(\\w+)\\s+(\\w+)\\s*;").matcher(text);
        while (fm.find()) fieldTypes.put(fm.group(2), fm.group(1));

        String[] lines = text.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().startsWith("@Test")) continue;
            // Next non-annotation line should be the test method signature.
            int j = i + 1;
            while (j < lines.length && lines[j].trim().startsWith("@")) j++;
            if (j >= lines.length) continue;
            Matcher mm = Pattern.compile("public\\s+void\\s+(\\w+)\\s*\\(").matcher(lines[j]);
            if (!mm.find()) continue;
            TestMethod tm = new TestMethod();
            tm.javaName = mm.group(1);
            tm.readableName = readableName(tm.javaName);
            // Capture the method body by brace counting.
            StringBuilder body = new StringBuilder();
            int depth = 0; boolean started = false;
            for (int k = j; k < lines.length; k++) {
                body.append(lines[k]).append("\n");
                for (char c : lines[k].toCharArray()) {
                    if (c == '{') { depth++; started = true; }
                    if (c == '}') depth--;
                }
                if (started && depth == 0) break;
            }
            tm.body = body.toString();
            tm.assertions = convertAssertions(tm.body, info, fieldTypes);
            tm.mappable = tm.assertions.stream().anyMatch(a -> a.trim().startsWith("expect("));
            info.methods.add(tm);
        }
        return info;
    }

    private static String readableName(String javaName) {
        String s = javaName.replaceFirst("^test", "");
        String spaced = s.replaceAll("([A-Z])", " $1").trim().toLowerCase();
        return spaced.isEmpty() ? javaName : Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    /** Split "a, b(c, d)" on top-level commas only. */
    private static List<String> splitTopLevel(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0; boolean inStr = false; char quote = 0;
        StringBuilder cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (inStr) { cur.append(c); if (c == quote) inStr = false; continue; }
            if (c == '"' || c == '\'') { inStr = true; quote = c; cur.append(c); continue; }
            if (c == '(' || c == '[' || c == '{') depth++;
            if (c == ')' || c == ']' || c == '}') depth--;
            if (c == ',' && depth == 0) { out.add(cur.toString().trim()); cur = new StringBuilder(); continue; }
            cur.append(c);
        }
        if (!cur.toString().isBlank()) out.add(cur.toString().trim());
        return out;
    }

    private static String replaceGetter(String input, String prefix) {
        Matcher m = Pattern.compile("\\." + prefix + "([A-Z]\\w*)\\(\\)").matcher(input);
        StringBuffer sb = new StringBuffer();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement("." + decapitalize(m.group(1))));
        m.appendTail(sb);
        return sb.toString();
    }

    /** Translate a Java expression in a test to a TypeScript expression (best effort). */
    private String javaExprToTs(String expr, TestInfo info, Map<String, String> fieldTypes) {
        String out = expr.trim();
        // .isEmpty() is a collection check, not a bean getter - convert it first
        // so replaceGetter() below does not turn it into ".empty".
        out = out.replace(".isEmpty()", ".length === 0");
        // Getters -> properties: .getTitle() -> .title, .isCompleted() -> .completed
        out = replaceGetter(out, "get");
        out = replaceGetter(out, "is");
        // Known bean/service field calls -> generated API namespace, awaited by the caller.
        for (Map.Entry<String, String> e : fieldTypes.entrySet()) {
            String field = e.getKey();
            String type = e.getValue();
            if (beansByClass.containsKey(type)) {
                out = out.replace(field + ".", type + "Api.");
            }
        }
        // Direct calls on the class under test, e.g. service.findAll() in a service test.
        out = out.replaceAll("\\bservice\\.", info.targetClass + "Api.");
        out = out.replaceAll("\\bcontroller\\.", info.targetClass + "Api.");
        out = out.replaceAll("\\bbean\\.", info.targetClass + "Api.");
        out = out.replace("new Task()", "({} as Task)");
        out = out.replaceAll("\\.delete\\(", ".deleteById(");
        out = out.replaceAll("(\\d+)[Ll]\\b", "$1");
        out = out.replace(".size()", ".length");
        return out;
    }

    private List<String> convertAssertions(String body, TestInfo info, Map<String, String> fieldTypes) {
        List<String> out = new ArrayList<>();
        Matcher am = Pattern.compile("assert(\\w+)\\s*\\(").matcher(body);
        while (am.find()) {
            String kind = am.group(1);
            // Extract the full argument list by counting parentheses from the '('.
            int start = am.end() - 1; int depth = 0; int end = -1;
            for (int i = start; i < body.length(); i++) {
                char c = body.charAt(i);
                if (c == '(') depth++;
                if (c == ')') { depth--; if (depth == 0) { end = i; break; } }
            }
            if (end < 0) continue;
            List<String> args = splitTopLevel(body.substring(start + 1, end));
            String raw = body.substring(am.start(), end + 1).replaceAll("\\s+", " ").trim();
            switch (kind) {
                case "Equals" -> {
                    if (args.size() >= 2) {
                        String expected = javaExprToTs(args.get(0), info, fieldTypes);
                        String actual = javaExprToTs(args.get(1), info, fieldTypes);
                        if (expected.contains("faces-redirect")) {
                            // A JSF navigation outcome has no React equivalent (App.tsx
                            // switches pages) - do not assert on it.
                            out.add("// TODO: JSF2REACT: JSF navigation outcome '" + expected
                                    + "' has no React equivalent; check the page switch in App.tsx instead.");
                            out.add("expect(await " + actual + ").toBeDefined();");
                        } else if (actual.matches(".*Api\\.\\w+$")) {
                            out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
                        } else if (actual.contains("Api.")) actual = "await " + actual;
                        if (actual.endsWith(".length")) {
                            String base = actual.substring(0, actual.length() - ".length".length());
                            if (base.matches(".*Api\\.\\w+$")) {
                                // A Java getter on a bean/controller (e.g. controller.getTasks())
                                // has no generated API function - getters are not exported.
                                out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
                            } else {
                                out.add("expect(" + base + ").toHaveLength(" + expected + ");");
                            }
                        } else if (!expected.contains("faces-redirect") && !actual.matches(".*Api\\.\\w+$")) {
                            out.add("expect(" + actual + ").toBe(" + expected + ");");
                        }
                    } else out.add("// TODO: JSF2REACT: could not map assertion: " + raw);
                }
                case "True" -> {
                    if (!args.isEmpty()) {
                        String actual = javaExprToTs(args.get(0), info, fieldTypes);
                        if (actual.matches(".*Api\\.\\w+$")) {
                            out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
                        } else if (actual.contains(".length === 0")) {
                            String base = actual.replace(".length === 0", "").trim();
                            if (base.matches(".*Api\\.\\w+$")) {
                                out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
                            } else {
                                if (base.contains("Api.")) base = "await " + base;
                                out.add("expect(" + base + ").toHaveLength(0);");
                            }
                        } else {
                            if (actual.contains("Api.")) actual = "await " + actual;
                            out.add("expect(" + actual + ").toBe(true);");
                        }
                    }
                }
                case "False" -> {
                    if (!args.isEmpty()) {
                        String actual = javaExprToTs(args.get(0), info, fieldTypes);
                        if (actual.matches(".*Api\\.\\w+$")) {
                            out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
                        } else {
                            if (actual.contains("Api.")) actual = "await " + actual;
                            out.add("expect(" + actual + ").toBe(false);");
                        }
                    }
                }
                case "NotNull" -> {
                    if (!args.isEmpty()) out.add("expect(" + javaExprToTs(args.get(0), info, fieldTypes) + ").not.toBeNull();");
                }
                case "Null" -> {
                    if (!args.isEmpty()) out.add("expect(" + javaExprToTs(args.get(0), info, fieldTypes) + ").toBeNull();");
                }
                default -> out.add("// TODO: JSF2REACT: could not map assertion cleanly: " + raw);
            }
        }
        return out;
    }


    /** Field name -> type for a test class, from its @Mock / field declarations. */
    private Map<String, String> fieldTypesForTest(TestInfo test) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            String text = Files.readString(test.source, StandardCharsets.UTF_8);
            Matcher fm = Pattern.compile("(?:private|protected)(?:\\s+final)?\\s+(\\w+)\\s+(\\w+)\\s*(?:=.*?)?;").matcher(text);
            while (fm.find()) out.put(fm.group(2), fm.group(1));
        } catch (IOException e) {
            // best effort only
        }
        return out;
    }

    /**
     * Convert the non-assertion setup lines of a JUnit test method to TypeScript,
     * so variables used in assertions (e.g. "Task saved = service.save(task);")
     * are actually declared in the generated test. Lines that cannot be mapped
     * become TODO comments instead of broken code.
     */
    private List<String> convertTestSetup(TestMethod m, TestInfo info, Map<String, String> fieldTypes) {
        List<String> out = new ArrayList<>();
        for (String raw : m.body.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.equals("{") || line.equals("}") || line.startsWith("@")
                    || line.startsWith("public ") || line.contains("assert") || line.startsWith("//")) continue;
            if (line.startsWith("when(") || line.contains("Mockito")) {
                out.add("// TODO: JSF2REACT: Mockito mock setup was not converted: " + line);
                continue;
            }
            // Setter: task.setTitle("x"); -> task.title = "x";
            Matcher setter = Pattern.compile("^(\\w+)\\.set([A-Z]\\w*)\\((.*)\\);$").matcher(line);
            if (setter.find()) {
                out.add(setter.group(1) + "." + decapitalize(setter.group(2)) + " = "
                        + javaExprToTs(setter.group(3), info, fieldTypes) + ";");
                continue;
            }
            // Declaration: Task saved = service.save(task); -> const saved: Task = await TaskServiceApi.save(task);
            Matcher decl = Pattern.compile("^(\\w+(?:<[^>]+>)?)\\s+(\\w+)\\s*=\\s*(.+);$").matcher(line);
            if (decl.find()) {
                String expr = javaExprToTs(decl.group(3), info, fieldTypes);
                if (expr.contains("Api.")) expr = "await " + expr;
                out.add("const " + decl.group(2) + ": " + javaTypeToTs(decl.group(1)) + " = " + expr + ";");
                continue;
            }
            // Bare method call on a bean/service/field: service.delete(1L); -> await TaskServiceApi.delete(1L);
            Matcher call = Pattern.compile("^(\\w+)\\.(\\w+)\\((.*)\\);$").matcher(line);
            if (call.find()) {
                String expr = javaExprToTs(line.substring(0, line.length() - 1), info, fieldTypes);
                if (expr.contains("Api.")) out.add("await " + expr + ";");
                else out.add("// TODO: JSF2REACT: setup line not converted: " + line);
                continue;
            }
            out.add("// TODO: JSF2REACT: setup line not converted: " + line);
        }
        return out;
    }

    /** Write Vitest tests for every parsed *Test.java file. */
    private void generateTestFiles(Path outputDir) throws IOException {
        for (TestInfo test : parsedTests) {
            String target = test.targetClass;
            boolean isPageBean = target.endsWith("Bean") && !target.endsWith("Service");
            // A bean with a matching page gets a page test; services/controllers get an API test.
            String pageName = null;
            if (isPageBean) {
                String base = target.replaceAll("Bean$", "");
                // DashboardBean -> Dashboard page, LoginBean -> Login page (if such a page exists).
                pageName = base;
            }
            boolean hasPage = pageName != null && Files.exists(outputDir.resolve("src/pages/" + pageName + ".tsx"));
            if (hasPage) {
                StringBuilder out = new StringBuilder();
                out.append("// Generated from ").append(test.source.getFileName())
                   .append(" by the Taskly JSF-to-React converter.\n")
                   .append("// Vitest + React Testing Library. Run with: npm test\n")
                   .append("// TODO: JSF2REACT: these tests check the React page, not the Java bean.\n")
                   .append("// The original JUnit assertions are converted below where possible;\n")
                   .append("// mock fetch() / the API stubs before relying on them (see README-REACT.md).\n");
                out.append("import { describe, expect, it, vi } from 'vitest';\n");
                out.append("import { render, screen } from '@testing-library/react';\n");
                out.append("import ").append(pageName).append(" from './").append(pageName).append("';\n");
                out.append("import * as ").append(target).append("Api from '../api/").append(target).append("';\n");
                if (beansByClass.containsKey(target) && !"SERVICE".equals(beansByClass.get(target).kind)) {
                    out.append("import type { ").append(target).append(" } from '../types/").append(target).append("';\n");
                }
                out.append("\n");
                out.append("vi.stubGlobal('fetch', vi.fn(async () => ({\n")
                   .append("  ok: true,\n  json: async () => [],\n} as unknown as Response)));\n\n");
                out.append("describe('").append(pageName).append("', () => {\n");
                out.append("  it('renders the page', () => {\n    render(<").append(pageName).append(" />);\n")
                   .append("    expect(screen.getAllByText('").append(pageName).append("').length).toBeGreaterThan(0);\n  });\n");
                for (TestMethod m : test.methods) {
                    out.append("\n  it('").append(escape(m.readableName)).append("', async () => {\n");
                    out.append("    // Original JUnit test: ").append(m.javaName).append(" in ")
                       .append(test.className).append("\n");
                    List<String> setupLines = convertTestSetup(m, test, fieldTypesForTest(test));
                    for (Map.Entry<String, String> field : fieldTypesForTest(test).entrySet()) {
                        boolean referenced = setupLines.stream().anyMatch(l -> l.contains(field.getKey() + "."));
                        if (referenced && beansByClass.containsKey(field.getValue())
                                && !"SERVICE".equals(beansByClass.get(field.getValue()).kind)) {
                            out.append("    const ").append(field.getKey()).append(": ").append(field.getValue())
                               .append(" = ({} as ").append(field.getValue()).append(");\n");
                        }
                    }
                    for (String setup : setupLines) {
                        out.append("    ").append(setup).append("\n");
                    }
                    if (m.assertions.isEmpty()) {
                        out.append("    // TODO: JSF2REACT: no assertion could be mapped from this test.\n");
                        unconvertedTests.add(test.className + "." + m.javaName);
                    } else {
                        for (String a : m.assertions) out.append("    ").append(a).append("\n");
                        if (m.mappable) convertedTests.add(test.className + "." + m.javaName);
                        else unconvertedTests.add(test.className + "." + m.javaName);
                    }
                    out.append("  });\n");
                }
                out.append("});\n");
                Path dest = outputDir.resolve("src/pages/" + pageName + ".test.tsx");
                writeFile(dest, out.toString());
                testFilesGenerated.add("src/pages/" + pageName + ".test.tsx");
            } else {
                StringBuilder out = new StringBuilder();
                out.append("// Generated from ").append(test.source.getFileName())
                   .append(" by the Taskly JSF-to-React converter.\n")
                   .append("// Vitest test for the generated API stubs in src/api/").append(target).append(".ts.\n")
                   .append("// Run with: npm test\n")
                   .append("// TODO: JSF2REACT: fetch() is stubbed here to return empty data.\n")
                   .append("// Replace the stub with realistic mock responses for your backend.\n");
                out.append("import { beforeEach, describe, expect, it, vi } from 'vitest';\n");
                out.append("import * as ").append(target).append("Api from './").append(target).append("';\n");
                if (beansByClass.containsKey("Task")) {
                    out.append("import type { Task } from '../types/Task';\n");
                }
                out.append("\n// Simple in-memory mock for the sample CRUD service: GET returns what\n")
                   .append("// was POSTed, DELETE removes the last item. Replace with realistic\n")
                   .append("// mock responses for your real backend (see README-REACT.md).\n")
                   .append("let mockStore: unknown[] = [];\n\n")
                   .append("beforeEach(() => {\n  mockStore = [];\n")
                   .append("  vi.stubGlobal('fetch', vi.fn(async (_input: unknown, init?: { method?: string; body?: string }) => {\n")
                   .append("    const method = init?.method ?? 'GET';\n")
                   .append("    if (method === 'POST' || method === 'PUT') {\n")
                   .append("      const item = init?.body ? JSON.parse(init.body) : {};\n")
                   .append("      mockStore.push(item);\n")
                   .append("      return { ok: true, json: async () => item } as unknown as Response;\n    }\n")
                   .append("    if (method === 'DELETE') { mockStore.pop(); return { ok: true, json: async () => undefined } as unknown as Response; }\n")
                   .append("    return { ok: true, json: async () => mockStore } as unknown as Response;\n  }));\n});\n\n");
                out.append("describe('").append(target).append("', () => {\n");
                for (TestMethod m : test.methods) {
                    out.append("  it('").append(escape(m.readableName)).append("', async () => {\n");
                    out.append("    // Original JUnit test: ").append(m.javaName).append(" in ")
                       .append(test.className).append("\n");
                    List<String> setupLines = convertTestSetup(m, test, fieldTypesForTest(test));
                    for (Map.Entry<String, String> field : fieldTypesForTest(test).entrySet()) {
                        boolean referenced = setupLines.stream().anyMatch(l -> l.contains(field.getKey() + "."));
                        if (referenced && beansByClass.containsKey(field.getValue())
                                && !"SERVICE".equals(beansByClass.get(field.getValue()).kind)) {
                            out.append("    const ").append(field.getKey()).append(": ").append(field.getValue())
                               .append(" = ({} as ").append(field.getValue()).append(");\n");
                        }
                    }
                    for (String setup : setupLines) {
                        out.append("    ").append(setup).append("\n");
                    }
                    if (m.assertions.isEmpty()) {
                        out.append("    // TODO: JSF2REACT: no assertion could be mapped from this test.\n");
                        unconvertedTests.add(test.className + "." + m.javaName);
                    } else {
                        for (String a : m.assertions) out.append("    ").append(a).append("\n");
                        if (m.mappable) convertedTests.add(test.className + "." + m.javaName);
                        else unconvertedTests.add(test.className + "." + m.javaName);
                    }
                    out.append("  });\n");
                }
                out.append("});\n");
                Path dest = outputDir.resolve("src/api/" + target + ".test.ts");
                writeFile(dest, out.toString());
                testFilesGenerated.add("src/api/" + target + ".test.ts");
            }
        }
    }


    // ------------------------------------------------------------------
    // React Vite scaffold + README-REACT.md
    // ------------------------------------------------------------------

    private void generateScaffold(Path outputDir, List<PageInfo> pages) throws IOException {
        Files.createDirectories(outputDir.resolve("public"));
        Files.createDirectories(outputDir.resolve("src/components"));
        Files.createDirectories(outputDir.resolve("src/hooks"));

        // Reusable components extracted from the pages.
        for (PageInfo page : pages) {
            for (ComponentInfo c : page.components) {
                writeFile(outputDir.resolve("src/components/" + c.fileName), c.content);
            }
        }
        // Hooks, only when a page actually needs one.
        if (hooksGenerated.contains("useTasks")) {
            writeFile(outputDir.resolve("src/hooks/useTasks.ts"), generateUseTasksHook());
        }

        // Tests converted from linked JUnit tests.
        generateTestFiles(outputDir);

        writeFile(outputDir.resolve("package.json"),
                "{\n"
                + "  \"name\": \"taskly-react-converted\",\n"
                + "  \"private\": true,\n"
                + "  \"version\": \"0.1.0\",\n"
                + "  \"type\": \"module\",\n"
                + "  \"scripts\": {\n"
                + "    \"dev\": \"vite\",\n"
                + "    \"build\": \"tsc -b && vite build\",\n"
                + "    \"preview\": \"vite preview\",\n"
                + "    \"test\": \"vitest run\"\n"
                + "  },\n"
                + "  \"dependencies\": {\n"
                + "    \"react\": \"^18.3.1\",\n"
                + "    \"react-dom\": \"^18.3.1\"\n"
                + "  },\n"
                + "  \"devDependencies\": {\n"
                + "    \"@testing-library/jest-dom\": \"^6.4.2\",\n"
                + "    \"@testing-library/react\": \"^14.2.1\",\n"
                + "    \"@types/react\": \"^18.3.3\",\n"
                + "    \"@types/react-dom\": \"^18.3.0\",\n"
                + "    \"@vitejs/plugin-react\": \"^4.3.1\",\n"
                + "    \"jsdom\": \"^24.0.0\",\n"
                + "    \"typescript\": \"^5.5.0\",\n"
                + "    \"vite\": \"^5.3.0\",\n"
                + "    \"vitest\": \"^1.6.0\"\n"
                + "  }\n"
                + "}\n");

        writeFile(outputDir.resolve("vite.config.ts"),
                "import { defineConfig } from 'vite';\n"
                + "import react from '@vitejs/plugin-react';\n\n"
                + "// https://vitejs.dev/config/\n"
                + "export default defineConfig({\n"
                + "  plugins: [react()],\n"
                + "  server: { port: 5173 },\n"
                + "  test: {\n"
                + "    environment: 'jsdom',\n"
                + "    globals: true,\n"
                + "    setupFiles: './src/setupTests.ts',\n"
                + "  },\n"
                + "});\n");

        writeFile(outputDir.resolve("tsconfig.json"),
                "{\n"
                + "  \"compilerOptions\": {\n"
                + "    \"target\": \"ES2020\",\n"
                + "    \"useDefineForClassFields\": true,\n"
                + "    \"lib\": [\"ES2020\", \"DOM\", \"DOM.Iterable\"],\n"
                + "    \"module\": \"ESNext\",\n"
                + "    \"skipLibCheck\": true,\n"
                + "    \"moduleResolution\": \"bundler\",\n"
                + "    \"allowImportingTsExtensions\": true,\n"
                + "    \"resolveJsonModule\": true,\n"
                + "    \"isolatedModules\": true,\n"
                + "    \"moduleDetection\": \"force\",\n"
                + "    \"noEmit\": true,\n"
                + "    \"jsx\": \"react-jsx\",\n"
                + "    \"strict\": true,\n"
                + "    \"noUnusedLocals\": false,\n"
                + "    \"noUnusedParameters\": false,\n"
                + "    \"noFallthroughCasesInSwitch\": true\n"
                + "  },\n"
                + "  \"include\": [\"src\", \"vite.config.ts\"]\n"
                + "}\n");

        writeFile(outputDir.resolve("index.html"),
                "<!doctype html>\n<html lang=\"en\">\n  <head>\n"
                + "    <meta charset=\"UTF-8\" />\n"
                + "    <link rel=\"icon\" type=\"image/svg+xml\" href=\"/favicon.svg\" />\n"
                + "    <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" />\n"
                + "    <title>Taskly (React)</title>\n  </head>\n  <body>\n"
                + "    <div id=\"root\"></div>\n"
                + "    <script type=\"module\" src=\"/src/main.tsx\"></script>\n  </body>\n</html>\n");

        writeFile(outputDir.resolve("public/favicon.svg"),
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\">"
                + "<rect width=\"100\" height=\"100\" rx=\"20\" fill=\"#2563eb\"/>"
                + "<text x=\"50\" y=\"68\" font-size=\"60\" text-anchor=\"middle\" fill=\"white\" font-family=\"sans-serif\">T</text></svg>\n");

        writeFile(outputDir.resolve("src/main.tsx"),
                "import React from 'react';\n"
                + "import ReactDOM from 'react-dom/client';\n"
                + "import App from './App';\n"
                + "import './index.css';\n\n"
                + "// Entry point - like faces-config / startup in JSF: it renders the root App.\n"
                + "ReactDOM.createRoot(document.getElementById('root')!).render(\n"
                + "  <React.StrictMode>\n    <App />\n  </React.StrictMode>,\n);\n");

        // App.tsx: simple routing between the generated pages.
        StringBuilder app = new StringBuilder();
        app.append("// Root component - like a JSF template with navigation.\n")
           .append("// It keeps the current page in state and renders it. This is simple\n")
           .append("// routing on purpose: add react-router later if you need real URLs.\n")
           .append("import { useState } from 'react';\n");
        for (PageInfo page : pages) {
            app.append("import ").append(page.componentName).append(" from './pages/")
               .append(page.componentName).append("';\n");
        }
        app.append("\nconst pages = [");
        app.append(pages.stream().map(p -> "'" + p.componentName + "'").collect(Collectors.joining(", ")));
        app.append("] as const;\n\n");
        app.append("export default function App() {\n")
           .append("  const [current, setCurrent] = useState<string>(pages[0] ?? '');\n\n")
           .append("  return (\n    <div className=\"app\">\n      <nav className=\"nav\">\n")
           .append("        {pages.map((name) => (\n          <button key={name} type=\"button\"\n")
           .append("            className={name === current ? 'active' : ''}\n")
           .append("            onClick={() => setCurrent(name)}>{name}</button>\n        ))}\n      </nav>\n");
        for (PageInfo page : pages) {
            app.append("      {current === '").append(page.componentName).append("' && <")
               .append(page.componentName).append(" />}\n");
        }
        app.append("    </div>\n  );\n}\n");
        writeFile(outputDir.resolve("src/App.tsx"), app.toString());

        writeFile(outputDir.resolve("src/index.css"),
                "/* Global styles - like a site-wide stylesheet in JSF. */\n"
                + "* { box-sizing: border-box; }\n"
                + "body { margin: 0; font-family: system-ui, sans-serif; color: #1f2937; }\n"
                + ".app { max-width: 960px; margin: 0 auto; padding: 1rem; }\n"
                + ".nav { display: flex; gap: 0.5rem; margin-bottom: 1rem; }\n"
                + ".nav button { padding: 0.5rem 1rem; border: 1px solid #d1d5db; background: white; cursor: pointer; }\n"
                + ".nav button.active { background: #2563eb; color: white; border-color: #2563eb; }\n"
                + ".page { display: flex; flex-direction: column; gap: 1rem; }\n"
                + ".page form { display: flex; flex-direction: column; gap: 0.5rem; max-width: 480px; }\n"
                + ".page label { font-weight: 600; }\n"
                + ".page input, .page select, .page textarea { padding: 0.5rem; border: 1px solid #d1d5db; border-radius: 4px; }\n"
                + ".page button { padding: 0.5rem 1rem; background: #2563eb; color: white; border: none; border-radius: 4px; cursor: pointer; width: fit-content; }\n"
                + ".data-table { border-collapse: collapse; width: 100%; }\n"
                + ".data-table th, .data-table td { border: 1px solid #d1d5db; padding: 0.5rem; text-align: left; }\n"
                + ".message { color: #b91c1c; }\n"
                + ".modal { position: fixed; inset: 0; background: rgba(0,0,0,0.4); display: flex; align-items: center; justify-content: center; }\n"
                + ".modal-content { background: white; padding: 1.5rem; border-radius: 8px; min-width: 320px; }\n"
                + ".grid { display: grid; gap: 1rem; }\n"
                + ".grid-cols-2 { grid-template-columns: 1fr 1fr; }\n");

        writeFile(outputDir.resolve("src/vite-env.d.ts"), "/// <reference types=\"vite/client\" />\n");
        boolean anyAuth = beansByClass.values().stream().anyMatch(b -> b.hasAuthHeader);
        writeFile(outputDir.resolve("src/api/http.ts"),
                "// Shared HTTP helper for the generated API files.\n"
                + "// The backend is UNCHANGED - set VITE_API_BASE_URL to your existing API base.\n"
                + "export const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? '';\n\n"
                + "export function apiUrl(path: string): string {\n"
                + "  return `${API_BASE_URL}${path}`;\n}\n\n"
                + "// Auth headers, carried over from the Java service class(es) that sent an\n"
                + "// Authorization header. TODO: JSF2REACT: point this at your real token storage\n"
                + "// (the sample reads localStorage 'authToken'; change it to match your app).\n"
                + "export function authHeaders(): Record<string, string> {\n"
                + (anyAuth
                        ? "  const token = localStorage.getItem('authToken');\n  return token ? { Authorization: `Bearer ${token}` } : {};\n"
                        : "  return {};\n")
                + "}\n");
        writeFile(outputDir.resolve(".env.example"),
                "# Copy to .env and set this to your EXISTING API base URL.\n"
                + "# The backend is unchanged - React talks to the same REST API the JSF\n"
                + "# service classes already used. Do not point this at a new backend.\n"
                + "VITE_API_BASE_URL=http://localhost:8080\n");
        writeFile(outputDir.resolve("src/setupTests.ts"),
                "// Vitest setup: adds jest-dom matchers like toBeInTheDocument().\n"
                + "import '@testing-library/jest-dom/vitest';\n");

        writeFile(outputDir.resolve("README-REACT.md"), generateReadmeReact(pages));
    }

    private String generateReadmeReact(List<PageInfo> pages) {
        StringBuilder out = new StringBuilder();
        out.append("# Taskly - React version (generated)\n\n");
        out.append("This project was generated from a JSF / PrimeFaces project by the\n");
        out.append("Taskly JSF-to-React converter. It is a normal React + TypeScript + Vite\n");
        out.append("project. You do **not** need Java or JSF to run it.\n\n");
        out.append("## Run it\n\n```\nnpm install\nnpm run dev\n```\n\n");
        out.append("Then open http://localhost:5173 in your browser.\n\n");
        out.append("## Run the tests\n\n```\nnpm test\n```\n\n");
        out.append("That runs Vitest + React Testing Library (`vitest run`). The tests were\n");
        out.append("converted from linked JUnit tests where possible - see\n");
        out.append("`CONVERSION-REPORT.md` for which tests converted cleanly and which did\n");
        out.append("not. `fetch()` is stubbed in the generated tests, so they check the React\n");
        out.append("pages and API stubs, not your real backend.\n\n");
        out.append("## How the folders map to JSF (beginner-friendly)\n\n");
        out.append("```\n");
        out.append(outputLayoutDiagram());
        out.append("```\n\n");
        out.append("| React folder / file | What it is | JSF analogy |\n");
        out.append("|---------------------|------------|-------------|\n");
        out.append("| `package.json`, `vite.config.ts`, `tsconfig.json`, `index.html` | Project config and entry page | Project config / entry page |\n");
        out.append("| `public/` | Static files (images, favicon) served as-is | Web resources / static files |\n");
        out.append("| `src/main.tsx` | Entry point - renders `App` | faces-config / startup |\n");
        out.append("| `src/App.tsx` | Root component, switches between pages | Template + navigation rules (simple version) |\n");
        out.append("| `src/index.css` | Global styles | Site-wide stylesheet |\n");
        out.append("| `src/pages/` | One file per XHTML page, e.g. `Login.tsx`, `Dashboard.tsx` | One XHTML page each |\n");
        out.append("| `src/components/` | Reusable UI pieces, e.g. `TaskList.tsx`, `TaskForm.tsx` | Composite components / `ui:include` |\n");
        out.append("| `src/api/` | `fetch()` calls to the backend, one file per controller/service | The direct bean/service call - now over HTTP |\n");
        out.append("| `src/types/` | TypeScript interfaces/models from Java beans and enums | Java beans / enums, as data shapes |\n");
        out.append("| `src/hooks/` | Custom hooks for shared state/logic, only when needed | Shared bean logic used by several pages |\n");
        out.append("| `src/pages/*.test.tsx`, `src/api/*.test.ts` | Tests, next to what they test | JUnit tests, converted to Vitest |\n\n");
        out.append("### The big idea, in one paragraph\n\n");
        out.append("**The backend is unchanged.** Your Java backend is already a REST API,\n");
        out.append("and the React app talks to that same API. Set `VITE_API_BASE_URL` in a\n");
        out.append("`.env` file (copy `.env.example`) to your existing API base URL, for\n");
        out.append("example `VITE_API_BASE_URL=http://localhost:8080`. Auth headers found in\n");
        out.append("your service classes are carried over via `authHeaders()` in `src/api/http.ts`.\n\n");
        out.append("In JSF, a page (`*.xhtml`) talks directly to a Java bean on the server.\n");
        out.append("In React, the page is a component (`src/pages/*.tsx`) that keeps its own\n");
        out.append("state with `useState` (that is what `#{bean.property}` became), calls a\n");
        out.append("button handler with `onClick` (that is what `action=\"#{bean.save}\"` became),\n");
        out.append("and talks to the backend only through `fetch()` in `src/api/` - it never\n");
        out.append("calls Java directly. So the Java backend has to be exposed as REST APIs\n");
        out.append("first (see the manual work below).\n\n");
        out.append("## What still needs manual work - please read this\n\n");
        out.append("The generated project should build (`npm run build`) with no TypeScript\n");
        out.append("syntax errors on the sample, but that does **not** mean it works end to\n");
        out.append("end with zero manual work. Search the code for `TODO: JSF2REACT` - every\n");
        out.append("stub and gap is marked that way so you can find it with grep.\n\n");
        out.append("### 1) Cannot be done automatically right now (needs manual work)\n\n");
        out.append("- Exposing the Java backend as REST APIs - **this is already done and is NOT a manual step**: the backend is unchanged, and the converter reuses the real endpoints extracted from your service classes. What still needs checking is that `VITE_API_BASE_URL` points at your existing API (see `.env.example`).\n");
        out.append("- Wiring any `fetch()` that could not be matched to a real endpoint: those methods are marked `TODO: JSF2REACT` with their Java file/line and no URL was invented for them - find the endpoint and add it.\n");
        out.append("- PrimeFaces advanced widgets: lazy dataTable, tree, schedule, charts, fileUpload.\n");
        out.append("- JSF lifecycle / validation / converters, view/conversation scope, navigation rules.\n");
        out.append("- Server push / WebSocket, and security / session handling (login, roles, CSRF).\n\n");
        out.append("### 2) Can be fixed with extra work (converter + manual follow-up)\n\n");
        out.append("- Simple forms, inputs, tables, selects and enums - already converted, check them.\n");
        out.append("- Bean fields to TypeScript types / `useState`, button handlers to `onClick` + API stubs.\n");
        out.append("- Controller/service methods to `src/api/*.ts`, JUnit tests to Vitest tests.\n");
        out.append("- Simple routing (currently a page switcher in `App.tsx`), i18n bundles to JSON, basic validation.\n\n");
        out.append("### 3) Next to impossible to do perfectly automatically\n\n");
        out.append("- A pixel-perfect, behaviour-identical 1:1 conversion of all PrimeFaces components.\n");
        out.append("- Converting stateful server-side view/conversation-scoped logic to stateless React without redesigning the architecture.\n");
        out.append("- Automatically preserving security, transactions and partial AJAX updates (`p:ajax` / `f:ajax`) without a backend redesign.\n\n");
        out.append("See `CONVERSION-REPORT.md` for the prioritised list for this project:\n");
        out.append("1) must-fix to run, 2) must-wire to work against the real backend,\n");
        out.append("3) nice-to-have polish.\n");
        return out.toString();
    }

    private String outputLayoutDiagram() {
        return "package.json, vite.config.ts, tsconfig.json, index.html   # root: config + entry page\n"
                + "public/                 # static assets (images, favicon)\n"
                + "src/\n"
                + "  main.tsx              # entry point, renders App (like faces-config / startup)\n"
                + "  App.tsx               # root component + simple routing between pages\n"
                + "  index.css             # global styles\n"
                + "  pages/                # one .tsx per XHTML page, e.g. Login.tsx, Dashboard.tsx\n"
                + "  components/           # reusable UI, e.g. TaskList.tsx, TaskForm.tsx\n"
                + "  api/                  # fetch calls, one file per controller/service\n"
                + "  types/                # interfaces/models from Java beans + enums, e.g. Task.ts\n"
                + "  hooks/                # custom hooks, only when needed\n"
                + "  pages/*.test.tsx      # Vitest + React Testing Library tests, next to the page\n"
                + "  api/*.test.ts         # Vitest tests, next to the API file\n";
    }

    // ------------------------------------------------------------------
    // CONVERSION-REPORT.md - prioritised, honest, with the three tiers
    // ------------------------------------------------------------------

    /** Classify an unmapped JSF tag into one of the three honesty tiers. */
    private static int tierForUnmapped(String tag) {
        String t = tag.toLowerCase();
        if (t.contains("ajax") || t.contains("poll") || t.contains("websocket")
                || t.contains("socket") || t.contains("push")) return 3;
        if (t.contains("fileupload") || t.contains("tree") || t.contains("schedule")
                || t.contains("chart") || t.contains("gmap") || t.contains("editor")
                || t.contains("captcha") || t.contains("validate") || t.contains("convert")) return 1;
        return 2;
    }

    private static String tierName(int tier) {
        return switch (tier) {
            case 1 -> "Tier 1 - Cannot be done automatically right now";
            case 3 -> "Tier 3 - Next to impossible to do perfectly automatically";
            default -> "Tier 2 - Can be fixed with extra work";
        };
    }

    private void generateReport(Path outputDir, List<PageInfo> pages,
                                List<Path> xhtmlFiles, List<Path> javaFiles) throws IOException {
        StringBuilder out = new StringBuilder();
        out.append("# Conversion report - JSF to React\n\n");
        out.append("Generated by the Taskly JSF-to-React converter. Read this before\n");
        out.append("assuming the React app works end to end.\n\n");
        out.append("## Honest summary\n\n");
        out.append("The generated React project is designed to **build** (`npm run build`)\n");
        out.append("with no TypeScript syntax errors on the sample, with stub API functions\n");
        out.append("and `TODO: JSF2REACT` markers where logic could not be auto-converted.\n");
        out.append("It is **not** a guarantee of zero functional errors or zero manual work.\n");
        out.append("Search the output for `TODO: JSF2REACT` to find every stub and gap.\n\n");
        out.append("## Output layout\n\n```\n").append(outputLayoutDiagram()).append("```\n\n");
        out.append("## Files converted\n\n");
        for (String f : convertedFiles) out.append("- ").append(f).append("\n");
        if (convertedFiles.isEmpty()) out.append("- (no .xhtml files found)\n");
        out.append("\n## API / type files generated\n\n");
        for (String f : apiFiles) out.append("- ").append(f).append("\n");
        out.append("\n## Enums\n\n");
        boolean anyEnum = false;
        for (BeanInfo b : enumsByName.values()) {
            anyEnum = true;
            out.append("- `").append(b.className).append("` -> `src/types/").append(b.className)
               .append(".ts` as a TypeScript union: ")
               .append(b.enumValues.stream().map(v -> "'" + v + "'").collect(Collectors.joining(" | ")))
               .append("\n");
        }
        if (!anyEnum) out.append("- (no enums found)\n");
        out.append("\n## REST endpoints extracted (backend unchanged - no endpoint invented)\n\n");
        out.append("Endpoints were extracted from JAX-RS annotations, URL literals and\n");
        out.append("HttpClient / REST Client calls in your service classes, and from\n");
        out.append("controller/bean methods that call those services. Base URL is\n");
        out.append("`VITE_API_BASE_URL` (see `.env.example`); paths below are path-only.\n\n");
        boolean anyEndpoint = false;
        for (BeanInfo b : beansByClass.values()) {
            for (MethodInfo m : b.methods) {
                if (m.isGetter() || m.isSetter()) continue;
                if (m.endpointFound) {
                    anyEndpoint = true;
                    out.append("- `").append(b.className).append(".").append(m.name).append("()` -> ")
                       .append(m.httpMethod).append(" `").append(m.endpointPath).append("` (")
                       .append(m.endpointSource).append(")\n");
                }
            }
        }
        if (!anyEndpoint) out.append("- (no REST endpoints could be extracted from the input)\n");
        out.append("\n### Methods with NO endpoint found (TODO, no URL invented)\n\n");
        boolean anyMissing = false;
        for (BeanInfo b : beansByClass.values()) {
            for (MethodInfo m : b.methods) {
                if (m.isGetter() || m.isSetter() || m.endpointFound) continue;
                anyMissing = true;
                out.append("- `").append(b.className).append(".").append(m.name).append("()`")
                   .append(m.lineNumber > 0 ? " (" + b.className + ".java:" + m.lineNumber + ")" : "")
                   .append(" - TODO: JSF2REACT: find the endpoint this method used and add a fetch() in `src/api/")
                   .append(b.className).append(".ts`; no URL was invented.\n");
            }
        }
        if (!anyMissing) out.append("- (none - every action method had a real endpoint)\n");
        out.append("\n## Button handlers\n\n");
        for (PageInfo p : pages) {
            for (ActionInfo a : p.actions) {
                out.append("- `").append(p.componentName).append("`: `#{").append(a.beanName)
                   .append(".").append(a.method).append("}` -> `").append(a.handlerName)
                   .append("` (onClick) calling `").append(a.beanClass).append("Api.")
                   .append(a.method).append("()` - TODO: JSF2REACT: wire to a real endpoint.\n");
            }
        }
        out.append("\n## Controller -> service mapping\n\n");
        boolean anyMapping = false;
        for (BeanInfo b : beansByClass.values()) {
            for (String svc : b.injectedServices()) {
                anyMapping = true;
                out.append("- `").append(b.className).append("` injects `").append(svc)
                   .append("` (@Inject) - the service is NOT React state; it became `src/api/")
                   .append(svc).append(".ts` with fetch() calls to the real endpoints it already used.\n");
            }
        }
        if (!anyMapping) out.append("- (no @Inject controller -> service mappings found)\n");
        out.append("\n## EL expressions found\n\n");
        Set<String> allEl = new TreeSet<>();
        for (PageInfo p : pages) allEl.addAll(p.elExpressions);
        for (String el : allEl) out.append("- `").append(el).append("`\n");
        if (allEl.isEmpty()) out.append("- (none)\n");

        out.append("\n## Tests converted\n\n");
        out.append("Assumption: \"linked tests\" means JUnit tests in the input project\n");
        out.append("(`*Test.java`, e.g. under `src/test/java/`), linked to the bean /\n");
        out.append("controller / service they test. If you meant something else, tell us.\n\n");
        for (String t : convertedTests) out.append("- Converted: `").append(t).append("`\n");
        for (String f : testFilesGenerated) out.append("- Test file: `").append(f).append("`\n");
        if (convertedTests.isEmpty() && testFilesGenerated.isEmpty()) {
            out.append("- (no JUnit tests found in the input)\n");
        }
        out.append("\n### Tests that could not be converted cleanly\n\n");
        for (String t : unconvertedTests) {
            out.append("- `").append(t).append("` - TODO: JSF2REACT: assertion(s) could not be mapped; see the TODO in the generated test file.\n");
        }
        if (unconvertedTests.isEmpty()) out.append("- (none - every test method produced at least one mapped assertion, or a render smoke test)\n");

        out.append("\n## Unmapped tags - by tier (nothing silently dropped)\n\n");
        Map<Integer, Set<String>> byTier = new TreeMap<>();
        for (PageInfo p : pages) {
            for (String tag : p.unmappedTags) {
                byTier.computeIfAbsent(tierForUnmapped(tag), k -> new TreeSet<>()).add(tag);
            }
        }
        if (byTier.isEmpty()) {
            out.append("- (no unmapped tags - every JSF/PrimeFaces tag in the sample was mapped or handled)\n");
        } else {
            for (Map.Entry<Integer, Set<String>> e : byTier.entrySet()) {
                out.append("\n### ").append(tierName(e.getKey())).append("\n\n");
                for (String tag : e.getValue()) {
                    out.append("- `").append(tag).append("` - TODO: JSF2REACT: ").append(tierName(e.getKey())).append(".\n");
                }
            }
        }

        out.append("\n## Manual work, prioritised\n\n");
        out.append("### 1) Must-fix to run\n\n");
        out.append("- Run `npm install` then `npm run build` and fix any error it reports for your real project (the sample is designed to build; a real project may surface a tag or type the converter did not expect - it will be listed above as unmapped).\n");
        out.append("- Check every `TODO: JSF2REACT` in `src/pages/`, `src/components/` and `src/api/`.\n");
        out.append("- If a page renders blank, check `src/App.tsx` routing and the page's `useState` initial values.\n\n");
        out.append("### 2) Must-wire to work against the real backend\n\n");
        out.append("- Check every real endpoint in `src/api/*.ts` against your existing API, and set `VITE_API_BASE_URL` in `.env` (copy `.env.example`). Any method with no endpoint found is marked `TODO: JSF2REACT` with its Java file/line - find its endpoint and add the fetch(); no URL was invented for it.\n");
        out.append("- Replace the stubbed `fetch()` in the generated Vitest tests with realistic mock responses, or point the tests at a test backend.\n");
        out.append("- Re-implement login / security / sessions on the backend and in React (the JSF session does not carry over).\n");
        out.append("- Re-implement JSF validation, converters and navigation rules that your pages relied on.\n\n");
        out.append("### 3) Nice-to-have polish\n\n");
        out.append("- Replace the simple page switcher in `src/App.tsx` with real routing (e.g. react-router) if you need shareable URLs.\n");
        out.append("- Add sorting / filtering / pagination to tables (PrimeFaces dataTable did this server-side).\n");
        out.append("- Convert i18n bundles to JSON and wire them into the pages.\n");
        out.append("- Style the app beyond the starter `src/index.css`.\n\n");

        out.append("## The three tiers, in full\n\n");
        out.append("### 1) Cannot be done automatically right now (needs manual work)\n\n");
        out.append("- Exposing the Java backend as REST APIs - **no longer a manual step**: the backend is already a REST API and is unchanged; the converter reuses the endpoints extracted from your service classes (see 'REST endpoints extracted' above).\n");
        out.append("- PrimeFaces advanced widgets (lazy dataTable, tree, schedule, charts, fileUpload).\n");
        out.append("- JSF lifecycle / validation / converters, view/conversation scope, navigation rules.\n");
        out.append("- Server push / WebSocket, and security / session handling.\n\n");
        out.append("### 2) Can be fixed with extra work (converter + manual follow-up)\n\n");
        out.append("- Simple forms / inputs / tables / selects / enums.\n");
        out.append("- Bean fields to TypeScript types / useState, button handlers to onClick + API stubs.\n");
        out.append("- Controller / service methods to `src/api/*.ts`, JUnit tests to Vitest tests.\n");
        out.append("- Simple routing, i18n bundles to JSON, basic validation.\n\n");
        out.append("### 3) Next to impossible to do perfectly automatically\n\n");
        out.append("- A pixel-perfect, behaviour-identical 1:1 conversion of all PrimeFaces components.\n");
        out.append("- Converting stateful server-side view/conversation-scoped logic to stateless React without redesigning the architecture.\n");
        out.append("- Automatically preserving security, transactions and partial AJAX updates (`p:ajax` / `f:ajax`) without a backend redesign.\n");
        writeFile(outputDir.resolve("CONVERSION-REPORT.md"), out.toString());
    }


}
