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
        new("Pink", "品牌粉", Hex(0xFFD6409F),
            new(Hex(0xFFFEE9F5), Hex(0xFFFBDCEF), Hex(0xFFF6CEE7), Hex(0xFFDD93C2), Hex(0xFFD6409F), Hex(0xFFCF3897), Hex(0xFFA91E75), Hex(0xFFFCFCFC)),
            new(Hex(0xFF37172F), Hex(0xFF4B143D), Hex(0xFF591C47), Hex(0xFFA84885), Hex(0xFFD6409F), Hex(0xFFDE51A8), Hex(0xFFFF8DCC), Hex(0xFFFCFCFC))),
        new("Blue", "海盐蓝", Hex(0xFF0090FF),
            new(Hex(0xFFE6F4FE), Hex(0xFFD5EFFF), Hex(0xFFC2E5FF), Hex(0xFF5EB1EF), Hex(0xFF0090FF), Hex(0xFF0588F0), Hex(0xFF0B60AB), Hex(0xFFFCFCFC)),
            new(Hex(0xFF0D2847), Hex(0xFF003362), Hex(0xFF004074), Hex(0xFF2870BD), Hex(0xFF0090FF), Hex(0xFF3B9EFF), Hex(0xFF70B8FF), Hex(0xFFFCFCFC))),
        new("Jade", "翡翠绿", Hex(0xFF29A383),
            new(Hex(0xFFE6F7ED), Hex(0xFFD6F1E3), Hex(0xFFC3E9D7), Hex(0xFF56BA9F), Hex(0xFF29A383), Hex(0xFF26997B), Hex(0xFF186A53), Hex(0xFFFCFCFC)),
            new(Hex(0xFF0F2E22), Hex(0xFF0B3B2C), Hex(0xFF114837), Hex(0xFF2A7E68), Hex(0xFF29A383), Hex(0xFF27B08B), Hex(0xFF1FD8A4), Hex(0xFFFCFCFC))),
        new("Amber", "琥珀金", Hex(0xFFAB6400),
            new(Hex(0xFFFFF7C2), Hex(0xFFFFEE9C), Hex(0xFFFBE577), Hex(0xFFE2A336), Hex(0xFFAB6400), Hex(0xFF8F5400), Hex(0xFF925500), Hex(0xFFFCFCFC)),
            new(Hex(0xFF302008), Hex(0xFF3F2700), Hex(0xFF4D3000), Hex(0xFF8F6424), Hex(0xFFFFC53D), Hex(0xFFFFD60A), Hex(0xFFFFCA16), Hex(0xFF211F26))),
    ];

    public static AccentPalette Resolve(string? key) =>
        Presets.FirstOrDefault(p => string.Equals(p.Key, key, StringComparison.OrdinalIgnoreCase)) ?? Presets[0];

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
