@echo off
rem carpet build helper (ASCII only on purpose: cmd.exe reads .cmd files in the OEM code page).
rem   1) points JAVA_HOME at a JDK 21 for THIS process only - system PATH / JAVA_HOME are never touched.
rem      Override the location with CARPET_JDK_HOME if your JDK 21 lives somewhere else.
rem   2) if .mvn\maven.config is missing, copies it from .mvn\maven.config.example
rem      (that file sends every dependency to a project-local Maven repository; edit it to your taste).
rem Usage: build.cmd package | build.cmd test | build.cmd run | build.cmd clean verify
setlocal
if not defined CARPET_JDK_HOME set "CARPET_JDK_HOME=E:\java\jdk-21"
if exist "%CARPET_JDK_HOME%\bin\java.exe" (
  set "JAVA_HOME=%CARPET_JDK_HOME%"
  set "PATH=%JAVA_HOME%\bin;%PATH%"
) else (
  echo [carpet] warning: JDK 21 not found at %CARPET_JDK_HOME% - keeping the current JAVA_HOME
)

if not exist "%~dp0.mvn\maven.config" (
  if exist "%~dp0.mvn\maven.config.example" (
    echo [carpet] .mvn\maven.config not found, copying from maven.config.example
    copy /y "%~dp0.mvn\maven.config.example" "%~dp0.mvn\maven.config" >nul
  )
)

where mvn >nul 2>nul
if errorlevel 1 (
  echo [carpet] mvn not found on PATH. Install Maven 3.9+ or set MAVEN_HOME, then retry.
  exit /b 1
)

if /i "%~1"=="run" (
  call mvn -f "%~dp0pom.xml" spring-boot:run
) else (
  call mvn -f "%~dp0pom.xml" %*
)
set "RC=%ERRORLEVEL%"
endlocal & exit /b %RC%
