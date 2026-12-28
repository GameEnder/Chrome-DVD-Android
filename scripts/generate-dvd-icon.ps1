Add-Type -AssemblyName System.Drawing

$rendererSource = @"
using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;

public static class DvdIconRenderer
{
    private static Color C(int a, int r, int g, int b)
    {
        return Color.FromArgb(a, r, g, b);
    }

    public static void Render(string output, int pixels)
    {
        const int logical = 512;
        const int supersample = 3;
        using (var high = new Bitmap(logical * supersample, logical * supersample, PixelFormat.Format32bppArgb))
        using (var g = Graphics.FromImage(high))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            g.ScaleTransform(supersample, supersample);

            using (var bg = new LinearGradientBrush(new Rectangle(0, 0, logical, logical), C(255, 9, 16, 24), C(255, 22, 34, 47), 38f))
                g.FillRectangle(bg, 0, 0, logical, logical);

            using (var shadow = new SolidBrush(C(100, 0, 0, 0)))
                g.FillEllipse(shadow, 62, 68, 388, 388);

            using (var discPath = new GraphicsPath())
            {
                discPath.AddEllipse(66, 62, 380, 380);
                using (var disc = new PathGradientBrush(discPath))
                {
                    disc.CenterColor = C(255, 247, 250, 253);
                    disc.SurroundColors = new[] { C(255, 116, 137, 158) };
                    g.FillPath(disc, discPath);
                }
            }

            using (var edge = new Pen(C(240, 235, 242, 249), 3f)) g.DrawEllipse(edge, 68, 64, 376, 376);
            using (var outerGroove = new Pen(C(110, 61, 78, 96), 2f)) g.DrawEllipse(outerGroove, 87, 83, 338, 338);
            using (var outerShine = new Pen(C(120, 255, 255, 255), 2f)) g.DrawArc(outerShine, 87, 83, 338, 338, 195f, 118f);

            using (var broadRing = new Pen(C(125, 235, 244, 250), 2f)) g.DrawEllipse(broadRing, 112, 108, 288, 288);
            using (var innerGroove = new Pen(C(115, 72, 93, 116), 2f)) g.DrawEllipse(innerGroove, 145, 141, 222, 222);
            using (var innerSheen = new Pen(C(145, 255, 255, 255), 2f)) g.DrawArc(innerSheen, 145, 141, 222, 222, 202f, 115f);

            Color[] spectrum = {
                C(175, 92, 151, 220), C(175, 82, 194, 220), C(175, 77, 194, 164), C(175, 142, 195, 112),
                C(175, 224, 188, 105), C(175, 224, 145, 120), C(175, 194, 119, 186), C(175, 132, 123, 205)
            };
            for (int i = 0; i < spectrum.Length; i++)
            {
                using (var pen = new Pen(spectrum[i], 8f))
                {
                    pen.StartCap = LineCap.Round;
                    pen.EndCap = LineCap.Round;
                    g.DrawArc(pen, 146, 142, 220, 220, -86f + i * 45f, 31f);
                }
            }

            using (var fineRing = new Pen(C(145, 100, 119, 139), 2f)) g.DrawEllipse(fineRing, 160, 156, 190, 190);
            using (var hubOuter = new LinearGradientBrush(new Rectangle(194, 190, 124, 124), C(255, 249, 251, 253), C(255, 137, 157, 178), 55f))
                g.FillEllipse(hubOuter, 194, 190, 124, 124);
            using (var hubRim = new Pen(C(210, 245, 249, 252), 3f)) g.DrawEllipse(hubRim, 195, 191, 122, 122);
            using (var hubInner = new LinearGradientBrush(new Rectangle(211, 207, 90, 90), C(255, 216, 228, 238), C(255, 132, 151, 171), 45f))
                g.FillEllipse(hubInner, 211, 207, 90, 90);
            using (var holeRim = new Pen(C(230, 249, 251, 253), 3f)) g.DrawEllipse(holeRim, 238, 234, 36, 36);
            using (var hole = new SolidBrush(C(255, 12, 20, 29))) g.FillEllipse(hole, 242, 238, 28, 28);

            using (var outputBitmap = new Bitmap(pixels, pixels, PixelFormat.Format32bppArgb))
            using (var outGraphics = Graphics.FromImage(outputBitmap))
            {
                outGraphics.SmoothingMode = SmoothingMode.HighQuality;
                outGraphics.InterpolationMode = InterpolationMode.HighQualityBicubic;
                outGraphics.PixelOffsetMode = PixelOffsetMode.HighQuality;
                outGraphics.DrawImage(high, new Rectangle(0, 0, pixels, pixels), new Rectangle(0, 0, high.Width, high.Height), GraphicsUnit.Pixel);
                outputBitmap.Save(output, ImageFormat.Png);
            }
        }
    }
}
"@
Add-Type -TypeDefinition $rendererSource -ReferencedAssemblies System.Drawing

$targets = @(
    @{ Directory = 'mipmap-mdpi'; Size = 48 },
    @{ Directory = 'mipmap-hdpi'; Size = 72 },
    @{ Directory = 'mipmap-xhdpi'; Size = 96 },
    @{ Directory = 'mipmap-xxhdpi'; Size = 144 },
    @{ Directory = 'mipmap-xxxhdpi'; Size = 192 }
)
foreach ($target in $targets) {
    $directory = Join-Path 'app/src/main/res' $target.Directory
    foreach ($name in @('ic_launcher.png', 'ic_launcher_round.png')) {
        [DvdIconRenderer]::Render((Join-Path $directory $name), $target.Size)
    }
}
[DvdIconRenderer]::Render('app/src/main/res/mipmap-nodpi/ic_launcher_store.png', 512)
