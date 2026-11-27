@echo off
setlocal
cd /d "%~dp0"
echo Starting Travel AI Planner...
echo Keep this window open while using the website.
call mvnw.cmd spring-boot:run
if errorlevel 1 (
  echo.
  echo Startup failed. Check the error above and confirm IDEA uses JDK 17 or newer.
  pause
)
