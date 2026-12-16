#Requires -Version 5.1
<#
.SYNOPSIS
    用 Android SDK 命令行工具（不依赖 Gradle）打一个 NAT 打洞 / 稳定性测试 APK
    （内含 JNI 回环自测入口）。

.DESCRIPTION
    依赖：JDK（javac/keytool）、Android SDK 的 build-tools 34.0.0 与 platforms/android-33，
    android-test\libs\zxing-core-3.3.3.jar（二维码），以及已经用 scripts\build-android.ps1
    构建好的 dist\android\<abi>\libjuice_jni.so。
    产物：build-android\test-app\juice-nat-test.apk

.PARAMETER Abi
    要打进 APK 的 ABI，默认 x86（给 x86 模拟器用）。

.PARAMETER Sdk
    Android SDK 根目录，默认取 ANDROID_HOME。

.PARAMETER OutDir
    APK 输出目录，默认 build-android\test-app。
#>
param(
    [string]$Abi = 'x86',
    [string]$Sdk = '',
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

if (-not $Sdk) {
    if ($env:ANDROID_HOME) { $Sdk = $env:ANDROID_HOME }
    elseif (Test-Path 'D:\Program Files\android-sdk') { $Sdk = 'D:\Program Files\android-sdk' }
    else { $Sdk = 'D:\android-sdk' }
}
# 34.0.0 的 d8（R8 8.2.2-dev）处理 javac 21 生成的匿名内部类会内部崩溃，
# 所以 d8 单独用 36.0.0 的 build-tools，其余工具仍用 34.0.0。
$bt = Join-Path $Sdk 'build-tools\34.0.0'
$btD8 = Join-Path $Sdk 'build-tools\36.0.0'
$androidJar = Join-Path $Sdk 'platforms\android-33\android.jar'
foreach ($p in @((Join-Path $bt 'aapt2.exe'), (Join-Path $btD8 'd8.bat'), (Join-Path $bt 'zipalign.exe'), (Join-Path $bt 'apksigner.bat'), $androidJar)) {
    if (-not (Test-Path $p)) { throw "缺少工具：$p" }
}
$javac = (Get-Command javac -ErrorAction SilentlyContinue).Source
if (-not $javac) { throw '找不到 javac（需要 JDK 8+）。' }
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $javac) }
$keytool = Join-Path (Split-Path -Parent $javac) 'keytool.exe'

$work = Join-Path $root 'build-android\test-app'
$classes = Join-Path $work 'classes'
$dexDir = Join-Path $work 'dex'
Remove-Item -Recurse -Force $classes, $dexDir -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $classes, $dexDir | Out-Null
if (-not $OutDir) { $OutDir = $work }
New-Item -ItemType Directory -Force $OutDir | Out-Null

# ---- 编译 Java：封装源码 + 测试 Activity ----
$sources = @()
$sources += (Get-ChildItem (Join-Path $root 'java\org\libjuice') -Filter *.java | ForEach-Object FullName)
$sources += (Get-ChildItem (Join-Path $root 'android-test\src') -Recurse -Filter *.java | ForEach-Object FullName)

$zxing = Join-Path $root 'android-test\libs\zxing-core-3.3.3.jar'
if (-not (Test-Path $zxing)) { throw "缺少 $zxing" }

& $javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -classpath "$androidJar;$zxing" -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'javac 编译失败' }

# ---- d8 转 dex ----
$classFiles = Get-ChildItem $classes -Recurse -Filter *.class | ForEach-Object FullName
& (Join-Path $btD8 'd8.bat') --min-api 19 --lib $androidJar --output $dexDir @classFiles $zxing
if ($LASTEXITCODE -ne 0) { throw 'd8 失败' }

# ---- aapt2 生成资源/清单 ----
$apk = Join-Path $work 'juice-nat-test-unsigned.apk'
Remove-Item -Force $apk -ErrorAction SilentlyContinue
& (Join-Path $bt 'aapt2.exe') link -o $apk -I $androidJar --manifest (Join-Path $root 'android-test\AndroidManifest.xml') --min-sdk-version 19 --target-sdk-version 33
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link 失败' }

$so = Join-Path $root "dist\android\$Abi\libjuice_jni.so"
if (-not (Test-Path $so)) { throw "找不到 $so，先跑 scripts\build-android.ps1" }

# ---- 把 classes.dex 和 .so 塞进 APK ----
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($apk, 'Update')
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $dexDir 'classes.dex'), 'classes.dex', [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $so, "lib/$Abi/libjuice_jni.so", [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally {
    $zip.Dispose()
}

# ---- 对齐 + 签名 ----
$aligned = Join-Path $work 'juice-nat-test-aligned.apk'
& (Join-Path $bt 'zipalign.exe') -f 4 $apk $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign 失败' }

$ks = Join-Path $work 'debug.keystore'
if (-not (Test-Path $ks)) {
    # keytool 把进度信息写到 stderr，PS 5.1 在 ErrorActionPreference=Stop 下会把 stderr 当错误，这里临时放宽
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $keytool -genkeypair -keystore $ks -alias androiddebugkey -storepass android -keypass android -dname 'CN=JuiceJniTest' -keyalg RSA -keysize 2048 -validity 10000 2>$null | Out-Null
    $keytoolExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($keytoolExit -ne 0 -or -not (Test-Path $ks)) { throw 'keytool 生成调试签名失败' }
}
$signed = Join-Path $OutDir 'juice-nat-test.apk'
Remove-Item -Force $signed -ErrorAction SilentlyContinue
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner 失败' }

Write-Host ("APK: {0}  {1:N0} bytes" -f $signed, (Get-Item $signed).Length) -ForegroundColor Green
