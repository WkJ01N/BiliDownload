using System.ComponentModel;
using System.Globalization;
using System.Text.Json;

namespace BiliDownload.Core;

public enum LocalAudioFormat { Original, Mp3_320, Mp3_192, Mp3_128, Flac, M4a, Wav, Ogg }

public sealed record LocalAudioOptions(LocalAudioFormat Format = LocalAudioFormat.Original, bool WriteReplayGain = false);
public sealed record LocalAudioTags(string Title, string Artist, string Album, byte[]? Cover)
{
    public FileIdentity? Snapshot { get; init; }
}
public sealed record LocalReplayGain(double GainDecibels, double Peak);

public static class LocalAudioToolbox
{
    private const int MaximumCoverBytes = 8 * 1024 * 1024;
    private const string NoReplayGain = "音频已保存，未能写入音量均衡信息。";
    private static readonly string[] LocalInputArguments = ["-hide_banner", "-nostdin", "-protocol_whitelist", "file"];
    public static IReadOnlyList<string> AudioExtensions { get; } = Array.AsReadOnly(new[] { ".mp3", ".flac", ".m4a", ".wav", ".ogg" });

    private sealed record Preset(string Extension, string Muxer, string Encoder, string[] Arguments);
    private static readonly Preset Mp3High = new(".mp3", "mp3", "libmp3lame", ["-b:a", "320k", "-ac", "2"]);
    private static readonly Preset Mp3Medium = new(".mp3", "mp3", "libmp3lame", ["-b:a", "192k", "-ac", "2"]);
    private static readonly Preset Mp3Standard = new(".mp3", "mp3", "libmp3lame", ["-b:a", "128k", "-ac", "2"]);
    private static readonly Preset Flac = new(".flac", "flac", "flac", []);
    private static readonly Preset M4a = new(".m4a", "mp4", "aac", ["-b:a", "256k", "-movflags", "+faststart"]);
    private static readonly Preset Wav = new(".wav", "wav", "pcm_s16le", []);
    private static readonly Preset Ogg = new(".ogg", "ogg", "libvorbis", ["-q:a", "5"]);

    private static Preset Settings(LocalAudioFormat format) => format switch
    {
        LocalAudioFormat.Mp3_320 => Mp3High,
        LocalAudioFormat.Mp3_192 => Mp3Medium,
        LocalAudioFormat.Mp3_128 => Mp3Standard,
        LocalAudioFormat.Flac => Flac,
        LocalAudioFormat.M4a => M4a,
        LocalAudioFormat.Wav => Wav,
        LocalAudioFormat.Ogg => Ogg,
        _ => throw new ArgumentOutOfRangeException(nameof(format))
    };

    private static BiliException NeedFfmpeg() =>
        new("选择的操作需要完整版 FFmpeg，请在设置的组件管理中安装后重试。", BiliErrorKind.AudioComponent);

    public static async Task CheckAsync(string ffmpeg, LocalAudioOptions options, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (options.Format == LocalAudioFormat.Original && !options.WriteReplayGain) return;
        if (string.IsNullOrWhiteSpace(ffmpeg)) throw NeedFfmpeg();
        if (options.Format != LocalAudioFormat.Original)
        {
            var preset = Settings(options.Format);
            if (!await AudioExporter.Supports(ffmpeg, "-muxers", preset.Muxer, ct) ||
                !await AudioExporter.Supports(ffmpeg, "-encoders", preset.Encoder, ct)) throw NeedFfmpeg();
        }
        if (options.WriteReplayGain && !await AudioExporter.Supports(ffmpeg, "-filters", "loudnorm", ct)) throw NeedFfmpeg();
    }

    public static string[] BuildTranscodeArguments(LocalAudioFormat format, string input, string output)
    {
        var preset = Settings(format);
        return [.. LocalInputArguments, "-loglevel", "error", "-y", "-i", input,
            "-map", "0:a:0", "-vn", "-map_metadata", "0", "-c:a", preset.Encoder,
            .. preset.Arguments, "-f", preset.Muxer, output];
    }

    public static string[] BuildReplayGainArguments(string input) =>
        [.. LocalInputArguments, "-loglevel", "info", "-nostats", "-i", input, "-map", "0:a:0", "-vn",
            "-af", "loudnorm=I=-18:TP=-1.0:LRA=11:print_format=json", "-f", "null", "-"];

