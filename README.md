# Taskly — JSF to React Converter

A small, plain-Java tool that converts a JSF / PrimeFaces project
(`.xhtml` pages + Java managed beans) into a runnable React + TypeScript
(Vite) project.

**The backend is NOT changed.** Your Java backend is already a REST API,
and this converter reuses the real endpoints your service classes already
call. It never invents API URLs. If it cannot find an endpoint for a
method, it generates a clearly-marked `TODO: JSF2REACT` stub with the
Java file/line and lists it in `CONVERSION-REPORT.md` — it does not guess.

## What you get out

A complete React (Vite + TypeScript) project, in this exact structure:

```
package.json, vite.config.ts, tsconfig.json, index.html   # root: config + entry page
public/                 # static assets (images, favicon)
src/
  main.tsx              # entry point, renders App (like faces-config / startup)
  App.tsx               # root component + simple routing between pages
  index.css             # global styles
  pages/                # one .tsx per XHTML page, e.g. Login.tsx, Dashboard.tsx
  components/           # reusable UI, e.g. TaskList.tsx, TaskForm.tsx
  api/                  # fetch calls, one file per controller/service
  types/                # interfaces/models from Java beans + enums, e.g. Task.ts
  hooks/                # custom hooks, only when needed
  pages/*.test.tsx      # Vitest + React Testing Library tests, next to the page
  api/*.test.ts         # Vitest tests, next to the API file
.env.example            # copy to .env; set VITE_API_BASE_URL to your existing API base
CONVERSION-REPORT.md    # what converted, what did not, and what to do next
README-REACT.md         # beginner-friendly guide to the generated project
```

| React thing | JSF analogy |
|---|---|
| `src/pages/*.tsx` | One XHTML page each |
| `src/components/*.tsx` | Composite components / `ui:include` |
| `src/api/*.ts` | The direct bean/service call — now over HTTP `fetch()` |
| `src/types/*.ts` | Java beans / enums, as data shapes |
| `src/hooks/*.ts` | Shared bean logic used by several pages |
| `src/main.tsx` | faces-config / startup |
| `src/App.tsx` | Template + navigation (simple page switcher) |

## How to use it (work laptop, IntelliJ)

1. **Download this project.** Go to `github.com/philpil/Taskly`,
   **Code > Download ZIP**, unzip it.
2. **Open it in IntelliJ** as a Maven project (open the folder, or
   open `pom.xml` and choose **Open as Project**). You need JDK 17+.
   No external dependencies are needed — the converter is plain Java,
   so it runs offline once Maven has its plugins.
3. **Run the converter.** Open
   `src/main/java/com/taskly/jsf2react/JsfToReactConverter.java`
   and press **Run**, or from a terminal in this folder:
   ```sh
   ./run.sh
   # or, on Windows:
   run.bat
   ```
   With no arguments it prompts for two folders:
   - **Input JSF project folder** — the folder containing your
     `.xhtml` files and Java beans (it is searched recursively).
   - **Output React folder** — where the React project is written.
   Or pass them directly:
   ```sh
   ./run.sh --input /path/to/jsf-project --output /path/to/react-output
   # Maven equivalent:
   mvn exec:java -Dexec.args="--input /path/to/jsf-project --output /path/to/react-output"
   ```
4. **Run the React app.**
   ```sh
   cd /path/to/react-output
   cp .env.example .env   # set VITE_API_BASE_URL to your existing API base
   npm install
   npm run dev            # open http://localhost:5173
   npm run build          # TypeScript + Vite production build
   npm test               # Vitest + React Testing Library
   ```

## Standalone .exe version (no IntelliJ needed)

Prefer a double-clickable program? See **`README-EXE.md`**.

- **Easiest:** download the ready-made `TasklyConverter.exe` from
  GitHub Releases (or the `TasklyConverter-windows` artifact from the
  Actions tab), unzip it, double-click it, pick your JSF folder and
  an output folder, and press **Convert to React**.
- **Or build it yourself on Windows:** run `package-exe.bat` — it
  builds the jar with Maven, then uses `jpackage` to bundle a Java
  runtime into `dist\TasklyConverter\TasklyConverter.exe`. It must be
  run on Windows; `jpackage` cannot cross-build a Windows .exe
  from Linux or macOS.
- The GUI, the .exe and the command-line version all call the same
  converter code, so they produce exactly the same React output.
  Your backend is unchanged and no separate Java install is needed
  to run the .exe.

## How the conversion works

