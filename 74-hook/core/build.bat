@echo off
rem Build the hooks and the launcher. Messages: build.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1"
if errorlevel 1 pause
