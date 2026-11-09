@echo off
rem Setup (run once): checks the folder, builds the hook if needed, creates the shortcut. Usage: setup.bat [ElectronicObserver folder] (omitted: searched in the folder next to 74-hook)
rem Always pauses at the end, so that the result can be read when this is double-clicked.
rem The edition (iwakawa / EN) is detected from the folder. Messages: eo-setup.ps1
rem (An empty "-Folder" is dropped by Windows, so the argument is passed only when it is given.)
if "%~1"=="" (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-setup.ps1"
) else (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0core\eo-setup.ps1" -Folder "%~1"
)
pause
