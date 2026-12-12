using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class LocalAudioToolboxTests
{
    [Theory]
    [InlineData(LocalAudioFormat.Mp3_320, "libmp3lame", "mp3", "320k")]
    [InlineData(LocalAudioFormat.Mp3_192, "libmp3lame", "mp3", "192k")]
    [InlineData(LocalAudioFormat.Mp3_128, "libmp3lame", "mp3", "128k")]
    [InlineData(LocalAudioFormat.Flac, "flac", "flac", null)]
    [InlineData(LocalAudioFormat.M4a, "aac", "mp4", "256k")]
    [InlineData(LocalAudioFormat.Wav, "pcm_s16le", "wav", null)]
    [InlineData(LocalAudioFormat.Ogg, "libvorbis", "ogg", null)]
    public void BuildsLocalAudioOnlyArguments(LocalAudioFormat format, string encoder, string muxer, string? bitrate)
    {
        const string input = @"D:\音乐 文件\我的曲目.wav";
        const string output = @"D:\音乐 文件\新文件";
        var arguments = LocalAudioToolbox.BuildTranscodeArguments(format, input, output);
        Assert.Equal("file", After(arguments, "-protocol_whitelist"));
        Assert.Equal(input, After(arguments, "-i"));
        Assert.Equal("0:a:0", After(arguments, "-map"));
        Assert.Equal("0", After(arguments, "-map_metadata"));
        Assert.Equal(encoder, After(arguments, "-c:a"));
        Assert.Equal(muxer, After(arguments, "-f"));
        Assert.Equal(output, arguments[^1]);
        Assert.Contains("-vn", arguments);
        if (bitrate != null) Assert.Equal(bitrate, After(arguments, "-b:a"));
        if (format == LocalAudioFormat.M4a) Assert.Equal("+faststart", After(arguments, "-movflags"));
        if (format == LocalAudioFormat.Ogg) Assert.Equal("5", After(arguments, "-q:a"));
    }

    [Fact]
    public async Task OriginalUnlockDoesNotRequireFfmpeg()
    {
        await LocalAudioToolbox.CheckAsync("", new());
        var error = await Assert.ThrowsAsync<BiliException>(() =>
            LocalAudioToolbox.CheckAsync("", new(WriteReplayGain: true)));
        Assert.Equal(BiliErrorKind.AudioComponent, error.Kind);
    }

    [Fact]
    public void ParsesReplayGainFromFfmpegInputStats()
    {
        var arguments = LocalAudioToolbox.BuildReplayGainArguments("source.wav");
        Assert.Equal("loudnorm=I=-18:TP=-1.0:LRA=11:print_format=json", After(arguments, "-af"));
        Assert.Equal("null", After(arguments, "-f"));
        var gain = Assert.IsType<LocalReplayGain>(LocalAudioToolbox.ParseReplayGain("""
            Input from 'source {draft}.wav'
            [Parsed_loudnorm_0 @ 0] {
              "input_i" : "-21.25", "input_tp" : -6.020599913,
              "output_i" : "-18.00", "output_tp" : "-1.0"
            }
            [out] something {not json}
            """));
        Assert.Equal(3.25, gain.GainDecibels, 8);
        Assert.Equal(.5, gain.Peak, 8);
    }

    [Theory]
    [InlineData("""{"input_i":"-inf","input_tp":"-inf"}""")]
    [InlineData("""{"input_i":-20,"input_tp":"NaN"}""")]
    [InlineData("""{"output_i":"-18.0","output_tp":"-1.0"}""")]
    [InlineData("ffmpeg failed {")]
    public void IgnoresInvalidReplayGain(string diagnostics) =>
        Assert.Null(LocalAudioToolbox.ParseReplayGain(diagnostics));

    [Fact]
    public async Task ReplayGainReopensSavedTagsAndChecksBothValues()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "volume.mp3");
            var frame = new byte[417];
            new byte[] { 0xff, 0xfb, 0x90, 0x00 }.CopyTo(frame, 0);
            await File.WriteAllBytesAsync(audio, [.. frame, .. frame]);
            const string measurement = """{"input_i":"-21.25","input_tp":"-2.34"}""";
            var expected = LocalAudioToolbox.ParseReplayGain(measurement)!;
            Assert.False(LocalAudioToolbox.ReplayGainMatches(audio, expected));
            var warning = await LocalAudioToolbox.ApplyReplayGainAsync(audio, _ => Task.FromResult(measurement), default);
            Assert.Null(warning);
            Assert.True(LocalAudioToolbox.ReplayGainMatches(audio, expected));
            Assert.False(LocalAudioToolbox.ReplayGainMatches(audio, expected with { GainDecibels = -3.25 }));
            Assert.False(LocalAudioToolbox.ReplayGainMatches(audio, expected with { Peak = 1.0 }));

            // A positive 1e-10 peak becomes zero in the saved ID3 field. The original must survive.
            var before = await File.ReadAllBytesAsync(audio);
            const string tinyPeak = """{"input_i":-24,"input_tp":-200}""";
            var rejected = await LocalAudioToolbox.ApplyReplayGainAsync(audio, _ => Task.FromResult(tinyPeak), default);
            Assert.Contains("未能写入", rejected);
            Assert.Equal(before, await File.ReadAllBytesAsync(audio));
            Assert.Single(work.GetFiles());
        }
        finally { work.Delete(true); }
    }

    [Fact]
    public async Task M4aReadbackChecksBothAppleFreeformFields()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "volume.m4a");
            // Minimal ftyp, moov/udta and mdat boxes for TagLib's metadata-only reader.
            await File.WriteAllBytesAsync(audio, Convert.FromHexString(
                "00000014667479704D344120000000004D344120000000106D6F6F7600000008756474610000000C6D64617400000000"));
            const string measurement = """{"input_i":-14.75,"input_tp":-6.020599913}""";
            var expected = LocalAudioToolbox.ParseReplayGain(measurement)!;
            Assert.Null(await LocalAudioToolbox.ApplyReplayGainAsync(audio, _ => Task.FromResult(measurement), default));
            Assert.True(LocalAudioToolbox.ReplayGainMatches(audio, expected));
            using (var file = TagLib.File.Create(audio, TagLib.ReadStyle.None))
            {
                var apple = Assert.IsType<TagLib.Mpeg4.AppleTag>(file.GetTag(TagLib.TagTypes.Apple));
                Assert.Equal("-3.25 dB", apple.GetDashBox("com.apple.iTunes", "replaygain_track_gain"));
                Assert.Equal("0.50000000", apple.GetDashBox("com.apple.iTunes", "replaygain_track_peak"));
                apple.SetDashBox("com.apple.iTunes", "replaygain_track_peak", "0.25000000");
                file.Save();
            }
            Assert.False(LocalAudioToolbox.ReplayGainMatches(audio, expected));
            Assert.Single(work.GetFiles());
        }
        finally { work.Delete(true); }
    }

    [Fact]
    public async Task UnsupportedReplayGainWarnsWithoutReplacingAudioAndCancellationStillPropagates()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var path = Path.Combine(work.FullName, "audio.unknown");
            WriteWave(path);
            var original = await File.ReadAllBytesAsync(path);
            static Task<string> Analyze(CancellationToken _) => Task.FromResult("""{"input_i":-20,"input_tp":-3}""");
            var warning = await LocalAudioToolbox.ApplyReplayGainAsync(path, Analyze, default);
            Assert.Contains("音频已保存", warning);
            Assert.Contains("未能写入", warning);
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
                LocalAudioToolbox.ApplyReplayGainAsync(path, Analyze, new CancellationToken(true)));
            Assert.Equal(original, await File.ReadAllBytesAsync(path));
            Assert.Single(work.GetFiles());
        }
        finally { work.Delete(true); }
    }

    [Fact]
    public async Task EditsTagsInPlaceAndKeepsUnrelatedTagsAndImages()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "曲目.wav");
            var image = Path.Combine(work.FullName, "封面.png");
            var png = Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVQImWNgAAAAAgAB9HFd6QAAAABJRU5ErkJggg==");
            WriteWave(audio);
            await File.WriteAllBytesAsync(image, png);
            using (var initial = TagLib.File.Create(audio))
            {
                initial.Tag.Comment = "备注";
                initial.Tag.Pictures = [new TagLib.Picture(new TagLib.ByteVector(png)) { Type = TagLib.PictureType.BackCover, MimeType = "image/png" }];
                initial.Save();
            }

            await LocalAudioToolbox.SaveTagsAsync(audio, "曲目标题", "歌手一 / 歌手二", "专辑标题", image);
            var tags = await LocalAudioToolbox.ReadTagsAsync(audio);
            Assert.Equal("曲目标题", tags.Title);
            Assert.Equal("歌手一 / 歌手二", tags.Artist);
            Assert.Equal("专辑标题", tags.Album);
            Assert.Equal(png, tags.Cover);

            await LocalAudioToolbox.SaveTagsAsync(audio, "新标题", tags.Artist, "", snapshot: tags.Snapshot);
            var updated = await LocalAudioToolbox.ReadTagsAsync(audio);
            Assert.Equal("新标题", updated.Title);
            Assert.Empty(updated.Album);
            Assert.Equal(png, updated.Cover);
            using var inspected = TagLib.File.Create(audio);
            Assert.Equal("备注", inspected.Tag.Comment);
            Assert.Equal(["歌手一", "歌手二"], inspected.Tag.Performers);
            Assert.Contains(inspected.Tag.Pictures, picture => picture.Type == TagLib.PictureType.FrontCover);
            Assert.Contains(inspected.Tag.Pictures, picture => picture.Type == TagLib.PictureType.BackCover);
            Assert.Equal(2, work.GetFiles().Length);
        }
        finally { work.Delete(recursive: true); }
    }

    [Fact]
    public async Task StaleEditorCannotOverwriteExternalTagChanges()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "song.wav");
            WriteWave(audio);
            var opened = await LocalAudioToolbox.ReadTagsAsync(audio);
            var snapshot = Assert.IsType<FileIdentity>(opened.Snapshot);
            await LocalAudioToolbox.SaveTagsAsync(audio, "外部编辑", "", "");
            var external = await File.ReadAllBytesAsync(audio);
            var error = await Assert.ThrowsAsync<BiliException>(() =>
                LocalAudioToolbox.SaveTagsAsync(audio, "覆盖", "", "", snapshot: snapshot));
            Assert.Contains("重新打开", error.Message);
            Assert.Equal(external, await File.ReadAllBytesAsync(audio));
            Assert.Single(work.GetFiles());
        }
        finally { work.Delete(recursive: true); }
    }

    [Fact]
    public async Task SameSizeTimestampChangeInvalidatesEditorSnapshot()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "song.wav");
            WriteWave(audio);
            var opened = await LocalAudioToolbox.ReadTagsAsync(audio);
            var snapshot = Assert.IsType<FileIdentity>(opened.Snapshot);
            File.SetLastWriteTimeUtc(audio, snapshot.LastWriteTimeUtc.AddMinutes(1));
            await Assert.ThrowsAsync<BiliException>(() =>
                LocalAudioToolbox.SaveTagsAsync(audio, "更改", "", "", snapshot: snapshot));
            Assert.Equal("", (await LocalAudioToolbox.ReadTagsAsync(audio)).Title);
        }
        finally { work.Delete(recursive: true); }
    }

    [Fact]
    public async Task InvalidCoverLeavesOriginalAudioUnchanged()
    {
        var work = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(work.FullName, "song.wav");
            var cover = Path.Combine(work.FullName, "bad.png");
            WriteWave(audio);
            var original = await File.ReadAllBytesAsync(audio);
            await File.WriteAllTextAsync(cover, "ordinary text");
            await Assert.ThrowsAsync<BiliException>(() => LocalAudioToolbox.SaveTagsAsync(audio, "new", "", "", cover));
            Assert.Equal(original, await File.ReadAllBytesAsync(audio));
        }
        finally { work.Delete(recursive: true); }
    }

    private static string After(string[] arguments, string option) => arguments[Array.IndexOf(arguments, option) + 1];

    private static void WriteWave(string path)
    {
        using var wave = new BinaryWriter(File.Create(path));
        wave.Write("RIFF"u8);
        wave.Write(36 + 2048);
        wave.Write("WAVEfmt "u8);
        wave.Write(16);
        wave.Write((short)1);
        wave.Write((short)1);
        wave.Write(44100);
        wave.Write(88200);
        wave.Write((short)2);
        wave.Write((short)16);
        wave.Write("data"u8);
        wave.Write(2048);
        wave.Write(new byte[2048]);
    }
}
