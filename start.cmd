@echo off
rem Start carpet from the packaged jar, with a Java 21 runtime pinned explicitly.
rem Reason: this machine's global JAVA_HOME points at a JRE 8, so a bare "java -jar" fails.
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
echo [carpet] %JDK%\bin\java.exe -jar %JAR%
"%JDK%\bin\java.exe" -jar "%JAR%" %*
set "RC=%ERRORLEVEL%"
endlocal & exit /b %RC%