    public static LocalReplayGain? ParseReplayGain(string diagnostics)
    {
        var end = diagnostics.LastIndexOf('}');
        while (end > 0)
        {
            var start = diagnostics.LastIndexOf('{', end - 1);
            if (start < 0) break;
            try
            {
                using var json = JsonDocument.Parse(diagnostics.AsMemory(start, end - start + 1));
                if (TryMeasurement(json.RootElement, "input_i", out var loudness) &&
                    TryMeasurement(json.RootElement, "input_tp", out var peak))
                {
                    // ReplayGain uses a playback reference of -18 LUFS and stores a linear peak.
                    var amplitude = Math.Pow(10, peak / 20);
                    if (double.IsFinite(amplitude) && amplitude > 0)
                        return new(-18 - loudness, amplitude);
                }
            }
            catch (JsonException) { }
            end = start == 0 ? -1 : diagnostics.LastIndexOf('}', start - 1);
        }
        return null;
    }

    private static bool TryMeasurement(JsonElement json, string property, out double result)
    {
        result = 0;
        if (json.ValueKind != JsonValueKind.Object || !json.TryGetProperty(property, out var field)) return false;
        var numeric = field.ValueKind switch
        {
            JsonValueKind.String => double.TryParse(field.GetString(), NumberStyles.Float, CultureInfo.InvariantCulture, out result),
            JsonValueKind.Number => field.TryGetDouble(out result),
            _ => false
        };
        return numeric && double.IsFinite(result);
    }

    public static Task<LocalUnlockResult> ConvertPathsAsync(IReadOnlyList<string> paths, string directory, LocalAudioOptions options,
        string ffmpeg, IProgress<LocalUnlockProgress>? progress = null, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (options.Format == LocalAudioFormat.Original) throw new ArgumentException("请选择转码输出格式。", nameof(options));
        return ProcessPathsAsync(paths, directory, options, ffmpeg, false, progress, ct);
    }

    internal static Task<LocalUnlockResult> ProcessPathsAsync(IReadOnlyList<string> paths, string directory, LocalAudioOptions options,
        string ffmpeg, bool unlock, IProgress<LocalUnlockProgress>? progress, CancellationToken ct)
    {
        ArgumentNullException.ThrowIfNull(paths);
        ArgumentException.ThrowIfNullOrWhiteSpace(directory);
        return Task.Run(async () =>
        {
            var results = new List<LocalUnlockFileResult>();
            var total = 0;
            try
            {
                ct.ThrowIfCancellationRequested();
                await CheckAsync(ffmpeg, options, ct);
                progress?.Report(new(0, 0, null, IsScanning: true));
                var files = LocalAudioUnlock.FindFiles(paths, ct, unlock ? null :
                    static path => AudioExtensions.Contains(Path.GetExtension(path), StringComparer.OrdinalIgnoreCase));
                total = files.Count;
                if (total > 0) Directory.CreateDirectory(directory);
                foreach (var path in files)
                {
                    ct.ThrowIfCancellationRequested();
                    var current = new LocalUnlockProgress(results.Count, total, path);
                    progress?.Report(current);
                    results.Add(await ProcessOneAsync(path, directory, options, ffmpeg, unlock, progress == null ? null :
                        fraction => progress.Report(current with { CurrentFileFraction = fraction / 2 }), ct));
                }
                progress?.Report(new(results.Count, total, null));
                return new LocalUnlockResult(results);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                return new LocalUnlockResult(results) { Canceled = true, TotalCount = total };
            }
        });
    }

