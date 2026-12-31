using BiliDownload.Core;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.Web.WebView2.Core;
using System.Diagnostics;
using Windows.Storage.Pickers;

namespace BiliDownload_Windows.Services;

public enum WebLoginPlatform
{
    YouTube, X, Netease, Douyin, Xiaohongshu, Instagram, Pixiv,
    Osu, NicoNico, Facebook, TikTok, Twitch, Reddit, Bandcamp,
}

public sealed class WebLoginWindow : Window
{
    // All callers and Window.Closed run on the application's UI dispatcher.
    private static readonly Dictionary<WebLoginPlatform, WebLoginWindow> ActiveWindows = [];
    private const string NeteaseOrigin = "https://music.163.com";
    private const string DouyinLoginUrl = "https://www.douyin.com/user/self";
    private const string XhsLoginUrl = "https://www.xiaohongshu.com/explore";
    private const string NeteasePrompt = "请在网页点击「登录」，扫码或用手机号登录，再点击「完成登录」。";
    private readonly WebLoginPlatform platform;
    private readonly bool verifyMode;
    private readonly string? customTargetUrl;
    private readonly long neteaseGeneration;
    private readonly string tempProfileDir;
    private readonly string neteasePrompt;
    private readonly TaskCompletionSource<LoginResult> tcs = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly WebView2 webView = new();
    private readonly TextBlock statusText = new() { VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly ProgressBar progressBar = new() { IsIndeterminate = true, Height = 2, Visibility = Visibility.Collapsed };
    private readonly Button completeButton = new() { Content = "完成登录", IsEnabled = false, Style = (Style)Application.Current.Resources["SaltPillAccentButtonStyle"] };
    private readonly Button cancelButton = new() { Content = "取消", Style = (Style)Application.Current.Resources["SaltTonalButtonStyle"] };
    private readonly Border googleNoticeBanner = new() { Visibility = Visibility.Collapsed };
    private readonly Grid root = new();
    private CoreWebView2Environment? webEnv;
    private readonly List<Window> popupWindows = [];
    private bool finished;
    private bool initialized;
    private bool refreshing;
    private string? attemptedNeteaseHeader;
    private VerifiedNeteaseSession? verifiedNeteaseSession;
    private CancellationTokenSource? neteaseValidation;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? pollTimer;

    private sealed record VerifiedNeteaseSession(string BrowserHeader, string CookieHeader, string Nickname, long UserId);

    public static Task<LoginResult> ShowAsync(
        WebLoginPlatform platform,
        string? neteaseFallbackReason = null,
        bool verifyMode = false,
        string? targetUrl = null)
    {
        if (App.Main.IsExiting) return Task.FromResult(new LoginResult(LoginOutcome.Canceled));
        WebLoginWindow? window = null;
        try
        {
            if (ActiveWindows.TryGetValue(platform, out window))
            {
                if (!window.NeteaseSessionChanged && window.verifyMode == verifyMode)
                {
                    if (window.AppWindow.Presenter is OverlappedPresenter { State: OverlappedPresenterState.Minimized } presenter)
                        presenter.Restore();
                    window.Activate();
                    return window.tcs.Task;
                }
                window.CloseWithResult(new(LoginOutcome.Canceled));
            }
            window = new WebLoginWindow(platform, neteaseFallbackReason, verifyMode, targetUrl);
            ActiveWindows.Add(platform, window);
            window.Activate();
            if (!window.finished) _ = window.InitializeAsync();
            return window.tcs.Task;
        }
        catch (Exception)
        {
            var failure = new LoginResult(LoginOutcome.Failed, BrowserUnavailable(platform));
            window?.CloseWithResult(failure);
            return Task.FromResult(failure);
        }
    }

    internal static void CloseAll()
    {
        foreach (var window in ActiveWindows.Values.ToArray()) window.CloseWithResult(new(LoginOutcome.Canceled));
    }

    private bool NeteaseSessionChanged => platform == WebLoginPlatform.Netease &&
        App.Services.Netease.SessionGeneration != neteaseGeneration;

    private WebLoginWindow(WebLoginPlatform platform, string? neteaseFallbackReason, bool verifyMode = false, string? targetUrl = null)
    {
        this.platform = platform;
        this.verifyMode = verifyMode;
        this.customTargetUrl = targetUrl;
        if (verifyMode) completeButton.Content = "完成验证";
        neteaseGeneration = App.Services.Netease.SessionGeneration;
        neteasePrompt = string.IsNullOrWhiteSpace(neteaseFallbackReason) ? NeteasePrompt : $"{neteaseFallbackReason} {NeteasePrompt}";
        tempProfileDir = Path.Combine(Path.GetTempPath(), "BiliDownload-WebLogin-" + Guid.NewGuid().ToString("N"));
        Title = platform switch
        {
            WebLoginPlatform.X => "登录 X",
            WebLoginPlatform.Netease => "登录网易云音乐",
            WebLoginPlatform.Douyin => "登录抖音",
            WebLoginPlatform.Xiaohongshu => "登录小红书",
            WebLoginPlatform.Instagram => "登录 Instagram",
            WebLoginPlatform.Pixiv => "登录 Pixiv",
            WebLoginPlatform.Osu => "登录 osu!",
            WebLoginPlatform.NicoNico => "登录 NicoNico",
            WebLoginPlatform.Facebook => "登录 Facebook",
            WebLoginPlatform.TikTok => "登录 TikTok",
            WebLoginPlatform.Twitch => "登录 Twitch",
            WebLoginPlatform.Reddit => "登录 Reddit",
            WebLoginPlatform.Bandcamp => verifyMode ? "Bandcamp 人机验证" : "登录 Bandcamp",
            _ => "登录 YouTube"
        };
        AppWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Assets", "AppIcon.ico"));
        var (initialW, initialH) = platform is WebLoginPlatform.Douyin or WebLoginPlatform.Xiaohongshu
            ? (1160, 760)
            : (960, 740);
        MainWindow.ResizeInitialWindow(this, initialW, initialH);

        if (App.Main?.Content is FrameworkElement mainRoot)
            root.RequestedTheme = mainRoot.RequestedTheme;

        root.Background = (Brush)Application.Current.Resources["SaltCanvasBackgroundBrush"];
        root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        var header = new Border
        {
            Padding = new Thickness(16, 12, 16, 12),
            Background = (Brush)Application.Current.Resources["SaltCardBackgroundBrush"],
            BorderBrush = (Brush)Application.Current.Resources["CardStrokeColorDefaultBrush"],
            BorderThickness = new Thickness(0, 0, 0, 1),
        };
        var headerGrid = new Grid { ColumnSpacing = 12 };
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        statusText.Text = platform switch
        {
            WebLoginPlatform.X => "请在下方网页登录 X，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Netease => neteasePrompt,
            WebLoginPlatform.Douyin => "请在下方网页完成抖音登录或风控验证，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Xiaohongshu => "请在下方网页登录小红书，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Instagram => "请在下方网页登录 Instagram，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Pixiv => "请在下方网页登录 Pixiv，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Osu => "请在下方网页登录 osu!，完成后点击右侧「完成登录」。",
            WebLoginPlatform.NicoNico => "请在下方网页登录 NicoNico，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Facebook => "请在下方网页登录 Facebook，完成后点击右侧「完成登录」。",
            WebLoginPlatform.TikTok => "请在下方网页登录 TikTok，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Twitch => "请在下方网页登录 Twitch，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Reddit => "请在下方网页登录 Reddit，完成后点击右侧「完成登录」。",
            WebLoginPlatform.Bandcamp => verifyMode
                ? "请在下方网页手动通过人机验证，页面正常显示后点击右侧「完成验证」。"
                : "请在下方网页登录 Bandcamp，完成后点击右侧「完成登录」。",
            _ => "请在下方网页登录 Google / YouTube，完成后点击右侧「完成登录」。"
        };
        headerGrid.Children.Add(statusText);

        var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        cancelButton.Click += (_, _) => CloseWithResult(new(LoginOutcome.Canceled));
        completeButton.Click += async (_, _) => await CompleteLoginAsync();
        actions.Children.Add(cancelButton);
        actions.Children.Add(completeButton);
        Grid.SetColumn(actions, 1);
        headerGrid.Children.Add(actions);
        header.Child = headerGrid;

        Grid.SetRow(progressBar, 1);

        googleNoticeBanner.Padding = new Thickness(16, 10, 16, 10);
        googleNoticeBanner.Background = (Brush)Application.Current.Resources["SaltSubCardBackgroundBrush"];
        googleNoticeBanner.BorderBrush = (Brush)Application.Current.Resources["CardStrokeColorDefaultBrush"];
        googleNoticeBanner.BorderThickness = new Thickness(0, 0, 0, 1);
        var noticeGrid = new Grid { ColumnSpacing = 12 };
        noticeGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        noticeGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var noticeText = new TextBlock
        {
            Text = platform == WebLoginPlatform.YouTube
                ? "Google 禁止在应用内置浏览器中登录账号。请点击「系统浏览器打开」登录后导出并导入 cookies.txt。"
                : "Google 禁止在应用内置浏览器中登录。建议直接用站内账号密码/扫码登录，或在系统浏览器登录后导入 cookies.txt。",
            TextWrapping = TextWrapping.Wrap,
            VerticalAlignment = VerticalAlignment.Center,
            Style = (Style)Application.Current.Resources["SaltCaptionStyle"],
        };
        noticeGrid.Children.Add(noticeText);
        var noticeActions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        var openExternalBtn = new Button { Content = "系统浏览器打开", Style = (Style)Application.Current.Resources["SaltCompactButtonStyle"] };
        openExternalBtn.Click += (_, _) => OpenInSystemBrowser();
        noticeActions.Children.Add(openExternalBtn);
        if (platform != WebLoginPlatform.Netease)
        {
            var importBtn = new Button { Content = "导入 cookies.txt", Style = (Style)Application.Current.Resources["SaltCompactButtonStyle"] };
            importBtn.Click += async (_, _) => await ImportCookiesFromWindowAsync();
            noticeActions.Children.Add(importBtn);
        }
        Grid.SetColumn(noticeActions, 1);
        noticeGrid.Children.Add(noticeActions);
        googleNoticeBanner.Child = noticeGrid;
        googleNoticeBanner.Visibility = platform == WebLoginPlatform.YouTube ? Visibility.Visible : Visibility.Collapsed;
        Grid.SetRow(googleNoticeBanner, 2);

        Grid.SetRow(webView, 3);
        root.Children.Add(header);
        root.Children.Add(progressBar);
        root.Children.Add(googleNoticeBanner);
        root.Children.Add(webView);
        Content = root;

        Closed += (_, _) => Finish(new(LoginOutcome.Canceled));
    }

    private async Task InitializeAsync()
    {
        try
        {
            progressBar.Visibility = Visibility.Visible;
            Directory.CreateDirectory(tempProfileDir);
            var env = await CoreWebView2Environment.CreateWithOptionsAsync(string.Empty, tempProfileDir, null);
            if (finished) return;
            webEnv = env;
            await webView.EnsureCoreWebView2Async(env);
            if (finished || webView.CoreWebView2 == null) return;
            initialized = true;
            completeButton.IsEnabled = true;
            webView.CoreWebView2.NewWindowRequested += CoreWebView2_NewWindowRequested;
            webView.NavigationStarting += (_, args) =>
            {
                if (finished) return;
                if (IsGoogleAuthUrl(args.Uri)) googleNoticeBanner.Visibility = Visibility.Visible;
                if (HandleBlockedAppRedirect(args.Uri))
                {
                    args.Cancel = true;
                    return;
                }
                progressBar.Visibility = Visibility.Visible;
            };
            webView.NavigationCompleted += async (_, _) =>
            {
                if (finished) return;
                progressBar.Visibility = Visibility.Collapsed;
                if (webView.CoreWebView2?.Source is { } currentSource)
                {
                    if (IsGoogleAuthUrl(currentSource)) googleNoticeBanner.Visibility = Visibility.Visible;
                    if (HandleBlockedAppRedirect(currentSource)) return;
                }
                await RefreshDetectedHintAsync();
            };
            pollTimer = DispatcherQueue.CreateTimer();
            pollTimer.Interval = TimeSpan.FromMilliseconds(800);
            pollTimer.Tick += async (_, _) =>
            {
                if (!finished) await RefreshDetectedHintAsync();
            };
            pollTimer.Start();
            var url = platform switch
            {
                WebLoginPlatform.X => "https://x.com/i/flow/login",
                WebLoginPlatform.Netease => NeteaseOrigin,
                WebLoginPlatform.Douyin => DouyinLoginUrl,
                WebLoginPlatform.Xiaohongshu => XhsLoginUrl,
                WebLoginPlatform.Instagram => "https://www.instagram.com/accounts/login/",
                WebLoginPlatform.Pixiv => "https://accounts.pixiv.net/login",
                WebLoginPlatform.Osu => "https://osu.ppy.sh/home",
                WebLoginPlatform.NicoNico => "https://account.nicovideo.jp/login",
                WebLoginPlatform.Facebook => "https://www.facebook.com/login/",
                WebLoginPlatform.TikTok => "https://www.tiktok.com/login",
                WebLoginPlatform.Twitch => "https://www.twitch.tv/login",
                WebLoginPlatform.Reddit => "https://www.reddit.com/login/",
                WebLoginPlatform.Bandcamp => verifyMode && !string.IsNullOrWhiteSpace(customTargetUrl)
                    ? customTargetUrl
                    : (verifyMode ? "https://bandcamp.com/" : "https://bandcamp.com/login"),
                _ => "https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fwww.youtube.com%2F"
            };
            webView.CoreWebView2.Navigate(url);
        }
        catch (Exception)
        {
            if (finished) return;
            progressBar.Visibility = Visibility.Collapsed;
            CloseWithResult(new(LoginOutcome.Failed, BrowserUnavailable(platform)));
        }
    }

    private static bool IsGoogleAuthUrl(string? rawUri)
    {
        if (string.IsNullOrWhiteSpace(rawUri) || !Uri.TryCreate(rawUri, UriKind.Absolute, out var uri)) return false;
        var host = uri.Host.ToLowerInvariant();
        return host == "accounts.google.com" || host.EndsWith(".accounts.google.com", StringComparison.Ordinal) ||
            host == "accounts.youtube.com";
    }

    private string ExternalBrowserUrl() => platform switch
    {
        WebLoginPlatform.X => "https://x.com/i/flow/login",
        WebLoginPlatform.Netease => NeteaseOrigin,
        WebLoginPlatform.Douyin => DouyinLoginUrl,
        WebLoginPlatform.Xiaohongshu => XhsLoginUrl,
        WebLoginPlatform.Instagram => "https://www.instagram.com/accounts/login/",
        WebLoginPlatform.Pixiv => "https://accounts.pixiv.net/login",
        WebLoginPlatform.Osu => "https://osu.ppy.sh/home",
        WebLoginPlatform.NicoNico => "https://account.nicovideo.jp/login",
        WebLoginPlatform.Facebook => "https://www.facebook.com/login/",
        WebLoginPlatform.TikTok => "https://www.tiktok.com/login",
        WebLoginPlatform.Twitch => "https://www.twitch.tv/login",
        WebLoginPlatform.Reddit => "https://www.reddit.com/login/",
        WebLoginPlatform.Bandcamp => "https://bandcamp.com/",
        _ => "https://www.youtube.com/"
    };

    private void OpenInSystemBrowser()
    {
        try
        {
            Process.Start(new ProcessStartInfo(ExternalBrowserUrl()) { UseShellExecute = true });
        }
        catch { }
    }

    private async Task ImportCookiesFromWindowAsync()
    {
        if (finished || !completeButton.IsEnabled) return;
        completeButton.IsEnabled = false;
        try
        {
            var picker = new FileOpenPicker();
            picker.FileTypeFilter.Add(".txt");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(this));
            var file = await picker.PickSingleFileAsync();
            if (file == null || finished) return;
            if (ToBridgePlatform(platform) is { } ext)
            {
                App.Services.ImportExternalSession(ext, file.Path);
            }
            else if (platform is WebLoginPlatform.YouTube or WebLoginPlatform.X)
            {
                App.Services.ImportSession(file.Path, platform == WebLoginPlatform.X);
            }
            CloseWithResult(new(LoginOutcome.Success));
        }
        catch (Exception ex)
        {
            if (!finished) statusText.Text = ex is BiliException ? ex.Message : "无法导入 cookies.txt，请确认文件格式。";
        }
        finally
        {
            if (!finished) completeButton.IsEnabled = true;
        }
    }

