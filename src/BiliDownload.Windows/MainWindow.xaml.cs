using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using BiliDownload_Windows.Pages;
using BiliDownload_Windows.Services;
using Microsoft.UI;
using Microsoft.UI.Composition.SystemBackdrops;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Windows.ApplicationModel.DataTransfer;

namespace BiliDownload_Windows;

public sealed partial class MainWindow : Window
{
    private ClipboardWatcher? watcher;
    private TrayIcon? tray;
    private bool exiting;
    private bool allowClose, closePrompt, systemClosing, foreground;
    private Guid? pendingClipboard;
    private string? lastClipboard;
    private int clipboardRevision;
    private int dropRevision;
    private readonly DispatcherQueueTimer dragLeaveTimer;
    private readonly DispatcherQueueTimer completedNavigationTimer;
    private readonly DispatcherQueueTimer queueRefreshTimer;
    private readonly TaskbarProgress taskbarProgress;
    private int queueRefreshPending;
    private long queueRevision;
    private QueueSummary? queueSummary;
    private DownloadTaskData[] runningTasks = [];
    private readonly HashSet<Guid> pendingCompletedNavigation = new();
    private long suppressCompletedNavigationUntil;
    private DropPreview? dragPreview;
    private SystemLifetime? lifetime;
    private readonly Queue<ActivationRequest> activations = new();
    private bool processingActivation;
    public bool IsExiting => exiting;
    internal bool IsForeground => foreground;
    public bool IsTrayAvailable => tray?.IsAvailable == true;
    private bool expectCommands;
    private string[] expectedLabels = [];
    private readonly bool usingMica;
    private int currentPageIndex;
    private bool smokeMode;
    private bool expectResultSelection;
    private bool startupUpdateChecked;
    private CancellationTokenSource? startupUpdateCts;
    private CancellationTokenSource? updateNoticeCts;
    private AppUpdateCheckResult? startupUpdateResult;

    private NavigationTransitionInfo SlideTransitionTo(int targetIndex)
    {
        if (smokeMode) return new SuppressNavigationTransitionInfo();
        var effect = targetIndex >= currentPageIndex ? SlideNavigationTransitionEffect.FromRight : SlideNavigationTransitionEffect.FromLeft;
        return new SlideNavigationTransitionInfo { Effect = effect };
    }

    private static int PageIndexForTag(string? tag) => tag switch
    {
        "home" => 0,
        "queue" => 1,
        "completed" => 2,
        "settings" => 3,
        "recycle_bin" => 4,
        _ => 0
    };

