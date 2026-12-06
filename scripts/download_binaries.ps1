#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Downloads FFmpeg and N_m3u8DL-RE native binaries for the VideoDownloader Android app.
.DESCRIPTION
    Places the binaries in app/src/main/jniLibs/arm64-v8a/ with the naming convention
    required by Android's APK installer (lib*.so) so they get extracted with exec permissions.
#>

param(
    [string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = 'Stop'

$JniLibsDir = Join-Path $ProjectRoot "app\src\main\jniLibs\arm64-v8a"
if (-not (Test-Path $JniLibsDir)) {
    New-Item -ItemType Directory -Path $JniLibsDir -Force | Out-Null
    Write-Host "Created jniLibs directory: $JniLibsDir"
}

$TempDir = Join-Path $env:TEMP "vidgrab_binaries"
if (-not (Test-Path $TempDir)) {
    New-Item -ItemType Directory -Path $TempDir -Force | Out-Null
}

$AssetsDir = Join-Path $ProjectRoot "app\src\main\assets"
$EnginesJsonPath = Join-Path $AssetsDir "engines.json"
$nm3u8Version = "v0.6.0-beta"

# --- N_m3u8DL-RE ---
$N3u8Target = Join-Path $JniLibsDir "libnm3u8dlre.so"
if (Test-Path $N3u8Target) {
    Write-Host "[SKIP] N_m3u8DL-RE already exists at $N3u8Target"
} else {
    Write-Host "[DOWNLOAD] Fetching N_m3u8DL-RE latest release info from GitHub..."
    
    $headers = @{ 'User-Agent' = 'VideoDownloader-Build-Script/1.0' }
    try {
        $releaseInfo = Invoke-RestMethod -Uri "https://api.github.com/repos/nilaoda/N_m3u8DL-RE/releases/latest" -Headers $headers
        $asset = $releaseInfo.assets | Where-Object { $_.name -like "*bionic-arm64*" } | Select-Object -First 1
        
        if (-not $asset) {
            Write-Warning "Could not find bionic-arm64 asset in latest release. Checking recent releases..."
            $releaseInfo = Invoke-RestMethod -Uri "https://api.github.com/repos/nilaoda/N_m3u8DL-RE/releases" -Headers $headers
            foreach ($release in $releaseInfo) {
                $asset = $release.assets | Where-Object { $_.name -like "*bionic-arm64*" } | Select-Object -First 1
                if ($asset) {
                    $releaseInfo = $release
                    break
                }
            }
        }
        if ($releaseInfo.tag_name) {
            $nm3u8Version = $releaseInfo.tag_name
        }
        
        if ($asset) {
            $downloadUrl = $asset.browser_download_url
            $tarFile = Join-Path $TempDir $asset.name
            Write-Host "  Downloading from: $downloadUrl"
            Invoke-WebRequest -Uri $downloadUrl -OutFile $tarFile -Headers $headers
            
            # Extract the tar.gz
            $extractDir = Join-Path $TempDir "n3u8_extract"
            if (Test-Path $extractDir) { Remove-Item -Recurse -Force $extractDir }
            New-Item -ItemType Directory -Path $extractDir -Force | Out-Null
            
            tar -xzf $tarFile -C $extractDir 2>$null
            
            # Find the N_m3u8DL-RE binary
            $binary = Get-ChildItem -Path $extractDir -Recurse -File | Where-Object { $_.Name -like "N_m3u8DL-RE*" -and $_.Name -notlike "*.md" } | Select-Object -First 1
            if ($binary) {
                Copy-Item -Path $binary.FullName -Destination $N3u8Target -Force
                Write-Host "[OK] N_m3u8DL-RE installed to $N3u8Target"
            } else {
                Write-Warning "[FAIL] Could not find N_m3u8DL-RE binary in extracted archive"
                Write-Host "  Contents of extract dir:"
                Get-ChildItem -Path $extractDir -Recurse | ForEach-Object { Write-Host "    $($_.FullName)" }
            }
        } else {
            Write-Warning "[FAIL] No android-bionic-arm64 asset found in any release"
        }
    } catch {
        Write-Warning "[FAIL] Failed to download N_m3u8DL-RE: $_"
        Write-Host "  You can manually download from: https://github.com/nilaoda/N_m3u8DL-RE/releases"
        Write-Host "  Extract the android-bionic-arm64 binary and place it at: $N3u8Target"
    }
}

# --- FFmpeg ---
$FfmpegTarget = Join-Path $JniLibsDir "libffmpeg.so"
if (Test-Path $FfmpegTarget) {
    Write-Host "[SKIP] FFmpeg already exists at $FfmpegTarget"
} else {
    Write-Host "[DOWNLOAD] Fetching FFmpeg 9.0 for Android arm64..."
    
    # hzw1199/Android-FFmpeg-Prebuilt stores binaries directly in the repo tree (not releases).
    # The standalone ffmpeg executable is at ffmpeg-9.0/bin/ffmpeg (~15MB, arm64-v8a, 16KB page aligned).
    $downloadUrl = "https://raw.githubusercontent.com/hzw1199/Android-FFmpeg-Prebuilt/main/ffmpeg-9.0/bin/ffmpeg"
    
    try {
        Write-Host "  Downloading from: $downloadUrl"
        Invoke-WebRequest -Uri $downloadUrl -OutFile $FfmpegTarget -Headers @{ 'User-Agent' = 'VideoDownloader-Build-Script/1.0' }
        Write-Host "[OK] FFmpeg installed to $FfmpegTarget"
    } catch {
        Write-Warning "[FAIL] Failed to download FFmpeg: $_"
        Write-Host "  You can manually download from: https://github.com/hzw1199/Android-FFmpeg-Prebuilt/tree/main/ffmpeg-9.0/bin"
        Write-Host "  Place the 'ffmpeg' binary at: $FfmpegTarget"
    }
}

Write-Host ""
Write-Host "=== Binary Status ==="
if (Test-Path $N3u8Target) {
    $size = (Get-Item $N3u8Target).Length
    Write-Host "  N_m3u8DL-RE: OK ($([math]::Round($size/1MB, 1)) MB)"
} else {
    Write-Host "  N_m3u8DL-RE: MISSING"
}
if (Test-Path $FfmpegTarget) {
    $size = (Get-Item $FfmpegTarget).Length
    Write-Host "  FFmpeg:      OK ($([math]::Round($size/1MB, 1)) MB)"
} else {
    Write-Host "  FFmpeg:      MISSING"
}
Write-Host ""
if (-not (Test-Path $AssetsDir)) {
    New-Item -ItemType Directory -Path $AssetsDir -Force | Out-Null
}
$enginesObj = @{
    newpipe = "v0.27.0"
    nm3u8dlre = $nm3u8Version
    ffmpeg = "9.0"
    ytdlp_library = "0.18.1"
}
$enginesObj | ConvertTo-Json | Set-Content -Path $EnginesJsonPath -Encoding UTF8
Write-Host "Wrote bundled versions to $EnginesJsonPath"

# Cleanup temp dir
if (Test-Path $TempDir) {
    Remove-Item -Recurse -Force $TempDir -ErrorAction SilentlyContinue
}