    private async void CoreWebView2_NewWindowRequested(CoreWebView2 sender, CoreWebView2NewWindowRequestedEventArgs args)
    {
        if (finished || webEnv == null) return;
        if (IsGoogleAuthUrl(args.Uri)) googleNoticeBanner.Visibility = Visibility.Visible;
        var deferral = args.GetDeferral();
        try
        {
            var popupWindow = new Window { Title = $"{Title} - 验证窗口" };
            popupWindow.AppWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Assets", "AppIcon.ico"));
            MainWindow.ResizeInitialWindow(popupWindow, 560, 700);
            var popupWebView = new WebView2();
            popupWindow.Content = popupWebView;
            popupWindows.Add(popupWindow);
            popupWindow.Closed += (_, _) =>
            {
                popupWindows.Remove(popupWindow);
                try { popupWebView.Close(); } catch { }
                if (!finished) _ = RefreshDetectedHintAsync();
            };
            popupWindow.Activate();
            await popupWebView.EnsureCoreWebView2Async(webEnv);
            if (finished || popupWebView.CoreWebView2 == null)
            {
                try { popupWindow.Close(); } catch { }
                return;
            }
            popupWebView.CoreWebView2.WindowCloseRequested += (_, _) =>
            {
                try { popupWindow.Close(); } catch { }
            };
            popupWebView.NavigationStarting += (_, navArgs) =>
            {
                if (!finished && IsGoogleAuthUrl(navArgs.Uri))
                    DispatcherQueue.TryEnqueue(() => googleNoticeBanner.Visibility = Visibility.Visible);
            };
            args.NewWindow = popupWebView.CoreWebView2;
            args.Handled = true;
        }
        catch
        {
            // Fallback to default behavior if popup initialization fails.
        }
        finally
        {
            deferral.Complete();
        }
    }

