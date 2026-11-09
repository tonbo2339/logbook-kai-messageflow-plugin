@echo off
rem Start ElectronicObserver (EN edition, .NET 10) with the hook. Usage: start-en.bat <ElectronicObserver folder>
rem Checks the folder, creates the shortcut once, starts it. Messages: eo-launch.ps1
rem (An empty "-Folder" is dropped by Windows, so the argument is passed only when it is given.)
if "%~1"=="" (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0eo-launch.ps1" -Kind en
) else (
  powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0eo-launch.ps1" -Kind en -Folder "%~1"
)
if errorlevel 1 pause
