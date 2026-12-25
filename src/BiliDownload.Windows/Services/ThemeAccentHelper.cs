using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace BiliDownload_Windows.Services;

public static class ThemeAccentHelper
{
    public sealed record AccentPalette(
        string Key,
        string Label,
        Color Swatch,
        AccentSteps Light,
        AccentSteps Dark);

    public sealed record AccentSteps(
        Color Step3,
        Color Step4,
        Color Step5,
        Color Step8,
        Color Step9,
        Color Step10,
        Color Step11,
        Color OnAccent);

    private static Color Hex(uint argb) => Color.FromArgb(
        (byte)(argb >> 24),
        (byte)((argb >> 16) & 0xFF),
        (byte)((argb >> 8) & 0xFF),
        (byte)(argb & 0xFF));

    public static IReadOnlyList<AccentPalette> Presets { get; } =
    [
        new("Pink", "B 站粉", Hex(0xFFFB7299),
            new(Hex(0xFFFFEDF2), Hex(0xFFFFDCE6), Hex(0xFFFFC9D9), Hex(0xFFF39BB5), Hex(0xFFFB7299), Hex(0xFFE85C84), Hex(0xFFC43B64), Hex(0xFFFFFFFF)),
            new(Hex(0xFF391826), Hex(0xFF4D1A30), Hex(0xFF60203C), Hex(0xFFA84266), Hex(0xFFFB7299), Hex(0xFFFF88AA), Hex(0xFFFFACC4), Hex(0xFFFFFFFF))),
        new("Blue", "海盐蓝", Hex(0xFF0090FF),
            new(Hex(0xFFE6F4FE), Hex(0xFFD5EFFF), Hex(0xFFC2E5FF), Hex(0xFF5EB1EF), Hex(0xFF0090FF), Hex(0xFF0588F0), Hex(0xFF0B60AB), Hex(0xFFFCFCFC)),
            new(Hex(0xFF0D2847), Hex(0xFF003362), Hex(0xFF004074), Hex(0xFF2870BD), Hex(0xFF0090FF), Hex(0xFF3B9EFF), Hex(0xFF70B8FF), Hex(0xFFFCFCFC))),
        new("Jade", "翡翠绿", Hex(0xFF29A383),
            new(Hex(0xFFE6F7ED), Hex(0xFFD6F1E3), Hex(0xFFC3E9D7), Hex(0xFF56BA9F), Hex(0xFF29A383), Hex(0xFF26997B), Hex(0xFF186A53), Hex(0xFFFCFCFC)),
            new(Hex(0xFF0F2E22), Hex(0xFF0B3B2C), Hex(0xFF114837), Hex(0xFF2A7E68), Hex(0xFF29A383), Hex(0xFF27B08B), Hex(0xFF1FD8A4), Hex(0xFFFCFCFC))),
        new("Amber", "琥珀金", Hex(0xFFF5A623),
            new(Hex(0xFFFFF7C2), Hex(0xFFFFEE9C), Hex(0xFFFBE577), Hex(0xFFE2A336), Hex(0xFFAB6400), Hex(0xFF8F5400), Hex(0xFF925500), Hex(0xFFFCFCFC)),
            new(Hex(0xFF302008), Hex(0xFF3F2700), Hex(0xFF4D3000), Hex(0xFF8F6424), Hex(0xFFFFC53D), Hex(0xFFFFD60A), Hex(0xFFFFCA16), Hex(0xFF211F26))),
    ];

    public const string CustomPrefix = "Custom:#";

    public static bool IsCustomKey(string? key) => ParseCustomRgb(key) != null;

    public static Color? ParseCustomRgb(string? key)
    {
        if (string.IsNullOrWhiteSpace(key) || !key.StartsWith(CustomPrefix, StringComparison.OrdinalIgnoreCase))
            return null;
        var hex = key[CustomPrefix.Length..].Trim();
        if (hex.Length != 6 || !uint.TryParse(hex, System.Globalization.NumberStyles.HexNumber, System.Globalization.CultureInfo.InvariantCulture, out var rgb))
            return null;
        return Color.FromArgb(0xFF, (byte)((rgb >> 16) & 0xFF), (byte)((rgb >> 8) & 0xFF), (byte)(rgb & 0xFF));
    }