    private static string BrowserUnavailable(WebLoginPlatform platform) => platform == WebLoginPlatform.Netease
        ? "无法启动内置浏览器（WebView2）。请在设置的网易云账号「更多」中选择「扫码登录（原生）」或「导入 cookies.txt」。"
        : "无法启动内置浏览器组件（WebView2），可通过「更多 -> 导入 cookies.txt」作为备用方案。";

    private bool HandleBlockedAppRedirect(string? rawUri)
    {
        if (string.IsNullOrWhiteSpace(rawUri) || webView.CoreWebView2 == null) return false;
        if (!Uri.TryCreate(rawUri, UriKind.Absolute, out var uri)) return false;
        var scheme = uri.Scheme.ToLowerInvariant();
        if (scheme is not ("http" or "https" or "about" or "blob" or "data"))
            return true;
        var host = uri.Host.ToLowerInvariant();
        var path = uri.AbsolutePath.ToLowerInvariant();
        if (platform == WebLoginPlatform.Douyin &&
            (host is "d.douyin.com" or "app.douyin.com" or "m.douyin.com" or "z.douyin.com" ||
             path.StartsWith("/download", StringComparison.Ordinal) ||
             path.StartsWith("/app", StringComparison.Ordinal) ||
             path.StartsWith("/falcon/webcast_opensec", StringComparison.Ordinal)))
        {
            DispatcherQueue.TryEnqueue(() =>
            {
                if (!finished && webView.CoreWebView2 != null)
                    webView.CoreWebView2.Navigate(DouyinLoginUrl);
            });
            return true;
        }
        if (platform == WebLoginPlatform.Xiaohongshu &&
            (host == "download.xiaohongshu.com" || path.StartsWith("/download", StringComparison.Ordinal)))
        {
            DispatcherQueue.TryEnqueue(() =>
            {
                if (!finished && webView.CoreWebView2 != null)
                    webView.CoreWebView2.Navigate(XhsLoginUrl);
            });
            return true;
        }
        return false;
    }