    public MainWindow()
    {
        InitializeComponent();
        dragLeaveTimer = DispatcherQueue.CreateTimer();
        dragLeaveTimer.Interval = TimeSpan.FromMilliseconds(75);
        dragLeaveTimer.IsRepeating = false;
        dragLeaveTimer.Tick += (_, _) => ClearDropPreview();
        completedNavigationTimer = DispatcherQueue.CreateTimer();
        completedNavigationTimer.Interval = TimeSpan.FromMilliseconds(400);
        completedNavigationTimer.IsRepeating = false;
        completedNavigationTimer.Tick += (_, _) => NavigateAfterCompletion();
        // Editable controls can handle drag events before they reach the window's root.
        Root.AddHandler(UIElement.DragOverEvent, new DragEventHandler(Root_DragOver), true);
        Root.AddHandler(UIElement.DragLeaveEvent, new DragEventHandler(Root_DragLeave), true);
        Root.AddHandler(UIElement.DropEvent, new DragEventHandler(Root_Drop), true);
        UiMotion.EnableTapOutsideAnyTextInputUnfocus(Root);
        VersionBadgeText.Text = typeof(MainWindow).Assembly.GetName().Version?.ToString(3) ?? "0.5.2";
        TitleRegion.SizeChanged += (_, e) => VersionBadge.Visibility =
            e.NewSize.Width - TitleRegion.Padding.Left - TitleRegion.Padding.Right >= 176 ? Visibility.Visible : Visibility.Collapsed;
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(TitleRegion);
        AppWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Assets", "AppIcon.ico"));
        ResizeInitialWindow(this, 1180, 820);

        var isSmoke = Environment.GetCommandLineArgs().Any(a => a == "--smoke-test");
        smokeMode = isSmoke;
        UiMotion.IsSmokeTest = isSmoke;
        if (!isSmoke && MicaController.IsSupported())
        {
            SystemBackdrop = new MicaBackdrop();
            usingMica = true;
            Root.Background = new SolidColorBrush(Colors.Transparent);
        }

        ApplyTheme();
        Root.ActualThemeChanged += (_, _) => RefreshWindowTheme();
        Navigation.DisplayModeChanged += (_, _) => AdjustNavigationLayout();
        Root.Loaded += (_, _) =>
        {
            AdjustNavigationLayout();
            if (!smokeMode && !startupUpdateChecked)
            {
                startupUpdateChecked = true;
                _ = RunSilentStartupUpdateCheckAsync();
            }
        };
        if (ContentFrame.Content == null) NavigateToPage("home");

        var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(this);
        taskbarProgress = new(hwnd, DispatcherQueue);
        queueRefreshTimer = DispatcherQueue.CreateTimer();
        queueRefreshTimer.Interval = TimeSpan.FromMilliseconds(50);
        queueRefreshTimer.IsRepeating = false;
        queueRefreshTimer.Tick += RefreshQueue_OnTick;
        App.Services.Queue.Changed += ScheduleQueueRefresh;
        App.Services.Queue.TaskCompleted += Queue_TaskCompleted;
        RefreshQueue();

        tray = new(hwnd, RestoreWindow, () => _ = RequestExitAsync());
        tray.TaskbarButtonCreated += taskbarProgress.Restore;
        lifetime = new(hwnd, () => systemClosing = true,
            ending => { systemClosing = ending; if (ending) _ = RequestExitAsync(); });
        AppWindow.Closing += async (_, e) => {
            if (allowClose) return;
            e.Cancel = true;
            if (systemClosing) { await RequestExitAsync(); return; }
            if (exiting || closePrompt) return;
            closePrompt = true;
            try {
                var preference = App.Services.Settings.CloseBehavior;
                if (preference == "Exit") { await RequestExitAsync(); return; }
                if (preference == "Tray" && tray?.IsAvailable == true) { AppWindow.Hide(); return; }
                var remember = new CheckBox { Content = "记住我的选择" };
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetAutomationId(remember, "RememberCloseChoice");
                var panel = new StackPanel { Spacing = 12 };
                panel.Children.Add(new TextBlock { Text = "最小化到托盘后，下载会继续运行。退出应用将暂停未完成任务，下次可继续。", TextWrapping = TextWrapping.Wrap });
                panel.Children.Add(remember);
                var dialog = new ContentDialog { XamlRoot = Root.XamlRoot, Title = "关闭 BiliDownload",
                    Content = panel,
                    PrimaryButtonText = "最小化到托盘", SecondaryButtonText = "退出应用", CloseButtonText = "取消",
                    DefaultButton = ContentDialogButton.Primary };
                var result = await DialogCoordinator.ShowAsync(dialog);
                if (exiting) return;
                if (result == ContentDialogResult.Primary && tray?.IsAvailable != true)
                {
                    ShowMessage("托盘图标暂时不可用，窗口已保留。可以稍后重试或选择退出应用。");
                    return;
                }
                if (remember.IsChecked == true && result != ContentDialogResult.None) {
                    try { App.Services.SaveSettings(App.Services.Settings with { CloseBehavior = result == ContentDialogResult.Primary ? "Tray" : "Exit" }); }
                    catch { ShowMessage("关闭偏好保存失败，下次仍会询问。"); }
                    if (ContentFrame.Content is SettingsPage settingsPage) settingsPage.SyncClosePreference();
                }
                if (result == ContentDialogResult.Primary) {
                    if (tray?.IsAvailable == true) AppWindow.Hide();
                    else ShowMessage("托盘图标暂时不可用，窗口已保留。可以稍后重试或选择退出应用。");
                } else if (result == ContentDialogResult.Secondary) await RequestExitAsync();
            } finally { closePrompt = false; }
        };
        Activated += async (_, e) => {
            foreground = e.WindowActivationState != WindowActivationState.Deactivated;
            if (foreground && currentPageIndex == PageIndexForTag("queue")) taskbarProgress.AcknowledgeFailures();
            if (foreground && App.Services.Settings.DetectOnActivate) await CheckClipboardAsync(onActivation: true);
        };
        App.Services.ClipboardSettingsChanged += InvalidateClipboardChecks;
        try { watcher = new(hwnd, ClipboardChanged); }
        catch (InvalidOperationException) { ShowMessage("系统暂时无法监听剪贴板，仍可手动粘贴链接。"); }
        Closed += (_, _) =>
        {
            startupUpdateCts?.Cancel();
            startupUpdateCts?.Dispose();
            startupUpdateCts = null;
            updateNoticeCts?.Cancel();
            updateNoticeCts?.Dispose();
            updateNoticeCts = null;
            dragLeaveTimer.Stop();
            dragPreview?.Dispose();
            dragPreview = null;
            CancelCompletedNavigation();
            StopQueueUpdates();
            App.Services.ClipboardSettingsChanged -= InvalidateClipboardChecks;
            watcher?.Dispose();
            tray?.Dispose();
            lifetime?.Dispose();
        };
        if (App.Services.ClipboardMigrationNotice) ShowGlobalNotice(BehaviorNotice, BehaviorNoticeHost);
        if (App.Services.SettingsLoadWarning is { } warning) ShowMessage(warning);
    }

    private void ScheduleQueueRefresh()
    {
        // Keep the gate closed until the tick, even if the dispatcher is otherwise idle.
        if (Interlocked.CompareExchange(ref queueRefreshPending, 1, 0) != 0) return;
        if (!DispatcherQueue.TryEnqueue(() =>
        {
            if (queueRefreshPending == 1) queueRefreshTimer.Start();
        })) Interlocked.CompareExchange(ref queueRefreshPending, 0, 1);
    }

    private void RefreshQueue_OnTick(DispatcherQueueTimer sender, object args) => RefreshQueue();

    private void RefreshQueue()
    {
        if (Interlocked.CompareExchange(ref queueRefreshPending, 0, 1) < 0) return;
        var queue = App.Services.Queue;
        var page = ContentFrame.Content as QueuePage;
        var viewingQueue = foreground && currentPageIndex == PageIndexForTag("queue");
        if (queueSummary != null && queue.TryReadProgress(queueRevision, runningTasks))
        {
            var progress = queueSummary.WithProgress(runningTasks);
            taskbarProgress.Update(progress, viewingQueue);
            if (page is { IsLoaded: true }) page.RefreshProgress(runningTasks, progress);
            return;
        }
        var tasks = queue.Snapshot(out queueRevision);
        runningTasks = tasks.Where(task => task.State is DownloadState.Downloading or DownloadState.Merging).ToArray();
        var summary = queueSummary = QueueSummary.From(tasks);
        UpdateBadge(QueueBadge, summary.Running + summary.Waiting);
        UpdateBadge(CompletedBadge, summary.Completed);
        taskbarProgress.Update(summary, viewingQueue);
        if (page is { IsLoaded: true }) page.RefreshRows(tasks, summary);
    }

