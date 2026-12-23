param([switch]$BuildOnly)
$ErrorActionPreference = "Stop"
$QDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $QDir

# versionCode is set by app/build.gradle.kts (minutes since epoch); this value is for labels.
$nextVc = [int][math]::Floor([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() / 60)
$verName = "local.$nextVc"

Write-Host "=== Building Q $verName (verCode=$nextVc) ===" -ForegroundColor Cyan
$gradleArgs = @(
    "assembleRelease",
    "-x", "lintVitalAnalyzeRelease",
        "-PverName=$verName",
    "-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8",
    "-Dorg.gradle.parallel=false",
    "-Dorg.gradle.workers.max=2",
    "-Pkotlin.compiler.execution.strategy=in-process"
)
& .\gradlew.bat @gradleArgs
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed (exit $LASTEXITCODE)" }

$apk = Join-Path $QDir "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $apk)) { throw "APK not found at $apk" }
$info = Get-Item $apk
Write-Host ("Built APK: {0} ({1:N1} KB)" -f $info.FullName, ($info.Length / 1KB)) -ForegroundColor Green

if ($BuildOnly) { return }

Write-Host "=== Installing over USB (preserving logins) ===" -ForegroundColor Cyan
& adb install -r $apk
if ($LASTEXITCODE -ne 0) { throw "adb install failed (exit $LASTEXITCODE)" }
& adb shell am force-stop com.q.app
& adb shell am start -n com.q.app/.PermGateActivity
Write-Host "=== DONE: Installed versionCode=$nextVc ===" -ForegroundColor Green