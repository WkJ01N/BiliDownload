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
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xFF, 0x7A, 0x00)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0xA0, 0x40) : Argb(0xFF, 0xC2, 0x59, 0x00)),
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

        if (key.Contains("tiktok"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x34 : 0x22), 0x00, 0xBF, 0xA5)),
                new SolidColorBrush(dark ? Argb(0xFF, 0x5C, 0xF6, 0xF0) : Argb(0xFF, 0x00, 0x7A, 0x70)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("小红书") || key.Contains("xiaohongshu"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0xFF, 0x24, 0x42)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x5C, 0x72) : Argb(0xFF, 0xD9, 0x1B, 0x36)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("instagram"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0xD6, 0x29, 0x76)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xF4, 0x72, 0xB6) : Argb(0xFF, 0xB8, 0x1D, 0x64)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("pixiv"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0x00, 0x96, 0xFA)),
                new SolidColorBrush(dark ? Argb(0xFF, 0x47, 0xB5, 0xFF) : Argb(0xFF, 0x00, 0x6E, 0xC7)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("twitch"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0x91, 0x46, 0xFF)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xB7, 0x8B, 0xFA) : Argb(0xFF, 0x6E, 0x28, 0xD9)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("niconico"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x34 : 0x22), 0x71, 0x71, 0x7A)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xE4, 0xE4, 0xE7) : Argb(0xFF, 0x27, 0x27, 0x2A)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("reddit"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0xFF, 0x45, 0x00)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x78, 0x49) : Argb(0xFF, 0xCC, 0x37, 0x00)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("vimeo"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0x1A, 0xB7, 0xEA)),
                new SolidColorBrush(dark ? Argb(0xFF, 0x54, 0xD1, 0xF7) : Argb(0xFF, 0x02, 0x7C, 0xA5)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("facebook"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0x18, 0x77, 0xF2)),
                new SolidColorBrush(dark ? Argb(0xFF, 0x60, 0xA5, 0xFA) : Argb(0xFF, 0x12, 0x5B, 0xC4)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("bandcamp"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x22), 0x1D, 0xA0, 0xC3)),
                new SolidColorBrush(dark ? Argb(0xFF, 0x4C, 0xC3, 0xE0) : Argb(0xFF, 0x0F, 0x72, 0x8C)),
                transparent,
                new Thickness(0));
        }

        if (key.Contains("osu"))
        {
            return new(
                new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xFF, 0x66, 0xAA)),
                new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x8C, 0xC2) : Argb(0xFF, 0xC7, 0x2C, 0x76)),
                transparent,
                new Thickness(0));
        }

        return new(
            new SolidColorBrush(Argb((byte)(dark ? 0x38 : 0x24), 0xD6, 0x40, 0x9F)),
            new SolidColorBrush(dark ? Argb(0xFF, 0xFF, 0x8D, 0xCC) : Argb(0xFF, 0xC2, 0x29, 0x8A)),
            transparent,
            new Thickness(0));
    }

    public static string? ResolveIconPathData(string? label)
    {
        var key = (label ?? "").Trim().ToLowerInvariant();
        if (key.StartsWith("bilibili", StringComparison.Ordinal) || key.Contains("b 站") || key.Contains("b站"))
            return "F0 M17.813 4.653h.854c1.51.054 2.769.578 3.773 1.574 1.004.995 1.524 2.249 1.56 3.76v7.36c-.036 1.51-.556 2.769-1.56 3.773s-2.262 1.524-3.773 1.56H5.333c-1.51-.036-2.769-.556-3.773-1.56S.036 18.858 0 17.347v-7.36c.036-1.511.556-2.765 1.56-3.76 1.004-.996 2.262-1.52 3.773-1.574h.774l-1.174-1.12a1.234 1.234 0 0 1 -.373 -.906c0-.356.124-.658.373-.907l.027-.027c.267-.249.573-.373.92-.373.347 0 .653.124.92.373L9.653 4.44c.071.071.134.142.187.213h4.267a.836 .836 0 0 1 .16 -.213l2.853-2.747c.267-.249.573-.373.92-.373.347 0 .662.151.929.4.267.249.391.551.391.907 0 .355-.124.657-.373.906zM5.333 7.24c-.746.018-1.373.276-1.88.773-.506.498-.769 1.13-.786 1.894v7.52c.017.764.28 1.395.786 1.893.507.498 1.134.756 1.88.773h13.334c.746-.017 1.373-.275 1.88-.773.506-.498.769-1.129.786-1.893v-7.52c-.017-.765-.28-1.396-.786-1.894-.507-.497-1.134-.755-1.88-.773zM8 11.107c.373 0 .684.124.933.373.25.249.383.569.4.96v1.173c-.017.391-.15.711-.4.96-.249.25-.56.374-.933.374s-.684-.125-.933-.374c-.25-.249-.383-.569-.4-.96V12.44c0-.373.129-.689.386-.947.258-.257.574-.386.947-.386zm8 0c.373 0 .684.124.933.373.25.249.383.569.4.96v1.173c-.017.391-.15.711-.4.96-.249.25-.56.374-.933.374s-.684-.125-.933-.374c-.25-.249-.383-.569-.4-.96V12.44c0-.373.129-.689.386-.947.258-.257.574-.386.947-.386z";
        if (key.StartsWith("yt music", StringComparison.Ordinal) || key.Contains("youtube") || key == "yt")
            return "F0 M23.498 6.186a3.016 3.016 0 0 0 -2.122 -2.136C19.505 3.545 12 3.545 12 3.545s-7.505 0-9.377.505A3.017 3.017 0 0 0 .502 6.186C0 8.07 0 12 0 12s0 3.93.502 5.814a3.016 3.016 0 0 0 2.122 2.136c1.871.505 9.376.505 9.376.505s7.505 0 9.377-.505a3.015 3.015 0 0 0 2.122 -2.136C24 15.93 24 12 24 12s0-3.93-.502-5.814zM9.545 15.568V8.432L15.818 12l-6.273 3.568z";
        if (key == "x" || key.StartsWith("x（", StringComparison.Ordinal) || key.StartsWith("x(", StringComparison.Ordinal) || key.Contains("twitter"))
            return "F0 M18.244 2.25h3.308l-7.227 8.26 8.502 11.24H16.17l-5.214-6.817L4.99 21.75H1.68l7.73-8.835L1.254 2.25H8.08l4.713 6.231zm-1.161 17.52h1.833L7.084 4.126H5.117z";
        if (key.Contains("网易云") || key.Contains("netease"))
            return "F0 M13.046 9.388a3.919 3.919 0 0 0 -.66 .19c-.809.312-1.447.991-1.666 1.775a2.269 2.269 0 0 0 -.074 .81c.048.546.333 1.05.764 1.35a1.483 1.483 0 0 0 2.01 -.286c.406-.531.355-1.183.24-1.636-.098-.387-.22-.816-.345-1.249a64.76 64.76 0 0 1 -.269 -.954zm-.82 10.07c-3.984 0-7.224-3.24-7.224-7.223 0-.98.226-3.02 1.884-4.822A7.188 7.188 0 0 1 9.502 5.6a.792 .792 0 1 1 .587 1.472 5.619 5.619 0 0 0 -2.795 2.462 5.538 5.538 0 0 0 -.707 2.7 5.645 5.645 0 0 0 5.638 5.638c1.844 0 3.627-.953 4.542-2.428 1.042-1.68.772-3.931-.627-5.238a3.299 3.299 0 0 0 -1.437 -.777c.172.589.334 1.18.494 1.772.284 1.12.1 2.181-.519 2.989-.39.51-.956.888-1.592 1.064a3.038 3.038 0 0 1 -2.58 -.44 3.45 3.45 0 0 1 -1.44 -2.514c-.04-.467.002-.93.128-1.376.35-1.256 1.356-2.339 2.622-2.826a5.5 5.5 0 0 1 .823 -.246l-.134-.505c-.37-1.371.25-2.579 1.547-3.007.329-.109.68-.145 1.025-.105.792.09 1.476.592 1.709 1.023.258.507-.096 1.153-.706 1.153a.788 .788 0 0 1 -.54 -.213c-.088-.08-.163-.174-.259-.247a.825 .825 0 0 0 -.632 -.166.807 .807 0 0 0 -.634 .551c-.056.191-.031.406.02.595.07.256.159.597.217.82 1.11.098 2.162.54 2.97 1.296 1.974 1.844 2.35 4.886.892 7.233-1.197 1.93-3.509 3.177-5.889 3.177zM0 12c0 6.627 5.373 12 12 12s12-5.373 12-12S18.627 0 12 0 0 5.373 0 12Z";
        if (key.Contains("soundcloud") || key == "sc")
            return "F0 M11.56 8.87V17h8.76c1.46 0 2.68-1.15 2.68-2.61 0-1.36-1.05-2.49-2.4-2.6.07-.34.11-.69.11-1.05 0-2.61-2.12-4.73-4.73-4.73-2.06 0-3.82 1.32-4.42 3.16v-.3zM9.2 9.48V17h1.45V9.13c-.51.06-.99.18-1.45.35zM6.88 10.67V17h1.44v-6.98c-.55.14-1.04.37-1.44.65zM4.56 12.1V17H6v-5.73c-.64.23-1.14.53-1.44.83zM2.24 13.7V17h1.44v-4.21c-.83.19-1.44.48-1.44.91zM1 14.95V17h.68v-2.45c-.41.12-.68.26-.68.4z";
        if (key.Contains("抖音") || key.Contains("douyin") || key.Contains("tiktok"))
            return "F0 M12.525.02c1.31-.02 2.61-.01 3.91-.02.08 1.53.63 3.09 1.75 4.17 1.12 1.11 2.7 1.62 4.24 1.79v4.03c-1.44-.05-2.89-.35-4.2-.97-.57-.26-1.1-.59-1.62-.93-.01 2.92.01 5.84-.02 8.75-.08 1.4-.54 2.79-1.35 3.94-1.31 1.92-3.58 3.17-5.91 3.21-1.43.08-2.86-.31-4.08-1.03-2.02-1.19-3.44-3.37-3.65-5.71-.02-.5-.03-1-.01-1.49.18-1.9 1.12-3.72 2.58-4.96 1.66-1.44 3.98-2.13 6.15-1.72.02 1.48-.04 2.96-.04 4.44-.99-.32-2.15-.23-3.02.37-.63.41-1.11 1.04-1.36 1.75-.21.51-.15 1.07-.14 1.61.24 1.64 1.82 3.02 3.5 2.87 1.12-.01 2.19-.66 2.77-1.61.19-.33.4-.67.41-1.06.1-1.79.06-3.57.07-5.36.01-4.03-.01-8.05.02-12.07z";
        if (key.Contains("小红书") || key.Contains("xiaohongshu"))
            return "F0 M4 3.5A2.5 2.5 0 0 1 6.5 1h11A2.5 2.5 0 0 1 20 3.5v17a2.5 2.5 0 0 1-2.5 2.5h-11A2.5 2.5 0 0 1 4 20.5v-17zM8 6.5a1 1 0 0 0 0 2h8a1 1 0 1 0 0-2H8zm0 4.5a1 1 0 0 0 0 2h8a1 1 0 1 0 0-2H8zm0 4.5a1 1 0 0 0 0 2h5a1 1 0 1 0 0-2H8z";
        if (key.Contains("instagram"))
            return "F0 M12 0C8.74 0 8.333.015 7.053.072 5.775.132 4.905.333 4.14.63c-.789.306-1.459.717-2.126 1.384S.935 3.35.63 4.14C.333 4.905.131 5.775.072 7.053.012 8.333 0 8.74 0 12s.015 3.667.072 4.947c.06 1.277.261 2.148.558 2.913.306.788.717 1.459 1.384 2.126.667.666 1.336 1.079 2.126 1.384.766.296 1.636.499 2.913.558C8.333 23.988 8.74 24 12 24s3.667-.015 4.947-.072c1.277-.06 2.148-.262 2.913-.558.788-.306 1.459-.718 2.126-1.384.666-.667 1.079-1.335 1.384-2.126.296-.765.499-1.636.558-2.913.06-1.28.072-1.687.072-4.947s-.015-3.667-.072-4.947c-.06-1.277-.262-2.149-.558-2.913-.306-.789-.718-1.459-1.384-2.126C21.319 1.347 20.651.935 19.86.63c-.765-.297-1.636-.499-2.913-.558C15.667.012 15.26 0 12 0zm0 2.16c3.203 0 3.585.016 4.85.071 1.17.055 1.805.249 2.227.415.562.217.96.477 1.382.896.419.42.679.819.896 1.381.164.422.36 1.057.413 2.227.057 1.266.07 1.646.07 4.85s-.015 3.585-.074 4.85c-.061 1.17-.256 1.805-.421 2.227-.224.562-.479.96-.899 1.382-.419.419-.824.679-1.38.896-.42.164-1.065.36-2.235.413-1.274.057-1.649.07-4.859.07-3.211 0-3.586-.015-4.859-.074-1.171-.061-1.816-.256-2.236-.421-.569-.224-.96-.479-1.379-.899-.421-.419-.69-.824-.9-1.38-.165-.42-.359-1.065-.42-2.235-.045-1.26-.061-1.649-.061-4.844 0-3.196.016-3.586.061-4.861.061-1.17.255-1.814.42-2.234.21-.57.479-.96.9-1.381.419-.419.81-.689 1.379-.898.42-.166 1.051-.361 2.221-.421 1.275-.045 1.65-.06 4.859-.06l.045.03zm0 3.678c-3.405 0-6.162 2.76-6.162 6.162 0 3.405 2.76 6.162 6.162 6.162 3.405 0 6.162-2.76 6.162-6.162 0-3.405-2.76-6.162-6.162-6.162zM12 16c-2.21 0-4-1.79-4-4s1.79-4 4-4 4 1.79 4 4-1.79 4-4 4zm7.846-10.405c0 .795-.646 1.44-1.44 1.44-.795 0-1.44-.646-1.44-1.44 0-.794.646-1.439 1.44-1.439.793-.001 1.44.645 1.44 1.439z";
        if (key.Contains("twitch"))
            return "F0 M11.571 4.714h1.715v5.143H11.57zm4.715 0H18v5.143h-1.714zM6 0L1.714 4.286v15.428h5.143V24l4.286-4.286h3.428L22.286 12V0zm14.571 11.143l-3.428 3.428h-3.429l-3 3v-3H6.857V1.714h13.714Z";
        if (key.Contains("niconico"))
            return "F0 M7.4,5.4L4.7,2.7c-0.4,-0.4 -1,-0.4 -1.4,0s-0.4,1 0,1.4L5.6,6.4H4c-1.1,0 -2,0.9 -2,2v9.2c0,1.1 0.9,2 2,2h1.2l0.8,1.7h2l-0.8,-1.7h9.6l-0.8,1.7h2l0.8,-1.7H20c1.1,0 2,-0.9 2,-2V8.4c0,-1.1 -0.9,-2 -2,-2h-1.6l2.3,-2.3c0.4,-0.4 0.4,-1 0,-1.4s-1,-0.4 -1.4,0l-2.7,2.7H7.4zM20,17.6H4V8.4h16v9.2zM8.5,11.5c-0.83,0 -1.5,0.67 -1.5,1.5s0.67,1.5 1.5,1.5 1.5,-0.67 1.5,-1.5 -0.67,-1.5 -1.5,-1.5zM15.5,11.5c-0.83,0 -1.5,0.67 -1.5,1.5s0.67,1.5 1.5,1.5 1.5,-0.67 1.5,-1.5 -0.67,-1.5 -1.5,-1.5z";
        if (key.Contains("reddit"))
            return "F0 M12 0A12 12 0 0 0 0 12a12 12 0 0 0 12 12 12 12 0 0 0 12-12A12 12 0 0 0 12 0zm5.01 4.744c.688 0 1.25.561 1.25 1.249a1.25 1.25 0 0 1-2.498.056l-2.597-.547-.8 3.747c1.824.07 3.48.632 4.674 1.488.308-.309.73-.491 1.207-.491.968 0 1.754.786 1.754 1.754 0 .716-.435 1.333-1.01 1.614a3.111 3.111 0 0 1 .042.52c0 2.694-3.13 4.87-7.004 4.87-3.874 0-7.004-2.176-7.004-4.87 0-.183.015-.366.043-.534A1.748 1.748 0 0 1 4.028 12c0-.968.786-1.754 1.754-1.754.463 0 .898.196 1.207.49 1.207-.883 2.878-1.43 4.744-1.487l.885-4.182a.342.342 0 0 1 .14-.197.35.35 0 0 1 .238-.042l2.906.617a1.214 1.214 0 0 1 1.108-.701zM9.25 12C8.561 12 8 12.562 8 13.25c0 .687.561 1.248 1.25 1.248.687 0 1.248-.561 1.248-1.249 0-.688-.561-1.249-1.249-1.249zm5.5 0c-.687 0-1.248.561-1.248 1.25 0 .687.561 1.248 1.249 1.248.688 0 1.249-.561 1.249-1.249 0-.687-.562-1.249-1.25-1.249zm-5.466 3.99a.327.327 0 0 0-.231.094.33.33 0 0 0 0 .463c.842.842 2.484.913 2.961.913.477 0 2.105-.056 2.961-.913a.361.361 0 0 0 .029-.463.33.33 0 0 0-.464 0c-.547.533-1.684.73-2.512.73-.828 0-1.979-.196-2.512-.73a.326.326 0 0 0-.232-.095z";
        if (key.Contains("vimeo"))
            return "F0 M23.977 6.416c-.105 2.338-1.739 5.543-4.894 9.609-3.268 4.247-6.026 6.37-8.29 6.37-1.409 0-2.578-1.294-3.553-3.881L5.322 11.4C4.603 8.816 3.834 7.522 3.01 7.522c-.179 0-.806.378-1.881 1.132L0 7.197c1.185-1.044 2.351-2.084 3.501-3.128C5.08 2.701 6.266 1.984 7.055 1.91c1.867-.18 3.016 1.1 3.447 3.838.465 2.953.789 4.789.971 5.507.539 2.45 1.131 3.674 1.776 3.674.502 0 1.256-.796 2.265-2.385 1.004-1.589 1.54-2.797 1.612-3.628.144-1.371-.395-2.061-1.614-2.061-.574 0-1.167.121-1.777.391 1.186-3.868 3.434-5.757 6.762-5.637 2.473.06 3.628 1.664 3.493 4.797l-.013.01z";
        if (key.Contains("facebook"))
            return "F0 M24 12.073c0-6.627-5.373-12-12-12s-12 5.373-12 12c0 5.99 4.388 10.954 10.125 11.854v-8.385H7.078v-3.47h3.047V9.43c0-3.007 1.792-4.669 4.533-4.669 1.312 0 2.686.235 2.686.235v2.953H15.83c-1.491 0-1.956.925-1.956 1.874v2.25h3.328l-.532 3.47h-2.796v8.385C19.612 23.027 24 18.062 24 12.073z";
        if (key.Contains("bandcamp"))
            return "F0 M0 18.75l7.437-13.5H24l-7.438 13.5H0z";
        if (key.Contains("pixiv"))
            return "F0 M12.6 2.6c2.7 0 5.0 .84 6.65 2.28 1.65 1.44 2.6 3.45 2.6 5.75 0 2.3 -1.08 4.3 -2.78 5.65 -1.7 1.35 -3.98 2.1 -6.48 2.1 -2.85 0 -5.48 -1.04 -5.48 -1.04v3.35c.5 .14 1.28 .45 .78 .96H4.02c-.5 -.5 .24 -.8 .8 -.96V6.45c-1.3 1 -1.96 1.86 -2.3 2.5 .38 .7 -.54 .95 -.86 .34L.45 7.02C2.7 4.44 6 2.6 12.6 2.6zm-.2 1.72c-2.14 0 -3.92 .59 -5.3 1.54v9.98s2.58 1.04 5.3 1.04c4.22 0 6.97 -2.46 6.97 -6.27 0 -3.81 -2.75 -6.29 -6.97 -6.29z";
        if (key.Contains("osu"))
            return "F0 M12,1.5A10.5,10.5 0,1 0,12 22.5A10.5,10.5 0,1 0,12 1.5ZM12,3.8A8.2,8.2 0,1 1,12 20.2A8.2,8.2 0,1 1,12 3.8ZM12.35,7.0C13.05,7.0 13.55,7.5 13.55,8.2V15.8C13.55,16.5 13.0,17.0 12.35,17.0C11.7,17.0 11.15,16.5 11.15,15.8V9.95L10.55,10.32C10.05,10.62 9.4,10.48 9.12,9.98C8.84,9.48 9.0,8.84 9.5,8.54L11.65,7.18C11.86,7.05 12.1,7.0 12.35,7.0Z";
        return null;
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