    public static string FormatCustomKey(Color c) => $"{CustomPrefix}{c.R:X2}{c.G:X2}{c.B:X2}";

    public static string DisplayLabel(string? key) =>
        ParseCustomRgb(key) is { } c ? $"自定义 #{c.R:X2}{c.G:X2}{c.B:X2}" : Resolve(key).Label;

    public static AccentPalette Resolve(string? key)
    {
        if (ParseCustomRgb(key) is { } custom)
            return BuildCustomPalette(custom);
        return Presets.FirstOrDefault(p => string.Equals(p.Key, key, StringComparison.OrdinalIgnoreCase)) ?? Presets[0];
    }

    private static AccentPalette BuildCustomPalette(Color seed)
    {
        RgbToHsl(seed, out var h, out var s, out var l);
        var lightL = Math.Clamp(l, 0.34, 0.62);
        var darkL = Math.Clamp(Math.Max(l, 0.56), 0.50, 0.72);
        var sat = Math.Clamp(s, 0.25, 0.95);

        var light9 = HslToColor(h, sat, lightL);
        var light10 = HslToColor(h, sat, Math.Max(0.26, lightL - 0.06));
        var light11 = HslToColor(h, Math.Min(1.0, sat + 0.06), Math.Max(0.24, lightL - 0.16));
        var lightOn = ContrastOnColor(light9);

        var dark9 = HslToColor(h, sat, darkL);
        var dark10 = HslToColor(h, sat, Math.Min(0.78, darkL + 0.06));
        var dark11 = HslToColor(h, Math.Min(1.0, sat + 0.04), Math.Min(0.84, darkL + 0.14));
        var darkOn = ContrastOnColor(dark9);

        var key = FormatCustomKey(seed);
        return new AccentPalette(
            key,
            $"自定义 #{seed.R:X2}{seed.G:X2}{seed.B:X2}",
            seed,
            new(
                Step3: HslToColor(h, Math.Min(sat, 0.85), 0.96),
                Step4: HslToColor(h, Math.Min(sat, 0.85), 0.92),
                Step5: HslToColor(h, Math.Min(sat, 0.82), 0.87),
                Step8: HslToColor(h, Math.Min(sat, 0.78), 0.74),
                Step9: light9,
                Step10: light10,
                Step11: light11,
                OnAccent: lightOn),
            new(
                Step3: HslToColor(h, Math.Min(sat * 0.60, 0.52), 0.16),
                Step4: HslToColor(h, Math.Min(sat * 0.65, 0.56), 0.21),
                Step5: HslToColor(h, Math.Min(sat * 0.68, 0.60), 0.26),
                Step8: HslToColor(h, Math.Min(sat * 0.72, 0.66), 0.44),
                Step9: dark9,
                Step10: dark10,
                Step11: dark11,
                OnAccent: darkOn));
    }

    public static Color ContrastOnColor(Color bg)
    {
        var lum = (0.2126 * bg.R + 0.7152 * bg.G + 0.0722 * bg.B) / 255.0;
        return lum > 0.62 ? Color.FromArgb(0xFF, 0x1A, 0x1A, 0x1E) : Color.FromArgb(0xFF, 0xFF, 0xFF, 0xFF);
    }

    public static void RgbToHsl(Color c, out double h, out double s, out double l)
    {
        var r = c.R / 255.0;
        var g = c.G / 255.0;
        var b = c.B / 255.0;
        var max = Math.Max(r, Math.Max(g, b));
        var min = Math.Min(r, Math.Min(g, b));
        l = (max + min) / 2.0;
        var d = max - min;
        if (d < 1e-6) { h = 0; s = 0; return; }
        s = l > 0.5 ? d / (2.0 - max - min) : d / (max + min);
        if (Math.Abs(max - r) < 1e-6) h = ((g - b) / d + (g < b ? 6 : 0)) * 60.0;
        else if (Math.Abs(max - g) < 1e-6) h = ((b - r) / d + 2) * 60.0;
        else h = ((r - g) / d + 4) * 60.0;
    }