    private async Task<bool?> CheckXiaohongshuWebViewLoginStateAsync()
    {
        if (finished || webView.CoreWebView2 == null) return null;
        try
        {
            const string script = """
                (() => {
                  try {
                    const st = window.__INITIAL_STATE__;
                    const user = st && st.user;
                    const rawInfo = user && (user.userInfo && (user.userInfo._rawValue || user.userInfo.value || user.userInfo));
                    if (user && user.loggedIn === true) return 'true';
                    if (rawInfo && rawInfo.guest === false && (rawInfo.userId || rawInfo.user_id || rawInfo.nickname)) return 'true';
                    if (rawInfo && rawInfo.guest === true) return 'false';
                    if (user && user.loggedIn === false) return 'false';
                  } catch {}
                  return '';
                })()
                """;
            var rawJson = await webView.CoreWebView2.ExecuteScriptAsync(script);
            if (string.IsNullOrWhiteSpace(rawJson)) return null;
            var value = System.Text.Json.JsonSerializer.Deserialize<string>(rawJson);
            return value switch
            {
                "true" => true,
                "false" => false,
                _ => null,
            };
        }
        catch
        {
            return null;
        }
    }

    private async Task RefreshDetectedHintAsync()
    {
        if (finished || !initialized || refreshing || !completeButton.IsEnabled || webView.CoreWebView2 == null) return;
        refreshing = true;
        try
        {
            var cookies = await ReadPlatformCookiesAsync();
            if (finished || !completeButton.IsEnabled) return;
            if (platform == WebLoginPlatform.Netease)
            {
                await RefreshNeteaseHintAsync(cookies);
            }
            else if (ToBridgePlatform(platform) is { } ext)
            {
                var detected = false;
                if (ext == BridgePlatform.Xiaohongshu)
                {
                    var state = await CheckXiaohongshuWebViewLoginStateAsync();
                    detected = state == true || (state == null && YoutubeCookies.HasExternalAuthCookies(ext, cookies));
                }
                else
                {
                    detected = YoutubeCookies.HasExternalAuthCookies(ext, cookies);
                }
                if (detected)
                    statusText.Text = "已检测到登录状态，请点击右侧「完成登录」保存。";
            }
            else
            {
                YoutubeCookies.FromBrowserCookies(cookies, platform == WebLoginPlatform.X);
                statusText.Text = "已检测到登录状态，请点击右侧「完成登录」保存。";
            }
        }
        catch
        {
            // Not logged in yet; keep prompting calmly.
        }
        finally { refreshing = false; }
    }

