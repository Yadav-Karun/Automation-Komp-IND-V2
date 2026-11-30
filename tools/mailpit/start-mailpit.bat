@echo off
REM Starts Mailpit (local mail catcher). Close this window (or press Ctrl+C) to stop it.
REM   Web inbox : http://localhost:8025
REM   SMTP      : localhost:1025  (no user name / password, no TLS)
REM Mails are kept in tools\mailpit\data\mailpit.db and survive a restart.
cd /d "%~dp0"
if not exist data mkdir data
echo Mailpit inbox: http://localhost:8025   SMTP: localhost:1025
"%~dp0bin\mailpit.exe" --listen 127.0.0.1:8025 --smtp 127.0.0.1:1025 --database "%~dp0data\mailpit.db"
pause