    public static Color HslToColor(double h, double s, double l)
    {
        var hue = ((h % 360.0) + 360.0) % 360.0;
        var sat = Math.Clamp(s, 0.0, 1.0);
        var lit = Math.Clamp(l, 0.0, 1.0);
        var c = (1.0 - Math.Abs(2.0 * lit - 1.0)) * sat;
        var x = c * (1.0 - Math.Abs((hue / 60.0) % 2.0 - 1.0));
        var m = lit - c / 2.0;
        var (r1, g1, b1) = hue switch
        {
            < 60 => (c, x, 0.0),
            < 120 => (x, c, 0.0),
            < 180 => (0.0, c, x),
            < 240 => (0.0, x, c),
            < 300 => (x, 0.0, c),
            _ => (c, 0.0, x),
        };
        return Color.FromArgb(
            0xFF,
            (byte)Math.Clamp((int)Math.Round((r1 + m) * 255.0), 0, 255),
            (byte)Math.Clamp((int)Math.Round((g1 + m) * 255.0), 0, 255),
            (byte)Math.Clamp((int)Math.Round((b1 + m) * 255.0), 0, 255));
    }

    public static void ApplyAccent(string? accentKey)
    {
        var palette = Resolve(accentKey);
        var radix = Application.Current.Resources.MergedDictionaries
            .FirstOrDefault(d => d.Source?.OriginalString.EndsWith("RadixTheme.xaml", StringComparison.OrdinalIgnoreCase) == true);
        if (radix == null) return;

        UpdateDictionary((ResourceDictionary)radix.ThemeDictionaries["Light"], palette.Light, isLight: true);
        UpdateDictionary((ResourceDictionary)radix.ThemeDictionaries["Default"], palette.Dark, isLight: false);
    }

