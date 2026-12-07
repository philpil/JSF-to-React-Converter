#!/bin/sh
# Build a standalone packaged app for the Taskly JSF-to-React converter
# on the CURRENT platform (Linux or macOS) using jpackage.
#
# This is the Linux/macOS equivalent of package-exe.bat, and the way the
# packaging is tested in this sandbox. It does NOT build a Windows .exe:
# jpackage packages for the operating system it runs on, so a Windows
# .exe can only be built on Windows, or by the GitHub Actions workflow
# (.github/workflows/build-exe.yml), which runs on windows-latest.
#
# Usage:
#   ./package-app.sh            builds dist/TasklyConverter/TasklyConverter (app image)
#   ./package-app.sh deb        also builds a .deb installer (Linux only, needs dpkg)
#   ./package-app.sh dmg        also builds a .dmg (macOS only)
#
# Requirements: JDK 17+ (jpackage ships with it) and Maven on your PATH.
# The packaged app bundles a Java runtime, so the machine that runs it
# does not need Java installed separately.
set -e
cd "$(dirname "$0")"

if ! command -v mvn >/dev/null 2>&1; then
    echo "ERROR: Maven (mvn) was not found on your PATH." >&2
    exit 1
fi
if ! command -v jpackage >/dev/null 2>&1; then
    echo "ERROR: jpackage was not found on your PATH." >&2
    echo "jpackage ships with JDK 14+ — make sure a JDK (not just a JRE) is on your PATH." >&2
    exit 1
fi

echo "Building the jar with Maven..."
mvn -q clean package

if [ ! -f "target/jsf2react-1.0.0.jar" ]; then
    echo "ERROR: target/jsf2react-1.0.0.jar was not built." >&2
    exit 1
fi

echo "Building the app image with jpackage..."
jpackage \
  --input target \
  --name TasklyConverter \
  --main-jar jsf2react-1.0.0.jar \
  --main-class com.taskly.jsf2react.JsfToReactGui \
  --type app-image \
  --dest dist \
  --app-version 1.0.0 \
  --vendor Taskly \
  --description "Taskly JSF to React Converter" \
  --java-options "-Dfile.encoding=UTF-8"

echo
echo "Done. Run:"
echo "  dist/TasklyConverter/bin/TasklyConverter"
echo "(on macOS the launcher is inside dist/TasklyConverter.app/Contents/MacOS/TasklyConverter)"

TYPE="${1:-}"
if [ -n "$TYPE" ]; then
    echo
    echo "Building installer ($TYPE)..."
    jpackage \
      --input target \
      --name TasklyConverter \
      --main-jar jsf2react-1.0.0.jar \
      --main-class com.taskly.jsf2react.JsfToReactGui \
      --type "$TYPE" \
      --dest dist \
      --app-version 1.0.0 \
      --vendor Taskly \
      --description "Taskly JSF to React Converter" \
      --java-options "-Dfile.encoding=UTF-8"
    echo "Done. Installer is in dist/"
fi
