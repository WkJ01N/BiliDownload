using BiliDownload.Core;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace BiliDownload_Windows.Services;

public sealed class AppServices : IAsyncDisposable
{
    public string DataDirectory { get; }
    public BiliClient Bili { get; }
    public NeteaseClient Netease { get; }
    public MediaRouter Media { get; }
    private AppSettings settings = null!;
    public AppSettings Settings { get => Volatile.Read(ref settings); private set => Volatile.Write(ref settings, value); }
    private readonly SettingsStore settingsStore;
    public bool ClipboardMigrationNotice => settingsStore.ClipboardMigrationNotice;
    public string? SettingsLoadWarning => settingsStore.Warning;
    public ClipboardRequestStore ClipboardRequests { get; }
    public NotificationService Notifications { get; } = new();
    public DownloadQueue Queue { get; }
    private readonly HttpClient componentHttp;
    public ComponentInstaller Components { get; }
    public IReadOnlyList<ComponentPackage> ComponentPackages { get; private set; }
    private ComponentPackage? activeYoutube;
    private string ActiveYoutubeFile => Path.Combine(DataDirectory, "youtube-component.json");
    public string ResolveFfmpeg() => ToolPathResolver.Resolve(Settings.FfmpegPath, AppContext.BaseDirectory,
        ComponentPackages.Where(c => c.EntryPoint == "ffmpeg.exe").Select(Components.InstalledPath).FirstOrDefault(p => p != null));
    public AppServices(string? dataDirectory = null)
    {
        DataDirectory = dataDirectory ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "BiliDownload");
        Directory.CreateDirectory(DataDirectory);
        settingsStore = new(Path.Combine(DataDirectory, "settings.json"));
        Settings = settingsStore.Load(new(App.IsAutomationTest ? Path.Combine(DataDirectory, "output") : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyVideos), "BiliDownload"), FindFfmpeg()));
        NetworkSettings Network() => Settings.EffectiveNetwork;
        Bili = new(App.IsAutomationTest ? new AutomationHttpHandler() : null, Network);
        Netease = new(App.IsAutomationTest ? new AutomationHttpHandler() : null, Network);
        componentHttp = new(NetworkSettings.CreateHandler(Network)) { Timeout = TimeSpan.FromMinutes(15) };
        RestoreBiliSession();
        RestoreNeteaseSession();
        ClipboardRequests = new(DataDirectory);
        Components = new(Path.Combine(DataDirectory, "components"), componentHttp);
        ComponentPackages = JsonSerializer.Deserialize<ComponentPackage[]>(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "Assets", "components.json"))) ?? [];
        try {
            if (File.Exists(ActiveYoutubeFile) && JsonSerializer.Deserialize<ComponentPackage>(File.ReadAllText(ActiveYoutubeFile)) is { } saved &&
                TrustedYoutube(saved) && Components.InstalledPath(saved) != null) {
                activeYoutube = saved;
                if (IsNewer(saved, ComponentPackages.Single(p => p.Id == "youtube"))) OfferYoutube(saved);
            }
        } catch (Exception ex) when (ex is JsonException or IOException) { }
        activeYoutube ??= ComponentPackages.FirstOrDefault(p => p.Id == "youtube" && Components.InstalledPath(p) != null);
        var youtube = new YoutubeEngine(() => activeYoutube == null ? null : Components.InstalledPath(activeYoutube),
            Path.Combine(AppContext.BaseDirectory, "Assets", "youtube_bridge.py"), () => ReadCookies(false), () => ReadCookies(true),
            proxy: target => Network().BridgeProxyFor(target));
        Media = new(Bili, youtube, () => Settings.ExpandRelatedItems, Netease, network: Network);
        var danmakuMuxer = new DanmakuMuxer(
            nativeGpuAvailable: () => WindowsGpuDanmakuBurner.IsAvailable,
            nativeGpuBurn: WindowsGpuDanmakuBurner.BurnAsync);
        Queue = new(Media, new TaskStore(DataDirectory), Path.Combine(DataDirectory, "cache"), ResolveFfmpeg, Netease, () => Settings, danmakuMuxer);
    }
    private static Version? EngineVersion(ComponentPackage p) => Version.TryParse(p.Version?.Replace('-', '.'), out var value) ? value : null;
    private static bool IsNewer(ComponentPackage a, ComponentPackage b) => EngineVersion(a) > EngineVersion(b);
    private static bool TrustedYoutube(ComponentPackage package) => package is { Id: "youtube", EntryPoint: "python.exe", DownloadBytes: > 0, InstalledBytes: > 0 } &&
        EngineVersion(package) != null && System.Text.RegularExpressions.Regex.IsMatch(package.Sha256 ?? "", "^[a-fA-F0-9]{64}$") &&
        System.Text.RegularExpressions.Regex.IsMatch(package.Url ?? "", @"^https://github\.com/WkJ01N/BiliDownload/releases/download/v[0-9.]+/youtube-win-x64\.zip$");
    private void OfferYoutube(ComponentPackage package) => ComponentPackages = ComponentPackages.Where(p => p.Id != "youtube").Append(package).ToArray();
    public async Task<bool> CheckYoutubeUpdateAsync(CancellationToken ct)
    {
        using var response = await componentHttp.GetAsync("https://github.com/WkJ01N/BiliDownload/releases/latest/download/youtube-component.json", HttpCompletionOption.ResponseHeadersRead, ct);
        response.EnsureSuccessStatusCode();
        await response.Content.LoadIntoBufferAsync(32768, ct);
        var candidate = JsonSerializer.Deserialize<ComponentPackage>(await response.Content.ReadAsStringAsync(ct));
        if (candidate == null || !TrustedYoutube(candidate)) throw new BiliException("YouTube 组件更新清单无效。");
        if (!IsNewer(candidate, ComponentPackages.Single(p => p.Id == "youtube"))) return false;
        OfferYoutube(candidate); return true;
    }
    public bool IsYoutubeActive(ComponentPackage package) => package.Id == "youtube" && string.Equals(activeYoutube?.Sha256, package.Sha256, StringComparison.OrdinalIgnoreCase);
    public void ActivateYoutube(ComponentPackage package)
    {
        if (!TrustedYoutube(package) || Components.InstalledPath(package) == null) throw new BiliException("组件尚未完成校验安装，请重新下载。");
        File.WriteAllText(ActiveYoutubeFile + ".tmp", JsonSerializer.Serialize(package));
        File.Move(ActiveYoutubeFile + ".tmp", ActiveYoutubeFile, true);
        var old = activeYoutube; activeYoutube = package;
        // An old engine can still be finishing a download. Its content-addressed directory is safe to keep.
        if (old != null && old.Sha256 != package.Sha256 && !Queue.Snapshot().Any(t => t.State is DownloadState.Downloading or DownloadState.Merging))
            try { Components.Remove(old); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }
    public void RemoveYoutube(ComponentPackage package)
    {
        Components.Remove(package);
        if (IsYoutubeActive(package)) { File.Delete(ActiveYoutubeFile); activeYoutube = null; }
    }
    private string SessionFile(bool x) => Path.Combine(DataDirectory, x ? "x-session.dat" : "youtube-session.dat");
    public bool HasSession(bool x) => File.Exists(SessionFile(x));
    private string? ReadCookies(bool x)
    {
        try { return HasSession(x) ? Encoding.UTF8.GetString(ProtectedData.Unprotect(File.ReadAllBytes(SessionFile(x)), null, DataProtectionScope.CurrentUser)) : null; }
        catch (CryptographicException) { throw new BiliException("会话无法解密，请重新导入。", x ? BiliErrorKind.XSession : BiliErrorKind.YoutubeSession); }
    }
    public void ImportSession(string path, bool x)
    {
        if (new FileInfo(path).Length > YoutubeCookies.MaximumBytes) throw new BiliException("会话文件超过 128 KiB，请仅导出该平台的记录。");
        var input = File.ReadAllText(path);
        SaveSessionCookies(input, x);
    }
    public void SaveSessionCookies(string netscapeInput, bool x)
    {
        var text = x ? YoutubeCookies.FilterX(netscapeInput) : YoutubeCookies.Filter(netscapeInput);
        var target = SessionFile(x);
        File.WriteAllBytes(target + ".tmp", ProtectedData.Protect(Encoding.UTF8.GetBytes(text), null, DataProtectionScope.CurrentUser));
        File.Move(target + ".tmp", target, true);
    }
    public void ClearSession(bool x) => File.Delete(SessionFile(x));
    public event Action? NetworkSettingsChanged;
    public event Action? ClipboardSettingsChanged;

    public void SaveLastParsedInput(string input)
    {
        if (settingsStore.CanSaveAutomatically && Settings.LastParsedInput != input)
            SaveSettings(Settings with { LastParsedInput = input });
    }

    public void SaveHomeGuideExpanded(bool expanded)
    {
        if (settingsStore.CanSaveAutomatically && Settings.HomeGuideExpanded != expanded)
            SaveSettings(Settings with { HomeGuideExpanded = expanded });
    }

    public int RecordClickableTipClicked()
    {
        var next = Math.Min(10, Math.Max(0, Settings.ClickableTipDismissCount) + 1);
        if (settingsStore.CanSaveAutomatically && Settings.ClickableTipDismissCount != next)
            SaveSettings(Settings with { ClickableTipDismissCount = next });
        return next;
    }

    public void SaveSettings(AppSettings settings)
    {
        settings = settings with
        {
            ConcurrentDownloads = AppSettings.NormalizeConcurrentDownloads(settings.ConcurrentDownloads),
            DownloadThreadsPerTask = AppSettings.NormalizeDownloadThreads(settings.DownloadThreadsPerTask),
            TaskSpeedLimitKbPerSecond = AppSettings.NormalizeTaskSpeedLimit(settings.TaskSpeedLimitKbPerSecond),
            QuickScrubberStyle = AppSettings.NormalizeQuickScrubberStyle(settings.QuickScrubberStyle),
            Network = settings.Network?.Validate()
        };
        settingsStore.Save(settings);
        var previous = Settings;
        Settings = settings;
        if (previous.MonitorClipboard != settings.MonitorClipboard || previous.DetectOnActivate != settings.DetectOnActivate)
            ClipboardSettingsChanged?.Invoke();
        if (previous.ConcurrentDownloads != settings.ConcurrentDownloads ||
            previous.TaskSpeedLimitKbPerSecond != settings.TaskSpeedLimitKbPerSecond)
            Queue?.UpdateLimits(settings.ConcurrentDownloads, settings.TaskSpeedLimitKbPerSecond);
        if (previous.Network != settings.Network)
        {
            Netease.ClearNetworkCache();
            NetworkSettingsChanged?.Invoke();
        }
    }
    private void RestoreBiliSession()
    {
        try
        {
            var bytes = File.ReadAllBytes(Path.Combine(DataDirectory, "session.dat"));
            var value = Encoding.UTF8.GetString(ProtectedData.Unprotect(bytes, null, DataProtectionScope.CurrentUser));
            Bili.Cookies.SetCookies(new Uri("https://www.bilibili.com"), value);
            Bili.RestoreSession();
        }
        catch (Exception ex) when (ex is CryptographicException or CookieException or IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
            foreach (Cookie cookie in Bili.Cookies.GetAllCookies()) cookie.Expired = true;
        }
    }
    public void SaveSession(BiliClient candidate)
    {
        var origin = new Uri("https://www.bilibili.com/");
        var cookies = candidate.Cookies.GetCookies(origin);
        if (string.IsNullOrEmpty(cookies["SESSDATA"]?.Value)) throw new BiliException("未获取到 B 站登录信息，请重新扫码。");
        var value = string.Join(", ", cookies.Cast<Cookie>().Select(c => $"{c.Name}={c.Value}; Domain=.bilibili.com; Path=/"));
        var file = Path.Combine(DataDirectory, "session.dat");
        File.WriteAllBytes(file + ".tmp", ProtectedData.Protect(Encoding.UTF8.GetBytes(value), null, DataProtectionScope.CurrentUser));
        File.Move(file + ".tmp", file, true);
        foreach (Cookie cookie in Bili.Cookies.GetAllCookies()) cookie.Expired = true;
        Bili.Cookies.Add(cookies);
        Bili.ConfirmLogin();
    }
    public void Logout()
    {
        File.Delete(Path.Combine(DataDirectory, "session.dat"));
        foreach (Cookie cookie in Bili.Cookies.GetAllCookies()) cookie.Expired = true;
        Bili.ClearSession();
    }
    private sealed record NeteaseSavedSession(string Cookie, string? Nickname, long UserId);
    private string NeteaseSessionFile => Path.Combine(DataDirectory, "netease-session.json");
    private void RestoreNeteaseSession()
    {
        try
        {
            if (!File.Exists(NeteaseSessionFile)) return;
            var value = Encoding.UTF8.GetString(ProtectedData.Unprotect(File.ReadAllBytes(NeteaseSessionFile), null, DataProtectionScope.CurrentUser));
            if (JsonSerializer.Deserialize<NeteaseSavedSession>(value) is { } saved)
                Netease.RestoreSession(NeteaseSession.Validate(saved.Cookie), saved.Nickname);
        }
        catch (Exception ex) when (ex is JsonException or CryptographicException or IOException or BiliException or CookieException or UnauthorizedAccessException or System.Security.SecurityException) { /* Keep other sessions available. */ }
    }
    public bool HasNeteaseSession() => File.Exists(NeteaseSessionFile);
    private void WriteNeteaseSession(string value, string? nickname, long userId)
    {
        var target = NeteaseSessionFile;
        var json = JsonSerializer.Serialize(new NeteaseSavedSession(value, nickname, userId));
        File.WriteAllBytes(target + ".tmp", ProtectedData.Protect(Encoding.UTF8.GetBytes(json), null, DataProtectionScope.CurrentUser));
        File.Move(target + ".tmp", target, true);
    }
    public void SaveNeteaseSession(string cookieHeader, string? nickname, long userId)
    {
        var value = NeteaseSession.Validate(cookieHeader);
        WriteNeteaseSession(value, nickname, userId);
        Netease.RestoreSession(value, nickname);
    }
    public async Task ImportNeteaseSessionAsync(string path, long expectedGeneration, CancellationToken ct)
    {
        string input;
        await using (var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 4096, useAsync: true))
        {
            if (stream.Length > NeteaseSession.MaximumBytes) throw new BiliException("会话文件超过 128 KiB，请仅导出网易云的记录。");
            using var reader = new StreamReader(stream);
            input = await reader.ReadToEndAsync(ct);
        }
        var cookie = NeteaseSession.Validate(input.Contains('\t') ? NeteaseSession.FromNetscape(input) : NeteaseSession.FromCookieHeader(input));
        var verified = await Netease.VerifyCookieHeaderAsync(cookie, ct)
            ?? throw new BiliException("网易云会话无效或已过期，未导入。", BiliErrorKind.NeteaseSession);
        ct.ThrowIfCancellationRequested();
        if (verified.Account.UserId <= 0) throw new BiliException("无法确认网易云账号，未导入会话。", BiliErrorKind.NeteaseSession);
        if (Netease.SessionGeneration != expectedGeneration) throw new BiliException("网易云账号已切换，未导入会话。");
        SaveNeteaseSession(verified.CookieHeader, verified.Account.Nickname, verified.Account.UserId);
    }
    public void ClearNeteaseSession()
    {
        File.Delete(NeteaseSessionFile);
        Netease.ClearSession();
    }
    public async Task<NeteaseAccount?> ValidateNeteaseAsync(CancellationToken ct = default)
    {
        var generation = Netease.SessionGeneration;
        var account = await Netease.FetchAccountAsync(ct);
        ct.ThrowIfCancellationRequested();
        if (generation != Netease.SessionGeneration) throw new BiliException("网易云账号已切换，请重试。");
        // Refresh the stored cookies without creating a new login generation.
        if (account != null)
            WriteNeteaseSession(NeteaseSession.Validate(Netease.ExportCookieHeader()), account.Nickname, account.UserId);
        return account;
    }
    private static string FindFfmpeg()
    {
        var bundled = Path.Combine(AppContext.BaseDirectory, "tools", "ffmpeg.exe");
        return File.Exists(bundled) ? bundled : "ffmpeg";
    }
    public async ValueTask DisposeAsync() { Notifications.Dispose(); await Queue.DisposeAsync(); Bili.Dispose(); Netease.Dispose(); componentHttp.Dispose(); }
}