    private static void UpdateDictionary(ResourceDictionary dict, AccentSteps s, bool isLight)
    {
        // WinUI templates may already hold these brushes, so their identities must survive a palette change.
        SetBrushes(dict, s.Step9,
            "AccentFillColorDefaultBrush", "ControlStrokeColorOnAccentDefaultBrush", "AccentButtonBackground",
            "ToggleButtonBackgroundChecked", "ToggleSwitchFillOn", "ToggleSwitchStrokeOn",
            "CheckBoxCheckBackgroundFillChecked", "CheckBoxCheckBackgroundStrokeChecked",
            "CheckBoxCheckBackgroundFillIndeterminate", "CheckBoxCheckBackgroundStrokeIndeterminate",
            "SliderThumbBackground", "SliderTrackValueFill",
            "RadioButtonOuterEllipseCheckedFill", "RadioButtonOuterEllipseCheckedStroke",
            "NavigationViewSelectionIndicatorForeground", "PivotHeaderItemSelectedPipeFill",
            "ListViewItemSelectionIndicatorBrush", "ListViewItemSelectionIndicatorPointerOverBrush",
            "ListViewItemSelectionIndicatorPressedBrush", "ListViewItemCheckBoxSelectedBrush",
            "ListViewItemMultiArrangeOverlayTextBackground", "GridViewItemSelectedBorderBrush",
            "GridViewItemCheckBoxSelectedBrush", "TreeViewItemSelectionIndicatorForeground",
            "TreeViewItemSelectionIndicatorForegroundPointerOver", "TreeViewItemSelectionIndicatorForegroundPressed",
            "ItemContainerSelectionVisualBackground", "ItemContainerSelectionVisualPointerOverBackground",
            "ItemContainerSelectionVisualPressedBackground", "ComboBoxItemPillFillBrush", "SelectorBarItemPillFill",
            "PagerControlSelectionIndicatorForeground", "RatingControlSelectedForeground",
            "RatingControlPointerOverSelectedForeground", "ProgressBarForeground", "ProgressRingForegroundThemeBrush",
            "InfoBadgeBackground", "PersonPictureEllipseBadgeFillThemeBrush",
            "AppBarToggleButtonBackgroundChecked", "CommandBarFlyoutAppBarButtonBackgroundChecked",
            "SplitButtonBackgroundChecked", "SwipeItemPostThresholdExecuteBackground",
            "CalendarViewSelectedBorderBrush", "CalendarViewTodayBackground", "VerticalThumbBrush");

        SetBrushes(dict, s.Step10,
            "AccentFillColorSecondaryBrush", "AccentFillColorTertiaryBrush", "ControlStrokeColorOnAccentSecondaryBrush",
            "AccentButtonBackgroundPointerOver", "AccentButtonBackgroundPressed",
            "ToggleButtonBackgroundCheckedPointerOver", "ToggleButtonBackgroundCheckedPressed",
            "ToggleSwitchFillOnPointerOver", "ToggleSwitchFillOnPressed",
            "ToggleSwitchStrokeOnPointerOver", "ToggleSwitchStrokeOnPressed",
            "CheckBoxCheckBackgroundFillCheckedPointerOver", "CheckBoxCheckBackgroundFillCheckedPressed",
            "CheckBoxCheckBackgroundStrokeCheckedPointerOver", "CheckBoxCheckBackgroundStrokeCheckedPressed",
            "CheckBoxCheckBackgroundFillIndeterminatePointerOver", "CheckBoxCheckBackgroundFillIndeterminatePressed",
            "CheckBoxCheckBackgroundStrokeIndeterminatePointerOver", "CheckBoxCheckBackgroundStrokeIndeterminatePressed",
            "SliderThumbBackgroundPointerOver", "SliderThumbBackgroundPressed",
            "SliderTrackValueFillPointerOver", "SliderTrackValueFillPressed",
            "RadioButtonOuterEllipseCheckedFillPointerOver", "RadioButtonOuterEllipseCheckedFillPressed",
            "RadioButtonOuterEllipseCheckedStrokePointerOver", "RadioButtonOuterEllipseCheckedStrokePressed",
            "ListViewItemCheckBoxSelectedPointerOverBrush", "ListViewItemCheckBoxSelectedPressedBrush",
            "GridViewItemSelectedPointerOverBorderBrush", "GridViewItemSelectedPressedBorderBrush",
            "GridViewItemCheckBoxSelectedPointerOverBrush", "GridViewItemCheckBoxSelectedPressedBrush",
            "AppBarToggleButtonBackgroundCheckedPointerOver", "AppBarToggleButtonBackgroundCheckedPressed",
            "CommandBarFlyoutAppBarButtonBackgroundCheckedPointerOver", "CommandBarFlyoutAppBarButtonBackgroundCheckedPressed",
            "SplitButtonBackgroundCheckedPointerOver", "SplitButtonBackgroundCheckedPressed",
            "CalendarViewSelectedHoverBorderBrush", "CalendarViewTodayBlackoutBackground",
            "CalendarViewTodayHoverBackground", "CalendarViewTodayPressedBackground");

        SetBrushes(dict, s.Step11,
            "AccentTextFillColorPrimaryBrush", "AccentTextFillColorSecondaryBrush", "AccentTextFillColorTertiaryBrush",
            "NavigationViewItemForegroundSelected", "SaltAccentSoftForegroundBrush",
            "HyperlinkButtonForeground", "HyperlinkButtonForegroundPointerOver", "HyperlinkButtonForegroundPressed",
            "HyperlinkForeground", "HyperlinkForegroundPointerOver", "HyperlinkForegroundPressed", "InfoBarHyperlinkButtonForeground",
            "CalendarViewSelectedForeground", "CalendarViewSelectedHoverForeground", "CalendarViewSelectedPressedForeground");

        SetBrushes(dict, s.OnAccent,
            "TextOnAccentFillColorPrimaryBrush", "TextOnAccentFillColorSecondaryBrush",
            "AccentButtonForeground", "AccentButtonForegroundPointerOver", "AccentButtonForegroundPressed",
            "ToggleButtonForegroundChecked", "ToggleButtonForegroundCheckedPointerOver", "ToggleButtonForegroundCheckedPressed",
            "ToggleSwitchKnobFillOn", "ToggleSwitchKnobFillOnPointerOver", "ToggleSwitchKnobFillOnPressed",
            "CheckBoxCheckGlyphForegroundChecked", "CheckBoxCheckGlyphForegroundCheckedPointerOver",
            "CheckBoxCheckGlyphForegroundCheckedPressed", "CheckBoxCheckGlyphForegroundIndeterminate",
            "CheckBoxCheckGlyphForegroundIndeterminatePointerOver", "CheckBoxCheckGlyphForegroundIndeterminatePressed",
            "RadioButtonCheckGlyphFill", "RadioButtonCheckGlyphFillPointerOver", "RadioButtonCheckGlyphFillPressed",
            "AppBarToggleButtonForegroundChecked", "AppBarToggleButtonForegroundCheckedPointerOver", "AppBarToggleButtonForegroundCheckedPressed",
            "AppBarToggleButtonCheckGlyphForegroundChecked", "AppBarToggleButtonCheckGlyphForegroundCheckedPointerOver",
            "AppBarToggleButtonCheckGlyphForegroundCheckedPressed", "CommandBarFlyoutAppBarButtonForegroundChecked",
            "CommandBarFlyoutAppBarButtonForegroundCheckedPointerOver", "CommandBarFlyoutAppBarButtonForegroundCheckedPressed",
            "SplitButtonForegroundChecked", "SplitButtonForegroundCheckedPointerOver", "SplitButtonForegroundCheckedPressed",
            "ListViewItemCheckBrush", "ListViewItemCheckPressedBrush", "ListViewItemMultiArrangeOverlayTextBorder",
            "GridViewItemCheckBrush", "GridViewItemCheckPressedBrush", "InfoBadgeForeground",
            "PersonPictureEllipseBadgeForegroundThemeBrush", "SwipeItemPostThresholdExecuteForeground",
            "CalendarViewTodayForeground", "CalendarViewTodayBlackoutForeground", "CalendarViewTodaySelectedInnerBorderBrush");

        SetBrushes(dict, s.Step3, "SaltAccentSoftBackgroundBrush");
        SetBrushes(dict, s.Step5, "AccentFillColorSelectedTextBackgroundBrush", "TextControlSelectionHighlightColor");
        SetBrushes(dict, s.Step8, "FocusStrokeColorInnerBrush", "SystemControlFocusVisualSecondaryBrush",
            "ListViewItemFocusVisualSecondaryBrush", "GridViewItemFocusVisualSecondaryBrush", "CalendarViewFocusVisualSecondaryBrush");
        SetBrushes(dict, isLight ? s.Step4 : s.Step3, "NavigationViewItemBackgroundSelected");
        SetBrushes(dict, isLight ? s.Step5 : s.Step4, "NavigationViewItemBackgroundSelectedPointerOver");

        foreach (var key in new[]
        {
            "SystemAccentColor", "SystemAccentColorLight1", "SystemAccentColorLight2",
            "SystemAccentColorLight3", "SystemAccentColorDark1", "SystemAccentColorDark2", "SystemAccentColorDark3"
        })
            SetColor(dict, key, s.Step9);
    }

    private static void SetBrushes(ResourceDictionary dict, Color color, params ReadOnlySpan<string> keys)
    {
        foreach (var key in keys)
        {
            if (dict.TryGetValue(key, out var existing) && existing is SolidColorBrush brush && brush.Color != color)
                brush.Color = color;
            if (key.EndsWith("Brush", StringComparison.Ordinal))
                SetColor(dict, key[..^5], color);
        }
    }

    private static void SetColor(ResourceDictionary dict, string key, Color color)
    {
        if (dict.TryGetValue(key, out var existing) && existing is Color previous && previous != color)
            dict[key] = color;
    }
}
