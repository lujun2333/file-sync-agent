@echo off
setlocal

set "APP_HOME=%~dp0.."
set "APP_NAME=file-sync-agent-server"
set "CONFIG_FILE=%~1"
if "%CONFIG_FILE%"=="" set "CONFIG_FILE=%APP_HOME%\conf\sync-receiver.properties"
if "%LOG_DIR%"=="" set "LOG_DIR=%APP_HOME%\logs"
set "APP_JAR="

if not exist "%LOG_DIR%" mkdir "%LOG_DIR%"

for %%F in ("%APP_HOME%\lib\file-sync-agent-*.jar") do (
  set "APP_JAR=%%~fF"
)

if not defined APP_JAR (
  echo Main jar not found under "%APP_HOME%\lib"
  exit /b 1
)

start "%APP_NAME%" /b cmd /c java %JAVA_OPTS% -DLOG_DIR="%LOG_DIR%" -jar "%APP_JAR%" "%CONFIG_FILE%" >> "%LOG_DIR%\%APP_NAME%.out.log" 2>&1
echo Started %APP_NAME% with "%APP_JAR%". Check Task Manager for the java process.
