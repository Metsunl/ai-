# Generates assets/icon.ico (multi-size Windows icon) from assets/icon.png.
# Sizes 16..128 are 32-bit BMP entries; 256x256 is stored as a PNG entry (Vista+ ICO format).
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File scripts/generate-ico.ps1
# ASCII-only on purpose: Windows PowerShell 5.1 reads BOM-less scripts as ANSI.
param(
  [string]$SourcePng = '',
  [string]$OutputIco = ''
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$desktopDir = Split-Path -Parent $PSScriptRoot
if (-not $SourcePng) { $SourcePng = Join-Path $desktopDir 'assets\icon.png' }
if (-not $OutputIco) { $OutputIco = Join-Path $desktopDir 'assets\icon.ico' }
if (-not (Test-Path $SourcePng)) { throw "Source PNG not found: $SourcePng" }

$source = New-Object System.Drawing.Bitmap($SourcePng)

function New-ResizedBitmap {
  param([System.Drawing.Bitmap]$Source, [int]$Size)
  $bmp = New-Object System.Drawing.Bitmap($Size, $Size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
  $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
  $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
  $g.Clear([System.Drawing.Color]::Transparent)
  $g.DrawImage($Source, 0, 0, $Size, $Size)
  $g.Dispose()
  return $bmp
}

function Get-DibBytes {
  param([System.Drawing.Bitmap]$Bmp)
  $w = $Bmp.Width
  $h = $Bmp.Height
  $xorSize = $w * $h * 4
  $maskStride = [int]([math]::Floor(($w + 31) / 32) * 4)
  $maskSize = $maskStride * $h
  $ms = New-Object System.IO.MemoryStream
  $bw = New-Object System.IO.BinaryWriter($ms)
  $bw.Write([uint32]40)                 # biSize
  $bw.Write([int32]$w)                  # biWidth
  $bw.Write([int32]($h * 2))            # biHeight (XOR + AND masks)
  $bw.Write([uint16]1)                  # biPlanes
  $bw.Write([uint16]32)                 # biBitCount
  $bw.Write([uint32]0)                  # biCompression = BI_RGB
  $bw.Write([uint32]($xorSize + $maskSize)) # biSizeImage
  $bw.Write([int32]0)                   # biXPelsPerMeter
  $bw.Write([int32]0)                   # biYPelsPerMeter
  $bw.Write([uint32]0)                  # biClrUsed
  $bw.Write([uint32]0)                  # biClrImportant

  # XOR bitmap: bottom-up BGRA
  for ($y = $h - 1; $y -ge 0; $y--) {
    for ($x = 0; $x -lt $w; $x++) {
      $c = $Bmp.GetPixel($x, $y)
      $bw.Write([byte]$c.B)
      $bw.Write([byte]$c.G)
      $bw.Write([byte]$c.R)
      $bw.Write([byte]$c.A)
    }
  }

  # AND mask: bottom-up, 1 = transparent (for legacy renderers without alpha support)
  for ($y = $h - 1; $y -ge 0; $y--) {
    $row = New-Object 'byte[]' $maskStride
    for ($x = 0; $x -lt $w; $x++) {
      $c = $Bmp.GetPixel($x, $y)
      if ($c.A -lt 128) {
        $idx = [int][math]::Floor($x / 8)
        $row[$idx] = [byte]($row[$idx] -bor (1 -shl (7 - ($x % 8))))
      }
    }
    $bw.Write($row)
  }
  $bw.Flush()
  $bytes = $ms.ToArray()
  $bw.Dispose()
  $ms.Dispose()
  return $bytes
}

function Get-PngBytes {
  param([System.Drawing.Bitmap]$Bmp)
  $ms = New-Object System.IO.MemoryStream
  $Bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
  $bytes = $ms.ToArray()
  $ms.Dispose()
  return $bytes
}

$sizes = @(16, 24, 32, 48, 64, 128, 256)
$images = @()
foreach ($size in $sizes) {
  $bmp = New-ResizedBitmap -Source $source -Size $size
  try {
    if ($size -ge 256) {
      $data = Get-PngBytes -Bmp $bmp
    } else {
      $data = Get-DibBytes -Bmp $bmp
    }
    $images += @{ Size = $size; Data = [byte[]]$data }
  } finally {
    $bmp.Dispose()
  }
}
$source.Dispose()

$outDir = Split-Path -Parent $OutputIco
if ($outDir -and -not (Test-Path $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }

$ms = New-Object System.IO.MemoryStream
$bw = New-Object System.IO.BinaryWriter($ms)
$bw.Write([uint16]0)                 # reserved
$bw.Write([uint16]1)                 # type = icon
$bw.Write([uint16]$images.Count)
$offset = 6 + (16 * $images.Count)
foreach ($img in $images) {
  $dim = if ($img.Size -ge 256) { 0 } else { $img.Size }
  $bw.Write([byte]$dim)              # width
  $bw.Write([byte]$dim)              # height
  $bw.Write([byte]0)                 # color count
  $bw.Write([byte]0)                 # reserved
  $bw.Write([uint16]1)               # planes
  $bw.Write([uint16]32)              # bit count
  $bw.Write([uint32]$img.Data.Length)
  $bw.Write([uint32]$offset)
  $offset += $img.Data.Length
}
foreach ($img in $images) {
  $bw.Write([byte[]]$img.Data)
}
$bw.Flush()
[System.IO.File]::WriteAllBytes($OutputIco, $ms.ToArray())
$bw.Dispose()
$ms.Dispose()

# Validate that .NET can load the ICO and report size
$icon = New-Object System.Drawing.Icon($OutputIco)
$loadedSize = "$($icon.Width)x$($icon.Height)"
$icon.Dispose()
$fileSize = (Get-Item $OutputIco).Length
Write-Host "Generated $OutputIco ($fileSize bytes; default $loadedSize; sizes: $($sizes -join ', '))"
