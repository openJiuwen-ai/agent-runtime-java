@echo off
rem Double-click launcher for start-java-stack.ps1.
rem The bypass is scoped to this one process; the machine policy is not changed.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-java-stack.ps1" %*
echo.
pause
