@echo off
setlocal
set "ORT_DISABLE_TELEMETRY=1"
set "DEFAULT_JAVA_HOME=%JAVA_HOME%"
if defined JAVA21_HOME set "JAVA_HOME=%JAVA21_HOME%"
call "%~dp0versions\1.21.1\gradlew.bat" -p "%~dp0versions\1.21.1" :fabric:remapJar :neoforge:jar %*
if errorlevel 1 exit /b 1
set "JAVA_HOME=%DEFAULT_JAVA_HOME%"
if defined JAVA25_HOME set "JAVA_HOME=%JAVA25_HOME%"
call "%~dp0versions\26.1.2\gradlew.bat" -p "%~dp0versions\26.1.2" :fabric:jar :neoforge:jar %*
exit /b %errorlevel%
