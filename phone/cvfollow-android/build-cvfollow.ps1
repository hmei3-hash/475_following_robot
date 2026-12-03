# CV Follow: get the MoveNet model, build the debug APK, copy it next to the Tagalong OTA files.
# Run:  powershell -ExecutionPolicy Bypass -File C:\ee475\dev\cvfollow\build-cvfollow.ps1
# Needs the tools that C:\ee475\dev\setup-and-build.ps1 already set up (JDK 17, SDK, Gradle 8.10.2).
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Invoke-WebRequest is very slow with the progress bar
$Proj  = $PSScriptRoot
$Ota   = Join-Path (Split-Path $Proj -Parent) 'ota'
$Tools = Join-Path $env:USERPROFILE '.tagalong-tools'
function Step($m) { Write-Host "`n=== $m ===" -ForegroundColor Cyan }

# JDK 17-23 (read the 'release' file; Android Studio's own JBR may be Java 25, too new for Gradle 8.10)
Step 'JDK'
function Get-JavaMajor($h) {
    $rel = Join-Path $h 'release'; if (-not (Test-Path $rel)) { return 0 }
    if ((Get-Content $rel -Raw) -match 'JAVA_VERSION="(\d+)(\.(\d+))?') { $m = [int]$Matches[1]; if ($m -eq 1) { $m = [int]$Matches[3] }; return $m }
    return 0
}
$jdk = foreach ($r in 'C:\Program Files\Microsoft', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java', 'C:\Program Files\Android\Android Studio') {
    Get-ChildItem $r -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^(jdk|jbr)' } |
        Where-Object { $m = Get-JavaMajor $_.FullName; $m -ge 17 -and $m -le 23 } | Select-Object -ExpandProperty FullName
}
$jdk = @($jdk)[0]
if (-not $jdk) { throw 'No JDK 17-23. Run C:\ee475\dev\setup-and-build.ps1 first (it installs JDK 17).' }
$env:JAVA_HOME = $jdk
Write-Host "JAVA_HOME = $jdk"

# Android SDK
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path (Join-Path $sdk 'platform-tools'))) { throw "Android SDK not found at $sdk" }
"sdk.dir=$($sdk -replace '\\','/')" | Set-Content -Encoding ascii (Join-Path $Proj 'local.properties')

# Gradle
$gradleBat = Join-Path $Tools 'gradle-8.10.2\bin\gradle.bat'
if (-not (Test-Path $gradleBat)) { throw 'Gradle 8.10.2 missing. Run C:\ee475\dev\setup-and-build.ps1 first.' }

# MoveNet SinglePose Lightning (float16 TFLite, Apache-2.0)
Step 'MoveNet model'
$assets = Join-Path $Proj 'app\src\main\assets'
New-Item -ItemType Directory -Force $assets | Out-Null
$model = Join-Path $assets 'movenet_lightning.tflite'
function Test-Tflite($p) {
    if (-not (Test-Path $p)) { return $false }
    $b = [IO.File]::ReadAllBytes($p)
    return $b.Length -gt 1MB -and [Text.Encoding]::ASCII.GetString($b, 4, 4) -eq 'TFL3'
}
if (-not (Test-Tflite $model)) {
    $tmp = Join-Path $env:TEMP 'movenet-dl'
    New-Item -ItemType Directory -Force $tmp | Out-Null
    try {
        Write-Host 'Downloading from tfhub.dev ...'
        Invoke-WebRequest 'https://tfhub.dev/google/lite-model/movenet/singlepose/lightning/tflite/float16/4?lite-format=tflite' -OutFile $model -UseBasicParsing
    } catch { Write-Host "tfhub failed: $($_.Exception.Message)" -ForegroundColor Yellow }
    if (-not (Test-Tflite $model)) {
        Write-Host 'Trying Kaggle ...'
        $tgz = Join-Path $tmp 'movenet.tar.gz'
        Invoke-WebRequest 'https://www.kaggle.com/api/v1/models/google/movenet/tfLite/singlepose-lightning-tflite-float16/1/download' -OutFile $tgz -UseBasicParsing
        tar -xzf $tgz -C $tmp
        $found = Get-ChildItem $tmp -Recurse -Filter *.tflite | Select-Object -First 1
        if ($found) { Copy-Item $found.FullName $model -Force }
    }
    if (-not (Test-Tflite $model)) {
        throw "Could not download MoveNet. Download 'MoveNet singlepose lightning tflite float16' from kaggle.com/models/google/movenet by hand and save it as $model"
    }
}
Write-Host ("Model OK: {0:N1} MB" -f ((Get-Item $model).Length / 1MB))

# OSNet ReID (Qualcomm AI Hub export of osnet_x1_0, MIT licence), for Follow Mode's owner check
Step 'OSNet ReID model'
$reid = Join-Path $assets 'osnet.tflite'
if (-not (Test-Tflite $reid)) {
    $tmp = Join-Path $env:TEMP 'osnet-dl'
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $tmp | Out-Null
    $zip = Join-Path $tmp 'osnet.zip'
    Write-Host 'Downloading OSNet (Qualcomm AI Hub) ...'
    Invoke-WebRequest 'https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/osnet/releases/v0.66.0/osnet-tflite-float.zip' -OutFile $zip -UseBasicParsing
    Expand-Archive $zip -DestinationPath $tmp -Force
    $found = Get-ChildItem $tmp -Recurse -Filter *.tflite | Select-Object -First 1
    if ($found) { Copy-Item $found.FullName $reid -Force }
    Get-ChildItem $tmp -Recurse | Where-Object { -not $_.PSIsContainer } | ForEach-Object { Write-Host "  zip: $($_.FullName.Substring($tmp.Length)) ($([int]($_.Length/1KB)) KB)" }
    if (-not (Test-Tflite $reid)) { throw "Could not get osnet.tflite. Download osnet-tflite-float.zip from huggingface.co/qualcomm/OSNet and put the .tflite at $reid" }
}
Write-Host ("ReID model OK: {0:N1} MB" -f ((Get-Item $reid).Length / 1MB))

# Unit tests first, then build (first build also downloads the NDK + CMake for the AprilTag C code)
# Test report if something fails: app\build\reports\tests\testDebugUnitTest\index.html
Step 'Unit tests + build'
Push-Location $Proj
try {
    & $gradleBat testDebugUnitTest assembleDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw "gradle failed (exit $LASTEXITCODE). If tests failed, open app\build\reports\tests\testDebugUnitTest\index.html" }
} finally { Pop-Location }

Step 'Copy APK'
New-Item -ItemType Directory -Force $Ota | Out-Null
$apk = Join-Path $Proj 'app\build\outputs\apk\debug\app-debug.apk'
Copy-Item $apk (Join-Path $Ota 'cvfollow-hongyi.apk') -Force
Write-Host "Copied to $Ota\cvfollow-hongyi.apk"
Write-Host 'If the server from setup-and-build.ps1 is running, open on the phone:' -ForegroundColor Green
Write-Host '  http://<laptop IP>:8000/cvfollow-hongyi.apk' -ForegroundColor Green
