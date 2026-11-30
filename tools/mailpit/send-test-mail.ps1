# Sends one test mail to the local Mailpit (start-mailpit.bat must be running).
# Usage:  powershell -File tools\mailpit\send-test-mail.ps1
#         powershell -File tools\mailpit\send-test-mail.ps1 -To "someone@yopmail.com" -Subject "Hello" -Body "Text"
param(
    [string]$From    = "sender@local.test",
    [string]$To      = "receiver@local.test",
    [string]$Subject = "Mailpit test mail",
    [string]$Body    = "Hello! This mail was sent to the local Mailpit at $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss').",
    [int]$Port       = 1025
)
$smtp = New-Object System.Net.Mail.SmtpClient("localhost", $Port)
$smtp.EnableSsl = $false
$smtp.Send($From, $To, $Subject, $Body)
Write-Host "Sent '$Subject' to $To. Open http://localhost:8025 to read it."
