# Mailpit - local mail sending and receiving

Mailpit (https://github.com/axllent/mailpit, v1.33.1, Windows binary in `bin/`) is a small local mail server:
every mail sent to it is caught and shown in a web inbox. Nothing leaves this computer.

| What | Address |
|---|---|
| Web inbox (read mails) | http://localhost:8025 |
| SMTP server (send mails to it) | `localhost` port `1025`, no user name, no password, no TLS |

## Use it (manual)
1. Double-click `tools\mailpit\start-mailpit.bat` (keep the window open; closing it stops Mailpit).
2. Open http://localhost:8025 in the browser.
3. Send a mail: `powershell -File tools\mailpit\send-test-mail.ps1` (optional `-To`, `-Subject`, `-Body`), or point any application at SMTP `localhost:1025`.
4. The mail appears in the inbox at once. Any address works (all mails are accepted, whoever they are for).

Mails are stored in `tools\mailpit\data\mailpit.db` and are still there after a restart.
To clear them: the trash icon in the web inbox, or delete the `data` folder while Mailpit is stopped.

## Other ways to send
- Any mail program: server `localhost`, port `1025`, security "none", no login.
- Command line (curl): `curl --url smtp://localhost:1025 --mail-from a@local.test --mail-rcpt b@local.test -T mail.txt`
- Mailpit also has a REST API at http://localhost:8025/api/v1/messages (list) and `POST /api/v1/send`.

## If a port is busy
Edit `start-mailpit.bat` and change `127.0.0.1:8025` (web) or `127.0.0.1:1025` (SMTP) to a free port.

## Notes
- This is separate from the Yopmail mails the KOMP test suites read: the sandbox application still sends to Yopmail.
  To make the KOMP application deliver into Mailpit, the application's own mail settings would have to point at this computer's SMTP port (not changed here).
- `bin/` and `data/` are git-ignored.
