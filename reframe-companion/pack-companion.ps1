# Package the minimal NX500 Reframe Companion Pack into a ready-to-unzip SD bundle.
# Usage: .\reframe-companion\pack-companion.ps1 [-Version "1.2.0"]
param(
    [string]$Version = "1.2.0"
)
$ErrorActionPreference = 'Stop'

$RepoRoot  = Split-Path -Parent $PSScriptRoot
$OutDir    = Join-Path $RepoRoot 'dist'
$ZipPath   = Join-Path $OutDir "NX500-Reframe-Companion-v$Version.zip"
$StageDir  = Join-Path $OutDir "_stage_reframe_companion"

# Locate prebuilt ARMv7 binaries
$DaemonBin   = Join-Path $RepoRoot 'NXConnect\app\src\main\assets\nx-remote-controller-daemon-v2'
$HistBin     = Join-Path $RepoRoot '_daemon_dev\nx-hist\nx-hist'
$EshutterBin = Join-Path $RepoRoot '_daemon_dev\nx-eshutter-sound\nx-eshutter-sound'
$DropbearDir = Join-Path $RepoRoot '_daemon_dev\metol-pr\scripts\dropbear'

foreach ($req in @(
    $DaemonBin,
    $HistBin,
    $EshutterBin,
    (Join-Path $DropbearDir 'dropbear'),
    (Join-Path $DropbearDir 'dropbearkey'),
    (Join-Path $DropbearDir 'sftp-server')
)) {
    if (-not (Test-Path $req)) {
        throw "Required ARMv7 binary not found: $req"
    }
}

function Copy-TextLF {
    param([string]$Src, [string]$Dst)
    $text = [System.IO.File]::ReadAllText($Src, [System.Text.UTF8Encoding]::new($false))
    $text = $text.Replace("`r`n", "`n").Replace("`r", "`n")
    $parent = Split-Path -Parent $Dst
    if (-not (Test-Path $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
    [System.IO.File]::WriteAllText($Dst, $text, [System.Text.UTF8Encoding]::new($false))
}

Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $StageDir
New-Item -ItemType Directory -Force -Path `
    $OutDir, `
    (Join-Path $StageDir 'reframe-companion\nx-rc'), `
    (Join-Path $StageDir 'reframe-companion\dropbear'), `
    (Join-Path $StageDir 'uninstall') | Out-Null

# 1. SD root auto-install triggers
Copy-TextLF (Join-Path $PSScriptRoot 'sd\info.tg')              (Join-Path $StageDir 'info.tg')
Copy-TextLF (Join-Path $PSScriptRoot 'sd\nx_cs.adj')            (Join-Path $StageDir 'nx_cs.adj')
Copy-TextLF (Join-Path $PSScriptRoot 'sd\install-companion.sh') (Join-Path $StageDir 'install-companion.sh')
Copy-TextLF (Join-Path $PSScriptRoot 'README.md')               (Join-Path $StageDir 'README.md')

# 2. Companion scripts payload
$PayloadDir = Join-Path $StageDir 'reframe-companion'
foreach ($s in @('companion-init.sh', 'nx-rc.sh', 'eshutter_sound.sh', 'off_eshutter_sound.sh', 'hist.sh', 'off_hist.sh')) {
    Copy-TextLF (Join-Path $PSScriptRoot "scripts\$s") (Join-Path $PayloadDir $s)
}
Copy-TextLF (Join-Path $PSScriptRoot 'sd\uninstall\uninstall-companion.sh') (Join-Path $PayloadDir 'uninstall-companion.sh')

# 3. ARMv7 binaries
Copy-Item -Force $DaemonBin   (Join-Path $PayloadDir 'nx-rc\nx-remote-controller-daemon')
Copy-Item -Force $HistBin     (Join-Path $PayloadDir 'nx-hist')
Copy-Item -Force $EshutterBin (Join-Path $PayloadDir 'nx-eshutter-sound')
foreach ($b in @('dropbear', 'dropbearkey', 'sftp-server')) {
    Copy-Item -Force (Join-Path $DropbearDir $b) (Join-Path $PayloadDir "dropbear\$b")
}

# 4. Standalone SD uninstaller folder
Copy-TextLF (Join-Path $PSScriptRoot 'sd\uninstall\info.tg')              (Join-Path $StageDir 'uninstall\info.tg')
Copy-TextLF (Join-Path $PSScriptRoot 'sd\uninstall\nx_cs.adj')            (Join-Path $StageDir 'uninstall\nx_cs.adj')
Copy-TextLF (Join-Path $PSScriptRoot 'sd\uninstall\uninstall-companion.sh') (Join-Path $StageDir 'uninstall\uninstall-companion.sh')

# 5. Build zip with POSIX '/' entry separators (PowerShell 5.1 Compress-Archive writes '\')
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
Remove-Item -Force -ErrorAction SilentlyContinue $ZipPath
$zipStream = [System.IO.File]::Open($ZipPath, [System.IO.FileMode]::CreateNew)
try {
    $zip = New-Object System.IO.Compression.ZipArchive($zipStream, [System.IO.Compression.ZipArchiveMode]::Create, $false)
    try {
        $stagePrefixLen = (Resolve-Path $StageDir).Path.TrimEnd('\', '/').Length + 1
        foreach ($file in (Get-ChildItem -Path $StageDir -Recurse -File | Sort-Object FullName)) {
            $entryName = $file.FullName.Substring($stagePrefixLen).Replace('\', '/')
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $zip,
                $file.FullName,
                $entryName,
                [System.IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
        }
    } finally {
        $zip.Dispose()
    }
} finally {
    $zipStream.Dispose()
}
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $StageDir

$item = Get-Item $ZipPath
$sha  = (Get-FileHash -Algorithm SHA256 $ZipPath).Hash.ToLower()
Write-Host "PACKED: $ZipPath ($($item.Length) bytes, SHA256=$sha)" -ForegroundColor Green
