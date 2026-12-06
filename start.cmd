@echo off
rem Start carpet from the packaged jar, with a Java 21 runtime pinned explicitly.
rem Reason: this machine's global JAVA_HOME points at a JRE 8, so a bare "java -jar" fails.
rem
rem Why we copy the jar before running it: a running JVM locks the jar file on Windows, and then
rem Maven cannot repackage target\carpet-*.jar ("Unable to rename ... .jar to .jar.original").
rem Running from a copy under the data dir means you can rebuild whenever you want, even while
rem carpet is up. The copy is refreshed on every start.
setlocal
set "JDK=%CARPET_JDK_HOME%"
if "%JDK%"=="" set "JDK=E:\java\jdk-21"
if not exist "%JDK%\bin\java.exe" set "JDK="
set "JAR=%~dp0target\carpet-0.1.0-SNAPSHOT.jar"
if not exist "%JAR%" (
  echo [carpet] jar not found: %JAR%
  echo [carpet] build it first:  build.cmd package
  exit /b 1
)
if "%JDK%"=="" (
  echo [carpet] no JDK 21 found; set CARPET_JDK_HOME or put java 21 on PATH
  exit /b 1
)
set "RUNDIR=%~dp0data\run"
if not exist "%RUNDIR%" mkdir "%RUNDIR%" >nul 2>nul
set "RUNJAR=%RUNDIR%\carpet.jar"
copy /y "%JAR%" "%RUNJAR%" >nul
if errorlevel 1 (
  echo [carpet] cannot refresh %RUNJAR% - is another carpet instance still running?
  exit /b 1
)
echo [carpet] %JDK%\bin\java.exe -jar %RUNJAR%
"%JDK%\bin\java.exe" -jar "%RUNJAR%" %*
set "RC=%ERRORLEVEL%"
endlocal & exit /b %RC%
