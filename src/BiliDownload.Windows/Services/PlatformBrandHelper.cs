using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;
using Windows.UI;

namespace BiliDownload_Windows.Services;

public static class PlatformBrandHelper
{
    public readonly record struct BadgeVisual(
        Brush Background,
        Brush Foreground,
        Brush BorderBrush,
        Thickness BorderThickness);

    private static Color Argb(byte a, byte r, byte g, byte b) => Color.FromArgb(a, r, g, b);

    public static bool IsDarkTheme()
    {
        if (App.Main?.Content is FrameworkElement fe)
            return fe.ActualTheme == ElementTheme.Dark;
        return Application.Current.RequestedTheme == ApplicationTheme.Dark;
    }

    public static BadgeVisual ResolveBadge(string? label, bool? isDarkOverride = null)
    {
        var dark = isDarkOverride ?? IsDarkTheme();
        var key = (label ?? "").Trim().ToLowerInvariant();
        var transparent = new SolidColorBrush(Color.FromArgb(0, 0, 0, 0));

        if (key.StartsWith("bilibili", StringComparison.Ordinal) || key.Contains("b 站") || key.Contains("b站"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xFB, 0x72, 0x99)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x85, 0xA8) : Argb(0xFF, 0xC7, 0x38, 0x66)),
                transparent,
                new Thickness(0));
        }

        if (key.StartsWith("yt music", StringComparison.Ordinal) || key.Contains("youtube music") || key == "yt音乐")
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0xE1, 0x1D, 0x48)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFB, 0x71, 0x85) : Argb(0xFF, 0xBE, 0x12, 0x3C)),
                transparent,
                new Thickness(0));
        }

        if (key.StartsWith("youtube", StringComparison.Ordinal) || key == "yt")
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x33 : 0x1F), 0xFF, 0x00, 0x00)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x5C, 0x5C) : Argb(0xFF, 0xCC, 0x00, 0x00)),
                transparent,
                new Thickness(0));
        }

        if (key == "x" || key.StartsWith("x（", StringComparison.Ordinal) || key.StartsWith("x(", StringComparison.Ordinal) || key.Contains("twitter"))
        {
            return new(
                new SolidColorBrush(dark ? Argb(0xFF, 0x0C, 0x0C, 0x0E) : Argb(0xFF, 0x18, 0x18, 0x1B)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xF4, 0xF4, 0xF5) : Argb(0xFF, 0xFF, 0xFF, 0xFF)),
                dark ? new SolidColorBrush(Argb(0x42, 0xFF, 0xFF, 0xFF)) : transparent,
                dark ? new Thickness(1) : new Thickness(0));
        }

        if (key.Contains("网易云") || key.Contains("netease"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x1F), 0xE6, 0x00, 0x26)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x52, 0x63) : Argb(0xFF, 0xC2, 0x0C, 0x0C)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("soundcloud") || key == "sc")
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xFF, 0x55, 0x00)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x7A, 0x33) : Argb(0xFF, 0xD4, 0x45, 0x00)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("抖音") || key.Contains("douyin"))
        {
            var grad = new LinearGradientBrush
            {
                StartPoint = new Point(0, 0.5),
                EndPoint = new Point(1, 0.5),
            };
            grad.GradientStops.Add(new GradientStop { Offset = 0.0, Color = Argb(0xFF, 0x25, 0xF4, 0xEE) });
            grad.GradientStops.Add(new GradientStop { Offset = 1.0, Color = Argb(0xFF, 0xFE, 0x2C, 0x55) });
            return new(
                new SolidColorBrush(dark ? Argb(0xFF, 0x12, 0x13, 0x1C) : Argb(0xFF, 0x16, 0x18, 0x23)),
                new SolidColorBrush(Argb(0xFF, 0xFF, 0xFF, 0xFF)),
                grad,
                new Thickness(1.25));
        }

        if (key.Contains("小红书") || key.Contains("xiaohongshu"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0xFF, 0x24, 0x42)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x5C, 0x72) : Argb(0xFF, 0xD9, 0x1B, 0x36)),
                transparent,
                new Thickness(0));
        }

        return new(
            new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xD6, 0x40, 0x9F)),
            new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x8D, 0xCC) : Argb(0xFF, 0xC2, 0x29, 0x8A)),
            transparent,
            new Thickness(0));
    }

    public static Brush ResolveStage1BaseBrush(string? accentKey, bool? isDarkOverride = null)
    {
        var dark = isDarkOverride ?? IsDarkTheme();
        var palette = ThemeAccentHelper.Resolve(accentKey);
        var c = dark ? palette.Dark.Step9 : palette.Light.Step9;
        return new SolidColorBrush(Argb((byte)(dark ? 0x66 : 0x58), c.R, c.G, c.B));
    }

    public static Brush ResolveStage1ActiveBrush(string? accentKey, bool? isDarkOverride = null)
    {
        var dark = isDarkOverride ?? IsDarkTheme();
        var palette = ThemeAccentHelper.Resolve(accentKey);
        var c = dark ? palette.Dark.Step9 : palette.Light.Step9;
        return new SolidColorBrush(c);
    }

    public static Brush ResolveStage2OverlayBrush(string? accentKey, bool? isDarkOverride = null)
    {
        var dark = isDarkOverride ?? IsDarkTheme();
        var resolved = ThemeAccentHelper.Resolve(accentKey);
        var key = resolved.Key;
        (Color start, Color end) pair;
        if (ThemeAccentHelper.ParseCustomRgb(key) is { } customRgb)
        {
            ThemeAccentHelper.RgbToHsl(customRgb, out var h, out _, out _);
            var h2 = (h + 140.0) % 360.0;
            pair = (ThemeAccentHelper.HslToColor(h2, 0.85, dark ? 0.58 : 0.50),
                ThemeAccentHelper.HslToColor((h2 + 16.0) % 360.0, 0.90, dark ? 0.68 : 0.60));
        }
        else
        {
            pair = key switch
            {
                "Blue" => dark
                    ? (Argb(0xFF, 0x10, 0xB9, 0x81), Argb(0xFF, 0x34, 0xD3, 0x99))
                    : (Argb(0xFF, 0x10, 0xB9, 0x81), Argb(0xFF, 0x34, 0xD3, 0x99)),
                "Jade" => dark
                    ? (Argb(0xFF, 0xF5, 0x9E, 0x0B), Argb(0xFF, 0xFB, 0xBF, 0x24))
                    : (Argb(0xFF, 0xE5, 0x9A, 0x24), Argb(0xFF, 0xFB, 0xBF, 0x24)),
                "Amber" => dark
                    ? (Argb(0xFF, 0x00, 0x90, 0xFF), Argb(0xFF, 0x60, 0xB8, 0xFF))
                    : (Argb(0xFF, 0x00, 0x90, 0xFF), Argb(0xFF, 0x4D, 0xA6, 0xFF)),
                // Pink (default): Warm Amber Gold overlay
                _ => dark
                    ? (Argb(0xFF, 0xF5, 0x9E, 0x0B), Argb(0xFF, 0xFF, 0xC6, 0x6D))
                    : (Argb(0xFF, 0xF5, 0x9E, 0x0B), Argb(0xFF, 0xFB, 0xBF, 0x24)),
            };
        }
        var (start, end) = pair;
        var grad = new LinearGradientBrush
        {
            StartPoint = new Point(0, 0.5),
            EndPoint = new Point(1, 0.5),
        };
        grad.GradientStops.Add(new GradientStop { Offset = 0.0, Color = start });
        grad.GradientStops.Add(new GradientStop { Offset = 1.0, Color = end });
        return grad;
    }
}
