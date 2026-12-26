using System.Net;
using System.Text;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class BiliDanmakuTests
{
    [Fact]
    public void BothFormatsRejectExcessiveNestingEvenInsideAComment()
    {
        var input = "<i><d p=\"0,1,25,0\">first</d><d p=\"1,1,25,0\">" +
            string.Concat(Enumerable.Repeat("<x>", 40)) + string.Concat(Enumerable.Repeat("</x>", 40)) + "</d></i>";
        using var xml = Xml(input);
        Assert.False(BiliDanmaku.IsValidXml(xml, default));
        xml.Position = 0;
        Assert.Null(BiliDanmaku.ToAss(xml));
    }

    [Fact]
    public void ConvertsTimesPositionsSizesColorsAndLiteralText()
    {
        using var xml = Xml("""
            <?xml version="1.0" encoding="UTF-8"?>
            <i>
              <d p="2.345,4,52,255">底部</d>
              <d p="1.234,1,25,1122867,0,0,0,0">行</d>
              <d p="1.234,5,10,0">{\N}
            &amp;</d>
              <d p="1.234,6,25,16777215">逆</d>
              <d p="0,7,25,16777215">高级弹幕</d>
              <d p="-1,1,25,16777215">无效</d>
              <d p="1,1,25,16777215"><b>非纯文本</b></d>
            </i>
            """);

        var ass = Assert.IsType<string>(BiliDanmaku.ToAss(xml));
        Assert.Contains("PlayResX: 1280\nPlayResY: 720", ass.ReplaceLineEndings("\n"));
        Assert.Contains("Style: Danmaku,Microsoft YaHei,25,", ass);
        var events = ass.Split('\n').Where(line => line.StartsWith("Dialogue:", StringComparison.Ordinal)).ToArray();
        Assert.Equal(new[]
        {
            @"Dialogue: 0,0:00:01.23,0:00:09.23,Danmaku,,0,0,0,,{\an7\move(1280,160,-31,160)\fs25\c&H332211&}行",
            @"Dialogue: 0,0:00:01.23,0:00:05.23,Danmaku,,0,0,0,,{\an8\pos(640,16)\fs12\c&H000000&}｛＼N｝ &",
            @"Dialogue: 0,0:00:01.23,0:00:09.23,Danmaku,,0,0,0,,{\an7\move(-31,208,1280,208)\fs25\c&HFFFFFF&}逆",
            @"Dialogue: 0,0:00:02.34,0:00:06.34,Danmaku,,0,0,0,,{\an2\pos(640,704)\fs40\c&HFF0000&}底部",
        }, events);
    }

    [Fact]
    public void ReusesScrollingLanesOnlyWhenBothCommentsKeepTheirGap()
    {
        var longText = new string('长', 80);
        using var xml = Xml($"""
            <i>
              <d p="0,1,25,16777215">前</d>
              <d p="0.25,1,40,16777215">{longText}</d>
              <d p="2,1,25,16777215">后</d>
              <d p="8,6,25,16777215">逆</d>
              <d p="10,6,25,16777215">返</d>
            </i>
            """);
        var ass = Assert.IsType<string>(BiliDanmaku.ToAss(xml));
        Assert.Contains(@"\move(1280,208,-3206,208)\fs40", ass);
        Assert.Contains(@"\move(1280,160,-31,160)\fs25\c&HFFFFFF&}后", ass);
        Assert.Contains(@"\move(-31,256,1280,256)\fs25\c&HFFFFFF&}逆", ass);
        Assert.Contains(@"\move(-31,160,1280,160)\fs25\c&HFFFFFF&}返", ass);
    }

    [Fact]
    public void FixedLanesAreIndependentAndDropOverflowUntilExpired()
    {
        using var xml = Xml("""
            <i>
              <d p="0,5,25,0">顶部甲</d><d p="0,5,25,0">顶部乙</d><d p="0,5,25,0">顶部丙</d>
              <d p="1,5,25,0">顶部满轨</d><d p="4,5,25,0">顶部复用</d>
              <d p="0,4,25,0">底部甲</d><d p="0,4,25,0">底部乙</d><d p="0,4,25,0">底部丙</d>
              <d p="1,4,25,0">底部满轨</d><d p="4,4,25,0">底部复用</d>
            </i>
            """);
        var ass = Assert.IsType<string>(BiliDanmaku.ToAss(xml));
        Assert.DoesNotContain("满轨", ass);
        Assert.Contains(@"\pos(640,112)\fs25\c&H000000&}顶部丙", ass);
        Assert.Contains(@"\pos(640,608)\fs25\c&H000000&}底部丙", ass);
        Assert.Contains(@"\pos(640,16)\fs25\c&H000000&}顶部复用", ass);
        Assert.Contains(@"\pos(640,704)\fs25\c&H000000&}底部复用", ass);
    }

    [Fact]
    public async Task FetchesExactPartXmlAndSkipsUnusableResponses()
    {
        var originalXml = new UTF8Encoding(true).GetPreamble()
            .Concat(Encoding.UTF8.GetBytes("<i>\r\n<d p=\"0,1,25,16777215\">滚动</d>\r\n</i>")).ToArray();
        var handler = new DanmakuHandler(originalXml);
        var sessionHandler = new DanmakuHandler([]);
        using var client = new BiliClient(sessionHandler, network: null, danmakuHandler: handler);
        client.Cookies.Add(new Uri("https://bilibili.com/"), new Cookie("SESSDATA", "logged-in", "/", ".bilibili.com"));
        var part = new MediaItem("video:99", "视频", "P2", "", MediaKind.Video, 22, "BV1MU411S7iJ", 99, 0, 2, "");

        Assert.Null(await client.GetDanmakuAsync(part, BiliDanmakuFormat.Disabled));
        Assert.Empty(handler.Requests);
        Assert.Equal(originalXml, await client.GetDanmakuAsync(part, BiliDanmakuFormat.Xml));
        var ass = Assert.IsType<byte[]>(await client.GetDanmakuAsync(part, BiliDanmakuFormat.Ass));
        Assert.Contains("滚动", Encoding.UTF8.GetString(ass));
        Assert.All(handler.Requests, uri => Assert.Equal("https://comment.bilibili.com/99.xml", uri.AbsoluteUri));
        handler.Body = Encoding.UTF8.GetBytes("<!DOCTYPE i [<!ENTITY x SYSTEM \"file:///no-read\">]><i>&x;</i>");
        Assert.Null(await client.GetDanmakuAsync(part, BiliDanmakuFormat.Xml));
        Assert.Null(await client.GetDanmakuAsync(part, BiliDanmakuFormat.Ass));
        Assert.Empty(sessionHandler.Requests);
    }

    [Fact]
    public void LoadsLegacySettingsWithDanmakuOff()
    {
        var settings = Assert.IsType<AppSettings>(JsonSerializer.Deserialize<AppSettings>("""{"DownloadDirectory":"downloads"}"""));
        Assert.Equal(BiliDanmakuFormat.Disabled, settings.BiliDanmaku);
    }

    [Theory]
    [InlineData(0, BiliDanmakuFormat.Disabled)]
    [InlineData(1, BiliDanmakuFormat.Xml)]
    [InlineData(2, BiliDanmakuFormat.Ass)]
    [InlineData(3, BiliDanmakuFormat.EmbedMkv)]
    [InlineData(4, BiliDanmakuFormat.BurnMp4)]
    public void KeepsStoredDanmakuModeValuesStable(int storedValue, BiliDanmakuFormat expected)
    {
        var json = $$"""{"DownloadDirectory":"downloads","BiliDanmaku":{{storedValue}}}""";
        var settings = Assert.IsType<AppSettings>(JsonSerializer.Deserialize<AppSettings>(json));
        Assert.Equal(expected, settings.BiliDanmaku);
        using var serialized = JsonDocument.Parse(JsonSerializer.Serialize(settings));
        Assert.Equal(storedValue, serialized.RootElement.GetProperty("BiliDanmaku").GetInt32());
    }

    [Fact]
    public void ProtobufParsesViewReplyAndSegReplyAccurately()
    {
        // DmWebViewReply: state=0 (field 1), dmSge (field 4) = { pageSize=360000 (field 1), total=5 (field 2) }
        byte[] segCfg = [0x08, 0xA0, 0xFC, 0x15, 0x10, 0x05];
        byte[] viewReply = [0x08, 0x00, 0x22, (byte)segCfg.Length, .. segCfg];
        var meta = DanmakuProtobuf.ParseViewReply(viewReply);
        Assert.Equal(0, meta.State);
        Assert.Equal(5, meta.TotalSegments);

        // DanmakuElem: id=101 (f1), progress=2500ms (f2), mode=1 (f3), fontsize=25 (f4), color=0x66CCFF (f5), content="前方高能🔥" (f7), weight=8 (f9)
        var textBytes = Encoding.UTF8.GetBytes("前方高能🔥");
        byte[] elem =
        [
            0x08, 101,
            0x10, 0xC4, 0x13, // 2500
            0x18, 0x01,       // Scroll
            0x20, 25,
            0x28, 0xFF, 0x99, 0x9B, 0x03, // 0x66CCFF = 6737151
            0x3A, (byte)textBytes.Length, .. textBytes,
            0x48, 8,          // weight=8
        ];
        byte[] segReply = [0x0A, (byte)elem.Length, .. elem];
        var parsed = DanmakuProtobuf.ParseSegReply(segReply);
        var comment = Assert.Single(parsed);
        Assert.Equal(101L, comment.Id);
        Assert.Equal(2500, comment.TimeMs);
        Assert.Equal(DanmakuMotion.Scroll, comment.Motion);
        Assert.Equal(25, comment.FontSize);
        Assert.Equal(0x66CCFF, comment.RgbColor);
        Assert.Equal("前方高能🔥", comment.Text);
        Assert.Equal(8, comment.Weight);
    }

    [Fact]
    public void LayoutEngineMergesDuplicatesFiltersWeightAndRespectsDisplayArea()
    {
        var comments = new List<DanmakuComment>
        {
            new(1, 1000, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", Weight: 9),
            new(2, 1800, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", Weight: 8),
            new(3, 2500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", Weight: 7),
            new(4, 3000, DanmakuMotion.Scroll, 25, 0xFFFFFF, "低权重刷屏", Weight: 2),
            new(5, 3200, DanmakuMotion.Top, 25, 0xFFD966, "高能预警", Weight: 10),
        };
        var style = new DanmakuStyleSettings(Opacity: 0.75f, DisplayAreaRatio: 0.5f, MergeDuplicates: true, MinWeight: 5);
        var placed = DanmakuLayoutEngine.Layout(comments, 1920, 1080, style);

        Assert.Equal(2, placed.Count);
        Assert.Equal("哈哈哈 ×3", placed[0].Text);
        Assert.Equal("高能预警", placed[1].Text);
        Assert.All(placed.Where(p => !p.IsFixed), p => Assert.True(p.TopY < 1080 * 0.5f));

        // Portrait 9:16 video scales cleanly without clipping
        var portrait = DanmakuLayoutEngine.Layout(comments, 1080, 1920, style);
        Assert.Equal(2, portrait.Count);
        var ass = DanmakuLayoutEngine.ToStyledAss(portrait, 1080, 1920, style);
        Assert.Contains("PlayResX: 1080", ass);
        Assert.Contains("PlayResY: 1920", ass);
        Assert.Contains("哈哈哈 ×3", ass);
    }

    [Fact]
    public void ProtobufParsesHighLikeAttrAndVipGradualColorful()
    {
        var textBytes = Encoding.UTF8.GetBytes("高赞大会员🔥");
        // field 13 (attr=4 -> bit2 highLike): tag 0x68, val 0x04
        // field 24 (colorful=60001 -> VipGradualColor): tag 0xC0 0x01, val 0xE1 0xD4 0x03
        byte[] elem =
        [
            0x08, 202, 0x01,
            0x10, 0xE8, 0x07, // 1000ms
            0x18, 0x01,       // Scroll
            0x20, 25,
            0x28, 0xFF, 0xFF, 0xFF, 0x07,
            0x3A, (byte)textBytes.Length, .. textBytes,
            0x48, 10,
            0x68, 0x04,       // attr bit2 = highLike
            0xC0, 0x01, 0xE1, 0xD4, 0x03, // colorful = 60001
        ];
        byte[] segReply = [0x0A, (byte)elem.Length, .. elem];
        var comment = Assert.Single(DanmakuProtobuf.ParseSegReply(segReply));
        Assert.True(comment.IsHighLike);
        Assert.True(comment.IsVipGradual);
        Assert.Equal(10, comment.Weight);

        var placed = DanmakuLayoutEngine.Layout([comment], 1280, 720, DanmakuStyleSettings.Default);
        var item = Assert.Single(placed);
        Assert.True(item.IsHighLike);
        Assert.True(item.IsVipGradual);
        var ass = DanmakuLayoutEngine.ToStyledAss(placed, 1280, 720, DanmakuStyleSettings.Default);
        Assert.Contains("\\c&H5CD1FF&", ass); // warm gold thumbs-up
        Assert.Contains("\\p1", ass);         // vector drawing
        Assert.Contains("9972FB", ass);       // VIP pink color
    }

    [Fact]
    public void SamplePreviewCommentsProgressivelyFilterFromWeight0To10()
    {
        var samples = DanmakuLayoutEngine.SamplePreviewComments();
        Assert.Equal(12, samples.Count);
        var prevCount = int.MaxValue;
        for (var w = 0; w <= 10; w++)
        {
            var placed = DanmakuLayoutEngine.Layout(samples, 640, 360, new DanmakuStyleSettings(MinWeight: w, DisplayAreaRatio: 1.0f));
            Assert.True(placed.Count < prevCount, $"Expected strict decrease at weight={w}, prev={prevCount}, cur={placed.Count}");
            Assert.True(placed.Count >= 1, $"Preview must stay non-empty at weight={w}");
            prevCount = placed.Count;
        }
        var weight10 = DanmakuLayoutEngine.Layout(samples, 640, 360, new DanmakuStyleSettings(MinWeight: 10, DisplayAreaRatio: 1.0f));
        var top = Assert.Single(weight10);
        Assert.True(top.IsHighLike);
    }

    [Fact]
    public void SourceBvidIntroFollowsIndependentToggleAndDanmakuStyle()
    {
        var baseComments = new List<DanmakuComment>
        {
            new(10, 500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "普通弹幕", Weight: 5),
        };
        var enabledStyle = new DanmakuStyleSettings(Opacity: 0.70f, FontScale: 1.2f, MinWeight: 10, ShowSourceBvidIntro: true);
        var withIntro = DanmakuLayoutEngine.WithSourceBvidIntro(baseComments, "BV1xx411c7mD", enabledStyle);
        Assert.Equal(2, withIntro.Count);
        Assert.Equal("原视频：BV1xx411c7mD", withIntro[0].Text);
        Assert.Equal(0, withIntro[0].TimeMs);
        Assert.Equal(DanmakuMotion.Top, withIntro[0].Motion);

        // Idempotent & survives MinWeight=10 while following style opacity
        var dedup = DanmakuLayoutEngine.WithSourceBvidIntro(withIntro, "BV1xx411c7mD", enabledStyle);
        Assert.Equal(2, dedup.Count);
        var placed = DanmakuLayoutEngine.Layout(withIntro, 1280, 720, enabledStyle);
        var introPlaced = Assert.Single(placed);
        Assert.Equal("原视频：BV1xx411c7mD", introPlaced.Text);
        Assert.Equal(0.70f, introPlaced.Opacity, 3);

        // Disabled toggle does not inject intro
        var disabledStyle = enabledStyle with { ShowSourceBvidIntro = false };
        var withoutIntro = DanmakuLayoutEngine.WithSourceBvidIntro(baseComments, "BV1xx411c7mD", disabledStyle);
        Assert.Single(withoutIntro);
    }

    [Fact]
    public async Task UserEditedTipsCatalogAndCustomAccentPortableBackupValidateCleanly()
    {
        Assert.Equal(17, PageFooters.QueueTips.Count);
        Assert.All(PageFooters.QueueTips, tip =>
        {
            Assert.False(string.IsNullOrWhiteSpace(tip));
            Assert.DoesNotContain("·", tip);
        });

        var settings = new AppSettings("D:\\Downloads", AccentColor: "Custom:#33AACC", ScrubberSoftBlur: false, PerformancePreset: "Low");
        var backup = PortableBackup.Create(settings, []);
        using var stream = new MemoryStream();
        await backup.WriteAsync(stream);
        stream.Position = 0;
        var restored = await PortableBackup.ReadAsync(stream);
        var applied = restored.ApplyTo(new AppSettings("D:\\Downloads"));
        Assert.Equal("Custom:#33AACC", applied.AccentColor);
    }

    [Fact]
    public void DanmakuBurnBitrateTracksMeasuredSourceWithoutBloating()
    {
        var measured = DanmakuBurnBitrate.MeasureSourceVideoBitrateBps(
            fileSizeBytes: 144_600_000L,
            durationUs: 600_000_000L,
            containerVideoBitrateBps: 0,
            containerAudioBitrateBps: 0,
            hasAudio: true);
        Assert.InRange(measured, 1_750_000L, 1_850_000L);

        var targetAvc = DanmakuBurnBitrate.ComputeTargetBitrate(1920, 1080, 30, measured, "avc");
        Assert.InRange(targetAvc, 1_800_000u, 2_100_000u);

        var targetHevc = DanmakuBurnBitrate.ComputeTargetBitrate(1920, 1080, 60, 3_200_000L, "hevc");
        Assert.InRange(targetHevc, 3_500_000u, 4_200_000u);

        var targetStatic = DanmakuBurnBitrate.ComputeTargetBitrate(1920, 1080, 30, 350_000L, "avc");
        Assert.InRange(targetStatic, 1_000_000u, 1_500_000u);

        var targetFallback = DanmakuBurnBitrate.ComputeTargetBitrate(1920, 1080, 30, 0, null);
        Assert.InRange(targetFallback, 3_000_000u, 4_000_000u);
    }

    [Fact]
    public void DanmakuDefaultsFontScalePreviewAndDualVideoFileSummaryWork()
    {
        Assert.Equal(1.0f, DanmakuStyleSettings.Default.Opacity, 3);
        Assert.Equal(0.9f, DanmakuStyleSettings.Default.FontScale, 3);

        var samples = DanmakuLayoutEngine.SamplePreviewComments();
        var px06 = DanmakuLayoutEngine.Layout(samples, 1920, 1080, new DanmakuStyleSettings(FontScale: 0.6f))[0].FontPx;
        var px09 = DanmakuLayoutEngine.Layout(samples, 1920, 1080, new DanmakuStyleSettings(FontScale: 0.9f))[0].FontPx;
        var px15 = DanmakuLayoutEngine.Layout(samples, 1920, 1080, new DanmakuStyleSettings(FontScale: 1.5f))[0].FontPx;
        Assert.True(px06 < px09 && px09 < px15);

        var root = Directory.CreateTempSubdirectory("bili-dual-file-");
        try
        {
            var orig = Path.Combine(root.FullName, "video.mp4");
            var dm = Path.Combine(root.FullName, "video [弹幕].mp4");
            File.WriteAllBytes(orig, new byte[4096]);
            File.WriteAllBytes(dm, new byte[5120]);
            var item = new MediaItem("v1", "测试", "", "", MediaKind.Video, 60, "BV1xx411c7mD", 1, 1, 1, "");
            var task = new DownloadTaskData(Guid.NewGuid(), item, 80, root.FullName, DownloadState.Completed, FilePath: orig, FileSizeBytes: 4096);

            var insp = CompletedFile.InspectTaskFiles(task);
            Assert.Equal(dm, insp.DanmakuPath);
            Assert.Equal(9216L, insp.TotalDisplaySizeBytes);

            var bothSummary = CompletedFile.SummarizeDeletable([task]);
            Assert.True(bothSummary.NeedsVariantChoice);
            Assert.Equal(2, bothSummary.CountFor(DeleteVideoFileScope.Both));
            Assert.Equal(1, bothSummary.CountFor(DeleteVideoFileScope.OriginalOnly));
            Assert.Equal(1, bothSummary.CountFor(DeleteVideoFileScope.DanmakuOnly));

            File.Delete(dm);
            var singleSummary = CompletedFile.SummarizeDeletable([task]);
            Assert.False(singleSummary.NeedsVariantChoice);
            Assert.Equal(1, singleSummary.CountFor(DeleteVideoFileScope.Both));
        }
        finally
        {
            root.Delete(true);
        }
    }

    [Fact]
    public async Task DeleteCompletedFilesOnlyKeepsRecordAndPromotesSurvivingDanmakuVideo()
    {
        var root = Directory.CreateTempSubdirectory("bili-keep-record-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var orig = Path.Combine(root.FullName, "demo.mp4");
            var dm = Path.Combine(root.FullName, "demo [弹幕].mp4");
            await File.WriteAllBytesAsync(orig, new byte[2048]);
            await File.WriteAllBytesAsync(dm, new byte[3072]);

            var item = new MediaItem("v2", "演示", "", "", MediaKind.Video, 60, "BV1xx411c7mD", 1, 1, 1, "");
            var seeded = new DownloadTaskData(
                Guid.NewGuid(), item, 80, root.FullName, DownloadState.Completed,
                FilePath: orig, FinalFileName: "demo.mp4", FileSizeBytes: 2048,
                DanmakuFilePath: dm, DanmakuFileSizeBytes: 3072);
            await store.SaveAsync(seeded);

            await using var queue = new DownloadQueue(
                new BiliClient(), store, Path.Combine(root.FullName, "cache"), () => "");
            var res = await queue.DeleteCompletedFilesOnlyAsync([seeded], DeleteVideoFileScope.OriginalOnly);
            Assert.Equal(1, res.Removed);
            Assert.Equal(0, res.FileFailures);
            Assert.False(File.Exists(orig));
            Assert.True(File.Exists(dm));

            var kept = Assert.Single(queue.Snapshot());
            Assert.Equal(seeded.Id, kept.Id);
            Assert.Equal(dm, kept.FilePath);
            Assert.Equal("demo [弹幕].mp4", kept.FinalFileName);
            Assert.Equal(3072L, kept.FileSizeBytes);
            Assert.Null(kept.DanmakuFilePath);
            Assert.Null(kept.DanmakuFileSizeBytes);
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    private static MemoryStream Xml(string source) => new(Encoding.UTF8.GetBytes(source));

    private sealed class DanmakuHandler(byte[] body) : HttpMessageHandler
    {
        public byte[] Body { get; set; } = body;
        public List<Uri> Requests { get; } = [];

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Assert.Equal(HttpMethod.Get, request.Method);
            Assert.False(request.Headers.Contains("Cookie"));
            Requests.Add(request.RequestUri!);
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(Body) });
        }
    }
}
