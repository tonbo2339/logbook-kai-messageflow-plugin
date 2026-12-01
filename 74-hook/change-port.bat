@echo off
rem Changes the port the hook sends to (the messageflow port of logbook-kai). Usage: change-port.bat [port] (omitted: asks)
rem The value is saved in settings.ini next to this file, and read when ElectronicObserver starts. Messages: core\eo-port.ps1
if "%~1"=="" (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-port.ps1"
) else (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-port.ps1" -Port "%~1"
)
pause