### Pages (`.xhtml` → `src/pages/*.tsx`)
- `h:form` → `<form>`, `h:inputText` / `p:inputText` → `<input>`,
  `h:inputTextarea` → `<textarea>`, `h:inputSecret` → password input,
  `h:outputText` → text/`<span>`, `h:outputLabel` → `<label>`,
  `h:commandButton` / `p:button` → `<button onClick>`,
  `h:selectOneMenu` + `f:selectItem` → `<select>`,
  `h:selectBooleanCheckbox` → checkbox, `h:panelGrid` → grid `<div>`,
  `p:calendar` → date input, `p:dialog` → conditional modal `<div>`,
  `h:dataTable` / `p:dataTable` → `items.map()` table,
  `ui:repeat` / `c:forEach` → `.map()`, `c:if` → conditional rendering.
- EL `#{bean.property}` becomes React state: `useState` for that
  property, with its Java type. `#{bean.method()}` becomes an `onClick`
  handler.
- XHTML is parsed with string/regex processing, not a strict XML
  parser — real-world JSF pages are often not well-formed XML.

### Enums
A Java enum becomes a TypeScript union type in `src/types/`, e.g.
`TaskStatus` → `'TODO' | 'IN_PROGRESS' | 'DONE'`, with a
`TaskStatusValues` array. A `<h:selectOneMenu>` / `<p:selectOneMenu>`
bound to an enum field gets `<option>`s for every enum value, even
when the XHTML has no `f:selectItem`s.

### Button handlers
`action="#{bean.save}"` and `actionListener="#{bean.onSave}"` become
`onClick` handlers, e.g. `handleSave`, which call the matching
generated API function (`DashboardBeanApi.save()`). A handler with an
argument, e.g. `#{taskController.deleteTask(task)}`, becomes
`handleDeleteTask(task)` and is wired through the row in `TaskList`.

### Controllers and services
- A controller's `@Inject`ed service field is **never** turned into
  React state. It becomes a generated API module, and the mapping is
  listed in `CONVERSION-REPORT.md`, e.g.
  `TaskController` injects `TaskService`.
- Service methods become `src/api/<Service>.ts` functions.
- A controller/bean method that calls a service (e.g.
  `TaskController.deleteTask()` → `taskService.delete(task.getId())`)
  reuses that service method's real endpoint.

### REST endpoints — real ones only, backend unchanged
The converter extracts endpoints from the service classes themselves:
- JAX-RS annotations: `@Path` on the class, `@GET` / `@POST` /
  `@PUT` / `@DELETE` and `@Path("/{id}")` on methods.
- URL string literals: `"/api/tasks"`, `"http://.../api/tasks"`,
  and constants such as `BASE_URL = "http://localhost:8080/api/tasks"`.
- `HttpClient` / REST Client / `WebTarget` calls.
- `@Inject` service usage from controllers/beans (see above).

Generated API files use those exact paths and HTTP methods, with the
base URL from `VITE_API_BASE_URL` (`src/api/http.ts`, `apiUrl()`),
never hard-coded. Auth headers found in a service class (e.g. an
`Authorization: Bearer …` header) are carried over via `authHeaders()`
in `src/api/http.ts` — point it at your real token storage.

If no endpoint can be found for a method, the generated function is a
`TODO: JSF2REACT` stub naming the Java method and file/line, with no
invented URL, and it is listed in `CONVERSION-REPORT.md`.
One Java quirk handled: `delete` is a reserved word in TypeScript, so
`TaskService.delete()` is exported as `deleteById()`.

### Linked tests — JUnit → Vitest
**Assumption:** “linked tests” means JUnit tests in the input project
(`*Test.java`, e.g. under `src/test/java/`), linked to the bean /
controller / service they test. If you meant something else, say so.

- The converter scans for `*Test.java`, parses `@Test` method names
  and assertions, and generates Vitest + React Testing Library tests
  alongside what they test: `src/pages/<Page>.test.tsx` for beans with
  a matching page, `src/api/<Service>.test.ts` for services/controllers.
- Java test names become readable names, e.g.
  `testSaveAddsTask` → “Save adds task”.
- `assertEquals` → `expect(...).toBe(...)` / `.toHaveLength(...)`,
  `assertTrue` / `assertFalse` → `.toBe(true/false)`,
  `assertNotNull` → `.not.toBeNull()`, and so on.
- `fetch()` is stubbed in the generated tests (a simple in-memory
  mock in API tests). Replace it with realistic mock responses for
  your backend.
- Assertions that cannot be mapped cleanly (JSF navigation outcomes,
  getters on a bean/controller with no API function, Mockito setups)
  become `TODO: JSF2REACT` comments in the test file and are listed in
  `CONVERSION-REPORT.md` — they are not silently dropped.

### Reusable components and hooks
- A `h:dataTable` over a model type becomes `src/components/TaskList.tsx`
  (and the page uses `<TaskList tasks={tasks} onDelete={handleDeleteTask} />`).
- An `h:form` becomes `src/components/TaskForm.tsx` / `LoginForm.tsx`.
- A page that lists tasks loaded from a service gets
  `src/hooks/useTasks.ts`, used by the page instead of a plain `useState`.

