@echo off
rem Unit tests for EoForward.cs (compiled together with it; no SDK needed). Run: test\run-selftest.bat
set CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe
cd /d "%~dp0"
"%CSC%" -nologo -codepage:65001 -target:exe -out:SelfTest.exe -r:System.Core.dll -r:Microsoft.CSharp.dll -r:System.Web.Extensions.dll SelfTest.cs ..\EoForward.cs || exit /b 1
"%~dp0SelfTest.exe"
