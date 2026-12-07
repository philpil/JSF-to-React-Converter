# Taskly JSF to React Converter — standalone Windows .exe

The same converter as the command-line version in `README.md`, but as a
double-clickable Windows program with a window and folder pickers.

**No IntelliJ needed. No separate Java install needed.** The .exe bundles
a Java runtime, so you just download it and run it.

**Your backend is not changed.** The converter reuses the real REST
endpoints your JSF service classes already call. It never invents API
URLs — if it cannot find an endpoint for a method, it writes a
clearly-marked `TODO: JSF2REACT` stub and lists it in
`CONVERSION-REPORT.md`.

## Option A — easiest: download the ready-made .exe from GitHub

1. Go to the Taskly repo on GitHub: `github.com/philpil/Taskly`
2. **Releases** (right-hand side) — download the latest
   `TasklyConverter-windows.zip` and unzip it.
   - If there is no Release yet, use the **Actions** tab instead:
     open the latest successful “Build Windows exe” run and download
     the `TasklyConverter-windows` artifact, then unzip it.
3. Double-click `TasklyConverter.exe`.
4. In the window:
   - **JSF project folder** — Browse to the folder with your `.xhtml`
     pages and Java beans. (If you only pick this one, the output
     folder is suggested for you as `<project>-react` next to it.)
   - **Output React folder** — Browse to where the React project
     should be written.
   - Press **Convert to React** and watch the log in the window.
5. When it says “Conversion finished”, press **Open conversion report**
   to read `CONVERSION-REPORT.md` — it lists what converted and what
   still needs manual work — or **Open output folder** to see the
   React project.
6. Run the React app:
   ```sh
   cd <output folder>
   copy .env.example .env   # set VITE_API_BASE_URL to your existing API base
   npm install
   npm run dev              # open http://localhost:5173
   npm run build            # TypeScript + Vite production build
   npm test                 # Vitest + React Testing Library
   ```

Windows may show a “Windows protected your PC” / SmartScreen warning
the first time, because the .exe is not code-signed. Click
**More info → Run anyway** if you are happy to run it — it is built
from this repo by the GitHub Actions workflow, and nothing is sent
anywhere: the converter runs entirely on your machine, on folders
you choose.

## Option B — build the .exe yourself on Windows

Use this if you want to build it from source, or if no Release /
Actions artifact is available yet.

1. Download this repo (**Code > Download ZIP**) and unzip it.
2. Make sure you have **JDK 17+** and **Maven** installed and on
   your `PATH` (a normal IntelliJ / JDK install provides both).
3. Double-click `package-exe.bat`, or run it from a terminal in the
   project folder:
   ```bat
   package-exe.bat
   ```
   This builds the jar with Maven, then runs `jpackage` to build the
   app image. It must be run **on Windows** — `jpackage` cannot
   cross-build a Windows .exe from Linux or macOS.
4. Double-click `dist\TasklyConverter\TasklyConverter.exe` and use it
   as in Option A, step 4 onwards.
5. Optional installer: `package-exe.bat msi` also builds
   `dist\TasklyConverter-1.0.0.msi` (needs the WiX Toolset installed).
   Double-click the `.msi` to install it, then run it from the Start
   menu.

## Option C — command-line version (no .exe)

If you would rather run it from IntelliJ or a terminal, follow
`README.md` instead: open `JsfToReactConverter.java` and press Run,
or run `./run.sh` / `run.bat`. It is the same converter — the GUI,
the .exe and the command line all call the same code
(`JsfToReactConverter.convertProject`), so they produce exactly the
same React output.

## What the .exe does and does not do

- **Does:** convert `.xhtml` pages to React pages, beans/enums to
  TypeScript types, button handlers to `onClick` + API calls,
  controllers/services to `src/api/*.ts` using your real REST
  endpoints, and linked JUnit tests to Vitest tests. Writes a full
  React + TypeScript (Vite) project plus `CONVERSION-REPORT.md`.
- **Does not:** change your backend, invent API URLs, need IntelliJ,
  need a Java install on the machine that runs it, or send your code
  anywhere. Everything runs locally on folders you pick.
- **Still manual, as with the CLI version:** wiring any method for
  which no endpoint could be found, PrimeFaces advanced widgets,
  JSF validation/converters, navigation, server push and security.
  See “Honest limits” in `README.md` — the generated React project
  is designed to build, not to be zero functional errors out of the
  box.

## How the .exe is built (for reference)

- `src/main/java/com/taskly/jsf2react/JsfToReactGui.java` — the Swing
  window (plain Java, no external dependencies). Its `main` is the
  jar's `Main-Class` in `pom.xml`, so double-clicking the jar opens
  the GUI too.
- `package-exe.bat` — build it yourself on Windows with `jpackage`.
- `package-app.sh` — same idea for Linux/macOS (for testing only;
  it builds an app for the platform it runs on, not a Windows .exe).
- `.github/workflows/build-exe.yml` — GitHub Actions builds the
  Windows .exe on `windows-latest` on every push to `main`, uploads
  it as an artifact, and attaches a zip to a Release when a version
  tag like `v1.0.0` is pushed.