    private static void UpdateBadge(InfoBadge badge, int count)
    {
        if (badge.Value == count) return;
        badge.Value = count;
        badge.Visibility = count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void StopQueueUpdates()
    {
        if (Interlocked.Exchange(ref queueRefreshPending, -1) < 0) return;
        App.Services.Queue.Changed -= ScheduleQueueRefresh;
        App.Services.Queue.TaskCompleted -= Queue_TaskCompleted;
        queueRefreshTimer.Stop();
        queueRefreshTimer.Tick -= RefreshQueue_OnTick;
        if (tray != null) tray.TaskbarButtonCreated -= taskbarProgress.Restore;
        taskbarProgress.Dispose();
    }

    private static double WindowScale(Window window)
    {
        if (window.Content?.XamlRoot?.RasterizationScale is > 0 and var scale) return scale;
        var dpi = GetDpiForWindow(WinRT.Interop.WindowNative.GetWindowHandle(window));
        return dpi > 0 ? dpi / 96.0 : 1;
    }

    internal static void ResizeInitialWindow(Window window, double width, double height)
    {
        var scale = WindowScale(window);
        if (DisplayArea.GetFromWindowId(window.AppWindow.Id, DisplayAreaFallback.Nearest) is { WorkArea: { Width: > 0, Height: > 0 } work })
            scale = Math.Min(scale, Math.Min(work.Width * 0.9 / width, work.Height * 0.9 / height));
        window.AppWindow.Resize(new Windows.Graphics.SizeInt32((int)(width * scale), (int)(height * scale)));
    }

    private void AdjustNavigationLayout()
    {
        var isMinimal = Navigation.DisplayMode == NavigationViewDisplayMode.Minimal;
        TitlePaneButton.Visibility = isMinimal ? Visibility.Visible : Visibility.Collapsed;
        Navigation.IsPaneToggleButtonVisible = !isMinimal;
    }

    private void TitlePaneButton_Click(object sender, RoutedEventArgs e) => Navigation.IsPaneOpen = !Navigation.IsPaneOpen;

    public void ApplyTheme()
    {
        ThemeAccentHelper.ApplyAccent(App.Services.Settings.AccentColor);
        PreviewTheme(App.Services.Settings.Theme);
    }

    public void PreviewAccent(string accentKey)
    {
        ThemeAccentHelper.ApplyAccent(accentKey);
        RefreshWindowTheme();
    }

    public void PreviewTheme(string themeKey)
    {
        var target = themeKey switch { "Light" => ElementTheme.Light, "Dark" => ElementTheme.Dark, _ => ElementTheme.Default };
        if (Root.RequestedTheme != target) Root.RequestedTheme = target;
        RefreshWindowTheme();
    }

    private void RefreshWindowTheme()
    {
        ApplyTitleBarColors();
        switch (ContentFrame.Content)
        {
            case HomePage homePage: homePage.RefreshTheme(); break;
            case QueuePage queuePage: queuePage.RefreshTheme(); break;
            case SettingsPage settingsPage: settingsPage.RefreshTheme(); break;
        }
    }

    private void ApplyTitleBarColors()
    {
        var dictionary = Application.Current.Resources.MergedDictionaries.First(d => d.Source?.OriginalString.EndsWith("RadixTheme.xaml") == true);
        var theme = (ResourceDictionary)dictionary.ThemeDictionaries[Root.ActualTheme == ElementTheme.Light ? "Light" : "Default"];
        Windows.UI.Color Color(string key) => ((SolidColorBrush)theme[key]).Color;
        var bar = AppWindow.TitleBar;
        bar.ButtonForegroundColor = Color("TextFillColorPrimaryBrush");
        bar.ButtonInactiveForegroundColor = Color("TextFillColorSecondaryBrush");
        bar.ButtonBackgroundColor = bar.ButtonInactiveBackgroundColor = usingMica ? Colors.Transparent : Color("ApplicationPageBackgroundThemeBrush");
        bar.ButtonHoverBackgroundColor = Color("ControlFillColorSecondaryBrush");
        bar.ButtonPressedBackgroundColor = Color("ControlFillColorTertiaryBrush");
        bar.ButtonHoverForegroundColor = bar.ButtonPressedForegroundColor = Color("TextFillColorPrimaryBrush");
    }

    public void ExitApplication() => _ = RequestExitAsync();
    public async Task RequestExitAsync()
    {
        if (exiting) return; exiting = true;
        startupUpdateCts?.Cancel();
        updateNoticeCts?.Cancel();
        StopQueueUpdates();
        DialogCoordinator.DismissForExit();
        WebLoginWindow.CloseAll();
        (ContentFrame.Content as HomePage)?.CancelPending();
        watcher?.Dispose(); watcher = null;
        try { await App.Services.DisposeAsync(); }
        finally { tray?.Dispose(); tray = null; lifetime?.Dispose(); lifetime = null; App.ReleaseInstance(); allowClose = true; Close(); }
    }

    public void RestoreWindow()
    {
        if (exiting) return;
        AppWindow.Show();
        (AppWindow.Presenter as Microsoft.UI.Windowing.OverlappedPresenter)?.Restore();
        Activate(); SetForegroundWindow(WinRT.Interop.WindowNative.GetWindowHandle(this));
    }

    public void OpenHome()
    {
        Navigation.SelectedItem = Navigation.MenuItems.OfType<NavigationViewItem>().First(i => i.Tag as string == "home");
        NavigateToPage("home");
    }

    private static DataPackageOperation SupportedDropOperation(DragEventArgs args)
    {
        var data = args.DataView;
        var hasWebLink = data.Contains(StandardDataFormats.WebLink);
        var hasFiles = data.Contains(StandardDataFormats.StorageItems);
        var hasText = data.Contains(StandardDataFormats.Text);
        if (!hasWebLink && !hasFiles && !hasText)
            return DataPackageOperation.None;
        if ((args.AllowedOperations & DataPackageOperation.Copy) != 0) return DataPackageOperation.Copy;
        return hasWebLink || hasText && !hasFiles ? args.AllowedOperations & DataPackageOperation.Link : DataPackageOperation.None;
    }

    private static bool IsTextOnlyDragHandledByControl(DragEventArgs args)
    {
        if (!args.Handled) return false;
        var data = args.DataView;
        return !data.Contains(StandardDataFormats.StorageItems) && !data.Contains(StandardDataFormats.WebLink);
    }

    private void ClearDropPreview()
    {
        dragLeaveTimer.Stop();
        dragPreview?.Dispose();
        dragPreview = null;
        UiMotion.SetVisibilityAnimated(DropOverlay, false, offsetY: 0);
    }

    private void Root_DragLeave(object sender, DragEventArgs args)
    {
        // DragLeave also bubbles when crossing a child; the next DragOver keeps the overlay in place.
        if (dragPreview != null) dragLeaveTimer.Start();
    }

    private async void Root_DragOver(object sender, DragEventArgs args)
    {
        dragLeaveTimer.Stop();
        var operation = SupportedDropOperation(args);
        if (exiting || ToolboxDialog.IsOpen || IsTextOnlyDragHandledByControl(args) || operation == DataPackageOperation.None)
        {
            ClearDropPreview();
            return;
        }
        args.AcceptedOperation = operation;
        args.Handled = true;
        if (dragPreview != null)
        {
            if (dragPreview.Rejected) args.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        var preview = dragPreview = new DropPreview(allowText: true);
        try
        {
            DropHint.Text = args.DataView.Contains(StandardDataFormats.StorageItems) ? "正在识别文件…" : "正在识别链接…";
            UiMotion.SetVisibilityAnimated(DropOverlay, true, offsetY: 0);
            var content = await preview.StartAsync(args);
            if (dragPreview != preview || exiting) return;
            DropHint.Text = content.Hint(inToolbox: false);
            if (!content.IsSupported && !content.Files.HasFolders)
                UiMotion.SetVisibilityAnimated(DropOverlay, false, offsetY: 0);
        }
        catch (Exception)
        {
            if (dragPreview == preview) DropHint.Text = "无法读取拖入的内容";
        }
    }

    private async void Root_Drop(object sender, DragEventArgs args)
    {
        using var drop = dragPreview ?? new DropPreview(allowText: true);
        dragPreview = null;
        ClearDropPreview();
        if (exiting || ToolboxDialog.IsOpen || IsTextOnlyDragHandledByControl(args)) return;
        var operation = SupportedDropOperation(args);
        if (operation == DataPackageOperation.None) return;
        args.AcceptedOperation = operation;
        args.Handled = true;
        var revision = ++dropRevision;

        try
        {
            var content = await drop.ReadAsync(args);
            if (revision != dropRevision || exiting) return;
            if (!content.IsSupported)
            {
                ShowMessage(content.Files.HasFolders ? content.Files.Summary : "请拖入可解析的链接、.txt 链接文件或音频文件。");
                return;
            }

            await DialogCoordinator.WaitForIdleAsync();
            if (revision != dropRevision || exiting) return;
            OpenHome();
            if (ContentFrame.Content is not HomePage home) return;
            if (content.Text is { } text) await home.ParseDroppedTextAsync(text);
            else await home.ProcessDroppedFilesAsync(content.Files);
        }
        catch (Exception ex)
        {
            if (revision == dropRevision && !exiting)
                ShowMessage(ex is InvalidDataException ? ex.Message : "无法处理拖入的内容，请重新拖放或从链接解析页打开文件。");
        }
    }

    public void OpenXSettings() { OpenSettings(); (ContentFrame.Content as SettingsPage)?.SelectXAccount(); }
    public void OpenYoutubeSettings() { OpenSettings(); (ContentFrame.Content as SettingsPage)?.SelectYoutubeComponent(); }
    public void OpenNeteaseSettings() { OpenSettings(); (ContentFrame.Content as SettingsPage)?.SelectNeteaseAccount(); }
    public void OpenSettings()
    {
        Navigation.SelectedItem = Navigation.SettingsItem;
        NavigateToPage("settings");
    }
    public void OpenRecycleBin()
    {
        Navigation.SelectedItem = Navigation.SettingsItem;
        NavigateToPage("recycle_bin");
    }
    public void OpenAudioSettings() { OpenSettings(); (ContentFrame.Content as SettingsPage)?.SelectFullFfmpeg(); }
    public async Task ReparseAsync(string url, bool audio, bool forceRefresh = false)
    {
        OpenHome();
        await ((HomePage)ContentFrame.Content).ReparseAsync(url, audio, forceRefresh);
    }

    internal Task OpenImportedLinksAsync(IReadOnlyList<string> links)
    {
        OpenHome();
        return ((HomePage)ContentFrame.Content).ParseImportedLinksAsync(links);
    }

    public void OpenQueue()
    {
        Navigation.SelectedItem = Navigation.MenuItems.OfType<NavigationViewItem>().First(i => i.Tag as string == "queue");
        NavigateToPage("queue");
    }

    internal void OnDownloadsQueued(Page source)
    {
        if (App.Services.Settings.AutoJumpToQueueOnDownload && CanAutoNavigate() && ReferenceEquals(source, ContentFrame.Content))
            OpenQueue();
    }

    private bool CanAutoNavigate() => !exiting && !closePrompt && !DialogCoordinator.IsActive && ContentFrame.Content is not SettingsPage;

    private bool CanNavigateAfterCompletion() => App.Services.Settings.AutoJumpToCompletedOnFinish && CanAutoNavigate() &&
        currentPageIndex != PageIndexForTag("completed") && Environment.TickCount64 >= suppressCompletedNavigationUntil;

    private void Queue_TaskCompleted(DownloadTaskData task)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (!CanNavigateAfterCompletion()) return;
            pendingCompletedNavigation.Add(task.Id);
            if (!completedNavigationTimer.IsRunning) completedNavigationTimer.Start();
        });
    }

    private void NavigateAfterCompletion()
    {
        var shouldNavigate = pendingCompletedNavigation.Count > 0 && CanNavigateAfterCompletion() &&
            App.Services.Queue.Snapshot().Any(task => task.State == DownloadState.Completed && pendingCompletedNavigation.Contains(task.Id));
        pendingCompletedNavigation.Clear();
        if (!shouldNavigate) return;

        // Treat nearby completions as one jump even if the user immediately leaves the completed page.
        suppressCompletedNavigationUntil = Environment.TickCount64 + 2000;
        Navigation.SelectedItem = Navigation.MenuItems.OfType<NavigationViewItem>().First(i => i.Tag as string == "completed");
        NavigateToPage("completed");
    }

    private void CancelCompletedNavigation()
    {
        completedNavigationTimer.Stop();
        pendingCompletedNavigation.Clear();
    }

    public void EnqueueActivation(ActivationRequest request)
    {
        if (exiting) return;
        if (request.Action == "exit") { _ = RequestExitAsync(); return; }
        activations.Enqueue(request); if (!processingActivation) _ = ProcessActivationsAsync();
    }

    private async Task ProcessActivationsAsync()
    {
        processingActivation = true;
        try {
            while (activations.TryDequeue(out var activation) && !exiting) {
                if (activation.Action == "exit") { await RequestExitAsync(); break; }
                await DialogCoordinator.WaitForIdleAsync();
                if (exiting) break;
                RestoreWindow();
                if (activation.Action == "open") continue;
                try {
                    var request = activation.Id is { } id ? await Task.Run(() => App.Services.ClipboardRequests.Consume(id)) : null;
                    if (exiting) break;
                    if (request == null) { ShowMessage("此链接提示已处理或已超过 24 小时，请重新复制链接。"); continue; }
                    if (pendingClipboard == request.Id)
                    {
                        pendingClipboard = null;
                        if (ViewClipboardButton.Visibility == Visibility.Visible)
                            HideGlobalNotice(ClipboardNotice, ClipboardNoticeHost);
                    }
                    OpenHome();
                    await ((HomePage)ContentFrame.Content).OpenClipboardAsync(request, activation.Action == "notification");
                } catch (Exception) { ShowMessage("无法处理此通知，请重新复制链接，或手动粘贴后解析。"); }
            }
        } finally { processingActivation = false; }
    }

    public void ShowMessage(string message)
    {
        ViewClipboardButton.Visibility = Visibility.Collapsed;
        ClipboardNotice.Title = "提示";
        ClipboardNotice.Message = message;
        ShowGlobalNotice(ClipboardNotice, ClipboardNoticeHost);
    }

    private static void ShowGlobalNotice(InfoBar notice, Grid host)
    {
        notice.IsOpen = true;
        UiMotion.SetVisibilityAnimated(host, true);
    }

    private static void HideGlobalNotice(InfoBar notice, Grid host) =>
        UiMotion.AnimateHide(host, onHidden: () => notice.IsOpen = false);

    private void GlobalNotice_Closing(InfoBar sender, InfoBarClosingEventArgs args)
    {
        if (args.Reason != InfoBarCloseReason.CloseButton) return;
        args.Cancel = true;
        HideGlobalNotice(sender, sender == ClipboardNotice ? ClipboardNoticeHost : BehaviorNoticeHost);
    }

    private void DisableClipboard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            App.Services.SaveSettings(App.Services.Settings with { MonitorClipboard = false });
            HideGlobalNotice(BehaviorNotice, BehaviorNoticeHost);
        }
        catch (Exception ex) when (ex is BiliException or IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
            ShowMessage("无法关闭剪贴板监听，请检查设置文件的写入权限后重试。");
        }
    }

    public void ConfigureSmoke(int width, string page, string state, string theme = "Default")
    {
        smokeMode = true;
        expectResultSelection = page == "results";
        Root.RequestedTheme = theme switch { "Light" => ElementTheme.Light, "Dark" => ElementTheme.Dark, _ => ElementTheme.Default };
        ApplyTitleBarColors();
        var scale = WindowScale(this);
        AppWindow.Resize(new Windows.Graphics.SizeInt32((int)(width * scale), (int)(850 * scale)));
        if (page is "queue" or "completed")
        {
            expectCommands = true;
            expectedLabels = state switch {
                "Completed" => ["复制文件", "文件夹", "播放", "合成弹幕"],
                "Failed" => ["登录 B 站", "继续 / 重试", "取消"],
                "Paused" => ["继续 / 重试", "取消"],
                "Canceled" => [],
                _ => ["暂停", "取消"]
            };
            expectedLabels = expectedLabels.Concat(["其他格式", "移除记录"]).ToArray();
            Navigation.SelectedItem = Navigation.MenuItems.OfType<NavigationViewItem>().First(i => i.Tag as string == page);
            NavigateToPage(page);
            ((QueuePage)ContentFrame.Content).ShowSmokeState(Enum.Parse<BiliDownload.Core.DownloadState>(state));
        }
        else if (page == "settings")
        {
            OpenSettings();
        }
        else if (page is "home" or "results")
        {
            OpenHome();
            if (expectResultSelection) ((HomePage)ContentFrame.Content).ShowResultSmokeState();
        }
    }

    public async Task<string> VerifyCommandsAsync()
    {
        static IEnumerable<DependencyObject> Descendants(DependencyObject root)
        {
            for (var i = 0; i < Microsoft.UI.Xaml.Media.VisualTreeHelper.GetChildrenCount(root); i++)
            {
                var child = Microsoft.UI.Xaml.Media.VisualTreeHelper.GetChild(root, i); yield return child;
                foreach (var descendant in Descendants(child)) yield return descendant;
            }
        }
        static string ButtonLabel(Button btn)
        {
            if (btn.Content is string text && !string.IsNullOrWhiteSpace(text)) return text;
            var autoName = Microsoft.UI.Xaml.Automation.AutomationProperties.GetName(btn);
            if (!string.IsNullOrWhiteSpace(autoName)) return autoName;
            return string.Join("", Descendants(btn).OfType<TextBlock>().Select(t => t.Text)).Trim();
        }
        var details = new List<string> { $"Width={Root.ActualWidth}; DpiScale={Root.XamlRoot?.RasterizationScale}" };
        var bars = Descendants(Root).OfType<Controls.SaltWrapPanel>()
            .Where(p => Microsoft.UI.Xaml.Automation.AutomationProperties.GetAutomationId(p) == "TaskActionBar")
            .ToArray();
        if (expectCommands && bars.Length == 0) throw new InvalidOperationException("Expected task commands were not rendered.");
        await Task.Delay(120);
        var visible = bars.SelectMany(b => b.Children.OfType<Button>()).Where(b => b.Visibility == Visibility.Visible).ToArray();
        if (expectCommands && !expectedLabels.Order().SequenceEqual(visible.Select(ButtonLabel).Order()))
            throw new InvalidOperationException("Task command visibility does not match its state.");
        if (visible.Any(b => b.Tag is not BiliDownload_Windows.ViewModels.DownloadTaskViewModel))
            throw new InvalidOperationException("Command lost its task binding.");
        foreach (var bar in bars)
        {
            foreach (var button in bar.Children.OfType<Button>().Where(b => b.Visibility == Visibility.Visible))
            {
                var label = ButtonLabel(button);
                if (button.ActualWidth <= 0 || button.ActualHeight <= 0)
                    throw new InvalidOperationException("Command was not rendered: " + label);
                var position = button.TransformToVisual(bar).TransformPoint(new Windows.Foundation.Point(0, 0));
                if (position.X < -1 || position.X + button.ActualWidth > bar.ActualWidth + 1.5)
                    throw new InvalidOperationException("Clipped command: " + label);
                details.Add($"{label}: {button.ActualWidth:F0}x{button.ActualHeight:F0}@{position.X:F0},{position.Y:F0}");
            }
        }
        if (expectResultSelection) details.Add(await ((HomePage)ContentFrame.Content).VerifyResultSelectionSmokeAsync());
        if (expectCommands && ContentFrame.Content is QueuePage queuePage) details.Add(await queuePage.VerifyQueueSmokeAsync());
        if (ContentFrame.Content is SettingsPage settings)
        {
            details.Add(await VerifyShellSmokeAsync());
            details.Add(await taskbarProgress.VerifySmokeAsync());
            details.Add(await settings.VerifySettingsSmokeAsync());
            details.Add(await VerifyCachedHomeSettingsSmokeAsync());
            settings = (SettingsPage)ContentFrame.Content;
            details.Add(await VerifyAutomaticQueueNavigationSmokeAsync(settings));
        }
        return string.Join("\n", details);
    }

    private async Task<string> VerifyShellSmokeAsync()
    {
        var origin = Navigation.TransformToVisual(Root).TransformPoint(default);
        ViewClipboardButton.Visibility = Visibility.Visible;
        ShowMessage("通知布局检查");
        Root.UpdateLayout();
        if (ViewClipboardButton.Visibility != Visibility.Collapsed ||
            ClipboardNoticeHost.Visibility != Visibility.Visible ||
            Navigation.TransformToVisual(Root).TransformPoint(default) != origin)
            throw new InvalidOperationException("A generic notice changed the navigation layout or retained the clipboard action.");
        HideGlobalNotice(ClipboardNotice, ClipboardNoticeHost);

        var dictionary = Application.Current.Resources.MergedDictionaries.First(d => d.Source?.OriginalString.EndsWith("RadixTheme.xaml") == true);
        var light = Root.ActualTheme == ElementTheme.Light;
        var resources = (ResourceDictionary)dictionary.ThemeDictionaries[light ? "Light" : "Default"];
        const string brushKey = "ToggleButtonBackgroundChecked";
        var checkedBrush = (SolidColorBrush)resources[brushKey];
        var themeChanges = 0;
        var callback = Root.RegisterPropertyChangedCallback(FrameworkElement.RequestedThemeProperty, (_, _) => themeChanges++);
        try
        {
            foreach (var palette in ThemeAccentHelper.Presets)
            {
                PreviewAccent(palette.Key);
                if (!ReferenceEquals(checkedBrush, resources[brushKey]) || checkedBrush.Color != (light ? palette.Light : palette.Dark).Step9)
                    throw new InvalidOperationException("An accent preview did not update a shared brush in place.");
            }
            if (themeChanges != 0) throw new InvalidOperationException("Accent preview changed the requested theme.");
        }
        finally
        {
            Root.UnregisterPropertyChangedCallback(FrameworkElement.RequestedThemeProperty, callback);
            PreviewAccent(App.Services.Settings.AccentColor);
        }

        var smoke = UiMotion.IsSmokeTest;
        try
        {
            UiMotion.IsSmokeTest = false;
            UiMotion.SetVisibilityAnimated(DropOverlay, true, offsetY: 0);
            await Task.Delay(30);
            UiMotion.AnimateHide(DropOverlay, toOffsetY: 0);
            await Task.Delay(30);
            UiMotion.SetVisibilityAnimated(DropOverlay, true, offsetY: 0);
            await Task.Delay(240);
            if (DropOverlay.Visibility != Visibility.Visible || DropOverlay.Opacity < 0.99)
                throw new InvalidOperationException("A stale hide animation interrupted the latest reveal.");
        }
        finally
        {
            UiMotion.IsSmokeTest = smoke;
            UiMotion.AnimateHide(DropOverlay, durationMs: 0);
        }
        return "Shell checks passed: notice overlay, in-place accent preview, and interrupted visibility animation.";
    }

    public async Task CaptureAsync(string path)
    {
        var bitmap = new Microsoft.UI.Xaml.Media.Imaging.RenderTargetBitmap();
        await bitmap.RenderAsync(Root);
        var buffer = await bitmap.GetPixelsAsync();
        using var stream = new Windows.Storage.Streams.InMemoryRandomAccessStream();
        var encoder = await Windows.Graphics.Imaging.BitmapEncoder.CreateAsync(Windows.Graphics.Imaging.BitmapEncoder.PngEncoderId, stream);
        var bytes = System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions.ToArray(buffer);
        encoder.SetPixelData(Windows.Graphics.Imaging.BitmapPixelFormat.Bgra8, Windows.Graphics.Imaging.BitmapAlphaMode.Premultiplied,
            (uint)bitmap.PixelWidth, (uint)bitmap.PixelHeight, 96, 96, bytes);
        await encoder.FlushAsync();
        using var input = System.IO.WindowsRuntimeStreamExtensions.AsStreamForRead(stream);
        input.Position = 0; using var file = File.Create(path); await input.CopyToAsync(file);
    }

    private void Navigation_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (ContentFrame == null) return;
        if (args.IsSettingsSelected) NavigateToPage("settings");
        else if (args.SelectedItem is NavigationViewItem { Tag: string tag }) NavigateToPage(tag);
    }

    private void NavigateToPage(string tag)
    {
        var targetIndex = PageIndexForTag(tag);
        var targetType = tag switch
        {
            "home" => typeof(HomePage),
            "settings" => typeof(SettingsPage),
            "recycle_bin" => typeof(RecycleBinPage),
            _ => typeof(QueuePage)
        };
        if (currentPageIndex == targetIndex && ContentFrame.Content?.GetType() == targetType) return;
        if (ContentFrame.Navigate(targetType, tag, SlideTransitionTo(targetIndex)))
        {
            currentPageIndex = targetIndex;
            if (tag == "queue") taskbarProgress.AcknowledgeFailures();
            CancelCompletedNavigation();
        }
    }

    private void InvalidateClipboardChecks()
    {
        ++clipboardRevision;
        ClearClipboardSuggestion();
        (ContentFrame.Content as SettingsPage)?.SyncClipboardSettings();
    }

    private void ClearClipboardSuggestion()
    {
        lastClipboard = null;
        pendingClipboard = null;
        if (ViewClipboardButton.Visibility == Visibility.Visible) HideGlobalNotice(ClipboardNotice, ClipboardNoticeHost);
    }

    private void ClipboardChanged()
    {
        if (exiting || !App.Services.Settings.MonitorClipboard) return;
        var revision = clipboardRevision;
        DispatcherQueue.TryEnqueue(async () =>
        {
            if (revision == clipboardRevision) await CheckClipboardAsync();
        });
    }

    public async Task CheckClipboardAsync(bool onActivation = false)
    {
        // The two triggers have independent opt-ins. A queued change never inherits activation permission.
        bool Enabled() => !exiting && (onActivation
            ? foreground && App.Services.Settings.DetectOnActivate
            : App.Services.Settings.MonitorClipboard);
        if (!Enabled()) return;
        var revision = ++clipboardRevision;
        bool Current() => revision == clipboardRevision && Enabled();
        try
        {
            await Task.Delay(120);
            if (!Current()) return;
            var content = Clipboard.GetContent();
            if (!content.Contains(StandardDataFormats.Text)) { ClearClipboardSuggestion(); return; }
            if (!Current()) return;
            var text = await content.GetTextAsync();
            if (!Current()) return;
            if (text.Length > ClipboardPolicy.MaxAutomaticText) { ClearClipboardSuggestion(); return; }
            var links = await Task.Run(() => ClipboardPolicy.Links(text));
            var signature = string.Join('\n', links);
            if (signature == lastClipboard || !Current()) return;
            if (links.Length == 0) { ClearClipboardSuggestion(); return; }
            if (pendingClipboard != null) ClearClipboardSuggestion();
            var request = await Task.Run(() => App.Services.ClipboardRequests.Create(links));
            if (!Current())
            {
                await Task.Run(() => App.Services.ClipboardRequests.Consume(request.Id));
                return;
            }
            pendingClipboard = request.Id;
            lastClipboard = signature;
            ClipboardNotice.Title = "发现可下载链接";
            ClipboardNotice.Message = "";
            ViewClipboardButton.Visibility = Visibility.Visible;
            ShowGlobalNotice(ClipboardNotice, ClipboardNoticeHost);
            if (!foreground && App.Services.Settings.MonitorClipboard) App.Services.Notifications.Show(request);
        }
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or InvalidOperationException or IOException or UnauthorizedAccessException) { }
    }

    [System.Runtime.InteropServices.DllImport("user32.dll")] private static extern bool SetForegroundWindow(nint window);
    [System.Runtime.InteropServices.DllImport("user32.dll")] private static extern uint GetDpiForWindow(nint window);
    private void ViewClipboard_Click(object sender, RoutedEventArgs e)
    {
        if (pendingClipboard is { } id) EnqueueActivation(new("preview", id));
    }

    private async Task RunSilentStartupUpdateCheckAsync()
    {
        var cts = new CancellationTokenSource();
        startupUpdateCts = cts;
        try
        {
            await Task.Delay(1200, cts.Token);
            if (exiting) return;
            var currentVersion = typeof(MainWindow).Assembly.GetName().Version?.ToString(3) ?? "0.5.5";
            var result = await AppUpdateChecker.CheckAsync(
                currentVersion,
                () => App.Services.Settings.EffectiveNetwork,
                cts.Token);
            if (exiting || cts.IsCancellationRequested) return;
            var prompt = AppUpdatePromptPolicy.ShouldShowStartupBanner(result, App.Services.Settings.DismissedUpdateVersion);
            if (prompt == null) return;
            startupUpdateResult = result;
            ShowStartupUpdateBanner(result);
        }
        catch (Exception)
        {
            // Silent on startup failure, cancellation, or timeout.
        }
        finally
        {
            if (ReferenceEquals(startupUpdateCts, cts)) startupUpdateCts = null;
            cts.Dispose();
        }
    }

    private async void ShowStartupUpdateBanner(AppUpdateCheckResult result)
    {
        updateNoticeCts?.Cancel();
        updateNoticeCts?.Dispose();
        var cts = new CancellationTokenSource();
        updateNoticeCts = cts;

        UpdateNotice.Title = $"发现新版本 v{result.Latest.Version}";
        UpdateNotice.Message = "点击查看更新详情并在应用内下载安装";
        UpdateNotice.Severity = InfoBarSeverity.Informational;
        UpdateNotice.IsOpen = true;

        if (Application.Current.Resources.TryGetValue("AccentFillColorDefaultBrush", out var brushObj) && brushObj is Brush brush)
            UpdateNoticeProgress.Background = brush;
        UpdateNoticeProgress.Visibility = Visibility.Visible;
        UpdateNoticeProgress.Opacity = 0.22;
        UpdateNoticeProgress.RenderTransformOrigin = new Windows.Foundation.Point(0, 0.5);
        var scale = UpdateNoticeProgress.RenderTransform as ScaleTransform ?? new ScaleTransform();
        scale.ScaleX = 1;
        scale.ScaleY = 1;
        UpdateNoticeProgress.RenderTransform = scale;

        UiMotion.SetVisibilityAnimated(UpdateNoticeHost, true);

        const int durationMs = 5500;
        var storyboard = new Storyboard();
        var countdown = new DoubleAnimation { From = 1, To = 0, Duration = TimeSpan.FromMilliseconds(durationMs) };
        Storyboard.SetTarget(countdown, scale);
        Storyboard.SetTargetProperty(countdown, nameof(ScaleTransform.ScaleX));
        storyboard.Children.Add(countdown);
        storyboard.Begin();

        try
        {
            await Task.Delay(durationMs, cts.Token);
            if (exiting || cts.IsCancellationRequested || !UpdateNotice.IsOpen) return;
            PersistDismissedUpdateVersion(result.Latest.Version);
            DismissStartupUpdateBannerVisual();
        }
        catch (OperationCanceledException)
        {
            // Cancelled by user action or app exit; app exit leaves DismissedUpdateVersion untouched.
        }
        finally
        {
            storyboard.Stop();
            if (ReferenceEquals(updateNoticeCts, cts)) updateNoticeCts = null;
            cts.Dispose();
        }
    }

    private void DismissStartupUpdateBannerVisual()
    {
        UpdateNoticeProgress.Visibility = Visibility.Collapsed;
        UiMotion.AnimateHide(UpdateNoticeHost, onHidden: () =>
        {
            try { UpdateNotice.IsOpen = false; }
            catch (Exception) { }
        });
    }

    private void PersistDismissedUpdateVersion(string version)
    {
        var normalized = AppUpdateChecker.NormalizeVersion(version);
        if (string.IsNullOrEmpty(normalized)) return;
        var current = App.Services.Settings;
        if (string.Equals(AppUpdateChecker.NormalizeVersion(current.DismissedUpdateVersion), normalized, StringComparison.OrdinalIgnoreCase))
            return;
        try { App.Services.SaveSettings(current with { DismissedUpdateVersion = normalized }); }
        catch (Exception) { }
    }

    private void UpdateNotice_Closing(InfoBar sender, InfoBarClosingEventArgs args)
    {
        if (args.Reason != InfoBarCloseReason.CloseButton) return;
        args.Cancel = true;
        updateNoticeCts?.Cancel();
        if (startupUpdateResult is { } result)
            PersistDismissedUpdateVersion(result.Latest.Version);
        DismissStartupUpdateBannerVisual();
    }

    internal Task RequestExitForUpdateAsync() => RequestExitAsync();

    private async void ViewUpdate_Click(object sender, RoutedEventArgs e)
    {
        updateNoticeCts?.Cancel();
        var result = startupUpdateResult;
        if (result != null) PersistDismissedUpdateVersion(result.Latest.Version);
        DismissStartupUpdateBannerVisual();
        if (result != null && Root.XamlRoot is { } root)
            await SettingsPage.ShowAppUpdateDialogAsync(root, result);
    }
}
