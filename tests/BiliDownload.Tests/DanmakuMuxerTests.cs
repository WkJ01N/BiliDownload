using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DanmakuMuxerTests : IDisposable
{
    private readonly string work = Directory.CreateTempSubdirectory("弹幕 test's files ").FullName;
    private static readonly byte[] Ass = "test ASS contents"u8.ToArray();

    [Theory]
    [InlineData(false, "0:a:0?", "1:s:0")]
    [InlineData(true, "1:a:0", "2:s:0")]
    public async Task MkvMapsAudioAndAssAndCopiesStreams(bool separateAudio, string audioMap, string assMap)
    {
        var output = Path.Combine(work, "merged.mkv");
        var audio = separateAudio ? Path.Combine(work, "audio.part") : null;
        var muxer = new DanmakuMuxer(Capabilities, async (_, args, directory, _, _, ct) =>
        {
            Assert.Equal(work, directory);
            Assert.Equal(Ass, await File.ReadAllBytesAsync(Path.Combine(directory, "danmaku.ass"), ct));
            Assert.Equal(["0:v:0", audioMap, assMap], ValuesAfter(args, "-map"));
            Assert.Equal(["copy"], ValuesAfter(args, "-c"));
            Assert.Equal(["matroska"], ValuesAfter(args, "-f"));
            Assert.Equal(["language=chi", "title=B站弹幕"], ValuesAfter(args, "-metadata:s:s:0"));
            Assert.Equal(["default"], ValuesAfter(args, "-disposition:s:0"));
            Assert.Equal("danmaku.ass", ValuesAfter(args, "-i")[^1]);
            Assert.Equal(output, args[^1]);
            await File.WriteAllBytesAsync(output, [1], ct);
        });

        await muxer.MuxAsync("ffmpeg", BiliDanmakuFormat.EmbedMkv, [Path.Combine(work, "video.part")], audio,
            Ass, work, output, null, CancellationToken.None);

        Assert.True(File.Exists(output));
        Assert.False(File.Exists(Path.Combine(work, "danmaku.ass")));
    }

    [Fact]
    public async Task BurnTriesOnlyLgplEncodersAndReportsSoftwareFallbackProgress()
    {
        var attempts = new List<string>();
        var updates = new List<(double? fraction, bool hardware)>();
        var output = Path.Combine(work, "merged.mp4");
        var muxer = new DanmakuMuxer(Capabilities, async (_, args, directory, report, diagnostic, ct) =>
        {
            Assert.Equal(work, directory);
            Assert.False(File.Exists(output));
            Assert.True(File.Exists(Path.Combine(directory, "danmaku.ass")));
            Assert.Equal(["ass=danmaku.ass"], ValuesAfter(args, "-vf"));
            Assert.Equal(["yuv420p"], ValuesAfter(args, "-pix_fmt"));
            Assert.Equal(["copy"], ValuesAfter(args, "-c:a"));
            Assert.Equal(["+faststart"], ValuesAfter(args, "-movflags"));
            Assert.Equal(["pipe:1"], ValuesAfter(args, "-progress"));
            var encoder = Assert.Single(ValuesAfter(args, "-c:v"));
            attempts.Add(encoder);
            await File.WriteAllBytesAsync(output, [1], ct);
            if (encoder != "libopenh264") throw new BiliException("Hardware encoder unavailable");
            diagnostic!("  Duration: 00:01:20.25, start: 0.000000, bitrate: 1000 kb/s");
            await report!("out_time_us=N/A");
            await report("out_time_us=40125000");
            await report("out_time_us=20000000");
            await report("out_time_us=80250000");
        });

        await muxer.MuxAsync("ffmpeg", BiliDanmakuFormat.BurnMp4, [Path.Combine(work, "video.part")], null,
            Ass, work, output, (fraction, hardware) =>
            {
                updates.Add((fraction, hardware));
                return Task.CompletedTask;
            }, CancellationToken.None);

        Assert.Equal(["h264_nvenc", "h264_qsv", "h264_amf", "h264_mf", "libopenh264"], attempts);
        Assert.Equal<(double?, bool)>([(null, true), (null, true), (null, true), (null, true),
            (null, false), (0.5, false), (1, false)], updates);
        Assert.True(File.Exists(output));
        Assert.False(File.Exists(Path.Combine(work, "danmaku.ass")));
    }

    [Theory]
    [InlineData("h264_nvenc", "-rc vbr -cq 20 -b:v 0")]
    [InlineData("h264_qsv", "-global_quality 20")]
    [InlineData("h264_amf", "-rc cqp -qp_i 20 -qp_p 20")]
    [InlineData("h264_mf", "-hw_encoding 1 -rate_control quality -quality 75")]
    [InlineData("libopenh264", "-b:v 6M -maxrate 10M")]
    public void BurnUsesEncoderSpecificQualityArguments(string encoder, string expectedQuality)
    {
        var args = DanmakuMuxer.BuildArguments(BiliDanmakuFormat.BurnMp4, [Path.Combine(work, "video.part")],
            null, Path.Combine(work, "merged.mp4"), encoder);

        var qualityIndex = args.IndexOf("-c:v") + 2;
        Assert.Equal(expectedQuality.Split(' '), args.Skip(qualityIndex).TakeWhile(arg => arg != "-pix_fmt").ToArray());
    }

    [Theory]
    [InlineData(BiliDanmakuFormat.EmbedMkv, "-muxers", " E  mp4   MP4")]
    [InlineData(BiliDanmakuFormat.EmbedMkv, "-demuxers", " D  asf   ASF")]
    [InlineData(BiliDanmakuFormat.BurnMp4, "-filters", " .. assp   V->V")]
    [InlineData(BiliDanmakuFormat.BurnMp4, "-encoders", " V..... libx264   GPL")]
    public async Task MissingCapabilitiesFailWithComponentRecovery(BiliDanmakuFormat format, string option, string listing)
    {
        var muxer = new DanmakuMuxer((exe, arg, ct) => arg == option ? Task.FromResult<string?>(listing) : Capabilities(exe, arg, ct),
            (_, _, _, _, _, _) => throw new InvalidOperationException("Should not attempt FFmpeg"));

        var preflight = await Assert.ThrowsAsync<BiliException>(() => muxer.CheckCapabilitiesAsync("ffmpeg", format, CancellationToken.None));
        var error = await Assert.ThrowsAsync<BiliException>(() => muxer.MuxAsync("ffmpeg", format, [Path.Combine(work, "video.part")],
            null, Ass, work, Path.Combine(work, "merged.mp4"), null, CancellationToken.None));

        Assert.Equal(BiliErrorKind.AudioComponent, preflight.Kind);
        Assert.Equal(BiliErrorKind.AudioComponent, error.Kind);
        Assert.Equal(preflight.Message, error.Message);
        Assert.Empty(Directory.EnumerateFileSystemEntries(work));
    }

    [Fact]
    public async Task CancellationKeepsPartsAndRemovesPartialOutputAndConcatFiles()
    {
        var videos = new[] { Path.Combine(work, "first.part"), Path.Combine(work, "second.part") };
        var output = Path.Combine(work, "merged.mp4");
        using var cancel = new CancellationTokenSource();
        foreach (var video in videos) await File.WriteAllBytesAsync(video, [1], cancel.Token);
        var attempts = 0;
        var muxer = new DanmakuMuxer(Capabilities, async (_, args, directory, _, _, ct) =>
        {
            attempts++;
            Assert.Equal(["concat", "mp4"], ValuesAfter(args, "-f"));
            Assert.Equal(["1"], ValuesAfter(args, "-safe"));
            var concat = Path.Combine(directory, Assert.Single(ValuesAfter(args, "-i")));
            Assert.Equal(["file 'first.part'", "file 'second.part'"], await File.ReadAllLinesAsync(concat, ct));
            await File.WriteAllBytesAsync(output, [1], ct);
            cancel.Cancel();
            ct.ThrowIfCancellationRequested();
        });

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => muxer.MuxAsync("ffmpeg", BiliDanmakuFormat.BurnMp4,
            videos, null, Ass, work, output, null, cancel.Token));

        Assert.Equal(1, attempts);
        Assert.Equal(videos, Directory.EnumerateFileSystemEntries(work).Order().ToArray());
    }

    [Fact]
    public async Task ConcatRejectsUnsafePartNames()
    {
        var muxer = new DanmakuMuxer(Capabilities, (_, _, _, _, _, _) => throw new InvalidOperationException("Should not attempt FFmpeg"));
        await Assert.ThrowsAsync<BiliException>(() => muxer.MuxAsync("ffmpeg", BiliDanmakuFormat.EmbedMkv,
            [Path.Combine(work, "invalid'name.part"), Path.Combine(work, "second.part")], null,
            Ass, work, Path.Combine(work, "merged.mkv"), null, CancellationToken.None));
        Assert.Empty(Directory.EnumerateFileSystemEntries(work));
    }

    private static Task<string?> Capabilities(string executable, string option, CancellationToken ct) => Task.FromResult<string?>(option switch
    {
        "-muxers" => "  E  matroska   Matroska\r\n",
        "-demuxers" => " D   ass        SSA Subtitle\r\n",
        "-filters" => " .. ass         V->V\r\n",
        "-encoders" => " V..... libx264    Ignored\r\n V..... libopenh264  Software\r\n V..... h264_mf    Media Foundation\r\n" +
            " V..... h264_amf   AMD\r\n V..... h264_qsv    Intel\r\n V..... h264_nvenc  NVIDIA\r\n",
        _ => throw new ArgumentOutOfRangeException(nameof(option)),
    });

    private static string[] ValuesAfter(IReadOnlyList<string> args, string flag) =>
        args.Select((argument, index) => (argument, index)).Where(entry => entry.argument == flag)
            .Select(entry => args[entry.index + 1]).ToArray();

    public void Dispose() => Directory.Delete(work, recursive: true);
}