## Honest limits — read this before expecting zero errors

The generated project is designed to **build** (`npm run build`) with
no TypeScript syntax errors on the sample, with stub API functions and
`TODO: JSF2REACT` markers where logic could not be auto-converted.
That is **not** a promise of zero functional errors or zero manual work.
Search the output for `TODO: JSF2REACT` — every stub and gap is marked
that way so you can find it with grep. `CONVERSION-REPORT.md` puts
each unmapped item into one of the three tiers below, and prioritises
the follow-up as: 1) must-fix to run, 2) must-wire to work against the
real backend, 3) nice-to-have polish.

### 1) Cannot be done automatically right now (needs manual work)
- Wiring any method for which no endpoint could be found (marked
  `TODO: JSF2REACT` with its Java file/line — no URL was invented).
- PrimeFaces advanced widgets: lazy dataTable, tree, schedule, charts,
  fileUpload.
- JSF lifecycle / validation / converters, view/conversation scope,
  navigation rules.
- Server push / WebSocket, and security / session handling (login,
  roles, CSRF) — the JSF session does not carry over; re-implement
  login/security on the backend and in React.
- **Not** in this tier any more: exposing the backend as REST. The
  backend is already a REST API and is unchanged — the converter
  reuses its endpoints (see above).

### 2) Can be fixed with extra work (converter + manual follow-up)
- Simple forms / inputs / tables / selects / enums.
- Bean fields to TypeScript types / `useState`, button handlers to
  `onClick` + API functions.
- Controller / service methods to `src/api/*.ts`, JUnit tests to
  Vitest tests.
- Simple routing (currently a page switcher in `App.tsx`), i18n
  bundles to JSON, basic validation.

### 3) Next to impossible to do perfectly automatically
- A pixel-perfect, behaviour-identical 1:1 conversion of all
  PrimeFaces components.
- Converting stateful server-side view/conversation-scoped logic to
  stateless React without redesigning the architecture.
- Automatically preserving security, transactions and partial AJAX
  updates (`p:ajax` / `f:ajax`) without a backend redesign.

## Project layout (this repo)

```
pom.xml                                  # Java 17, no external dependencies
run.sh / run.bat                         # run the converter via Maven (command line)
package-exe.bat                          # build the Windows .exe yourself (on Windows, with jpackage)
package-app.sh                           # same packaging for Linux/macOS (testing only)
README-EXE.md                            # standalone .exe version: download, build, use
.github/workflows/build-exe.yml         # GitHub Actions builds the Windows .exe on windows-latest
src/main/java/com/taskly/jsf2react/
  JsfToReactConverter.java               # the whole converter (plain Java only)
  JsfToReactGui.java                     # Swing window used by the .exe (folder pickers + log)
src/test/resources/sample-jsf/           # sample JSF input used for testing
  login.xhtml, dashboard.xhtml         # h:/p: tags, EL, dataTable, dialog, selects
  DashboardBean.java, LoginBean.java    # @Named beans, enum fields, button handlers
  TaskStatus.java, Priority.java        # enums
  Task.java                             # model / entity
  TaskController.java                   # @Named + @Inject TaskService
  TaskService.java                      # REST-backed service (JAX-RS + HttpClient)
  TaskServiceTest.java, TaskControllerTest.java, DashboardBeanTest.java
```

## Testing the converter

```sh
# Compile (Maven; in this sandbox Maven Central was unreachable through
# the egress proxy, so javac was used instead to verify the same code)
javac -d /tmp/javac-test src/main/java/com/taskly/jsf2react/JsfToReactConverter.java

# Run against the sample
java -cp /tmp/javac-test com.taskly.jsf2react.JsfToReactConverter \
  --input src/test/resources/sample-jsf \
  --output /tmp/taskly-converter-test-output

# Then, in the output:
cd /tmp/taskly-converter-test-output
npm install && npm run build   # must pass
npm test                       # Vitest, 8 tests on the sample
```

Also try the error paths: a missing input folder prints a clear error
and exits, and running with no arguments prompts for both folders.

## Testing the .exe packaging

The Windows .exe itself can only be built on Windows (or by the
GitHub Actions workflow, which runs on `windows-latest`). The
packaging was verified on Linux in the same way, with the same
`jpackage` command: the GUI classes compile with `javac`, a runnable
jar opens the GUI window (tested under Xvfb), `jpackage --type
app-image` builds a working app image, and the packaged launcher
opens the GUI. The GUI's conversion path was also tested directly
against the sample (`convertProject`): missing input throws a clear
error instead of exiting, and the sample output is complete with
real `/api/tasks` endpoints in `TaskService.ts`. Maven itself was
not verified here — plugin downloads from Maven Central fail
through this sandbox's egress proxy with an SSL error, the same
limitation noted above — so on Phil's work laptop `mvn clean
package` should work normally.
