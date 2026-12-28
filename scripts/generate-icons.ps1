$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$storeDir = Join-Path $root 'store-assets'
$sourcePath = Join-Path $root 'app\src\main\res\mipmap-nodpi\ic_launcher_store.png'
if (-not (Test-Path -LiteralPath $sourcePath)) {
    throw "Current app icon was not found: $sourcePath"
}
New-Item -ItemType Directory -Force $storeDir | Out-Null
$source = [System.Drawing.Bitmap]::FromFile($sourcePath)

function Save-IconSize([int]$size, [string]$path) {
    $bitmap = [System.Drawing.Bitmap]::new(
        $size,
        $size,
        [System.Drawing.Imaging.PixelFormat]::Format32bppArgb
    )
    $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
    try {
        $graphics.CompositingMode = [System.Drawing.Drawing2D.CompositingMode]::SourceCopy
        $graphics.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
        $graphics.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
        $graphics.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
        $graphics.Clear([System.Drawing.Color]::Transparent)
        $graphics.DrawImage($source, 0, 0, $size, $size)
        $bitmap.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    }
    finally {
        $graphics.Dispose()
        $bitmap.Dispose()
    }
}

try {
    Save-IconSize 512 (Join-Path $storeDir 'icon-512.png')
    Save-IconSize 512 (Join-Path $storeDir 'icon-512-playstore.png')

    $densities = @(
        @{ Name = 'mipmap-mdpi'; Size = 48 },
        @{ Name = 'mipmap-hdpi'; Size = 72 },
        @{ Name = 'mipmap-xhdpi'; Size = 96 },
        @{ Name = 'mipmap-xxhdpi'; Size = 144 },
        @{ Name = 'mipmap-xxxhdpi'; Size = 192 }
    )
    foreach ($density in $densities) {
        $directory = Join-Path $root "app\src\main\res\$($density.Name)"
        New-Item -ItemType Directory -Force $directory | Out-Null
        Save-IconSize $density.Size (Join-Path $directory 'ic_launcher.png')
        Save-IconSize $density.Size (Join-Path $directory 'ic_launcher_round.png')
    }
}
finally {
    $source.Dispose()
}
