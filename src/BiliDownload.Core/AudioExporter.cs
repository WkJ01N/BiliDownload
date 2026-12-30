using System.Diagnostics;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static class AudioExporter
{
    private static readonly HttpClient covers = CreateCoverClient();
    internal static HttpClient CreateCoverClient(Func<NetworkSettings>? network = null) =>
        new(NetworkSettings.CreateHandler(network, allowAutoRedirect: false)) { Timeout = TimeSpan.FromSeconds(8) };
    private static BiliException NeedTool() => new("此格式需要完整版 FFmpeg，请在设置的组件管理中安装后重试。", BiliErrorKind.AudioComponent);

    internal static async Task<bool> Supports(string executable, string option, string name, CancellationToken ct) =>
        HasCapability(await ReadCapabilitiesAsync(executable, option, ct), name);

    internal static bool HasCapability(string? listing, string name) =>
        listing != null && Regex.IsMatch(listing, @"(?m)^\s*\S+\s+" + Regex.Escape(name) + @"\s");

    internal static async Task<string?> ReadCapabilitiesAsync(string executable, string option, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        using var p = new Process { StartInfo = new(executable) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true } };
        p.StartInfo.ArgumentList.Add("-hide_banner"); p.StartInfo.ArgumentList.Add(option);
        try { p.Start(); } catch (System.ComponentModel.Win32Exception) { return null; }
        using var registration = ct.Register(() => MediaDownloader.KillProcess(p));
        var output = p.StandardOutput.ReadToEndAsync(ct); var errors = p.StandardError.ReadToEndAsync(ct);
        await Task.WhenAll(p.WaitForExitAsync(), output, errors);
        ct.ThrowIfCancellationRequested();
        return p.ExitCode == 0 ? await output : null;
    }

    public static async Task CheckGifAsync(string executable, CancellationToken ct)
    {
        if (!await Supports(executable,"-encoders","gif",ct) || !await Supports(executable,"-filters","palettegen",ct) ||
            !await Supports(executable,"-filters","paletteuse",ct)) throw new BiliException("导出 GIF 需要完整版 FFmpeg，请在设置中安装后重试。", BiliErrorKind.AudioComponent);
    }
    public static async Task CheckAsync(string executable, AudioOutput output, CancellationToken ct)
    {
        if (output.Mp3Kbps != 0 && (!new[] { 320, 192, 128 }.Contains(output.Mp3Kbps) || !await Supports(executable, "-encoders", "libmp3lame", ct))) throw NeedTool();
        if ((output.Track.Mixed || output.Extension == ".opus" && output.Track.Container == "webm" || output.Extension == ".flac" && output.Track.Container is "audio/mp4" or "m4a") && !await Supports(executable, "-muxers", output.Mp3Kbps > 0 ? "mp3" : Muxer(output.Extension), ct)) throw NeedTool();
    }
    private static string Muxer(string ext) => ext switch { ".m4a" => "mp4", ".opus" => "opus", ".flac" => "flac", ".mp3" => "mp3", ".wav" => "wav", _ => throw NeedTool() };

    internal static bool TryEmbedLyrics(string staging, string lyrics, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        try
        {
            using var tagged = TagLib.File.Create(staging, TagLib.ReadStyle.None);
            tagged.Tag.Lyrics = lyrics;
            tagged.Save();
            return true;
        }
        catch (Exception)
        {
            ct.ThrowIfCancellationRequested();
            return false;
        }
    }

    public static async Task ExportAsync(string executable, IReadOnlyList<string> inputs, AudioOutput output, MediaItem item, string path,
        CancellationToken ct, HttpClient? coverRequests = null, Func<double, string, Task>? onProgress = null)
    {
        var head = new byte[12];
        using (var file = File.OpenRead(inputs[0])) file.ReadExactly(head);
        var magic = Encoding.ASCII.GetString(head);
        var direct = inputs.Count == 1 && !output.Track.Mixed && output.Mp3Kbps == 0 && output.Extension switch {
            ".m4a" => magic.Substring(4, 4) == "ftyp", ".flac" => magic.StartsWith("fLaC"), ".opus" => magic.StartsWith("OggS"), ".wav" => magic.StartsWith("RIFF"),
            ".mp3" => magic.StartsWith("ID3") || (head[0] == 0xFF && (head[1] & 0xE0) == 0xE0), _ => false };
        if (direct)
        {
            if (onProgress != null) await onProgress(0.05, "复制原始音频");
            await using var input = File.OpenRead(inputs[0]); await using var dest = File.Create(path);
            var totalBytes = input.Length;
            if (onProgress == null || totalBytes <= 0)
            {
                await input.CopyToAsync(dest, ct);
            }
            else
            {
                var buffer = new byte[128 * 1024];
                long copied = 0;
                var lastTick = Environment.TickCount64;
                int read;
                while ((read = await input.ReadAsync(buffer, ct)) > 0)
                {
                    await dest.WriteAsync(buffer.AsMemory(0, read), ct);
                    copied += read;
                    var now = Environment.TickCount64;
                    if (now - lastTick >= 150 || copied >= totalBytes)
                    {
                        lastTick = now;
                        var frac = Math.Clamp((double)copied / totalBytes, 0, 1);
                        await onProgress(0.05 + frac * 0.81, $"复制原始音频 ({(int)Math.Round(frac * 100)}%)");
                    }
                }
            }
        }
        else
        {
            var muxer = Muxer(output.Extension);
            if (!await Supports(executable, "-muxers", muxer, ct)) throw NeedTool();
            var label = output.Mp3Kbps > 0 ? "正在转码 MP3" : "正在封装音频";
            if (onProgress != null) await onProgress(0.05, label);
            var args = new List<string> { "-hide_banner", "-loglevel", onProgress == null ? "error" : "info", "-nostdin", "-y", "-protocol_whitelist", "file" };
            if (inputs.Count > 1)
            {
                var list = Path.Combine(Path.GetDirectoryName(path)!, "audio-segments.txt");
                await File.WriteAllLinesAsync(list, inputs.Select(f => "file '" + Path.GetFileName(f) + "'"), ct);
                args.AddRange(["-f","concat","-safe","1","-i",list]);
            }
            else args.AddRange(["-i",inputs[0]]);
            args.AddRange(["-map","0:a:0","-vn","-c:a",output.Mp3Kbps > 0 ? "libmp3lame" : "copy"]);
            if (output.Mp3Kbps > 0) args.AddRange(["-b:a",output.Mp3Kbps+"k","-ac",output.Track.Channels == 1 ? "1" : "2"]);
            if (muxer == "mp4") args.AddRange(["-movflags","+faststart"]);
            if (onProgress != null) args.AddRange(["-nostats", "-progress", "pipe:1"]);
            args.AddRange(["-f",muxer,path]);
            var tracker = onProgress == null ? null : new FfmpegProgressTracker(frac =>
                onProgress(0.05 + Math.Clamp(frac, 0, 1) * 0.81, $"{label} ({(int)Math.Round(Math.Clamp(frac, 0, 1) * 100)}%)"));
            try
            {
                await MediaDownloader.RunWithDiagnosticsAsync(executable, args, ct, requireAudio: item.X != null,
                    onOutputLine: tracker == null ? null : tracker.ReportAsync,
                    onDiagnosticLine: tracker == null ? null : tracker.ReadDiagnostic);
            }
            catch (BiliException ex) when (ex.Kind != BiliErrorKind.NoAudio && (output.Track.Mixed || output.Mp3Kbps == 0)) { throw new BiliException("音轨封装失败。请确认已安装完整版 FFmpeg，并检查源文件。", BiliErrorKind.AudioComponent); }
        }
        var tags = output.Track.Tags ?? new MusicTags(item.PartCount > 1 ? item.PartTitle : item.Title, Cover: item.Cover);
        byte[]? image = null;
        if (Uri.TryCreate(tags.Cover, UriKind.Absolute, out var raw) && BiliMediaCdn.SecureUri(raw) is { } url)
        {
            if (onProgress != null) await onProgress(0.88, "获取封面");
            try {
                using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
                deadline.CancelAfter(TimeSpan.FromSeconds(8));
                for (var hop = 0; hop <= BiliMediaCdn.MaxRedirects; hop++)
                {
                    using var response = await (coverRequests ?? covers).GetAsync(url, HttpCompletionOption.ResponseHeadersRead, deadline.Token);
                    if (BiliMediaCdn.IsRedirect(response.StatusCode) &&
                        BiliMediaCdn.ResolveRedirect(url, response.Headers.Location) is { } next)
                    {
                        url = next;
                        continue;
                    }
                    if (response.StatusCode != HttpStatusCode.OK) break;
                    await response.Content.LoadIntoBufferAsync(6 * 1024 * 1024, deadline.Token);
                    image = await response.Content.ReadAsByteArrayAsync(deadline.Token);
                    break;
                }
            } catch (Exception e) when (!ct.IsCancellationRequested && e is HttpRequestException or OperationCanceledException or IOException) { }
        }
        ct.ThrowIfCancellationRequested();
        if (onProgress != null) await onProgress(0.92, "写入音频标签");
        using var tagged = TagLib.File.Create(path, TagLib.ReadStyle.None);
        tagged.Tag.Title = tags.Title;
        if (!string.IsNullOrWhiteSpace(tags.Artist)) tagged.Tag.Performers = [tags.Artist];
        if (!string.IsNullOrWhiteSpace(tags.Album)) tagged.Tag.Album = tags.Album;
        if (image is { Length: > 8 } && (image[0] == 0xff && image[1] == 0xd8 || image[0] == 0x89 && image[1] == 0x50))
            tagged.Tag.Pictures = [new TagLib.Picture(new TagLib.ByteVector(image)) { Type = TagLib.PictureType.FrontCover, MimeType = image[0] == 0xff ? "image/jpeg" : "image/png" }];
        tagged.Save();
    }
}