    private static async Task<LocalUnlockFileResult> ProcessOneAsync(string source, string directory,
        LocalAudioOptions options, string ffmpeg, bool unlock, Action<double>? progress, CancellationToken ct)
    {
        var staging = Path.Combine(directory, $".audio-{Guid.NewGuid():N}");
        string? decodedPath = null;
        string? convertedPath = null;
        try
        {
            var input = source;
            string? tagWarning = null;
            if (unlock)
            {
                var decoded = LocalAudioUnlock.DecodeToFile(source, staging, progress, ct);
                decodedPath = staging + decoded.Extension;
                File.Move(staging, decodedPath);
                tagWarning = LocalAudioUnlock.ApplyTags(decodedPath, decoded, ct);
                input = decodedPath;
            }

            var output = input;
            if (options.Format != LocalAudioFormat.Original)
            {
                convertedPath = staging + "-converted" + Settings(options.Format).Extension;
                await MediaDownloader.RunAsync(ffmpeg, BuildTranscodeArguments(options.Format, input, convertedPath), ct);
                if (new FileInfo(convertedPath).Length == 0) throw new BiliException("转码未生成有效音频。");
                CopyTags(input, convertedPath, ct);
                output = convertedPath;
            }
            var warning = options.WriteReplayGain ? await ApplyReplayGainAsync(ffmpeg, output, ct) : null;
            if (tagWarning != null) warning = tagWarning + warning;
            ct.ThrowIfCancellationRequested();
            var name = FileNaming.Normalize(Path.GetFileNameWithoutExtension(source), Path.GetExtension(output));
            return new(source, FileNaming.MoveUnique(output, directory, name), warning);
        }
        catch (BiliException error) { return new(source, null, error.Message); }
        catch (Win32Exception) { return new(source, null, NeedFfmpeg().Message); }
        catch (FileNotFoundException) { return new(source, null, "文件不存在。"); }
        catch (IOException) { return new(source, null, "文件读取或写入失败，请检查目录权限和磁盘空间。"); }
        catch (UnauthorizedAccessException) { return new(source, null, "没有权限读取或写入文件。"); }
        catch (Exception error) when (error is TagLib.UnsupportedFormatException or TagLib.CorruptFileException)
        {
            return new(source, null, "无法保留音频标签，请检查文件格式或完整性。");
        }
        finally
        {
            LocalAudioUnlock.TryDelete(staging);
            if (decodedPath != null) LocalAudioUnlock.TryDelete(decodedPath);
            if (convertedPath != null) LocalAudioUnlock.TryDelete(convertedPath);
        }
    }

    private static void CopyTags(string source, string output, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        TagLib.File original;
        try
        {
            original = TagLib.File.Create(source, TagLib.ReadStyle.None);
        }
        catch (Exception error) when (error is TagLib.UnsupportedFormatException or TagLib.CorruptFileException)
        {
            // Some unlocked containers (e.g. raw .aac/.dff) are not readable by TagLib; keep FFmpeg's converted output.
            return;
        }
        using (original)
        using (var converted = TagLib.File.Create(output, TagLib.ReadStyle.None))
        {
            // FFmpeg carries format-specific metadata. TagLib also restores portable tags and pictures.
            var sourceTag = original.Tag;
            var targetTag = converted.Tag;
            if (converted is TagLib.Mpeg4.File)
                CopyAppleTags(sourceTag, targetTag);
            else
                sourceTag.CopyTo(targetTag, true);
            if (sourceTag.Lyrics is { Length: > 0 } lyrics) targetTag.Lyrics = lyrics;
            if (double.IsFinite(sourceTag.ReplayGainTrackGain) && double.IsFinite(sourceTag.ReplayGainTrackPeak))
                WriteReplayGainTag(converted, sourceTag.ReplayGainTrackGain, sourceTag.ReplayGainTrackPeak);
            else
            {
                if (double.IsFinite(sourceTag.ReplayGainTrackGain)) targetTag.ReplayGainTrackGain = sourceTag.ReplayGainTrackGain;
                if (double.IsFinite(sourceTag.ReplayGainTrackPeak)) targetTag.ReplayGainTrackPeak = sourceTag.ReplayGainTrackPeak;
            }
            if (double.IsFinite(sourceTag.ReplayGainAlbumGain)) targetTag.ReplayGainAlbumGain = sourceTag.ReplayGainAlbumGain;
            if (double.IsFinite(sourceTag.ReplayGainAlbumPeak)) targetTag.ReplayGainAlbumPeak = sourceTag.ReplayGainAlbumPeak;
            targetTag.Pictures = sourceTag.Pictures;
            converted.Save();
        }
    }

