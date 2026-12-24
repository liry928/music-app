# Music APK fixed-signing script.
# Run this after every rebuild.
# Usage:
#   powershell -ExecutionPolicy Bypass -File sign.ps1
#   powershell -ExecutionPolicy Bypass -File sign.ps1 -Unsigned "path\to\unsigned.apk" -Out "path\to\out.apk"
#
# Password comes from, in order:
#   1. $env:MUSIC_KS_PASS
#   2. apk\tools\signing\password.txt  (local only, gitignored)
param(
    [string]$Unsigned = "",
    [string]$Out = ""
)

$ErrorActionPreference = "Stop"

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent (Split-Path -Parent $here)
if (-not $Unsigned) { $Unsigned = Join-Path $root "music-unsigned.apk" }
if (-not $Out) { $Out = Join-Path $root "music.apk" }

# --- locate Android SDK build-tools (no hardcoded machine paths) ---
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk -and (Test-Path (Join-Path $root "local.properties"))) {
    $line = Select-String -Path (Join-Path $root "local.properties") -Pattern '^sdk\.dir\s*=' | Select-Object -First 1
    if ($line) { $sdk = ($line.Line -split '=', 2)[1].Trim().Replace('\\', '\').Replace('\:', ':') }
}
if (-not $sdk -or -not (Test-Path $sdk)) { throw "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." }
$btRoot = Join-Path $sdk "build-tools"
if (-not (Test-Path $btRoot)) { throw "build-tools not found under $btRoot" }
$bt = Get-ChildItem $btRoot -Directory | Sort-Object { [version]$_.Name } | Select-Object -Last 1 | ForEach-Object { $_.FullName }
Write-Host "Using build-tools: $bt"

$javaHome = $env:JAVA_HOME
if (-not $javaHome) {
    $javac = Get-Command javac -ErrorAction SilentlyContinue
    if ($javac) { $javaHome = Split-Path -Parent (Split-Path -Parent $javac.Source) }
}
if (-not $javaHome) { throw "JAVA_HOME not found" }

# Fixed signing key: keep this folder/file. Losing it means the next APK cannot
# replace the installed one.
$ksDir = Join-Path $here "signing"
$ks = Join-Path $ksDir "music-sign.jks"
$alias = "music"
$passFile = Join-Path $ksDir "password.txt"

$pass = $env:MUSIC_KS_PASS
if (-not $pass -and (Test-Path $passFile)) {
    $pass = (Get-Content -LiteralPath $passFile -Raw -Encoding UTF8).Trim()
}
if (-not $pass) {
    throw "Signing password not set. Set `$env:MUSIC_KS_PASS or create apk\tools\signing\password.txt"
}

if (-not (Test-Path $ksDir)) { New-Item -ItemType Directory -Force -Path $ksDir | Out-Null }

if (-not (Test-Path $ks)) {
    Write-Host "Creating signing key..."
    & "$javaHome\bin\keytool.exe" -genkeypair -keystore $ks -storepass $pass -keypass $pass -alias $alias -keyalg RSA -keysize 2048 -validity 36500 -dname "CN=Music, OU=Personal, O=Music, L=CN, ST=CN, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$aligned = Join-Path $env:TEMP "music_aligned.apk"
& "$bt\zipalign.exe" -f 4 $Unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

& "$bt\apksigner.bat" sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --ks-key-alias $alias --out $Out $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$bt\apksigner.bat" verify --print-certs $Out
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host "Done: $Out"
Write-Host "Key file: $ks  (keep it; do not delete)"
