@echo off
REM Run the JSF-to-React converter via Maven.
REM Usage:
REM   run.bat
REM   run.bat --input C:\path\to\jsf-project --output C:\path\to\react-output
REM With no arguments you will be prompted for the folders.
cd /d "%~dp0"
mvn -q compile exec:java %*
