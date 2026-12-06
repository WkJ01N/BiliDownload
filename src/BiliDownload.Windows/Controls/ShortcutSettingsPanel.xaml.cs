using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Windows.System;

namespace BiliDownload_Windows.Controls;

public sealed partial class ShortcutSettingsPanel : UserControl
{
    private const string RecordingLabel = "录制中…";
    private Button? recordingButton;
    private IDisposable? recordingLease;
    private Window? recordingWindow;

    public ShortcutSettingsPanel()
    {
        InitializeComponent();
        Loaded += (_, _) => RefreshSettings();
        Unloaded += (_, _) => CancelCapture();
    }

    internal void RefreshSettings() => CancelCapture();

    internal void CancelCapture()
    {
        if (recordingWindow is { } window) window.Activated -= RecordingWindow_Activated;
        recordingWindow = null;
        recordingLease?.Dispose();
        recordingLease = null;
        recordingButton = null;
        UiMotion.SetVisibilityAnimated(RecordingPrompt, false);
        UiMotion.SetVisibilityAnimated(ShortcutError, false);

        var settings = App.Services.Settings;
        SetBindingLabel(PasteAndParseShortcut, DesktopShortcutAction.PasteAndParse, settings.ShortcutPasteAndParse);
        SetBindingLabel(ParseShortcut, DesktopShortcutAction.Parse, settings.ShortcutParse);
        SetBindingLabel(DownloadShortcut, DesktopShortcutAction.Download, settings.ShortcutDownload);
    }

    private void Shortcut_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button button) return;
        var wasRecording = ReferenceEquals(recordingButton, button);
        CancelCapture();
        if (wasRecording || !button.Focus(FocusState.Programmatic)) return;

        recordingButton = button;
        recordingLease = ShortcutRecording.Begin();
        recordingWindow = App.Main;
        if (recordingWindow is { } window) window.Activated += RecordingWindow_Activated;
        button.Content = RecordingLabel;
        AutomationProperties.SetName(button, $"{ActionLabel(ActionOf(button))}，{RecordingLabel}");
        UiMotion.SetVisibilityAnimated(RecordingPrompt, true);
        RecordingPrompt.StartBringIntoView(new BringIntoViewOptions { AnimationDesired = true });
    }

    private void Shortcut_LostFocus(object sender, RoutedEventArgs e)
    {
        if (ReferenceEquals(sender, recordingButton)) CancelCapture();
    }

    private void RecordingWindow_Activated(object sender, WindowActivatedEventArgs e)
    {
        if (e.WindowActivationState == WindowActivationState.Deactivated) CancelCapture();
    }

    private void Recording_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (recordingButton is not { } button) return;
        if (e.Key == VirtualKey.Tab && !DesktopShortcutInput.HasCtrlOrAlt) return;

        e.Handled = true;
        if (e.KeyStatus.WasKeyDown || DesktopShortcutInput.IsModifier(e.Key)) return;
        if (e.Key == VirtualKey.Escape && !DesktopShortcutInput.HasModifiers)
        {
            CancelCapture();
            return;
        }

        if (!DesktopShortcutInput.TryRead(e.Key, out var shortcut))
        {
            ShowError(DesktopShortcutInput.HasWindowsKey ? "不支持包含 Windows 键的组合。" :
                DesktopShortcutInput.HasCtrlOrAlt ? "请选用字母、数字、功能键或 Enter 等按键。" :
                "组合键须包含 Ctrl 或 Alt。");
            return;
        }

        var action = ActionOf(button);
        var binding = shortcut.ToString();
        var settings = App.Services.Settings;
        settings = action switch
        {
            DesktopShortcutAction.PasteAndParse => settings with { ShortcutPasteAndParse = binding },
            DesktopShortcutAction.Parse => settings with { ShortcutParse = binding },
            _ => settings with { ShortcutDownload = binding }
        };
        var conflict = DesktopShortcut.FindConflicts(settings.ShortcutPasteAndParse, settings.ShortcutParse, settings.ShortcutDownload)
            .FirstOrDefault(conflict => conflict.FirstAction == action || conflict.SecondAction == action);
        if (conflict is not null)
        {
            var other = conflict.FirstAction == action ? conflict.SecondAction : conflict.FirstAction;
            ShowError($"{shortcut.FormatForDisplay()} 已分配给「{ActionLabel(other)}」。");
            return;
        }

        SaveShortcuts(settings);
    }

    private void ResetShortcuts_Click(object sender, RoutedEventArgs e) => SaveShortcuts(App.Services.Settings with
    {
        ShortcutPasteAndParse = DesktopShortcut.DefaultPasteAndParse,
        ShortcutParse = DesktopShortcut.DefaultParse,
        ShortcutDownload = DesktopShortcut.DefaultDownload
    });

    private void SaveShortcuts(AppSettings settings)
    {
        try
        {
            if (settings != App.Services.Settings) App.Services.SaveSettings(settings);
            RefreshSettings();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or BiliException)
        {
            ShowError(ex is BiliException ? ex.Message : "快捷键保存失败，请检查本地目录权限。");
        }
    }

    private void ShowError(string message)
    {
        ShortcutError.Text = message;
        UiMotion.SetVisibilityAnimated(ShortcutError, true);
        ShortcutError.StartBringIntoView(new BringIntoViewOptions { AnimationDesired = true });
    }

    private static void SetBindingLabel(Button button, DesktopShortcutAction action, string? value)
    {
        var label = DesktopShortcut.TryParse(value, out var shortcut) ? shortcut.FormatForDisplay() : "未设置";
        button.Content = label;
        AutomationProperties.SetName(button, $"{ActionLabel(action)}，{label}");
    }

    private DesktopShortcutAction ActionOf(Button button) => ReferenceEquals(button, PasteAndParseShortcut)
        ? DesktopShortcutAction.PasteAndParse : ReferenceEquals(button, ParseShortcut)
            ? DesktopShortcutAction.Parse : DesktopShortcutAction.Download;

    private static string ActionLabel(DesktopShortcutAction action) => action switch
    {
        DesktopShortcutAction.PasteAndParse => "一键粘贴并解析",
        DesktopShortcutAction.Parse => "解析当前链接",
        _ => "下载当前选中项"
    };
}
