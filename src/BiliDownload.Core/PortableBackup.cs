using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public sealed class PortableBackup
{
    private const int SharedSchemaVersion = 1;
    private const int UiPreferencesSchemaVersion = 2;
    private const int MaxJsonBytes = 5 * 1024 * 1024;
    private const int MaxLinksPerGroup = 1000;
    private const int MaxTemplateLength = 256;
    private const int MaxProxyLength = 512;
    // The local renderer accepts literal text and sanitizes it only when creating a file.
    // Never serialize a pasted path, URL, authorization header or cookie assignment.
    private static readonly Regex PrivateTemplate = new(
        @"[/\\]|=\s*[^\s{]|(?:cookies?|authorization|sessdata|music_[ua]|bili_jct|csrf|token|password|signature|(?:api|access)[_-]?key|session(?:id)?|sid)\s*[:=]|(?:^|\s)bearer\s+",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private const string InvalidFormat = "配置与清单文件格式无效。";
    private const string TooManyLinks = "待下载清单与已完成清单各最多 1000 条链接。";
    private static readonly Encoding Utf8 = new UTF8Encoding(false, true);
    private static readonly string[] AccentColors = ["Pink", "Blue", "Jade", "Amber", "Dynamic"];

    private static bool IsValidAccentColor(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return false;
        if (AccentColors.Contains(value, StringComparer.OrdinalIgnoreCase)) return true;
        if (value.StartsWith("Custom:#", StringComparison.OrdinalIgnoreCase) && value.Length == 14)
            return uint.TryParse(value[8..], System.Globalization.NumberStyles.HexNumber, System.Globalization.CultureInfo.InvariantCulture, out _);
        return false;
    }

    private static string NormalizeAccentColor(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return "Pink";
        var preset = AccentColors.FirstOrDefault(color => color.Equals(value, StringComparison.OrdinalIgnoreCase));
        if (preset != null) return preset;
        if (value.StartsWith("Custom:#", StringComparison.OrdinalIgnoreCase) && value.Length == 14 &&
            uint.TryParse(value[8..], System.Globalization.NumberStyles.HexNumber, System.Globalization.CultureInfo.InvariantCulture, out var rgb))
            return $"Custom:#{rgb:X6}";
        return "Pink";
    }
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        WriteIndented = true,
        AllowDuplicateProperties = false,
        RespectNullableAnnotations = true,
        RespectRequiredConstructorParameters = true,
        UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        MaxDepth = 8
    };

    private readonly BackupDocument document;
    private readonly NetworkSettings network;
    public IReadOnlyList<string> PendingLinks { get; }
    public IReadOnlyList<string> CompletedLinks { get; }

    private PortableBackup(BackupDocument document, NetworkSettings network)
    {
        this.document = document;
        this.network = network;
        PendingLinks = Array.AsReadOnly(document.Links.Pending);
        CompletedLinks = Array.AsReadOnly(document.Links.Completed);
    }

    /// <summary>Creates a cross-platform v2 backup including the four shared UI preferences.</summary>
    public static PortableBackup Create(AppSettings settings, IEnumerable<DownloadTaskData> tasks) =>
        Create(settings, tasks, includeUiPreferences: true);

    /// <summary>
    /// Pass false to export v1 for older clients. Importing v1 leaves local UI preferences untouched.
    /// </summary>
    public static PortableBackup Create(AppSettings settings, IEnumerable<DownloadTaskData> tasks, bool includeUiPreferences)
    {
        var network = settings.EffectiveNetwork.RecoverStoredSettings();
        // Never leak proxy credentials into plain portable JSON backups.
        var exportProxy = NetworkSettings.StripProxyCredentials(network.ProxyAddress);
        var exportMode = network.Mode == ProxyMode.Custom && exportProxy.Length == 0 ? ProxyMode.System : network.Mode;
        if (exportProxy.Length > MaxProxyLength)
        {
            exportProxy = "";
            if (exportMode == ProxyMode.Custom) exportMode = ProxyMode.System;
        }
        var exportedNetwork = new NetworkSettings(exportMode, exportProxy, network.NeteaseRealIp);
        var preferences = new Preferences(
            settings.Theme is "Light" or "Dark" ? settings.Theme : "Default",
            NormalizeAccentColor(settings.AccentColor),
            settings.EffectiveListDensity,
            IsTemplateValid(settings.FileNameTemplate) ? settings.FileNameTemplate : FileNaming.DefaultTemplate,
            new(exportMode.ToString(), exportProxy, network.NeteaseRealIp),
            new(settings.ExpandRelatedItems, settings.AutoCollectionDirectory, settings.XSortByType,
                settings.SaveNeteaseLyrics, settings.EmbedNeteaseLyrics, settings.DownloadVideoSubtitles,
                Enum.IsDefined(settings.BiliDanmaku) ? settings.BiliDanmaku.ToString() : nameof(BiliDanmakuFormat.Disabled),
                AppSettings.NormalizeConcurrentDownloads(settings.ConcurrentDownloads),
                AppSettings.NormalizeTaskSpeedLimit(settings.TaskSpeedLimitKbPerSecond)),
            includeUiPreferences ? UiPreferences.From(settings) : null);

        var pending = new List<string>();
        var completed = new List<string>();
        var pendingSeen = new HashSet<string>(StringComparer.Ordinal);
        var completedSeen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var task in tasks.OrderByDescending(task => task.CreatedAt))
        {
            if (pending.Count == MaxLinksPerGroup && completed.Count == MaxLinksPerGroup) break;
            if (task.State == DownloadState.Canceled || task.Item == null || PortableLinkImport.SourceFor(task.Item) is not { } source) continue;
            if (task.State == DownloadState.Completed)
            {
                if (completed.Count < MaxLinksPerGroup && completedSeen.Add(source)) completed.Add(source);
            }
            else if (pending.Count < MaxLinksPerGroup && pendingSeen.Add(source)) pending.Add(source);
        }
        var version = preferences.Ui == null ? SharedSchemaVersion : UiPreferencesSchemaVersion;
        return new(new(version, preferences, new(pending.ToArray(), completed.ToArray())), exportedNetwork);
    }

    public Task WriteAsync(Stream output, CancellationToken ct = default) =>
        JsonSerializer.SerializeAsync(output, document, JsonOptions, ct);

    public static async Task<PortableBackup> ReadAsync(Stream input, CancellationToken ct = default)
    {
        var content = await PortableLinkImport.ReadBoundedAsync(input, MaxJsonBytes, "配置与清单文件不能超过 5 MB。", ct)
            .ConfigureAwait(false);
        if (content.Span.StartsWith<byte>([0xef, 0xbb, 0xbf])) content = content[3..];
        try
        {
            using var json = JsonDocument.Parse(content, new JsonDocumentOptions { MaxDepth = 8, AllowDuplicateProperties = false });
            var root = json.RootElement;
            if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty("schemaVersion", out var version) ||
                version.ValueKind != JsonValueKind.Number || !version.TryGetInt32(out var number))
                throw new InvalidDataException(InvalidFormat);
            if (number is not (SharedSchemaVersion or UiPreferencesSchemaVersion))
                throw new InvalidDataException("此配置与清单文件的版本不受支持。");

            var document = root.Deserialize<BackupDocument>(JsonOptions) ?? throw new InvalidDataException(InvalidFormat);
            var settings = document.Settings;
            var hasUi = root.GetProperty("settings").TryGetProperty("ui", out _);
            if (number == UiPreferencesSchemaVersion ? settings.Ui is null : hasUi)
                throw new InvalidDataException(InvalidFormat);
            if (settings.Theme is not ("Default" or "Light" or "Dark") || !IsValidAccentColor(settings.AccentColor) ||
                settings.ListDensity != AppSettings.NormalizeListDensity(settings.ListDensity) ||
                !IsTemplateValid(settings.FileNameTemplate) ||
                settings.Network.ProxyAddress.Length > MaxProxyLength || settings.Network.NeteaseRealIp.Length > 15 ||
                !TryReadEnum(settings.Network.Mode, out ProxyMode mode) ||
                !TryReadEnum(settings.Downloads.BiliDanmaku, out BiliDanmakuFormat _) ||
                settings.Downloads.ConcurrentDownloads is < 1 or > 4 || settings.Downloads.TaskSpeedLimitKbPerSecond < 0)
                throw new InvalidDataException(InvalidFormat);

            if (NetworkSettings.HasProxyCredentials(settings.Network.ProxyAddress))
                throw new InvalidDataException(InvalidFormat);
            var network = new NetworkSettings(mode, settings.Network.ProxyAddress, settings.Network.NeteaseRealIp).Validate();
            var links = new LinkGroups(ValidateLinks(document.Links.Pending), ValidateLinks(document.Links.Completed));
            var portableNetwork = new NetworkPreferences(network.Mode.ToString(), network.ProxyAddress, network.NeteaseRealIp);
            return new(document with { Settings = settings with { Network = portableNetwork }, Links = links }, network);
        }
        catch (Exception ex) when (ex is JsonException or BiliException or InvalidOperationException)
        {
            throw new InvalidDataException(InvalidFormat, ex);
        }
    }

    public AppSettings ApplyTo(AppSettings current)
    {
        var settings = document.Settings;
        var downloads = settings.Downloads;
        var restored = current with
        {
            Theme = settings.Theme,
            AccentColor = settings.AccentColor,
            ListDensity = settings.ListDensity,
            FileNameTemplate = settings.FileNameTemplate,
            Network = network,
            ExpandRelatedItems = downloads.ExpandRelatedItems,
            AutoCollectionDirectory = downloads.AutoCollectionDirectory,
            XSortByType = downloads.XSortByType,
            SaveNeteaseLyrics = downloads.SaveNeteaseLyrics,
            EmbedNeteaseLyrics = downloads.EmbedNeteaseLyrics,
            DownloadVideoSubtitles = downloads.DownloadVideoSubtitles,
            BiliDanmaku = Enum.Parse<BiliDanmakuFormat>(downloads.BiliDanmaku),
            ConcurrentDownloads = downloads.ConcurrentDownloads,
            TaskSpeedLimitKbPerSecond = downloads.TaskSpeedLimitKbPerSecond
        };
        return settings.Ui?.ApplyTo(restored) ?? restored;
    }

    private static bool IsTemplateValid(string? template)
    {
        if (template is not { Length: <= MaxTemplateLength } || template.Any(char.IsControl) || PrivateTemplate.IsMatch(template)) return false;
        try
        {
            _ = Utf8.GetByteCount(template);
            FileNaming.Validate(template);
        }
        catch (Exception ex) when (ex is EncoderFallbackException or BiliException)
        {
            return false;
        }
        return true;
    }

    private static bool TryReadEnum<T>(string text, out T value) where T : struct, Enum =>
        Enum.TryParse(text, out value) && Enum.GetName(value) == text;

    private static string[] ValidateLinks(string[] urls)
    {
        if (urls.Length > MaxLinksPerGroup) throw new InvalidDataException(TooManyLinks);
        var result = new List<string>(urls.Length);
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var url in urls)
        {
            var link = PortableLinkImport.Normalize(url, allowShort: true) ?? throw new InvalidDataException(InvalidFormat);
            if (seen.Add(link)) result.Add(link);
        }
        return result.ToArray();
    }

    // This wire model is the complete export allowlist. Do not serialize AppSettings or download task records.
    private sealed record BackupDocument(int SchemaVersion, Preferences Settings, LinkGroups Links);
    private sealed record Preferences(string Theme, string AccentColor, string ListDensity, string FileNameTemplate,
        NetworkPreferences Network, DownloadPreferences Downloads,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] UiPreferences? Ui = null);
    private sealed record NetworkPreferences(string Mode, string ProxyAddress, string NeteaseRealIp);
    private sealed record DownloadPreferences(bool ExpandRelatedItems, bool AutoCollectionDirectory, bool XSortByType,
        bool SaveNeteaseLyrics, bool EmbedNeteaseLyrics, bool DownloadVideoSubtitles, string BiliDanmaku,
        int ConcurrentDownloads, int TaskSpeedLimitKbPerSecond);
    private sealed record UiPreferences(bool AutoJumpToQueueOnDownload, bool AutoJumpToCompletedOnFinish,
        bool ShowSettingDescriptions, bool ShowHomeQuickFab)
    {
        public static UiPreferences From(AppSettings settings) => new(
            settings.AutoJumpToQueueOnDownload, settings.AutoJumpToCompletedOnFinish,
            settings.ShowSettingDescriptions, settings.ShowHomeQuickFab);

        public AppSettings ApplyTo(AppSettings settings) => settings with
        {
            AutoJumpToQueueOnDownload = AutoJumpToQueueOnDownload,
            AutoJumpToCompletedOnFinish = AutoJumpToCompletedOnFinish,
            ShowSettingDescriptions = ShowSettingDescriptions,
            ShowHomeQuickFab = ShowHomeQuickFab
        };
    }
    private sealed record LinkGroups(string[] Pending, string[] Completed);
}