    private async Task RefreshNeteaseHintAsync(List<BrowserCookie> cookies)
    {
        string header;
        try { header = NeteaseSession.FromBrowserCookies(cookies); }
        catch (BiliException)
        {
            if (attemptedNeteaseHeader != null) statusText.Text = neteasePrompt;
            attemptedNeteaseHeader = null;
            verifiedNeteaseSession = null;
            return;
        }

        if (header == attemptedNeteaseHeader) return;
        attemptedNeteaseHeader = header;
        verifiedNeteaseSession = null;
        completeButton.IsEnabled = false;
        try
        {
            verifiedNeteaseSession = await ValidateNeteaseAsync(header);
            if (!finished) statusText.Text = "网易云音乐登录已验证，点击「完成登录」保存。";
        }
        catch (Exception ex)
        {
            if (!finished) statusText.Text = ex is BiliException ? ex.Message : "暂时无法验证网易云音乐登录，点击「完成登录」可重试。";
        }
        finally { if (!finished) completeButton.IsEnabled = true; }
    }

    private static BridgePlatform? ToBridgePlatform(WebLoginPlatform platform) => platform switch
    {
        WebLoginPlatform.Douyin => BridgePlatform.Douyin,
        WebLoginPlatform.Xiaohongshu => BridgePlatform.Xiaohongshu,
        WebLoginPlatform.Instagram => BridgePlatform.Instagram,
        WebLoginPlatform.Pixiv => BridgePlatform.Pixiv,
        WebLoginPlatform.Osu => BridgePlatform.Osu,
        WebLoginPlatform.NicoNico => BridgePlatform.NicoNico,
        WebLoginPlatform.Facebook => BridgePlatform.Facebook,
        WebLoginPlatform.TikTok => BridgePlatform.TikTok,
        WebLoginPlatform.Twitch => BridgePlatform.Twitch,
        WebLoginPlatform.Reddit => BridgePlatform.Reddit,
        WebLoginPlatform.Bandcamp => BridgePlatform.Bandcamp,
        _ => null,
    };

    private async Task<List<BrowserCookie>> ReadPlatformCookiesAsync()
    {
        var manager = webView.CoreWebView2.CookieManager;
        string[] targets = platform switch
        {
            WebLoginPlatform.X => ["https://x.com", "https://twitter.com"],
            WebLoginPlatform.Netease => [NeteaseOrigin, "https://y.music.163.com"],
            WebLoginPlatform.Douyin => ["https://www.douyin.com", "https://www.iesdouyin.com"],
            WebLoginPlatform.Xiaohongshu => ["https://www.xiaohongshu.com"],
            WebLoginPlatform.Instagram => ["https://www.instagram.com"],
            WebLoginPlatform.Pixiv => ["https://www.pixiv.net"],
            WebLoginPlatform.Osu => ["https://osu.ppy.sh"],
            WebLoginPlatform.NicoNico => ["https://www.nicovideo.jp", "https://account.nicovideo.jp"],
            WebLoginPlatform.Facebook => ["https://www.facebook.com", "https://m.facebook.com"],
            WebLoginPlatform.TikTok => ["https://www.tiktok.com"],
            WebLoginPlatform.Twitch => ["https://www.twitch.tv"],
            WebLoginPlatform.Reddit => ["https://www.reddit.com", "https://old.reddit.com"],
            WebLoginPlatform.Bandcamp => ["https://bandcamp.com"],
            _ => ["https://www.youtube.com", "https://music.youtube.com"]
        };
        var result = new List<BrowserCookie>();
        var seen = new HashSet<(string, string, string)>();
        foreach (var target in targets)
        {
            if (finished) break;
            var list = await manager.GetCookiesAsync(target);
            foreach (var c in list)
            {
                if (!seen.Add((c.Domain.ToLowerInvariant(), c.Path, c.Name))) continue;
                var expires = c.IsSession || double.IsNaN(c.Expires) || c.Expires <= 0 ? 0L : (long)Math.Floor(c.Expires);
                result.Add(new BrowserCookie(c.Domain, c.Path, c.IsSecure, c.IsHttpOnly, expires, c.Name, c.Value));
            }
        }
        return result;
    }

