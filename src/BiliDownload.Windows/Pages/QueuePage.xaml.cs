using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using System.Diagnostics;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;
using BiliDownload_Windows.ViewModels;
using System.Collections.ObjectModel;
using BiliDownload_Windows.Services;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage : Page
{
    private bool completed;
    private readonly ObservableCollection<DownloadTaskViewModel> rows = new();
    private bool smoke;
    private bool selectionMode;
    private int refreshQueued;
    private CancellationTokenSource? noticeCts;

    public void ShowSmokeState(DownloadState state)
    {
        smoke = true;
        rows.Clear();
        var item = new MediaItem("video:smoke", "响应式界面验证：这是一条较长的视频标题，用于检查窄窗口中的文字换行和操作菜单", "第一部分  下载后可复制文件、打开文件夹或播放", "", MediaKind.Video, 1, "BV1xx411c7mD", 1, 0, 1, "https://www.bilibili.com/");
        var task = new DownloadTaskData(Guid.NewGuid(), item, 80, "", state, state == DownloadState.Completed ? 100 : 42,
            state == DownloadState.Failed ? "请求受限，可登录或稍后重试" : state.ToString(),
            FailureKind: state == DownloadState.Failed ? BiliErrorKind.RequestRestricted : null)
        {
            Transfer = state == DownloadState.Downloading ? new DownloadTelemetry(4.2 * 1024 * 1024, TimeSpan.FromSeconds(12)) : null
        };
        rows.Add(new(task));
        Empty.Visibility = Visibility.Collapsed;
        if (completed)
        {
            ActiveBadge.Visibility = Visibility.Collapsed;
            CompletedCountText.Text = $"已完成 {(state == DownloadState.Completed ? 1 : 0)}";
            BatchSelectButton.Visibility = state == DownloadState.Completed ? Visibility.Visible : Visibility.Collapsed;
        }
        else
        {
            ActiveBadge.Visibility = Visibility.Visible;
            ActiveCountText.Text = $"进行中 {(state is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging ? 1 : 0)}";
            CompletedCountText.Text = "队列 1";
            BatchSelectButton.Visibility = Visibility.Collapsed;
        }
    }

    public QueuePage()
    {
        InitializeComponent();
        Tasks.ItemsSource = rows;
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });
        Loaded += (_, _) => { App.Services.Queue.Changed += Refresh; Refresh(); };
        Unloaded += (_, _) => { App.Services.Queue.Changed -= Refresh; noticeCts?.Cancel(); };
        ActualThemeChanged += (_, _) => { foreach (var row in rows) row.RefreshTheme(); };
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        completed = e.Parameter as string == "completed";
        selectionMode = false;
        PageTitle.Text = completed ? "已完成" : "下载队列";
        EmptyTitle.Text = completed ? "暂无已完成内容" : "暂无下载任务";
        EmptySubtitle.Text = completed ? "内容下载并处理完成后，可在此批量管理、复制文件、打开目录或直接播放" : "未完成的下载任务会显示在这里，完成后自动归入「已完成」";
        UpdateBatchChrome();
        Refresh();
    }

    private void Refresh()
    {
        if (Interlocked.Exchange(ref refreshQueued, 1) != 0) return;
        if (!DispatcherQueue.TryEnqueue(RefreshRows)) Interlocked.Exchange(ref refreshQueued, 0);
    }

    private void RefreshRows()
    {
        Interlocked.Exchange(ref refreshQueued, 0);
        if (smoke) return;
        var all = App.Services.Queue.Snapshot();
        var items = all.Where(t => completed ? t.State == DownloadState.Completed : t.State != DownloadState.Completed).ToArray();

        if (completed)
        {
            ActiveBadge.Visibility = Visibility.Collapsed;
            CompletedCountText.Text = $"已完成 {items.Length}";
            BatchSelectButton.Visibility = items.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        else
        {
            ActiveBadge.Visibility = Visibility.Visible;
            ActiveCountText.Text = $"进行中 {items.Count(t => t.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging)}";
            CompletedCountText.Text = $"队列 {items.Length}";
            BatchSelectButton.Visibility = Visibility.Collapsed;
        }

        foreach (var row in rows.Where(r => items.All(i => i.Id != r.Data.Id)).ToArray())
        {
            row.SelectionChanged -= Row_SelectionChanged;
            rows.Remove(row);
        }
        for (var i = 0; i < items.Length; i++)
        {
            var row = rows.FirstOrDefault(r => r.Data.Id == items[i].Id);
            if (row == null)
            {
                row = new(items[i]);
                row.SelectionChanged += Row_SelectionChanged;
                row.SetSelectionMode(completed && selectionMode);
                rows.Insert(i, row);
            }
            else
            {
                row.Update(items[i]);
                row.SetSelectionMode(completed && selectionMode);
            }
        }
        Empty.Visibility = items.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
        if (completed && items.Length == 0 && selectionMode) selectionMode = false;
        UpdateBatchChrome();
    }

    private void Row_SelectionChanged(object? sender, EventArgs e) => UpdateBatchChrome();

    private void UpdateBatchChrome()
    {
        var wasVisible = BatchBar.Visibility == Visibility.Visible;
        if (!completed || !selectionMode)
        {
            if (wasVisible) UiMotion.AnimateHide(BatchBar, toOffsetY: -4, durationMs: 160);
            BatchSelectButton.Content = "批量选择";
            foreach (var row in rows) row.SetSelectionMode(false);
            return;
        }
        foreach (var row in rows) row.SetSelectionMode(true);
        if (!wasVisible) UiMotion.AnimateReveal(BatchBar, fromOffsetY: -6, durationMs: 200);
        BatchSelectButton.Content = "退出多选";
        var count = rows.Count(r => r.IsSelected);
        SelectedCountText.Text = $"已选 {count} 项";
        BatchCopyButton.IsEnabled = count > 0;
        BatchRemoveButton.IsEnabled = count > 0;
    }

    private void BatchSelect_Click(object sender, RoutedEventArgs e)
    {
        if (!completed || rows.Count == 0) return;
        selectionMode = !selectionMode;
        UpdateBatchChrome();
    }

    private void BatchExit_Click(object sender, RoutedEventArgs e)
    {
        selectionMode = false;
        UpdateBatchChrome();
    }

    private void SelectAll_Click(object sender, RoutedEventArgs e)
    {
        foreach (var row in rows) row.IsSelected = true;
    }

    private void SelectNone_Click(object sender, RoutedEventArgs e)
    {
        foreach (var row in rows) row.IsSelected = false;
    }

    private void Tasks_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (completed && selectionMode && e.ClickedItem is DownloadTaskViewModel row)
            row.IsSelected = !row.IsSelected;
    }

    private async void BatchCopy_Click(object sender, RoutedEventArgs e)
    {
        var selected = rows.Where(r => r.IsSelected).ToArray();
        if (selected.Length == 0) return;
        try
        {
            var files = new List<IStorageItem>();
            foreach (var row in selected)
            {
                if (row.Data.FilePath is { } path && File.Exists(path))
                    files.Add(await StorageFile.GetFileFromPathAsync(path));
            }
            if (files.Count == 0) throw new BiliException("所选条目找不到有效的本地文件。");
            var data = new DataPackage { RequestedOperation = DataPackageOperation.Copy };
            data.SetStorageItems(files);
            Clipboard.SetContent(data);
            Clipboard.Flush();
            Show($"已复制 {files.Count} 个文件。", InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "批量复制失败，请检查文件是否被移动或删除。", InfoBarSeverity.Warning);
        }
    }

    private async void BatchRemove_Click(object sender, RoutedEventArgs e)
    {
        var targets = rows.Where(r => r.IsSelected).Select(r => r.Data).ToArray();
        if (targets.Length == 0) return;
        await ConfirmRemoveAsync(targets);
    }

    private void GoHome_Click(object sender, RoutedEventArgs e) => App.Main.OpenHome();
    private static DownloadTaskData Item(object sender) => ((DownloadTaskViewModel)((FrameworkElement)sender).Tag).Data;
    private async void Pause_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Paused);
    private async void Resume_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Queued);
    private async void Cancel_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Canceled);

    private async Task Change(object sender, DownloadState state)
    {
        try { await App.Services.Queue.SetStateAsync(Item(sender).Id, state); }
        catch (Exception) { Show("无法更新任务状态，请重试。", InfoBarSeverity.Error); }
    }

    private async void Remove_Click(object sender, RoutedEventArgs e) => await ConfirmRemoveAsync([Item(sender)]);

    private async Task ConfirmRemoveAsync(IReadOnlyList<DownloadTaskData> targets)
    {
        var fileTargets = targets.Count(t => t.State == DownloadState.Completed && !string.IsNullOrWhiteSpace(t.FilePath) && File.Exists(t.FilePath));
        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(new TextBlock
        {
            Text = fileTargets > 0
                ? (targets.Count > 1 ? $"将移除选中的 {targets.Count} 条下载记录。" : "将移除此下载记录。")
                : "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。",
            TextWrapping = TextWrapping.Wrap,
        });
        CheckBox? deleteBox = null;
        if (fileTargets > 0)
        {
            deleteBox = new CheckBox
            {
                Content = fileTargets > 1 ? $"同时删除已下载的本地文件（{fileTargets} 个）" : "同时删除已下载的本地文件",
                IsChecked = false,
            };
            panel.Children.Add(deleteBox);
        }
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = targets.Count > 1 ? $"移除 {targets.Count} 条记录？" : "移除任务记录？",
            Content = panel,
            PrimaryButtonText = "移除",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return;

        var deleteFiles = deleteBox?.IsChecked == true;
        var fileFailures = 0;
        var failedAny = false;
        foreach (var target in targets)
        {
            try
            {
                await App.Services.Queue.RemoveAsync(target.Id, deleteFiles);
            }
            catch (BiliException)
            {
                fileFailures++;
            }
            catch
            {
                failedAny = true;
            }
        }
        if (selectionMode && targets.Count > 1)
        {
            selectionMode = false;
            UpdateBatchChrome();
        }
        if (failedAny) Show("部分记录移除失败，请重试。", InfoBarSeverity.Error);
        else if (fileFailures > 0) Show($"记录已移除，有 {fileFailures} 个本地文件正在使用或无权删除。", InfoBarSeverity.Warning);
        else if (deleteFiles && fileTargets > 0) Show("记录与所选本地文件已删除。", InfoBarSeverity.Success);
    }

    private async void YoutubeSettings_Click(object sender, RoutedEventArgs e)
    {
        var kind = Item(sender).FailureKind;
        if (kind is BiliErrorKind.XSession or BiliErrorKind.YoutubeSession)
        {
            var result = await WebLoginWindow.ShowAsync(kind == BiliErrorKind.XSession ? WebLoginPlatform.X : WebLoginPlatform.YouTube);
            if (result.Outcome == LoginOutcome.Success)
            {
                Show("登录成功，可点击「继续 / 重试」。", InfoBarSeverity.Success);
                Refresh();
            }
            else if (result.Outcome == LoginOutcome.Failed && result.Message != null)
            {
                Show(result.Message, InfoBarSeverity.Warning);
            }
        }
        else if (kind == BiliErrorKind.XComponent)
        {
            App.Main.OpenYoutubeSettings();
        }
        else
        {
            App.Main.OpenYoutubeSettings();
        }
    }

    private async void Login_Click(object sender, RoutedEventArgs e)
    {
        var result = Item(sender).FailureKind == BiliErrorKind.NeteaseSession
            ? await NeteaseLoginFlow.ShowAsync(XamlRoot)
            : await LoginFlow.ShowAsync(XamlRoot);
        if (result.Outcome == LoginOutcome.Success) Refresh();
        if (AuthRecovery.LoginMessage(result, forTask: true) is { } message) Show(message, result.Outcome == LoginOutcome.Success ? InfoBarSeverity.Success : InfoBarSeverity.Warning);
    }

    private void AudioSettings_Click(object sender, RoutedEventArgs e) => App.Main.OpenAudioSettings();

    private async void Reparse_Click(object sender, RoutedEventArgs e)
    {
        var task = Item(sender);
        await App.Main.ReparseAsync(task.Item.CanonicalPageUrl(), task.Item.X == null || task.AudioOutput != null);
    }

    private async void RedownloadOther_Click(object sender, RoutedEventArgs e)
    {
        var task = Item(sender);
        var item = task.Item;
        var isGif = item.X?.Kind == "gif";
        var canVideo = item.Netease == null && (item.X == null || item.X.Kind == "video");
        var canAudio = item.Netease != null || item.X == null || (item.X.Kind == "video" && item.X.HasAudio);

        var modeItems = new List<(string Key, string Label)>();
        if (isGif)
        {
            modeItems.Add(("mp4", "原始 MP4"));
            modeItems.Add(("gif", "动图 GIF"));
        }
        else
        {
            if (canVideo) modeItems.Add(("video", "视频"));
            if (canAudio)
            {
                modeItems.Add(("audio", "原音"));
                modeItems.Add(("mp3", "MP3"));
            }
        }

        var panel = new StackPanel { Spacing = 14, MinWidth = 380 };

        // Video preview header card
        var headerGrid = new Grid { ColumnSpacing = 12 };
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var coverBox = new Border
        {
            Width = 76,
            Height = 48,
            CornerRadius = new CornerRadius(8),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
        };
        var coverInner = new Grid();
        coverInner.Children.Add(new FontIcon { Glyph = "\uE714", FontSize = 16, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center });
        if (!string.IsNullOrWhiteSpace(item.Cover))
        {
            var normalized = item.Cover.StartsWith("//", StringComparison.Ordinal) ? "https:" + item.Cover : item.Cover;
            if (Uri.TryCreate(normalized, UriKind.Absolute, out var coverUri))
                coverInner.Children.Add(new Image { Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage(coverUri), Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill });
        }
        coverBox.Child = coverInner;
        headerGrid.Children.Add(coverBox);

        var titleStack = new StackPanel { Spacing = 3, VerticalAlignment = VerticalAlignment.Center };
        titleStack.Children.Add(new TextBlock
        {
            Text = item.Title,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap,
            MaxLines = 2,
        });
        var currentFormatLabel = task.AudioOutput != null
            ? task.AudioOutput.Summary
            : (item.X?.Kind == "gif" ? (item.X.ExportGif ? "动图 GIF" : "原始 MP4") : item.X?.Kind == "image" ? "图片" : item.X?.Kind == "markdown" ? "正文 Markdown" : "视频");
        titleStack.Children.Add(new TextBlock
        {
            Text = $"当前记录：{currentFormatLabel}",
            FontSize = 12,
            Opacity = 0.72,
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        Grid.SetColumn(titleStack, 1);
        headerGrid.Children.Add(titleStack);

        var headerCard = new Border
        {
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(10),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            Child = headerGrid,
        };
        panel.Children.Add(headerCard);

        var defaultKey = isGif
            ? (item.X?.ExportGif == true ? "mp4" : "gif")
            : (canVideo && canAudio ? (task.AudioOutput == null ? "audio" : "video") : modeItems.FirstOrDefault().Key ?? "direct");
        var selectedModeIdx = Math.Max(0, modeItems.FindIndex(m => m.Key == defaultKey));
        var selectedMp3Rate = 320;

        Border? modeSegBorder = null;
        Border? modePill = null;
        var modeButtons = new List<Button>();
        void UpdateModeSeg(bool animate)
        {
            if (modeSegBorder == null || modePill == null || modeButtons.Count == 0) return;
            var innerW = modeSegBorder.ActualWidth - 6;
            if (innerW > 12)
            {
                var w = (innerW - (modeButtons.Count - 1) * 2.0) / modeButtons.Count;
                UiMotion.AnimateSlidePill(modePill, selectedModeIdx * (w + 2.0), w, animate);
            }
            for (var i = 0; i < modeButtons.Count; i++)
            {
                modeButtons[i].FontWeight = i == selectedModeIdx ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
                modeButtons[i].Opacity = i == selectedModeIdx ? 1.0 : 0.72;
            }
        }

        if (modeItems.Count > 1)
        {
            var segGrid = new Grid();
            modePill = new Border
            {
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Stretch,
                CornerRadius = new CornerRadius(8),
                Background = Application.Current.Resources["SaltCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderThickness = new Thickness(1),
            };
            segGrid.Children.Add(modePill);

            var btnGrid = new Grid { ColumnSpacing = 2 };
            for (var i = 0; i < modeItems.Count; i++)
            {
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                var idx = i;
                var btn = new Button
                {
                    Content = modeItems[i].Label,
                    Style = Application.Current.Resources["SaltSegmentButtonStyle"] as Style,
                };
                Grid.SetColumn(btn, i);
                btnGrid.Children.Add(btn);
                modeButtons.Add(btn);
            }
            segGrid.Children.Add(btnGrid);
            modeSegBorder = new Border
            {
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(3),
                Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderThickness = new Thickness(1),
                Child = segGrid,
            };
            modeSegBorder.SizeChanged += (_, _) => UpdateModeSeg(animate: false);
            panel.Children.Add(modeSegBorder);
        }

        var loadingRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Visibility = Visibility.Collapsed };
        var spinner = new ProgressRing { Width = 18, Height = 18, IsActive = false };
        loadingRow.Children.Add(spinner);
        loadingRow.Children.Add(new TextBlock { Text = "正在获取可用画质 / 音轨…", VerticalAlignment = VerticalAlignment.Center });
        panel.Children.Add(loadingRow);

        var qualityBox = new ComboBox { Header = "选择画质", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };
        var trackBox = new ComboBox { Header = "选择音轨", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };

        // MP3 bitrate segmented control
        var bitrateHost = new StackPanel { Spacing = 6, Visibility = Visibility.Collapsed };
        bitrateHost.Children.Add(new TextBlock { Text = "MP3 码率", FontSize = 13, Opacity = 0.78 });
        var bitrateRates = new[] { 320, 192, 128 };
        var bitrateButtons = new List<Button>();
        var bitratePill = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Left,
            VerticalAlignment = VerticalAlignment.Stretch,
            CornerRadius = new CornerRadius(8),
            Background = Application.Current.Resources["SaltCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderThickness = new Thickness(1),
        };
        var bitrateSegGrid = new Grid();
        bitrateSegGrid.Children.Add(bitratePill);
        var bitrateBtnGrid = new Grid { ColumnSpacing = 2 };
        for (var i = 0; i < bitrateRates.Length; i++)
        {
            bitrateBtnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var btn = new Button
            {
                Content = $"{bitrateRates[i]} kb/s",
                Tag = bitrateRates[i],
                Style = Application.Current.Resources["SaltSegmentButtonStyle"] as Style,
            };
            Grid.SetColumn(btn, i);
            bitrateBtnGrid.Children.Add(btn);
            bitrateButtons.Add(btn);
        }
        bitrateSegGrid.Children.Add(bitrateBtnGrid);
        var bitrateSegBorder = new Border
        {
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(3),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderThickness = new Thickness(1),
            Child = bitrateSegGrid,
        };
        void UpdateBitrateSeg(bool animate)
        {
            var innerW = bitrateSegBorder.ActualWidth - 6;
            var idx = Math.Max(0, Array.IndexOf(bitrateRates, selectedMp3Rate));
            if (innerW > 12)
            {
                var w = (innerW - 4.0) / bitrateRates.Length;
                UiMotion.AnimateSlidePill(bitratePill, idx * (w + 2.0), w, animate);
            }
            for (var i = 0; i < bitrateButtons.Count; i++)
            {
                bitrateButtons[i].FontWeight = i == idx ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
                bitrateButtons[i].Opacity = i == idx ? 1.0 : 0.72;
            }
        }
        bitrateSegBorder.SizeChanged += (_, _) => UpdateBitrateSeg(animate: false);
        bitrateHost.Children.Add(bitrateSegBorder);

        var infoText = new TextBlock { FontSize = 12, TextWrapping = TextWrapping.Wrap, Opacity = 0.82 };
        panel.Children.Add(qualityBox);
        panel.Children.Add(bitrateHost);
        panel.Children.Add(trackBox);
        panel.Children.Add(infoText);

        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = "下载其他格式",
            Content = panel,
            PrimaryButtonText = "加入下载队列",
            SecondaryButtonText = "在解析页打开",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            IsPrimaryButtonEnabled = false,
        };

        IReadOnlyList<MediaVariant>? cachedVariants = null;
        IReadOnlyList<AudioTrack>? cachedTracks = null;
        IReadOnlyList<MediaVariant>? cachedNeteaseVariants = null;
        using var cts = new CancellationTokenSource();
        var requestSeq = 0;

        string CurrentKey() => modeItems.Count == 0 ? "direct" : modeItems[Math.Clamp(selectedModeIdx, 0, modeItems.Count - 1)].Key;
        int CurrentMp3Rate() => selectedMp3Rate;

        void UpdateSummary()
        {
            var key = CurrentKey();
            if (key == "video" && cachedVariants is { Count: > 0 } && qualityBox.SelectedIndex >= 0 && qualityBox.SelectedIndex < cachedVariants.Count)
            {
                var v = cachedVariants[qualityBox.SelectedIndex];
                infoText.Text = $"已选画质：{v.DisplayLabel}";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key is "audio" or "mp3" && cachedTracks is { Count: > 0 } && trackBox.SelectedIndex >= 0 && trackBox.SelectedIndex < cachedTracks.Count)
            {
                var output = new AudioOutput(cachedTracks[trackBox.SelectedIndex], key == "mp3" ? CurrentMp3Rate() : 0);
                infoText.Text = output.Summary;
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key is "mp4" or "gif")
            {
                infoText.Text = key == "gif" ? "将转换为循环 GIF 动图导出。" : "将保留原始 MP4 动图文件下载。";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key == "direct")
            {
                infoText.Text = "可直接重新加入下载队列，或在解析页重新解析整个帖子。";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = item.X?.Available != false;
            }
            else
            {
                dialog.IsPrimaryButtonEnabled = false;
            }
        }

        async Task RefreshModeAsync(bool initialOpen = false)
        {
            var seq = ++requestSeq;
            var key = CurrentKey();
            qualityBox.Visibility = Visibility.Collapsed;
            trackBox.Visibility = Visibility.Collapsed;
            UiMotion.SetVisibilityAnimated(bitrateHost, key == "mp3", offsetY: -4, revealMs: 190, hideMs: 120);
            if (key == "mp3") UpdateBitrateSeg(animate: false);
            dialog.IsPrimaryButtonEnabled = false;
            infoText.Text = "";

            if (initialOpen && !UiMotion.IsSmokeTest)
            {
                await Task.Delay(80);
                if (seq != requestSeq || cts.IsCancellationRequested) return;
            }

            if (key == "video")
            {
                if (cachedVariants == null)
                {
                    spinner.IsActive = true;
                    UiMotion.SetVisibilityAnimated(loadingRow, true, offsetY: 4, revealMs: 160);
                    try
                    {
                        var loaded = await App.Services.Media.GetVariantsAsync(item, cts.Token);
                        if (seq != requestSeq) return;
                        cachedVariants = loaded;
                        qualityBox.Items.Clear();
                        foreach (var v in cachedVariants) qualityBox.Items.Add(v.DisplayLabel);
                        var best = cachedVariants.Where(v => v.FormatId != null ? v.Height <= 1080 : v.Quality <= 80).MaxBy(v => v.Quality) ?? cachedVariants.FirstOrDefault();
                        qualityBox.SelectedIndex = best != null ? cachedVariants.ToList().IndexOf(best) : (cachedVariants.Count > 0 ? 0 : -1);
                    }
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex)
                    {
                        if (seq != requestSeq) return;
                        infoText.Text = ex is BiliException ? ex.Message : "无法获取画质，可点击「在解析页打开」。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                        return;
                    }
                    finally
                    {
                        if (seq == requestSeq)
                        {
                            spinner.IsActive = false;
                            loadingRow.Visibility = Visibility.Collapsed;
                        }
                    }
                }
                if (seq != requestSeq) return;
                if (cachedVariants.Count > 0) UiMotion.AnimateReveal(qualityBox, fromOffsetY: 6, durationMs: 200);
                else
                {
                    infoText.Text = "没有可用视频画质，可切换到音频。";
                    UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                }
            }
            else if (key is "audio" or "mp3")
            {
                if (cachedTracks == null)
                {
                    spinner.IsActive = true;
                    UiMotion.SetVisibilityAnimated(loadingRow, true, offsetY: 4, revealMs: 160);
                    try
                    {
                        IReadOnlyList<AudioTrack> loaded;
                        if (item.Netease != null)
                        {
                            cachedNeteaseVariants = NeteaseQuality.Variants(item);
                            loaded = cachedNeteaseVariants.Select(v => NeteaseQuality.TrackFor(item, v.Quality)).ToArray();
                        }
                        else
                        {
                            loaded = await App.Services.Media.AudioAsync(item, cts.Token);
                        }
                        if (seq != requestSeq) return;
                        cachedTracks = loaded;
                        trackBox.Items.Clear();
                        if (item.Netease != null && cachedNeteaseVariants != null)
                        {
                            trackBox.Header = "选择音质";
                            foreach (var v in cachedNeteaseVariants) trackBox.Items.Add(v.DisplayLabel);
                            var preferred = task.Quality > 0 ? task.Quality : NeteaseQuality.DefaultCode(item);
                            var preferredIndex = cachedNeteaseVariants.ToList().FindIndex(v => v.Quality == preferred);
                            trackBox.SelectedIndex = preferredIndex >= 0 ? preferredIndex : (cachedNeteaseVariants.Count > 0 ? 0 : -1);
                        }
                        else
                        {
                            foreach (var t in cachedTracks) trackBox.Items.Add(t.Label);
                            if (cachedTracks.Count > 0) trackBox.SelectedIndex = 0;
                        }
                    }
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex)
                    {
                        if (seq != requestSeq) return;
                        infoText.Text = ex is BiliException ? ex.Message : "无法获取音轨，可点击「在解析页打开」。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                        return;
                    }
                    finally
                    {
                        if (seq == requestSeq)
                        {
                            spinner.IsActive = false;
                            loadingRow.Visibility = Visibility.Collapsed;
                        }
                    }
                }
                if (seq != requestSeq) return;
                if (cachedTracks.Count > 1) UiMotion.AnimateReveal(trackBox, fromOffsetY: 6, durationMs: 200);
                if (cachedTracks.Count == 0)
                {
                    infoText.Text = "当前没有可用音轨。";
                    UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                }
            }
            UpdateSummary();
        }

        for (var i = 0; i < modeButtons.Count; i++)
        {
            var idx = i;
            modeButtons[i].Click += async (_, _) =>
            {
                if (selectedModeIdx == idx) return;
                selectedModeIdx = idx;
                UpdateModeSeg(animate: true);
                await RefreshModeAsync();
            };
        }
        foreach (var btn in bitrateButtons)
        {
            btn.Click += (_, _) =>
            {
                if (btn.Tag is int rate && selectedMp3Rate != rate)
                {
                    selectedMp3Rate = rate;
                    UpdateBitrateSeg(animate: true);
                    UpdateSummary();
                }
            };
        }
        qualityBox.SelectionChanged += (_, _) => UpdateSummary();
        trackBox.SelectionChanged += (_, _) => UpdateSummary();
        dialog.Opened += async (_, _) =>
        {
            UpdateModeSeg(animate: false);
            UpdateBitrateSeg(animate: false);
            await RefreshModeAsync(initialOpen: true);
        };

        var result = await DialogCoordinator.ShowAsync(dialog);
        cts.Cancel();

        if (result == ContentDialogResult.Secondary)
        {
            var url = item.CanonicalPageUrl();
            if (string.IsNullOrWhiteSpace(url))
            {
                Show("此记录缺少可解析的原始链接。", InfoBarSeverity.Warning);
                return;
            }
            await App.Main.ReparseAsync(url, CurrentKey() is "audio" or "mp3");
            return;
        }
        if (result != ContentDialogResult.Primary) return;

        try
        {
            var settings = App.Services.Settings;
            var key = CurrentKey();
            var targetItem = item;
            int quality = 0;
            string? formatId = null;
            AudioOutput? audio = null;
            string extension = item.X?.Extension ?? ".mp4";

            if (key == "video")
            {
                if (item.X == null) await MediaDownloader.CheckFfmpegAsync(App.Services.ResolveFfmpeg(), default);
                var v = cachedVariants![qualityBox.SelectedIndex];
                quality = v.Quality;
                formatId = v.FormatId;
                extension = item.X?.Extension ?? ".mp4";
            }
            else if (key is "audio" or "mp3")
            {
                audio = new AudioOutput(cachedTracks![trackBox.SelectedIndex], key == "mp3" ? CurrentMp3Rate() : 0);
                if (item.Netease != null && cachedNeteaseVariants != null && trackBox.SelectedIndex >= 0 && trackBox.SelectedIndex < cachedNeteaseVariants.Count)
                {
                    quality = cachedNeteaseVariants[trackBox.SelectedIndex].Quality;
                    if (audio.Mp3Kbps > 0) await AudioExporter.CheckAsync(App.Services.ResolveFfmpeg(), audio, default);
                }
                else
                {
                    await AudioExporter.CheckAsync(App.Services.ResolveFfmpeg(), audio, default);
                }
                formatId = audio.Track.Id;
                extension = audio.Extension;
            }
            else if (key is "mp4" or "gif" && item.X != null)
            {
                var asGif = key == "gif";
                if (asGif) await AudioExporter.CheckGifAsync(App.Services.ResolveFfmpeg(), default);
                targetItem = item with { X = item.X with { ExportGif = asGif } };
                extension = asGif ? ".gif" : ".mp4";
            }
            else
            {
                quality = task.Quality;
                formatId = task.FormatId;
                audio = task.AudioOutput;
                extension = audio?.Extension ?? item.X?.OutputExtension ?? ".mp4";
            }

            var dir = targetItem.X?.DirectoryUnder(settings.DownloadDirectory, settings.XSortByType, audio != null) ?? settings.DownloadDirectory;
            var fileName = FileNaming.Render(targetItem, settings.FileNameTemplate, null, extension);
            await App.Services.Queue.AddAsync([targetItem], quality, dir, new Dictionary<string, string> { [targetItem.Id] = fileName }, formatId, audio, allowCompletedDuplicate: true);
            Show("已加入下载队列", InfoBarSeverity.Success);
            if (completed) App.Main.OpenQueue();
        }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "无法加入下载队列，请重试。", InfoBarSeverity.Error);
        }
    }

    private async void Copy_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var file = await StorageFile.GetFileFromPathAsync(ExistingPath(sender));
            var data = new DataPackage { RequestedOperation = DataPackageOperation.Copy };
            data.SetStorageItems([file]); Clipboard.SetContent(data); Clipboard.Flush();
            Show("已复制文件。", InfoBarSeverity.Success);
        }
        catch (Exception ex) { Show(ex is BiliException ? ex.Message : "文件无法复制，请检查文件是否被移动或删除。", InfoBarSeverity.Warning); }
    }

    private void Folder_Click(object sender, RoutedEventArgs e)
    {
        try { var path = ExistingPath(sender); Process.Start(new ProcessStartInfo(Path.GetDirectoryName(path)!) { UseShellExecute = true }); }
        catch (Exception) { Show("完成下载后才能打开文件夹，请确认文件仍然存在。", InfoBarSeverity.Warning); }
    }

    private void Open_Click(object sender, RoutedEventArgs e)
    {
        try { Process.Start(new ProcessStartInfo(ExistingPath(sender)) { UseShellExecute = true }); }
        catch (Exception) { Show("暂时无法打开文件，请检查默认打开方式。", InfoBarSeverity.Warning); }
    }

    private static string ExistingPath(object sender)
    {
        var item = Item(sender);
        if (item.State != DownloadState.Completed || item.FilePath == null || !File.Exists(item.FilePath)) throw new BiliException("文件尚未下载完成，或文件已被移动、删除。");
        return item.FilePath;
    }

    private void Show(string text, InfoBarSeverity severity) =>
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions: false, noticeCts, c => noticeCts = c);
}
