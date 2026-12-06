using System.Diagnostics.CodeAnalysis;
using System.Globalization;

namespace BiliDownload.Core;

public enum DesktopShortcutAction { PasteAndParse, Parse, Download }

public sealed record DesktopShortcutConflict(DesktopShortcutAction FirstAction, DesktopShortcutAction SecondAction,
    DesktopShortcut Shortcut);

public sealed record DesktopShortcut
{
    public const string DefaultPasteAndParse = "Ctrl+Shift+V";
    public const string DefaultParse = "Ctrl+Enter";
    public const string DefaultDownload = "Ctrl+Shift+D";

    [Flags]
    private enum Modifier { None = 0, Ctrl = 1, Alt = 2, Shift = 4 }

    private readonly Modifier modifiers;
    public bool Ctrl => (modifiers & Modifier.Ctrl) != 0;
    public bool Alt => (modifiers & Modifier.Alt) != 0;
    public bool Shift => (modifiers & Modifier.Shift) != 0;
    public string Key { get; }

    private DesktopShortcut(Modifier modifiers, string key) => (this.modifiers, Key) = (modifiers, key);

    public static bool TryParse(string? text, [NotNullWhen(true)] out DesktopShortcut? shortcut)
    {
        shortcut = null;
        if (string.IsNullOrWhiteSpace(text)) return false;

        var parts = text.Split('+', StringSplitOptions.TrimEntries);
        if (parts.Length is < 2 or > 4) return false;

        var modifiers = Modifier.None;
        foreach (var token in parts.AsSpan(0, parts.Length - 1))
        {
            var modifier = token.ToUpperInvariant() switch
            {
                "CTRL" or "CONTROL" => Modifier.Ctrl,
                "ALT" => Modifier.Alt,
                "SHIFT" => Modifier.Shift,
                _ => Modifier.None
            };
            if (modifier == Modifier.None || (modifiers & modifier) != 0) return false;
            modifiers |= modifier;
        }

        if ((modifiers & (Modifier.Ctrl | Modifier.Alt)) == 0 || NormalizeKey(parts[^1]) is not { } key) return false;
        shortcut = new(modifiers, key);
        return true;
    }

    public static bool IsValid(string? text) => TryParse(text, out _);

    public static string? Normalize(string? text) => TryParse(text, out var shortcut) ? shortcut.ToString() : null;

    public override string ToString() => Format("+");

    public string FormatForDisplay() => Format(" + ");

    public static IReadOnlyList<DesktopShortcutConflict> FindConflicts(string? pasteAndParse, string? parse, string? download)
    {
        (DesktopShortcutAction Action, string? Text)[] bindings =
        [
            (DesktopShortcutAction.PasteAndParse, pasteAndParse),
            (DesktopShortcutAction.Parse, parse),
            (DesktopShortcutAction.Download, download)
        ];

        var conflicts = new List<DesktopShortcutConflict>();
        var previous = new List<(DesktopShortcutAction Action, DesktopShortcut Shortcut)>();
        foreach (var (action, text) in bindings)
        {
            if (!TryParse(text, out var shortcut)) continue;
            foreach (var binding in previous.Where(binding => binding.Shortcut == shortcut))
                conflicts.Add(new(binding.Action, action, shortcut));
            previous.Add((action, shortcut));
        }
        return conflicts;
    }

    private string Format(string separator) =>
        (Ctrl ? "Ctrl" + separator : "") + (Alt ? "Alt" + separator : "") + (Shift ? "Shift" + separator : "") + Key;

    private static string? NormalizeKey(string text)
    {
        var key = text.ToUpperInvariant();
        if (text.Length == 1 && char.IsAsciiLetterOrDigit(text[0])) return key;
        if (key.Length is 2 or 3 && key[0] == 'F' && key[1] != '0' &&
            int.TryParse(key.AsSpan(1), NumberStyles.None, CultureInfo.InvariantCulture, out var function) && function is >= 1 and <= 24)
            return key;

        return key switch
        {
            "ENTER" or "RETURN" => "Enter",
            "SPACE" or "SPACEBAR" => "Space",
            "ESC" or "ESCAPE" => "Escape",
            "TAB" => "Tab",
            "BACKSPACE" => "Backspace",
            "DELETE" or "DEL" => "Delete",
            "INSERT" or "INS" => "Insert",
            "HOME" => "Home",
            "END" => "End",
            "PAGEUP" or "PGUP" => "PageUp",
            "PAGEDOWN" or "PGDN" => "PageDown",
            "UP" => "Up",
            "DOWN" => "Down",
            "LEFT" => "Left",
            "RIGHT" => "Right",
            _ => null
        };
    }
}