    private async Task CompleteLoginAsync()
    {
        if (finished || !initialized || !completeButton.IsEnabled || webView.CoreWebView2 == null) return;
        completeButton.IsEnabled = false;
        try
        {
            var cookies = await ReadPlatformCookiesAsync();
            if (finished) return;
            if (platform == WebLoginPlatform.Netease)
            {
                var header = NeteaseSession.FromBrowserCookies(cookies);
                attemptedNeteaseHeader = header;
                var verified = await ValidateNeteaseAsync(header);
                if (finished) return;
                if (NeteaseSessionChanged)
                {
                    CloseWithResult(new(LoginOutcome.Failed, "网易云音乐登录状态已改变，请重新登录。"));
                    return;
                }
                verifiedNeteaseSession = verified;
                App.Services.SaveNeteaseSession(verified.CookieHeader, verified.Nickname, verified.UserId);
            }
            else if (ToBridgePlatform(platform) is { } ext)
            {
                bool? xhsState = ext == BridgePlatform.Xiaohongshu ? await CheckXiaohongshuWebViewLoginStateAsync() : null;
                if (ext == BridgePlatform.Xiaohongshu && xhsState == false)
                    throw new BiliException("尚未检测到小红书登录状态，请先完成网页登录。");
                var netscape = YoutubeCookies.FromExternalBrowserCookies(
                    ext,
                    cookies,
                    webViewConfirmedLogin: xhsState == true || (ext == BridgePlatform.Bandcamp && verifyMode));
                var username = await TryExtractWebViewUsernameAsync(platform);
                if (string.IsNullOrWhiteSpace(username))
                {
                    using var probeCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(4500));
                    username = await PlatformProfileProbe.FetchExternalUsernameAsync(
                        ext, netscape, () => App.Services.Settings.EffectiveNetwork, probeCts.Token);
                }
                App.Services.SaveExternalSessionCookies(ext, netscape, username);
            }
            else
            {
                var isX = platform == WebLoginPlatform.X;
                var netscape = YoutubeCookies.FromBrowserCookies(cookies, isX);
                var username = await TryExtractWebViewUsernameAsync(platform);
                if (string.IsNullOrWhiteSpace(username))
                {
                    using var probeCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(4500));
                    username = isX
                        ? await PlatformProfileProbe.FetchXUsernameAsync(netscape, () => App.Services.Settings.EffectiveNetwork, probeCts.Token)
                        : await PlatformProfileProbe.FetchYoutubeUsernameAsync(netscape, () => App.Services.Settings.EffectiveNetwork, probeCts.Token);
                }
                App.Services.SaveSessionCookies(netscape, isX, username);
            }
            if (finished) return;
            CloseWithResult(new(LoginOutcome.Success, platform == WebLoginPlatform.Netease ? "网易云音乐登录成功，可返回重试。" : null));
        }
        catch (Exception ex)
        {
            if (!finished) statusText.Text = ex is BiliException ? ex.Message : "无法读取或保存登录信息，请重试。";
        }
        finally { if (!finished) completeButton.IsEnabled = true; }
    }

    private async Task<string?> TryExtractWebViewUsernameAsync(WebLoginPlatform targetPlatform)
    {
        if (finished || webView.CoreWebView2 == null) return null;
        try
        {
            var script = targetPlatform switch
            {
                WebLoginPlatform.X => """
                  (() => {
                    try {
                      const st = window.__INITIAL_STATE__;
                      const twidMatch = (document.cookie || '').match(/(?:^|;\s*)twid=([^;]+)/);
                      let uid = st && st.session && st.session.user_id;
                      if (!uid && twidMatch) {
                        const dec = decodeURIComponent(twidMatch[1]);
                        const m = dec.match(/(\d{4,})/);
                        if (m) uid = m[1];
                      }
                      const users = st && st.entities && st.entities.users && st.entities.users.entities;
                      const u = (uid && users && users[uid]) || null;
                      if (u && u.screen_name) {
                        const sn = String(u.screen_name).replace(/^@/, '').trim();
                        if (sn) return '@' + sn;
                      }
                      const link = document.querySelector('a[data-testid="AppTabBar_Profile_Link"]');
                      const href = link && link.getAttribute('href');
                      if (href && /^\/[A-Za-z0-9_]{1,32}$/.test(href)) return '@' + href.slice(1);
                      const btn = document.querySelector('[data-testid="SideNav_AccountSwitcher_Button"]');
                      if (btn) {
                        const match = (btn.innerText || '').match(/@[A-Za-z0-9_]{1,32}/);
                        if (match) return match[0];
                      }
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.YouTube => """
                  (() => {
                    try {
                      const findObj = (node, key, depth) => {
                        if (!node || typeof node !== 'object' || depth > 12) return null;
                        if (Object.prototype.hasOwnProperty.call(node, key) && node[key] && typeof node[key] === 'object') return node[key];
                        const vals = Array.isArray(node) ? node : Object.values(node);
                        for (let i = 0; i < vals.length; i++) {
                          const found = findObj(vals[i], key, depth + 1);
                          if (found) return found;
                        }
                        return null;
                      };
                      const readText = (obj) => {
                        if (!obj) return '';
                        if (typeof obj === 'string') return obj.trim();
                        if (typeof obj.simpleText === 'string' && obj.simpleText.trim()) return obj.simpleText.trim();
                        if (typeof obj.content === 'string' && obj.content.trim()) return obj.content.trim();
                        if (Array.isArray(obj.runs)) return obj.runs.map(r => r && r.text || '').join('').trim();
                        return '';
                      };
                      const header = findObj(window.ytInitialData, 'activeAccountHeaderRenderer', 0)
                        || findObj(window.ytInitialData, 'googleAccountHeaderRenderer', 0)
                        || findObj(window.ytInitialData, 'accountItemRenderer', 0);
                      if (header) {
                        const name = readText(header.accountName) || readText(header.channelHandle) || readText(header.name) || readText(header.email);
                        if (name) return name;
                      }
                      const img = document.querySelector('#avatar-btn img, button#avatar-btn img, ytd-topbar-menu-button-renderer img#img');
                      const alt = img && img.getAttribute('alt');
                      if (alt && alt.trim().length > 0 && !/^(Avatar|Avatar image|头像|头像图片)/i.test(alt.trim())) return alt.trim();
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Douyin => """
                  (() => {
                    try {
                      const rdEl = document.getElementById('RENDER_DATA');
                      if (rdEl && rdEl.textContent) {
                        const data = JSON.parse(decodeURIComponent(rdEl.textContent));
                        for (const v of Object.values(data || {})) {
                          const info = v && (v.user && v.user.user || v.user && v.user.info || v.userInfo);
                          if (info && info.nickname && String(info.nickname).trim()) return String(info.nickname).trim();
                        }
                      }
                      const h1 = document.querySelector('[data-e2e="user-info"] h1, [data-e2e="user-detail"] h1, main h1, h1');
                      if (h1 && h1.textContent && h1.textContent.trim() && h1.textContent.trim().length <= 40) return h1.textContent.trim();
                      const tm = (document.title || '').match(/^(.+?)的(?:抖音|主页)\s*[-–—]\s*抖音$/);
                      if (tm && tm[1] && tm[1].trim()) return tm[1].trim();
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Xiaohongshu => """
                  (() => {
                    try {
                      const st = window.__INITIAL_STATE__;
                      const user = st && st.user;
                      const rawInfo = user && (user.userInfo && (user.userInfo._rawValue || user.userInfo.value || user.userInfo));
                      if (rawInfo && rawInfo.guest !== true) {
                        const name = (rawInfo.nickname || rawInfo.redId || rawInfo.red_id || '').trim();
                        if (name) return name;
                      }
                      const el = document.querySelector('.side-bar-component .user .channel, .user-name');
                      const text = el && el.textContent ? el.textContent.trim() : '';
                      if (text && text !== '我' && text !== '登录') return text;
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Instagram => """
                  (() => {
                    try {
                      const scripts = document.querySelectorAll('script[type="application/json"]');
                      for (const sc of scripts) {
                        const txt = sc.textContent || '';
                        if (txt.includes('PolarisViewer')) {
                          const m = txt.match(/"PolarisViewer"[\s\S]{0,1200}?"username"\s*:\s*"([A-Za-z0-9._]{1,30})"/);
                          if (m && m[1]) return '@' + m[1];
                        }
                      }
                      const navLinks = document.querySelectorAll('a[href^="/"]');
                      for (const a of navLinks) {
                        const href = a.getAttribute('href') || '';
                        const hm = href.match(/^\/([A-Za-z0-9._]{2,30})\/$/);
                        if (!hm) continue;
                        const seg = hm[1].toLowerCase();
                        if (['explore', 'reels', 'direct', 'accounts', 'stories', 'p', 'reel', 'notifications'].includes(seg)) continue;
                        const txt = (a.innerText || '').trim();
                        if (a.querySelector('img') || /^(Profile|主页|个人主页)$/i.test(txt)) return '@' + hm[1];
                      }
                      const imgs = document.querySelectorAll('img[alt]');
                      for (const img of imgs) {
                        const alt = (img.getAttribute('alt') || '').trim();
                        let m = alt.match(/^([A-Za-z0-9._]{1,30})'s profile picture$/i);
                        if (m) return '@' + m[1];
                        m = alt.match(/^([A-Za-z0-9._]{1,30})的头像$/);
                        if (m) return '@' + m[1];
                      }
                      const viewer = window._sharedData && window._sharedData.config && window._sharedData.config.viewer;
                      if (viewer && viewer.username) return '@' + viewer.username;
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Pixiv => """
                  (() => {
                    try {
                      if (window.pixiv && window.pixiv.user && window.pixiv.user.name) return String(window.pixiv.user.name);
                      const meta = document.querySelector('meta[name="global-data"]');
                      if (meta && meta.content) {
                        const g = JSON.parse(meta.content);
                        const ud = g && g.userData;
                        if (ud && (ud.name || ud.pixivId)) return String(ud.name || ud.pixivId);
                      }
                      const nextEl = document.getElementById('__NEXT_DATA__');
                      if (nextEl && nextEl.textContent) {
                        const nd = JSON.parse(nextEl.textContent);
                        const ga = nd && nd.props && nd.props.pageProps && nd.props.pageProps.gaUserData;
                        if (ga && ga.userName) return String(ga.userName);
                      }
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Osu => """
                  (() => {
                    try {
                      if (typeof currentUser !== 'undefined' && currentUser && currentUser.username) return String(currentUser.username);
                      if (window.currentUser && window.currentUser.username) return String(window.currentUser.username);
                      const el = document.getElementById('json-current-user') || document.getElementById('json-user');
                      if (el && el.textContent) {
                        const u = JSON.parse(el.textContent);
                        if (u && u.username) return String(u.username);
                      }
                      const dataEl = document.querySelector('[data-current-user], [data-initial-data]');
                      if (dataEl) {
                        const u = JSON.parse(dataEl.getAttribute('data-current-user') || dataEl.getAttribute('data-initial-data') || '{}');
                        const name = (u && (u.username || (u.current_user && u.current_user.username) || (u.user && u.user.username))) || '';
                        if (name) return String(name);
                      }
                      const av = document.querySelector('.js-current-user-avatar, .avatar--nav, .nav2__col--avatar a, .nav2__col--avatar img');
                      const avName = av && (av.getAttribute('title') || av.getAttribute('alt') || av.getAttribute('data-username'));
                      if (avName && avName.trim()) return avName.trim();
                      const tm = (document.title || '').match(/^(.+?)\s*[·•|\-]\s*(?:player info|玩家信息|玩家資訊|プレイヤー情報)\s*\|\s*osu!$/i);
                      if (tm && tm[1] && tm[1].trim()) return tm[1].trim();
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.NicoNico => """
                  (() => {
                    try {
                      const el = document.querySelector('[data-testid="header-user-name"], .common-header-user-name, .UserHeader-name');
                      if (el && el.textContent && el.textContent.trim()) return el.textContent.trim();
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Facebook => """
                  (() => {
                    try {
                      const scripts = document.querySelectorAll('script');
                      for (const sc of scripts) {
                        const txt = sc.textContent || '';
                        if (txt.includes('CurrentUserInitialData')) {
                          const uid = txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"USER_ID"\s*:\s*"(\d+)"/);
                          if (uid && uid[1] && uid[1] !== '0') {
                            const nm = txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"NAME"\s*:\s*"((?:\\.|[^"\\])+)"/)
                              || txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"SHORT_NAME"\s*:\s*"((?:\\.|[^"\\])+)"/);
                            if (nm && nm[1]) return JSON.parse('"' + nm[1] + '"');
                          }
                        }
                      }
                      const span = document.querySelector('a[href*="/me"] span, [aria-label="Your profile"] span, [aria-label="你的主页"] span');
                      if (span && span.textContent && span.textContent.trim()) return span.textContent.trim();
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.TikTok => """
                  (() => {
                    try {
                      const el = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
                      if (el && el.textContent) {
                        const data = JSON.parse(el.textContent);
                        const ctx = data && data.__DEFAULT_SCOPE__ && data.__DEFAULT_SCOPE__['webapp.app-context'];
                        const u = ctx && ctx.user;
                        if (u && (u.uniqueId || u.nickName)) return u.uniqueId ? '@' + u.uniqueId : String(u.nickName);
                      }
                    } catch {}
                    return '';
                  })()
                  """,
                WebLoginPlatform.Twitch => """
                  (() => {
                    try {
                      const m = (document.cookie || '').match(/(?:^|;\s*)twilight-user=([^;]+)/);
                      if (m) {
                        const obj = JSON.parse(decodeURIComponent(m[1]));
                        if (obj && (obj.displayName || obj.login)) return String(obj.displayName || obj.login);
                      }
                      const lm = (document.cookie || '').match(/(?:^|;\s*)login=([^;]+)/);
                      if (lm && lm[1]) return decodeURIComponent(lm[1]);
                    } catch {}
                    return '';
                  })()
                  """,
                _ => null,
            };
            if (script == null) return null;
            var rawJson = await webView.CoreWebView2.ExecuteScriptAsync(script);
            if (string.IsNullOrWhiteSpace(rawJson)) return null;
            var value = System.Text.Json.JsonSerializer.Deserialize<string>(rawJson);
            return PlatformProfileProbe.CleanUsername(value);
        }
        catch
        {
            return null;
        }
    }

    private async Task<VerifiedNeteaseSession> ValidateNeteaseAsync(string header)
    {
        if (verifiedNeteaseSession is { } verified && verified.BrowserHeader == header) return verified;
        statusText.Text = "正在验证网易云音乐登录状态…";
        using var validation = new CancellationTokenSource();
        neteaseValidation = validation;
        try
        {
            var candidate = await App.Services.Netease.VerifyCookieHeaderAsync(header, validation.Token);
            validation.Token.ThrowIfCancellationRequested();
            if (candidate is not { } validated || validated.Account.UserId <= 0)
                throw new BiliException("网易云音乐登录验证失败，请在网页中重新登录。", BiliErrorKind.NeteaseSession);
            return new VerifiedNeteaseSession(header, validated.CookieHeader, validated.Account.Nickname, validated.Account.UserId);
        }
        finally { neteaseValidation = null; }
    }

    private void CloseWithResult(LoginResult result)
    {
        if (finished) return;
        Finish(result);
        try { Close(); }
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or InvalidOperationException) { }
    }

    private void Finish(LoginResult result)
    {
        if (finished) return;
        finished = true;
        if (ReferenceEquals(ActiveWindows.GetValueOrDefault(platform), this)) ActiveWindows.Remove(platform);
        tcs.TrySetResult(result);
        try { pollTimer?.Stop(); } catch (System.Runtime.InteropServices.COMException) { }
        pollTimer = null;
        foreach (var popup in popupWindows.ToArray())
        {
            try { popup.Close(); } catch { }
        }
        popupWindows.Clear();
        try { neteaseValidation?.Cancel(); } catch (AggregateException) { }
        try { webView.Close(); } catch { }
        _ = CleanupProfileAsync(tempProfileDir);
    }

    private static async Task CleanupProfileAsync(string dir)
    {
        for (var i = 0; i < 6; i++)
        {
            await Task.Delay(400).ConfigureAwait(false);
            try
            {
                if (Directory.Exists(dir)) Directory.Delete(dir, true);
                return;
            }
            catch { }
        }
    }
}
