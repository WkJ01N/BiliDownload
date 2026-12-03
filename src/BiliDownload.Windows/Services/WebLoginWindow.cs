using BiliDownload.Core;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.Web.WebView2.Core;
using Windows.Graphics;

namespace BiliDownload_Windows.Services;

public enum WebLoginPlatform { YouTube, X, Netease }

public sealed class WebLoginWindow : Window
{
    private const string NeteaseOrigin = "https://music.163.com";
    private const string NeteasePrompt = "请在网页点击「登录」，扫码或用手机号登录，再点击「完成登录」。";
    private readonly WebLoginPlatform platform;
    private readonly string tempProfileDir;
    private readonly string neteasePrompt;
    private readonly TaskCompletionSource<LoginResult> tcs = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly WebView2 webView = new();
    private readonly TextBlock statusText = new() { VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly ProgressBar progressBar = new() { IsIndeterminate = true, Height = 2, Visibility = Visibility.Collapsed };
    private readonly Button completeButton = new() { Content = "完成登录", IsEnabled = false, Style = (Style)Application.Current.Resources["SaltPillAccentButtonStyle"] };
    private readonly Button cancelButton = new() { Content = "取消", Style = (Style)Application.Current.Resources["SaltTonalButtonStyle"] };
    private readonly Grid root = new();
    private bool finished;
    private bool initialized;
    private bool refreshing;
    private string? attemptedNeteaseHeader;
    private VerifiedNeteaseSession? verifiedNeteaseSession;
    private CancellationTokenSource? neteaseValidation;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? pollTimer;

    private sealed record VerifiedNeteaseSession(string BrowserHeader, string CookieHeader, string Nickname, long UserId);

    public static Task<LoginResult> ShowAsync(WebLoginPlatform platform, string? neteaseFallbackReason = null)
    {
        WebLoginWindow? window = null;
        try
        {
            window = new WebLoginWindow(platform, neteaseFallbackReason);
            window.Activate();
            return window.tcs.Task;
        }
        catch (Exception) when (platform == WebLoginPlatform.Netease)
        {
            if (window != null)
            {
                try { window.Close(); } catch { }
            }
            return Task.FromResult(new LoginResult(LoginOutcome.Failed, BrowserUnavailable(platform)));
        }
    }

    private WebLoginWindow(WebLoginPlatform platform, string? neteaseFallbackReason)
    {
        this.platform = platform;
        neteasePrompt = string.IsNullOrWhiteSpace(neteaseFallbackReason) ? NeteasePrompt : $"{neteaseFallbackReason} {NeteasePrompt}";
        tempProfileDir = Path.Combine(Path.GetTempPath(), "BiliDownload-WebLogin-" + Guid.NewGuid().ToString("N"));
        Title = platform switch
        {
            WebLoginPlatform.X => "登录 X",
            WebLoginPlatform.Netease => "登录网易云音乐",
            _ => "登录 YouTube"
        };
        AppWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Assets", "AppIcon.ico"));
        AppWindow.Resize(new SizeInt32(960, 740));

        if (App.Main?.Content is FrameworkElement mainRoot)
            root.RequestedTheme = mainRoot.RequestedTheme;

        root.Background = (Brush)Application.Current.Resources["SaltCanvasBackgroundBrush"];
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
            _ => "请在下方网页登录 Google / YouTube，完成后点击右侧「完成登录」。"
        };
        headerGrid.Children.Add(statusText);

        var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        cancelButton.Click += (_, _) => { Resolve(new(LoginOutcome.Canceled)); Close(); };
        completeButton.Click += async (_, _) => await CompleteLoginAsync();
        actions.Children.Add(cancelButton);
        actions.Children.Add(completeButton);
        Grid.SetColumn(actions, 1);
        headerGrid.Children.Add(actions);
        header.Child = headerGrid;

        Grid.SetRow(progressBar, 1);
        Grid.SetRow(webView, 2);
        root.Children.Add(header);
        root.Children.Add(progressBar);
        root.Children.Add(webView);
        Content = root;

        Closed += (_, _) =>
        {
            pollTimer?.Stop();
            pollTimer = null;
            neteaseValidation?.Cancel();
            try { webView.Close(); } catch { }
            Resolve(new(LoginOutcome.Canceled));
            _ = CleanupProfileAsync(tempProfileDir);
        };

        _ = InitializeAsync();
    }

