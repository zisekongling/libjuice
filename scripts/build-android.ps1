#Requires -Version 5.1
<#
.SYNOPSIS
    构建 libjuice 的 Android 产物（libjuice.so / libjuice-static.a / libjuice_jni.so）。

.DESCRIPTION
    用 NDK 的 CMake 工具链交叉编译，默认覆盖四个 ABI：
      armeabi-v7a / x86      -> android-19（API 19 起可用）
      arm64-v8a   / x86_64   -> android-21（64 位 Android 的最低版本）
    注意：NDK r27 起最低只支持 API 21，要出 API 19 的产物必须用 NDK r25c 或更早。
    libjuice_jni.so 是 JNI 封装（静态链接 libjuice-static），Java 侧见 java/org/libjuice/。

.PARAMETER Ndk
    NDK 根目录。默认依次查找：环境变量 ANDROID_NDK / ANDROID_NDK_HOME、
    D:\Tools\ndk\android-ndk-r25c、$env:ANDROID_HOME\ndk\25.2.9519653。

.PARAMETER Abis
    要构建的 ABI 列表，逗号分隔。

.PARAMETER Server
    编入内置的 STUN/TURN 服务端代码（默认关闭，客户端用不到）。

.PARAMETER OutDir
    产物输出目录，默认 <仓库根>/dist/android。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
#>
param(
    [string]$Ndk = '',
    [string]$Abis = 'arm64-v8a,armeabi-v7a,x86,x86_64',
    [switch]$Server,
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root 'dist\android' }

# ---- 找 NDK ----
$ndkCandidates = @()
if ($Ndk) { $ndkCandidates += $Ndk }
if ($env:ANDROID_NDK) { $ndkCandidates += $env:ANDROID_NDK }
if ($env:ANDROID_NDK_HOME) { $ndkCandidates += $env:ANDROID_NDK_HOME }
$ndkCandidates += 'D:\Tools\ndk\android-ndk-r25c'
if ($env:ANDROID_HOME) { $ndkCandidates += (Join-Path $env:ANDROID_HOME 'ndk\25.2.9519653') }
$ndkRoot = $ndkCandidates | Where-Object { $_ -and (Test-Path (Join-Path $_ 'build\cmake\android.toolchain.cmake')) } | Select-Object -First 1
if (-not $ndkRoot) {
    throw '找不到可用的 NDK（需要 build\cmake\android.toolchain.cmake）。请用 -Ndk 指定 NDK r25c 或更早版本的根目录。'
}
$toolchain = Join-Path $ndkRoot 'build\cmake\android.toolchain.cmake'

# ---- 找 cmake / ninja（优先用 Android SDK 自带的 3.22.1）----
$sdkCmakeBin = if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'cmake\3.22.1\bin' } else { '' }
$cmake = if ($sdkCmakeBin -and (Test-Path (Join-Path $sdkCmakeBin 'cmake.exe'))) { Join-Path $sdkCmakeBin 'cmake.exe' } else { (Get-Command cmake -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source) }
if (-not $cmake) { throw '找不到 cmake。' }
if ($sdkCmakeBin -and (Test-Path (Join-Path $sdkCmakeBin 'ninja.exe'))) {
    $env:PATH = "$sdkCmakeBin;$env:PATH"
} elseif (-not (Get-Command ninja -ErrorAction SilentlyContinue)) {
    throw '找不到 ninja。'
}

# ---- 读版本号 ----
$version = ((Select-String -Path (Join-Path $root 'CMakeLists.txt') -Pattern 'VERSION\s+([0-9]+\.[0-9]+\.[0-9]+)' | Select-Object -First 1).Matches[0].Groups[1].Value)
if (-not $version) { $version = '0.0.0' }

# 64 位 ABI 的最低 API 就是 21
$abiApi = @{ 'armeabi-v7a' = 19; 'x86' = 19; 'arm64-v8a' = 21; 'x86_64' = 21 }

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$results = @()

