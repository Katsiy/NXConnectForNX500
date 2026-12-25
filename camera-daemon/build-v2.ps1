# Cross-compile nx-remote-controller-daemon v2 (ARMv7, glibc 2.13) using local Zig
# and sync the compiled binary into NXConnect Android assets.
$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot
$ZigExe   = Join-Path $RepoRoot '_host\zig\zig.exe'
$ModDir   = Join-Path $RepoRoot '_daemon_dev\nx-remote-controller-mod'
$SrcDir   = Join-Path $ModDir 'nx-remote-controller-daemon'
$OutBin   = Join-Path $SrcDir 'nx-remote-controller-daemon-v2'
$AssetBin = Join-Path $RepoRoot 'NXConnect\app\src\main\assets\nx-remote-controller-daemon-v2'

if (-not (Test-Path $ZigExe)) { throw "Zig not found at $ZigExe" }
if (-not (Test-Path $SrcDir)) { throw "nx-remote-controller-mod source dir not found at $SrcDir" }

# Sync our v2 sources into the build tree
Copy-Item -Force (Join-Path $PSScriptRoot 'src\nx_*.c') $SrcDir
Copy-Item -Force (Join-Path $PSScriptRoot 'src\nx_*.h') $SrcDir

# Refresh patch from git diff (UTF-8 without BOM, pure LF; avoid PS5.1 '>' UTF-16LE redirect)
$PatchPath = Join-Path $PSScriptRoot 'nx-remote-controller-mod-v2.patch'
$diffBytes = cmd.exe /c ('git -C "{0}" diff' -f $ModDir)
if ($LASTEXITCODE -ne 0) { throw "git diff failed with exit code $LASTEXITCODE" }
[System.IO.File]::WriteAllText($PatchPath, (($diffBytes -join "`n") + "`n"), [System.Text.UTF8Encoding]::new($false))

Push-Location $SrcDir
try {
    $TmpBin = "$OutBin.tmp"
    Remove-Item -Force -ErrorAction SilentlyContinue $TmpBin
    & $ZigExe cc `
        -target arm-linux-gnueabi.2.13 -mcpu=generic+v7a -marm -O2 -fno-lto -fPIC `
        '-Wl,-z,nocopyreloc' -s -Wall `
        -DNX_ZIG_GLIBC213_COMPAT `
        -I../externals/mongoose `
        -DMG_DISABLE_HTTP_DIGEST_AUTH -DMG_DISABLE_MQTT -DMG_DISABLE_MD5 -DMG_DISABLE_JSON_RPC -DMG_DISABLE_SOCKETPAIR `
        -o $TmpBin `
        api_server.c command.c input.c lcd.c led.c liveview.c main.c ../externals/mongoose/mongoose.c `
        network.c nx_model.c osd.c shutter.c status.c util.c gallery.c `
        nx_mjpeg.c nx_fs.c nx_ext.c nx_events.c -lpthread -ldl
    if ($LASTEXITCODE -ne 0) { throw "zig cc failed with exit code $LASTEXITCODE" }
    Move-Item -Force $TmpBin $OutBin
} finally {
    Pop-Location
}

$item  = Get-Item $OutBin
$md5   = (Get-FileHash -Algorithm MD5 $OutBin).Hash.ToLower()
$bytes = [System.IO.File]::ReadAllBytes($OutBin)
$isElf = ($bytes[0] -eq 0x7F -and $bytes[1] -eq 0x45 -and $bytes[2] -eq 0x4C -and $bytes[3] -eq 0x46)
if (-not $isElf) { throw "Output is not a valid ELF binary!" }

Copy-Item -Force $OutBin $AssetBin
Write-Host "OK: $($item.Length) bytes, MD5=$md5 -> $AssetBin" -ForegroundColor Green
