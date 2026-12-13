@echo off
rem Sets the pairing key (shown in logbook-kai: MessageFlow settings). Usage: set-key.bat [key] (omitted: asks)
rem The value is saved in settings.ini next to this file, and read when ElectronicObserver starts. Without it, the hook sends nothing. Messages: core\eo-key.ps1
if "%~1"=="" (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-key.ps1"
) else (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-key.ps1" -Key "%~1"
)
pause