foreach ($abi in ($Abis -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })) {
    if (-not $abiApi.ContainsKey($abi)) { throw "不支持的 ABI：$abi" }
    $api = $abiApi[$abi]
    $buildDir = Join-Path $root "build-android\$abi"
    Write-Host "==== $abi (android-$api) ====" -ForegroundColor Cyan

    $argsList = @(
        '-S', $root,
        '-B', $buildDir,
        '-G', 'Ninja',
        "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
        "-DANDROID_ABI=$abi",
        "-DANDROID_PLATFORM=android-$api",
        '-DCMAKE_BUILD_TYPE=Release',
        '-DNO_TESTS=ON',
        '-DBUILD_SHARED_LIBS=ON',
        '-DUSE_NETTLE=OFF',
        '-DJUICE_JNI=ON',
        '-DCMAKE_C_FLAGS=-ffunction-sections -fdata-sections',
        '-DCMAKE_SHARED_LINKER_FLAGS=-Wl,--gc-sections -Wl,--strip-all'
    )
    if (-not $Server) { $argsList += '-DNO_SERVER=ON' }

    & $cmake @argsList
    if ($LASTEXITCODE -ne 0) { throw "cmake 配置失败：$abi" }
    & $cmake --build $buildDir --target juice juice-static juice-jni -- -j 4
    if ($LASTEXITCODE -ne 0) { throw "编译失败：$abi" }

    $soSrc = Get-ChildItem $buildDir -Filter 'libjuice.so*' -File | Where-Object { $_.Name -match '^libjuice\.so(\.[0-9]+)*$' } | Sort-Object Length -Descending | Select-Object -First 1
    $aSrc = Get-ChildItem $buildDir -Filter 'libjuice*.a' -File -ErrorAction SilentlyContinue | Select-Object -First 1
    $jniSrc = Get-ChildItem $buildDir -Filter 'libjuice_jni.so' -File -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $soSrc) { throw "没有找到 $abi 的 libjuice.so" }
    if (-not $jniSrc) { throw "没有找到 $abi 的 libjuice_jni.so" }

    $abiOut = Join-Path $OutDir $abi
    New-Item -ItemType Directory -Force -Path $abiOut | Out-Null
    $soOut = Join-Path $abiOut 'libjuice.so'
    Copy-Item $soSrc.FullName $soOut -Force
    if ($aSrc) { Copy-Item $aSrc.FullName (Join-Path $abiOut $aSrc.Name) -Force }
    $jniOut = Join-Path $abiOut 'libjuice_jni.so'
    Copy-Item $jniSrc.FullName $jniOut -Force

    $sha = (Get-FileHash $soOut -Algorithm SHA256).Hash.ToLower()
    $size = (Get-Item $soOut).Length
    $jniSha = (Get-FileHash $jniOut -Algorithm SHA256).Hash.ToLower()
    $jniSize = (Get-Item $jniOut).Length
    $results += [ordered]@{ abi = $abi; apiLevel = $api; so = "android/$abi/libjuice.so"; soBytes = $size; sha256 = $sha; jniSo = "android/$abi/libjuice_jni.so"; jniBytes = $jniSize; jniSha256 = $jniSha }
    Write-Host ("  -> {0}  {1:N0} bytes  sha256={2}" -f $soOut, $size, $sha) -ForegroundColor Green
    Write-Host ("  -> {0}  {1:N0} bytes  sha256={2}" -f $jniOut, $jniSize, $jniSha) -ForegroundColor Green
}

$headerOut = Join-Path $OutDir 'include\juice'
New-Item -ItemType Directory -Force -Path $headerOut | Out-Null
Copy-Item (Join-Path $root 'include\juice\juice.h') $headerOut -Force

$info = [ordered]@{
    library = 'libjuice'
    version = $version
    jni = $true
    ndk = (Split-Path -Leaf $ndkRoot)
    serverEnabled = [bool]$Server
    builtAt = (Get-Date).ToString('yyyy-MM-ddTHH:mm:ssK')
    artifacts = $results
}
$info | ConvertTo-Json -Depth 4 | Set-Content -Path (Join-Path $OutDir 'build-info.json') -Encoding UTF8
Write-Host "完成：$OutDir" -ForegroundColor Green