    private static void CopyAppleTags(TagLib.Tag source, TagLib.Tag target)
    {
        // Some AppleTag setters in TagLibSharp 2.3 reject absent fields during generic tag copy.
        target.Title = source.Title;
        target.Performers = source.Performers;
        if (source.PerformersRole is { } roles && roles.Any(role => !string.IsNullOrEmpty(role)))
            target.PerformersRole = roles.Select(role => role ?? "").ToArray();
        target.Album = source.Album;
        target.AlbumArtists = source.AlbumArtists;
        target.Composers = source.Composers;
        target.Genres = source.Genres;
        target.Comment = source.Comment;
        target.Year = source.Year;
        target.Track = source.Track;
        target.TrackCount = source.TrackCount;
        target.Disc = source.Disc;
        target.DiscCount = source.DiscCount;
        target.Grouping = source.Grouping;
        target.Copyright = source.Copyright;
        target.BeatsPerMinute = source.BeatsPerMinute;
        target.TitleSort = source.TitleSort;
        target.PerformersSort = source.PerformersSort;
        target.AlbumSort = source.AlbumSort;
        target.AlbumArtistsSort = source.AlbumArtistsSort;
        target.ComposersSort = source.ComposersSort;
        if (source.MusicBrainzArtistId is { Length: > 0 } artistId) target.MusicBrainzArtistId = artistId;
        if (source.MusicBrainzReleaseId is { Length: > 0 } releaseId) target.MusicBrainzReleaseId = releaseId;
        if (source.MusicBrainzTrackId is { Length: > 0 } trackId) target.MusicBrainzTrackId = trackId;
    }

    private static string GainText(double gain) => FormattableString.Invariant($"{gain:+0.00;-0.00;+0.00} dB");
    private static string PeakText(double peak) => peak.ToString("0.00000000", CultureInfo.InvariantCulture);

    private static void WriteReplayGainTag(TagLib.File file, double gainDecibels, double peak)
    {
        if (file.GetTag(TagLib.TagTypes.Apple) is TagLib.Mpeg4.AppleTag apple)
        {
            apple.SetDashBox("com.apple.iTunes", "replaygain_track_gain", GainText(gainDecibels));
            apple.SetDashBox("com.apple.iTunes", "replaygain_track_peak", PeakText(peak));
            return;
        }
        file.Tag.ReplayGainTrackGain = gainDecibels;
        file.Tag.ReplayGainTrackPeak = peak;
    }

    internal static bool ReplayGainMatches(string path, LocalReplayGain expected)
    {
        using var file = TagLib.File.Create(path, TagLib.ReadStyle.None);
        if (file.GetTag(TagLib.TagTypes.Apple) is TagLib.Mpeg4.AppleTag apple)
        {
            var peakText = apple.GetDashBox("com.apple.iTunes", "replaygain_track_peak");
            return apple.GetDashBox("com.apple.iTunes", "replaygain_track_gain") == GainText(expected.GainDecibels) &&
                peakText == PeakText(expected.Peak) && peakText != "0.00000000";
        }

        // TagLib rounds gain to hundredths of a dB and may serialize the peak to six places.
        var gain = file.Tag.ReplayGainTrackGain;
        var peak = file.Tag.ReplayGainTrackPeak;
        return double.IsFinite(gain) && double.IsFinite(peak) && peak > 0 &&
            Math.Abs(gain - expected.GainDecibels) <= 0.0050001 && Math.Abs(peak - expected.Peak) <= 0.00000051;
    }

    private static Task<string?> ApplyReplayGainAsync(string ffmpeg, string path, CancellationToken ct) =>
        ApplyReplayGainAsync(path, token => MediaDownloader.RunWithDiagnosticsAsync(ffmpeg, BuildReplayGainArguments(path), token), ct);

    internal static async Task<string?> ApplyReplayGainAsync(string path, Func<CancellationToken, Task<string>> analyze, CancellationToken ct)
    {
        try
        {
            ct.ThrowIfCancellationRequested();
            var diagnostic = await analyze(ct);
            ct.ThrowIfCancellationRequested();
            if (ParseReplayGain(diagnostic) is not { } gain) return NoReplayGain;
            await EditAtomicFileAsync(path, file => WriteReplayGainTag(file, gain.GainDecibels, gain.Peak), ct, verify: staging =>
            {
                if (!ReplayGainMatches(staging, gain)) throw new BiliException(NoReplayGain);
            });
            return null;
        }
        catch (Exception error) when (error is BiliException or IOException or UnauthorizedAccessException or Win32Exception or
            TagLib.UnsupportedFormatException or TagLib.CorruptFileException or NotSupportedException or
            InvalidOperationException or ArgumentException or FormatException)
        {
            ct.ThrowIfCancellationRequested();
            return NoReplayGain;
        }
    }

