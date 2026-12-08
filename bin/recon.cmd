@echo off
rem Starts Reconciliation Lens on Windows. Usage: bin\recon.cmd [--server.port=9090] [--cli --setup=x.json --out=out]
rem Heap: set RECON_HEAP=8g first (default 4g). Data and results go to .\recon-data unless --recon.work-dir is given.
setlocal
set "RECON_HOME=%~dp0.."
if "%RECON_HEAP%"=="" set RECON_HEAP=4g
set "JAR="
for %%f in ("%RECON_HOME%\target\reconciliation-lens-*.jar" "%RECON_HOME%\reconciliation-lens-*.jar") do if exist "%%~f" set "JAR=%%~f"
if "%JAR%"=="" (echo reconciliation-lens jar not found; build with: mvn -DskipTests package 1>&2 & exit /b 2)
java -Xmx%RECON_HEAP% -jar "%JAR%" %*
