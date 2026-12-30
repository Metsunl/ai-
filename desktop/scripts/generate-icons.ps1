# Generates the AI Briefing desktop icons (real PNG files with transparent background).
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File scripts/generate-icons.ps1
# ASCII-only on purpose: Windows PowerShell 5.1 reads BOM-less scripts as ANSI.
param(
  [string]$OutDir = (Join-Path (Split-Path -Parent $PSScriptRoot) 'assets')
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

function New-RoundedRectPath {
  param([float]$X, [float]$Y, [float]$W, [float]$H, [float]$R)
  $path = New-Object System.Drawing.Drawing2D.GraphicsPath
  $d = [float]($R * 2)
  $path.AddArc($X, $Y, $d, $d, 180, 90)
  $path.AddArc(($X + $W - $d), $Y, $d, $d, 270, 90)
  $path.AddArc(($X + $W - $d), ($Y + $H - $d), $d, $d, 0, 90)
  $path.AddArc($X, ($Y + $H - $d), $d, $d, 90, 90)
  $path.CloseFigure()
  return $path
}

function New-SparkPoints {
  param([float]$Cx, [float]$Cy, [float]$Outer, [float]$Inner)
  $d = $Inner * 0.7071
  return [System.Drawing.PointF[]]@(
    [System.Drawing.PointF]::new($Cx, ($Cy - $Outer)),
    [System.Drawing.PointF]::new(($Cx + $d), ($Cy - $d)),
    [System.Drawing.PointF]::new(($Cx + $Outer), $Cy),
    [System.Drawing.PointF]::new(($Cx + $d), ($Cy + $d)),
    [System.Drawing.PointF]::new($Cx, ($Cy + $Outer)),
    [System.Drawing.PointF]::new(($Cx - $d), ($Cy + $d)),
    [System.Drawing.PointF]::new(($Cx - $Outer), $Cy),
    [System.Drawing.PointF]::new(($Cx - $d), ($Cy - $d))
  )
}

function New-BrandPng {
  param([int]$Size, [string]$FileName, [bool]$WithSmallSparkle = $false)

  $bmp = New-Object System.Drawing.Bitmap($Size, $Size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
  $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
  $g.Clear([System.Drawing.Color]::Transparent)

  # Designed on a 32-unit grid and scaled so 16/32/256 share the same silhouette.
  $s = [float]($Size / 32.0)
  $pad = 0.5 * $s
  $w = $Size - 2 * $pad
  $rect = New-Object System.Drawing.RectangleF($pad, $pad, $w, $w)
  $tile = New-RoundedRectPath ($rect.X) ($rect.Y) ($rect.Width) ($rect.Height) ([float](7.6 * $s))
  $gradient = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    $rect,
    [System.Drawing.Color]::FromArgb(255, 61, 146, 230),
    [System.Drawing.Color]::FromArgb(255, 11, 82, 138),
    [single]55
  )
  $g.FillPath($gradient, $tile)

  # Soft highlight along the top edge.
  $glossRect = New-Object System.Drawing.RectangleF($pad, $pad, $w, ($w * 0.52))
  $glossPath = New-RoundedRectPath ($glossRect.X) ($glossRect.Y) ($glossRect.Width) ($glossRect.Height) ([float](7.0 * $s))
  $gloss = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    $glossRect,
    [System.Drawing.Color]::FromArgb(46, 255, 255, 255),
    [System.Drawing.Color]::FromArgb(0, 255, 255, 255),
    [single]90
  )
  $g.FillPath($gloss, $glossPath)

  # Main sparkle.
  $mainOuter = if ($WithSmallSparkle) { 9.1 * $s } else { 9.6 * $s }
  $mainInner = if ($WithSmallSparkle) { 2.9 * $s } else { 3.15 * $s }
  $mainCx = 15.6 * $s
  $mainCy = 16.4 * $s
  $white = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 255, 255, 255))
  $mainPts = New-SparkPoints -Cx $mainCx -Cy $mainCy -Outer $mainOuter -Inner $mainInner
  $g.FillPolygon($white, $mainPts)

  if ($WithSmallSparkle) {
    $smallBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(235, 255, 255, 255))
    $smallPts = New-SparkPoints -Cx (25.1 * $s) -Cy (7.6 * $s) -Outer (2.7 * $s) -Inner (0.9 * $s)
    $g.FillPolygon($smallBrush, $smallPts)
    $smallBrush.Dispose()
  }

  $outPath = Join-Path $OutDir $FileName
  $bmp.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)

  $white.Dispose()
  $gloss.Dispose()
  $glossPath.Dispose()
  $gradient.Dispose()
  $tile.Dispose()
  $g.Dispose()
  $bmp.Dispose()
  Write-Host "generated $outPath ($Size x $Size)"
}

New-BrandPng -Size 16 -FileName 'tray.png'
New-BrandPng -Size 32 -FileName 'tray@2x.png'
New-BrandPng -Size 256 -FileName 'icon.png' -WithSmallSparkle $true