    public static Task<LocalAudioTags> ReadTagsAsync(string path, CancellationToken ct = default) => Task.Run(() =>
    {
        ct.ThrowIfCancellationRequested();
        try
        {
            var snapshot = FileIdentity.Capture(path);
            using var file = TagLib.File.Create(path, TagLib.ReadStyle.None);
            var tag = file.Tag;
            var cover = tag.Pictures.FirstOrDefault(picture => picture.Type == TagLib.PictureType.FrontCover)
                ?? tag.Pictures.FirstOrDefault();
            return new LocalAudioTags(tag.Title ?? "", string.Join(" / ", tag.Performers), tag.Album ?? "",
                cover?.Data is { Count: > 0 and <= MaximumCoverBytes } data ? data.Data : null) { Snapshot = snapshot };
        }
        catch (Exception error) when (error is TagLib.UnsupportedFormatException or TagLib.CorruptFileException)
        {
            throw new BiliException("无法读取音频标签，请检查文件格式。");
        }
    }, ct);

    public static Task SaveTagsAsync(string path, string title, string artist, string album, string? coverPath = null,
        CancellationToken ct = default, FileIdentity? snapshot = null) => Task.Run(async () =>
    {
        var cover = coverPath == null ? null : await ReadCoverAsync(coverPath, ct);
        try
        {
            await EditAtomicFileAsync(path, file =>
            {
                var tag = file.Tag;
                if (title != (tag.Title ?? "")) tag.Title = title.Trim();
                if (artist != string.Join(" / ", tag.Performers))
                    tag.Performers = artist.Split(" / ", StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
                if (album != (tag.Album ?? "")) tag.Album = album.Trim();
                if (cover != null)
                {
                    // MP4 covr atoms do not retain picture roles, so the first attachment is the cover.
                    var otherPictures = Path.GetExtension(path).Equals(".m4a", StringComparison.OrdinalIgnoreCase)
                        ? tag.Pictures.Skip(1) : tag.Pictures.Where(picture => picture.Type != TagLib.PictureType.FrontCover);
                    tag.Pictures = [cover, .. otherPictures];
                }
            }, ct, snapshot);
        }
        catch (Exception error) when (error is TagLib.UnsupportedFormatException or TagLib.CorruptFileException)
        {
            throw new BiliException("无法写入音频标签，请检查文件格式。");
        }
    }, ct);

    private static async Task<TagLib.Picture> ReadCoverAsync(string path, CancellationToken ct)
    {
        await using var input = File.OpenRead(path);
        var length = input.Length;
        if (length is <= 0 or > MaximumCoverBytes) throw new BiliException("封面图片不能超过 8 MB。");
        var bytes = new byte[(int)length];
        await input.ReadExactlyAsync(bytes, ct);
        var mime = bytes.AsSpan().StartsWith(new byte[] { 0xFF, 0xD8, 0xFF }) ? "image/jpeg" :
            bytes.AsSpan().StartsWith(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }) ? "image/png" : null;
        if (mime == null) throw new BiliException("请选择 JPEG 或 PNG 封面。");
        return new TagLib.Picture(new TagLib.ByteVector(bytes)) { Type = TagLib.PictureType.FrontCover, MimeType = mime, Description = "Cover" };
    }

    private static FileIdentity VerifySnapshot(string path, FileIdentity? expected)
    {
        try
        {
            if (File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint)) throw new BiliException("请选择音频文件本身。");
            var current = FileIdentity.Capture(path);
            if (expected == null || expected.Matches(current)) return current;
        }
        catch (FileNotFoundException) when (expected != null) { }
        catch (DirectoryNotFoundException) when (expected != null) { }
        throw new BiliException("音频文件已被更改或移动，请重新打开后再保存。");
    }

    private static async Task EditAtomicFileAsync(string path, Action<TagLib.File> edit, CancellationToken ct,
        FileIdentity? snapshot = null, Action<string>? verify = null)
    {
        var source = Path.GetFullPath(path);
        var original = VerifySnapshot(source, snapshot);
        var staging = Path.Combine(Path.GetDirectoryName(source)!, $".audio-tags-{Guid.NewGuid():N}" + Path.GetExtension(source));
        try
        {
            await using (var input = File.OpenRead(source))
            await using (var output = new FileStream(staging, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920, true))
                await input.CopyToAsync(output, ct);
            ct.ThrowIfCancellationRequested();
            using (var file = TagLib.File.Create(staging, TagLib.ReadStyle.None))
            {
                edit(file);
                file.Save();
            }
            // Some containers accept the setters but discard fields during Save.
            verify?.Invoke(staging);
            ct.ThrowIfCancellationRequested();
            VerifySnapshot(source, original);
            File.Replace(staging, source, null);
        }
        finally { LocalAudioUnlock.TryDelete(staging); }
    }
}
