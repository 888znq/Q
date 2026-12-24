param([string]$Serial = "ZA222WD3BP")
chcp 65001 > $null
$utf8 = [System.Text.UTF8Encoding]::new($false)
[Console]::InputEncoding  = $utf8
[Console]::OutputEncoding = $utf8
$OutputEncoding           = $utf8

$logFile = "C:\DevCore\workspace\q_live_$(Get-Date -Format 'yyyyMMdd-HHmmss').log"
adb -s $Serial logcat -c
Write-Host "UTF-8 Hindi stream -> $logFile (Ctrl+C to stop)" -ForegroundColor Cyan

adb -s $Serial logcat -v time PatchOrchestrator:D GeminiLive:D HawkeyeA11y:I FFTBOTHotCache:D AndroidRuntime:E *:S |
  Where-Object { $_ -notmatch "Mic frame #" } |
  ForEach-Object {
    [System.IO.File]::AppendAllText($logFile, $_ + "`r`n", $utf8)
    $_
  }