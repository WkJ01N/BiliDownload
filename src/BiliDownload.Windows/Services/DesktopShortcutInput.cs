using System.Diagnostics.CodeAnalysis;
using BiliDownload.Core;
using Microsoft.UI.Input;
using Windows.System;
using Windows.UI.Core;

namespace BiliDownload_Windows.Services;

internal static class DesktopShortcutInput
{
    public static bool HasCtrlOrAlt => IsDown(VirtualKey.Control) || IsDown(VirtualKey.Menu);
    public static bool HasWindowsKey => IsDown(VirtualKey.LeftWindows) || IsDown(VirtualKey.RightWindows);
    public static bool HasModifiers => HasCtrlOrAlt || HasWindowsKey || IsDown(VirtualKey.Shift);

    public static bool IsModifier(VirtualKey key) => key is VirtualKey.Control or VirtualKey.Shift or VirtualKey.Menu or
        VirtualKey.LeftControl or VirtualKey.RightControl or VirtualKey.LeftShift or VirtualKey.RightShift or
        VirtualKey.LeftMenu or VirtualKey.RightMenu or VirtualKey.LeftWindows or VirtualKey.RightWindows;

    public static bool TryRead(VirtualKey key, [NotNullWhen(true)] out DesktopShortcut? shortcut)
    {
        shortcut = null;
        var ctrl = IsDown(VirtualKey.Control);
        var alt = IsDown(VirtualKey.Menu);
        if ((!ctrl && !alt) || HasWindowsKey || KeyName(key) is not { } name) return false;

        var modifiers = (ctrl ? "Ctrl+" : "") + (alt ? "Alt+" : "") + (IsDown(VirtualKey.Shift) ? "Shift+" : "");
        return DesktopShortcut.TryParse(modifiers + name, out shortcut);
    }

    private static bool IsDown(VirtualKey key) =>
        (InputKeyboardSource.GetKeyStateForCurrentThread(key) & CoreVirtualKeyStates.Down) != 0;

    private static string? KeyName(VirtualKey key) => key switch
    {
        >= VirtualKey.A and <= VirtualKey.Z or >= VirtualKey.Number0 and <= VirtualKey.Number9 => ((char)key).ToString(),
        >= VirtualKey.NumberPad0 and <= VirtualKey.NumberPad9 => ((char)('0' + (int)key - (int)VirtualKey.NumberPad0)).ToString(),
        >= VirtualKey.F1 and <= VirtualKey.F24 => $"F{(int)key - (int)VirtualKey.F1 + 1}",
        VirtualKey.Enter => "Enter",
        VirtualKey.Space => "Space",
        VirtualKey.Escape => "Escape",
        VirtualKey.Tab => "Tab",
        VirtualKey.Back => "Backspace",
        VirtualKey.Delete => "Delete",
        VirtualKey.Insert => "Insert",
        VirtualKey.Home => "Home",
        VirtualKey.End => "End",
        VirtualKey.PageUp => "PageUp",
        VirtualKey.PageDown => "PageDown",
        VirtualKey.Up => "Up",
        VirtualKey.Down => "Down",
        VirtualKey.Left => "Left",
        VirtualKey.Right => "Right",
        _ => null
    };
}
