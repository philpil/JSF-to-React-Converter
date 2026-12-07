@echo off
REM Build the standalone Windows .exe for the Taskly JSF-to-React converter.
REM
REM This script MUST be run on Windows. jpackage cannot cross-build a
REM Windows .exe from Linux or macOS — it packages the app for the
REM operating system it is running on.
REM
REM Usage:
REM   package-exe.bat            builds dist\TasklyConverter\TasklyConverter.exe (app image)
REM   package-exe.bat msi        also builds dist\TasklyConverter-1.0.0.msi (needs WiX Toolset installed)
REM
REM Requirements: JDK 17+ and Maven on your PATH (both come with a normal
REM IntelliJ / JDK install). No separate Java install is needed on the
REM machine that later runs the .exe — jpackage bundles a Java runtime
REM into the app image.
REM
REM If you do not want to build it yourself, download the ready-made .exe
REM from GitHub instead — see README-EXE.md (Option A).

setlocal
cd /d "%~dp0"

where mvn >nul 2>nul
if errorlevel 1 (
    echo ERROR: Maven (mvn) was not found on your PATH.
    echo Install JDK 17+ and Maven, or open this project in IntelliJ and use its bundled Maven.
    exit /b 1
)

where jpackage >nul 2>nul
if errorlevel 1 (
    echo ERROR: jpackage was not found on your PATH.
    echo jpackage ships with JDK 14+ — make sure a JDK (not just a JRE) is on your PATH.
    exit /b 1
)

echo Building the jar with Maven...
call mvn -q clean package
if errorlevel 1 (
    echo ERROR: Maven build failed. See the output above.
    exit /b 1
)

if not exist "target\jsf2react-1.0.0.jar" (
    echo ERROR: target\jsf2react-1.0.0.jar was not built.
    exit /b 1
)

echo Building the Windows app image with jpackage...
jpackage ^
  --input target ^
  --name TasklyConverter ^
  --main-jar jsf2react-1.0.0.jar ^
  --main-class com.taskly.jsf2react.JsfToReactGui ^
  --type app-image ^
  --dest dist ^
  --app-version 1.0.0 ^
  --vendor Taskly ^
  --description "Taskly JSF to React Converter" ^
  --java-options "-Dfile.encoding=UTF-8"
if errorlevel 1 (
    echo ERROR: jpackage failed. See the output above.
    exit /b 1
)

echo.
echo Done. Double-click:
echo   dist\TasklyConverter\TasklyConverter.exe
echo to run the converter — pick your JSF folder and an output folder, then press Convert.

if /i "%~1"=="msi" (
    echo.
    echo Building the MSI installer (needs WiX Toolset installed)...
    jpackage ^
      --input target ^
      --name TasklyConverter ^
      --main-jar jsf2react-1.0.0.jar ^
      --main-class com.taskly.jsf2react.JsfToReactGui ^
      --type msi ^
      --dest dist ^
      --app-version 1.0.0 ^
      --vendor Taskly ^
      --description "Taskly JSF to React Converter" ^
      --java-options "-Dfile.encoding=UTF-8" ^
      --win-shortcut ^
      --win-menu
    if errorlevel 1 (
        echo ERROR: jpackage MSI build failed. The app-image above still works.
        exit /b 1
    )
    echo Done. Installer: dist\TasklyConverter-1.0.0.msi
)
endlocal