    private async Task InitializeAsync()
    {
        try
        {
            progressBar.Visibility = Visibility.Visible;
            Directory.CreateDirectory(tempProfileDir);
            var env = await CoreWebView2Environment.CreateWithOptionsAsync(string.Empty, tempProfileDir, null);
            if (finished) return;
            await webView.EnsureCoreWebView2Async(env);
            if (finished || webView.CoreWebView2 == null) return;
            initialized = true;
            completeButton.IsEnabled = true;
            webView.NavigationStarting += (_, _) => progressBar.Visibility = Visibility.Visible;
            webView.NavigationCompleted += async (_, _) =>
            {
                progressBar.Visibility = Visibility.Collapsed;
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
                _ => "https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fwww.youtube.com%2F"
            };
            webView.CoreWebView2.Navigate(url);
        }
        catch (Exception)
        {
            if (finished) return;
            progressBar.Visibility = Visibility.Collapsed;
            Resolve(new(LoginOutcome.Failed, BrowserUnavailable(platform)));
            Close();
        }
    }

    private static string BrowserUnavailable(WebLoginPlatform platform) => platform == WebLoginPlatform.Netease
        ? "无法启动内置浏览器（WebView2）。请在设置的网易云账号「更多」中选择「扫码登录（原生）」或「导入 cookies.txt」。"
        : "无法启动内置浏览器组件（WebView2），可通过「更多 -> 导入 cookies.txt」作为备用方案。";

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

    private async Task<List<BrowserCookie>> ReadPlatformCookiesAsync()
    {
        var manager = webView.CoreWebView2.CookieManager;
        string[] targets = platform switch
        {
            WebLoginPlatform.X => ["https://x.com", "https://twitter.com"],
            WebLoginPlatform.Netease => [NeteaseOrigin, "https://y.music.163.com"],
            _ => ["https://www.youtube.com", "https://music.youtube.com"]
        };
        var result = new List<BrowserCookie>();
        var seen = new HashSet<(string, string, string)>();
        foreach (var target in targets)
        {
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
                verifiedNeteaseSession = verified;
                App.Services.SaveNeteaseSession(verified.CookieHeader, verified.Nickname, verified.UserId);
            }
            else
            {
                var isX = platform == WebLoginPlatform.X;
                var netscape = YoutubeCookies.FromBrowserCookies(cookies, isX);
                App.Services.SaveSessionCookies(netscape, isX);
            }
            if (finished) return;
            Resolve(new(LoginOutcome.Success, platform == WebLoginPlatform.Netease ? "网易云音乐登录成功，可返回重试。" : null));
            Close();
        }
        catch (Exception ex)
        {
            if (!finished) statusText.Text = ex is BiliException ? ex.Message : "无法读取或保存登录信息，请重试。";
        }
        finally { if (!finished) completeButton.IsEnabled = true; }
    }

    private async Task<VerifiedNeteaseSession> ValidateNeteaseAsync(string header)
    {
        if (verifiedNeteaseSession is { } verified && verified.BrowserHeader == header) return verified;
        statusText.Text = "正在验证网易云音乐登录状态…";
        using var validation = new CancellationTokenSource();
        neteaseValidation = validation;
        try
        {
            // Keep candidate credentials isolated until the account API confirms the session.
            using var candidate = new NeteaseClient(network: () => App.Services.Settings.EffectiveNetwork);
            candidate.RestoreSession(header);
            var account = await candidate.FetchAccountAsync(validation.Token);
            validation.Token.ThrowIfCancellationRequested();
            if (account is not { UserId: > 0 })
                throw new BiliException("网易云音乐登录验证失败，请在网页中重新登录。", BiliErrorKind.NeteaseSession);
            return new VerifiedNeteaseSession(header, candidate.ExportCookieHeader(), account.Nickname, account.UserId);
        }
        finally { neteaseValidation = null; }
    }

    private void Resolve(LoginResult result)
    {
        if (finished) return;
        finished = true;
        tcs.TrySetResult(result);
    }

    private static async Task CleanupProfileAsync(string dir)
    {
        for (var i = 0; i < 6; i++)
        {
            await Task.Delay(400);
            try
            {
                if (Directory.Exists(dir)) Directory.Delete(dir, true);
                return;
            }
            catch { }
        }
    }
}
