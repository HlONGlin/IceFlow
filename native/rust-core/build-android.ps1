# Build Rust into app/src/dual/jniLibs/<abi>/libiceflow_core.so on Windows.
# Requires: rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
#       cargo install cargo-ndk
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:ANDROID_NDK_HOME) {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $ndk = Get-ChildItem (Join-Path $sdk 'ndk') -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $ndk) { throw 'NDK not found; set ANDROID_NDK_HOME' }
    $env:ANDROID_NDK_HOME = $ndk.FullName
}
Write-Host "Using NDK: $env:ANDROID_NDK_HOME"

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -P 26 build --locked --release --target-dir target/ndk
if ($LASTEXITCODE -ne 0) { throw "cargo ndk failed ($LASTEXITCODE)" }

$targets = [ordered]@{
    'arm64-v8a' = 'aarch64-linux-android'
    'armeabi-v7a' = 'armv7-linux-androideabi'
    'x86_64' = 'x86_64-linux-android'
}
foreach ($abi in $targets.Keys) {
    $destination = Join-Path '../../app/src/dual/jniLibs' $abi
    New-Item -ItemType Directory -Force -Path $destination | Out-Null
    Copy-Item -LiteralPath "target/ndk/$($targets[$abi])/release/libiceflow_core.so" -Destination $destination -Force
}
Write-Host 'Rust core build complete'
