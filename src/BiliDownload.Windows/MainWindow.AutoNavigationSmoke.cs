using BiliDownload.Core;
using BiliDownload_Windows.Pages;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows;

public sealed partial class MainWindow
{
    private async Task<string> VerifyCachedHomeSettingsSmokeAsync()
    {
        var original = App.Services.Settings;
        try
        {
            OpenHome();
            var home = (HomePage)ContentFrame.Content;
            OpenSettings();
            var settings = (SettingsPage)ContentFrame.Content;
            var fabSwitch = (ToggleSwitch)settings.FindName("ShowHomeQuickFabSwitch");
            fabSwitch.IsOn = false;
            App.Services.SaveSettings(App.Services.Settings with { ShortcutParse = "Alt+Enter" });
            OpenHome();
            await Task.Delay(80);
            if (!ReferenceEquals(home, ContentFrame.Content) ||
                home.FindName("HomeQuickFab") is not Button { Visibility: Visibility.Collapsed } ||
                ToolTipService.GetToolTip((Button)home.FindName("ParseButton")) is not string tip || !tip.Contains("Alt + Enter"))
                throw new InvalidOperationException("The cached home page did not apply the changed FAB or shortcut setting.");
        }
        finally
        {
            App.Services.SaveSettings(original);
            OpenSettings();
        }
        return "Cached home checks passed: FAB visibility and the shortcut tooltip update when returning to the page.";
    }

    private async Task<string> VerifyAutomaticQueueNavigationSmokeAsync(SettingsPage settingsPage)
    {
        var original = App.Services.Settings;
        var queue = App.Services.Queue;
        var fixtures = new List<Guid>();
        try
        {
            if (settingsPage.FindName("AutoJumpQueueSwitch") is not ToggleSwitch queueSwitch ||
                settingsPage.FindName("AutoJumpCompletedSwitch") is not ToggleSwitch completedSwitch)
                throw new InvalidOperationException("The automatic navigation switches were not available.");
            queueSwitch.IsOn = completedSwitch.IsOn = true;
            if (!App.Services.Settings.AutoJumpToQueueOnDownload || !App.Services.Settings.AutoJumpToCompletedOnFinish)
                throw new InvalidOperationException("The automatic navigation switches did not save their values.");

            await CompleteLocalFixtureAsync();
            await Task.Delay(500);
            if (!ReferenceEquals(ContentFrame.Content, settingsPage))
                throw new InvalidOperationException("Completion interrupted the settings page.");

            OpenHome();
            var source = (Page)ContentFrame.Content;
            App.Services.SaveSettings(App.Services.Settings with { AutoJumpToQueueOnDownload = false });
            OnDownloadsQueued(source);
            if (!ReferenceEquals(ContentFrame.Content, source))
                throw new InvalidOperationException("Enqueuing navigated with the setting turned off.");

            var dialog = new ContentDialog { XamlRoot = Root.XamlRoot, Title = "自动跳转检查", CloseButtonText = "关闭" };
            var opened = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            dialog.Opened += (_, _) => opened.TrySetResult();
            var showing = DialogCoordinator.ShowAsync(dialog);
            try
            {
                await opened.Task.WaitAsync(TimeSpan.FromSeconds(3));
                await CompleteLocalFixtureAsync();
                await Task.Delay(500);
                if (!ReferenceEquals(ContentFrame.Content, source))
                    throw new InvalidOperationException("Completion interrupted an open dialog.");
            }
            finally { dialog.Hide(); await showing; }

            App.Services.SaveSettings(App.Services.Settings with { AutoJumpToQueueOnDownload = true });
            var completed = CompleteLocalFixtureAsync();
            OnDownloadsQueued(source);
            if (currentPageIndex != PageIndexForTag("queue"))
                throw new InvalidOperationException("Enqueuing did not open the queue.");

            await completed;
            var deadline = Environment.TickCount64 + 3000;
            while (currentPageIndex != PageIndexForTag("completed") && Environment.TickCount64 < deadline)
                await Task.Delay(40);
            if (currentPageIndex != PageIndexForTag("completed"))
                throw new InvalidOperationException("Completion did not open the completed page.");

            OpenHome();
            await CompleteLocalFixtureAsync();
            await Task.Delay(500);
            if (ContentFrame.Content is not HomePage)
                throw new InvalidOperationException("Nearby completions repeatedly navigated away from the user's page.");
        }
        finally
        {
            App.Services.SaveSettings(original);
            OpenSettings();
            foreach (var id in fixtures) await queue.RemoveAsync(id, deleteFile: true);
        }

        return "Automatic navigation checks passed: settings toggles, enqueue routing, real completions, debounce, and modal protection.";

        async Task CompleteLocalFixtureAsync()
        {
            var id = Guid.NewGuid().ToString("N");
            var item = new MediaItem($"x:{id}:doc", "自动跳转检查", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
                X: new(id, "fixture", "doc", "markdown", ".md", Markdown: "# 自动跳转检查"));
            var completion = new TaskCompletionSource<DownloadTaskData>(TaskCreationOptions.RunContinuationsAsynchronously);
            void OnCompleted(DownloadTaskData task)
            {
                if (task.Item.Id == item.Id) completion.TrySetResult(task);
            }
            queue.TaskCompleted += OnCompleted;
            try
            {
                if (await queue.EnqueueAsync([item], 0, original.DownloadDirectory) != 1)
                    throw new InvalidOperationException("The local navigation smoke task was not enqueued.");
                var task = await completion.Task.WaitAsync(TimeSpan.FromSeconds(5));
                fixtures.Add(task.Id);
            }
            finally { queue.TaskCompleted -= OnCompleted; }
        }
    }
}
