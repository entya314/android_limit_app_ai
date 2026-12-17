@echo off
echo FocusDPC 0.1.5-beta or later also pauses active NextDNS during this 30-minute window.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0FocusDpcMaintenance.ps1" -Action Open
pause
