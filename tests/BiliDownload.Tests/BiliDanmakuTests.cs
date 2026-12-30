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
        Assert.Equal(31, PageFooters.QueueTips.Count);
        Assert.All(PageFooters.QueueTips, tip =>
        {
            Assert.False(string.IsNullOrWhiteSpace(tip));
            Assert.DoesNotContain("·", tip);
        });
        Assert.Equal("这里是可以点的哟", PageFooters.QueueTips[PageFooters.ClickableHintTipIndex]);
        Assert.True(PageFooters.IsClickableHintTip(PageFooters.ClickableHintTipIndex));
        Assert.False(PageFooters.IsClickableHintTip(0));
        Assert.Equal(1.0, PageFooters.QueueTipWeight(PageFooters.ClickableHintTipIndex, 0), 3);
        Assert.Equal(0.20, PageFooters.QueueTipWeight(PageFooters.ClickableHintTipIndex, 1), 3);
        Assert.Equal(0.10, PageFooters.QueueTipWeight(PageFooters.ClickableHintTipIndex, 5), 3);
        Assert.Equal(1.0, PageFooters.QueueTipWeight(0, 5), 3);

        var rng0 = new Random(42);
        var rng1 = new Random(42);
        var hitsBefore = 0;
        var hitsAfter = 0;
        for (var i = 0; i < 4000; i++)
        {
            var next0 = PageFooters.NextQueueTipIndex(0, 0, rng0);
            Assert.NotEqual(0, next0);
            if (PageFooters.IsClickableHintTip(next0)) hitsBefore++;
            var next1 = PageFooters.NextQueueTipIndex(0, 2, rng1);
            Assert.NotEqual(0, next1);
            if (PageFooters.IsClickableHintTip(next1)) hitsAfter++;
        }
        Assert.True(hitsAfter < hitsBefore / 3, $"Expected clickable hint hits to drop sharply: before={hitsBefore}, after={hitsAfter}");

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

    [Fact]
    public void Mode7AdvancedDanmakuParsesProtobufSpecialDmsXmlMotionAndAss()
    {
        // 1) DmWebViewReply field 6 (specialDms)
        var specialUrl = "https://i0.hdslb.com/bfs/dm/special-sample.so";
        var urlBytes = Encoding.UTF8.GetBytes(specialUrl);
        byte[] viewReply = [0x08, 0x00, 0x22, 0x02, 0x10, 0x03, 0x32, (byte)urlBytes.Length, .. urlBytes];
        var meta = DanmakuProtobuf.ParseViewReply(viewReply);
        Assert.Equal(0, meta.State);
        Assert.Equal(3, meta.TotalSegments);
        Assert.Equal(specialUrl, Assert.Single(meta.SpecialDms!));

        // 2) Mode 7 DanmakuElem with normalized coords, fade, rotateZ/Y, move delay, outline=false, font, SVG path, literal newline
        var jsonPayload = "[\"0.1\",\"0.2\",\"1-0\",4.0,\"第一行\n第二行\",-15,30,\"0.8\",\"0.6\",2000,500,false,\"SimHei\",false,\"M0.1,0.2L0.5,0.2L0.5,0.6\"]";
        var contentBytes = Encoding.UTF8.GetBytes(jsonPayload);
        static byte[] Varint(int v)
        {
            var buf = new List<byte>();
            var u = (uint)v;
            while (u >= 0x80) { buf.Add((byte)((u & 0x7F) | 0x80)); u >>= 7; }
            buf.Add((byte)u);
            return [.. buf];
        }
        byte[] elem =
        [
            0x08, 0xE7, 0x07, // id = 999
            0x10, 0xE8, 0x07, // progress = 1000ms
            0x18, 0x07,       // mode = 7 (Advanced)
            0x20, 40,         // fontsize = 40
            0x28, 0xFF, 0x99, 0x99, 0x03, // rgb
            0x3A, .. Varint(contentBytes.Length), .. contentBytes,
            0x48, 0,          // weight = 0 (must NOT be dropped by MinWeight!)
        ];
        byte[] segReply = [0x0A, .. Varint(elem.Length), .. elem];
        var parsed = Assert.Single(DanmakuProtobuf.ParseSegReply(segReply));
        Assert.Equal(DanmakuMotion.Advanced, parsed.Motion);
        Assert.Equal("第一行\n第二行", parsed.Text);
        Assert.NotNull(parsed.Advanced);
        Assert.True(parsed.Advanced!.NormalizedCoords);
        Assert.Equal(-15f, parsed.Advanced.RotateZDeg, 2);
        Assert.Equal(30f, parsed.Advanced.RotateYDeg, 2);
        Assert.False(parsed.Advanced.HasOutline);
        Assert.Equal("SimHei", parsed.Advanced.FontFamily);
        Assert.Equal(3, parsed.Advanced.PathPoints!.Count);

        // 3) Toggle OFF excludes advanced danmaku completely
        var offPlaced = DanmakuLayoutEngine.Layout([parsed], 1920, 1080, new DanmakuStyleSettings(IncludeAdvancedDanmaku: false));
        Assert.Empty(offPlaced);

        // 4) Toggle ON lays out advanced danmaku even with MinWeight=10, and interpolates path & opacity
        var onStyle = new DanmakuStyleSettings(Opacity: 0.8f, MinWeight: 10, IncludeAdvancedDanmaku: true);
        var placed = Assert.Single(DanmakuLayoutEngine.Layout([parsed], 1000, 1000, onStyle));
        Assert.True(placed.IsAdvanced);
        Assert.Equal(1000, placed.StartMs);
        Assert.Equal(5000, placed.EndMs);
        // Before move delay (1000 + 500 = 1500ms) -> stays at start (100, 200)
        var (xBefore, yBefore) = placed.CurrentPosition(1200);
        Assert.Equal(100f, xBefore, 1);
        Assert.Equal(200f, yBefore, 1);
        // Halfway through 2000ms move (1500 + 1000 = 2500ms) along equal-length L-path -> corner (500, 200)
        var (xMid, yMid) = placed.CurrentPosition(2500);
        Assert.Equal(500f, xMid, 1);
        Assert.Equal(200f, yMid, 1);
        // Opacity fades from 0.8 to 0 over 4000ms -> 0.4 at 3000ms
        Assert.Equal(0.4f, placed.CurrentOpacity(3000), 2);

        // 5) ASS export emits layer 2, \frz, \fry, \bord0, \fnSimHei, \N, and multi-segment \move
        var ass = DanmakuLayoutEngine.ToStyledAss([placed], 1000, 1000, onStyle);
        Assert.Contains("Dialogue: 2,", ass);
        Assert.Contains("\\frz15", ass);
        Assert.Contains("\\fry-30", ass);
        Assert.Contains("\\bord0", ass);
        Assert.Contains("\\fnSimHei", ass);
        Assert.Contains("第一行\\N第二行", ass);
        Assert.Contains("\\move(100,200,500,200)", ass);
        Assert.Contains("\\move(500,200,500,600)", ass);

        // 6) XML Mode 7 fallback parsing
        var xml = "<i><d p=\"2.5,7,36,16777215,0,0,0,0\">[100,150,\"0.9-0.3\",3.0,\"XML高级/n换行\",12]</d></i>";
        var xmlParsed = Assert.Single(BiliDanmaku.ParseXmlComments(Xml(xml))!);
        Assert.Equal(DanmakuMotion.Advanced, xmlParsed.Motion);
        Assert.Equal("XML高级\n换行", xmlParsed.Text);
        Assert.False(xmlParsed.Advanced!.NormalizedCoords);

        // 7) Legacy settings JSON without IncludeAdvancedDanmaku defaults to true
        var legacySettings = System.Text.Json.JsonSerializer.Deserialize<DanmakuStyleSettings>("{\"Opacity\":0.85,\"FontScale\":1.0}");
        Assert.NotNull(legacySettings);
        Assert.True(legacySettings!.IncludeAdvancedDanmaku);

        // 8) Comma-separated font list & 3-tier Mode 7 stage inference
        var multiFont = DanmakuProtobuf.ParseAdvancedSpec("[1,765,\"1-1\",1.7,\"初音ミク\",0,0,850,1,1400,0,1,\"SimHei, \\\"Microsoft JhengHei\\\"\",0]");
        Assert.NotNull(multiFont);
        Assert.Equal("SimHei", multiFont.Value.Spec.FontFamily);
        var staged = Assert.Single(DanmakuLayoutEngine.Layout([new DanmakuComment(77, 500, DanmakuMotion.Advanced, 110, 0x019899, multiFont.Value.Text, Advanced: multiFont.Value.Spec)], 1920, 1080));
        // 850 on 1280 stage -> 850/1280*1920 = 1275 (stays inside 1920 width instead of flying off-screen!)
        Assert.InRange(staged.EndX, 1270f, 1280f);
    }

    [Fact]
    public void Mode9BasPathAndTextParseTimelineSvgCommandsAndRespectToggle()
    {
        var basScript = """
            // Bad Apple style BAS path + text
            let empty0 = path {
                d = ""
                viewBox = "0 0 4800 3600"
                width = 100%
                alpha = 0
            }
            set empty0 {} 0ms
            then set empty0 { alpha = 0.95 } 0ms
            then set empty0 {} 66ms

            let p44 = path {
                d = "M 0 1800 l 0 1800 859 0 c 14 -53 28 -137 32 -187 12 -180 53 -335 120 -459 z"
                viewBox = "0 0 4800 3600"
                width = 100%
                alpha = 0
            }
            set p44 {} 1000ms
            then set p44 { alpha = 0.95 } 0ms
            then set p44 {} 66ms
            then set p44 { alpha = 0 } 34ms

            def text title1 {
                content = "Bad Apple!!"
                x = 50%
                y = 10%
                fontSize = 36
                color = 0xFF6699
                alpha = 0
            }
            set title1 { alpha = 1 } 500ms
            then set title1 { x = 60%, alpha = 0 } 500ms
            """;

        var parsed = BasDanmakuParser.ParseScript(12345L, 3000, basScript);
        // Empty path skipped; p44 + title1 emitted
        Assert.Equal(2, parsed.Count);
        var pathComment = Assert.Single(parsed, c => c.Motion == DanmakuMotion.BasPath);
        Assert.Equal(4000, pathComment.TimeMs); // 3000 + 1000ms invisible delay trimmed!
        Assert.NotNull(pathComment.BasPath);
        Assert.Equal(4800f, pathComment.BasPath!.ViewBoxWidth);
        Assert.Equal(3600f, pathComment.BasPath.ViewBoxHeight);

        var segs = SvgPathParser.Parse(pathComment.BasPath.SvgPathData);
        Assert.Equal(6, segs.Count); // M, L, L (implicit pair), C, C (implicit 6-tuple), Z
        Assert.Equal(SvgPathParser.CmdMove, segs[0].Command);
        Assert.Equal(SvgPathParser.CmdLine, segs[1].Command);
        Assert.Equal(SvgPathParser.CmdLine, segs[2].Command);
        Assert.Equal(SvgPathParser.CmdCubic, segs[3].Command);
        Assert.Equal(SvgPathParser.CmdCubic, segs[4].Command);
        Assert.Equal(SvgPathParser.CmdClose, segs[5].Command);

        // Toggle OFF drops BAS completely
        Assert.Empty(DanmakuLayoutEngine.Layout(parsed, 1440, 1080, new DanmakuStyleSettings(IncludeAdvancedDanmaku: false)));

        // Toggle ON places both and samples keyframes accurately
        var placed = DanmakuLayoutEngine.Layout(parsed, 1440, 1080, new DanmakuStyleSettings(Opacity: 1.0f, IncludeAdvancedDanmaku: true));
        Assert.Equal(2, placed.Count);
        var placedPath = Assert.Single(placed, p => p.BasPath != null);
        Assert.Equal(4000, placedPath.StartMs);
        Assert.Equal(4100, placedPath.EndMs);
        Assert.Equal(0.95f, placedPath.SampleBasState(4030).Alpha, 2);
        Assert.InRange(placedPath.SampleBasState(4083).Alpha, 0.40f, 0.55f);

        var ass = DanmakuLayoutEngine.ToStyledAss(placed, 1440, 1080);
        Assert.Contains("Bad Apple!!", ass);

        // Regular-only vs Advanced-only split selection (with BV intro preserved!)
        var mixed = DanmakuLayoutEngine.WithSourceBvidIntro(
        [
            new DanmakuComment(1, 500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "普通弹幕", Weight: 8),
            parsed[0], // BasPath
        ], "BV1ZxtSzdEPn", new DanmakuStyleSettings(ShowSourceBvidIntro: true));
        var advOnly = DanmakuLayoutEngine.Layout(mixed, 1440, 1080,
            new DanmakuStyleSettings(ShowSourceBvidIntro: true, IncludeRegularDanmaku: false, IncludeAdvancedDanmaku: true));
        Assert.Equal(2, advOnly.Count);
        Assert.Contains(advOnly, p => p.Text == "原视频：BV1ZxtSzdEPn");
        Assert.Contains(advOnly, p => p.BasPath != null);
        Assert.DoesNotContain(advOnly, p => p.Text == "普通弹幕");

        var regOnly = DanmakuLayoutEngine.Layout(mixed, 1440, 1080,
            new DanmakuStyleSettings(ShowSourceBvidIntro: false, IncludeRegularDanmaku: true, IncludeAdvancedDanmaku: false));
        Assert.Contains(regOnly, p => p.Text == "普通弹幕");
        Assert.DoesNotContain(regOnly, p => p.BasPath != null);
    }

    [Fact]
    public void BurnSizePredictionUsesPlayInfoMetadataAndSelectionSummary()
    {
        // 1) Normal 1080p30 AVC DASH stream (600s, 2 Mbps video + 128 kbps AAC)
        using var dashDoc = System.Text.Json.JsonDocument.Parse("""
        {
          "dash": {
            "duration": 600,
            "video": [
              { "id": 80, "codecid": 7, "codecs": "avc1.640028", "width": 1920, "height": 1080, "frameRate": "30.000", "bandwidth": 2000000, "baseUrl": "https://cdn.example/v1080.m4s" },
              { "id": 64, "codecid": 7, "codecs": "avc1.64001F", "width": 1280, "height": 720, "frameRate": "16000/672", "bandwidth": 400000, "baseUrl": "https://cdn.example/v720.m4s" }
            ],
            "audio": [
              { "id": 30280, "codecs": "mp4a.40.2", "bandwidth": 128000, "baseUrl": "https://cdn.example/a.m4s" }
            ]
          }
        }
        """);
        var variants = BiliClient.Variants(dashDoc.RootElement);
        var v1080 = Assert.Single(variants, v => v.Quality == 80);
        Assert.NotNull(v1080.EstimatedBytes);
        Assert.NotNull(v1080.BurnSource);

        var burnBvid = v1080.EstimateBurn(DanmakuBurnProfile.BvidIntroOnly)!.Value;
        var burnAdv = v1080.EstimateBurn(DanmakuBurnProfile.AdvancedOnly)!.Value;
        var burnReg = v1080.EstimateBurn(DanmakuBurnProfile.RegularOnly)!.Value;
        var burnBoth = v1080.EstimateBurn(DanmakuBurnProfile.RegularAndAdvanced)!.Value;

        // Per-profile strict progression: BV intro stays very close to raw, then Advanced < Regular < Regular+Advanced
        Assert.InRange(burnBvid.NominalBytes, v1080.EstimatedBytes!.Value, (long)(v1080.EstimatedBytes.Value * 1.03));
        Assert.True(burnBvid.NominalBytes < burnAdv.NominalBytes);
        Assert.True(burnAdv.NominalBytes < burnReg.NominalBytes);
        Assert.True(burnReg.NominalBytes < burnBoth.NominalBytes);
        Assert.InRange(burnReg.NominalBytes, 165_000_000L, 175_000_000L);
        Assert.True(burnReg.MinBytes < burnReg.NominalBytes && burnReg.NominalBytes < burnReg.MaxBytes);
        Assert.Contains("BV号烧录约", v1080.BurnDisplayLabel(DanmakuBurnProfile.BvidIntroOnly, gpuBurnAvailable: true));
        Assert.Contains("全弹幕烧录约", v1080.BurnDisplayLabel(DanmakuBurnProfile.RegularAndAdvanced, gpuBurnAvailable: true));
        Assert.Contains("烧录不定", v1080.BurnDisplayLabel(DanmakuBurnProfile.RegularOnly, gpuBurnAvailable: false));

        // 2) Low-bitrate static 720p stream: BV-intro uses much lower floor than full danmaku
        var v720 = Assert.Single(variants, v => v.Quality == 64);
        var v720Bvid = v720.EstimateBurn(DanmakuBurnProfile.BvidIntroOnly)!.Value;
        var v720Reg = v720.EstimateBurn(DanmakuBurnProfile.RegularOnly)!.Value;
        var v720Both = v720.EstimateBurn(DanmakuBurnProfile.RegularAndAdvanced)!.Value;
        Assert.True(v720Bvid.NominalBytes < v720Reg.NominalBytes && v720Reg.NominalBytes < v720Both.NominalBytes);
        Assert.True(v720Reg.NominalBytes > v720.EstimatedBytes!.Value);
        Assert.InRange(MediaSize.ParseFrameRate("16000/672", 64), 23.8, 23.9);
        Assert.Equal(60.0, MediaSize.ParseFrameRate("bad", 116));

        // 3) Progressive durl stream infers dimensions/fps from quality and estimates burn size per profile
        using var durlDoc = System.Text.Json.JsonDocument.Parse("""
        {
          "quality": 80,
          "timelength": 120000,
          "durl": [
            { "url": "https://cdn.example/p1.flv", "size": 30000000, "length": 120000 }
          ]
        }
        """);
        var durlVariant = Assert.Single(BiliClient.Variants(durlDoc.RootElement));
        var durlBvid = durlVariant.EstimateBurn(DanmakuBurnProfile.BvidIntroOnly)!.Value;
        var durlReg = durlVariant.EstimateBurn(DanmakuBurnProfile.RegularOnly)!.Value;
        Assert.InRange(durlReg.NominalBytes, 28_000_000L, 38_000_000L);
        Assert.True(durlBvid.NominalBytes < durlReg.NominalBytes);

        // 4) ResolveBurnProfile predicts only danmaku burn modes (not BV-intro-only); runtime DetectProfile still handles all 4 modes
        var biliItem = new MediaItem("video:1", "Demo", "", "", MediaKind.Video, 1, "BV1xx411c7mD", 100, 0, 1, "");
        var ytItem = new MediaItem("yt:1", "YT", "", "", MediaKind.Video, 0, "", 0, 0, 1, "", YoutubeId: "abc");
        Assert.Equal(DanmakuBurnProfile.None, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.Disabled, false, false));
        Assert.Equal(DanmakuBurnProfile.None, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, false, false));
        Assert.Equal(DanmakuBurnProfile.RegularOnly, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.Disabled, true, false));
        Assert.Equal(DanmakuBurnProfile.AdvancedOnly, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, false, true));
        Assert.Equal(DanmakuBurnProfile.RegularAndAdvanced, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, true, true));
        Assert.Equal(DanmakuBurnProfile.None, MediaSize.ResolveBurnProfile(biliItem, BiliDanmakuFormat.EmbedMkv, true, true));
        Assert.Equal(DanmakuBurnProfile.None, MediaSize.ResolveBurnProfile(ytItem, BiliDanmakuFormat.BurnMp4, true, true));

        var introOnlyPlaced = DanmakuLayoutEngine.Layout(
            DanmakuLayoutEngine.WithSourceBvidIntro([], "BV1xx411c7mD"), 1920, 1080);
        Assert.Equal(DanmakuBurnProfile.BvidIntroOnly, DanmakuBurnBitrate.DetectProfile(introOnlyPlaced));

        var advWithIntroPlaced = DanmakuLayoutEngine.Layout(
            DanmakuLayoutEngine.WithSourceBvidIntro(
                [new DanmakuComment(2, 500, DanmakuMotion.Advanced, 28, 0xFFFFFF, "高级", Advanced: new AdvancedDanmakuSpec(0.5f, 0.5f, 0.5f, 0.5f, true, 1f, 1f, 3000))],
                "BV1xx411c7mD"),
            1920, 1080);
        Assert.Equal(DanmakuBurnProfile.AdvancedOnly, DanmakuBurnBitrate.DetectProfile(advWithIntroPlaced));

        // 5) Range & selection summary formatting (per-profile prefixes & non-GPU FFmpeg fallback)
        Assert.Equal("100.0–120.0 MiB", MediaSize.FormatRange(100L * 1048576, 120L * 1048576));
        Assert.Equal("920 KiB–1.2 MiB", MediaSize.FormatRange(920L * 1024, (long)(1.2 * 1048576)));
        var bvidSummary = MediaSize.FormatSelectionSummary([
            new SelectionSizeEntry(NormalBytes: v1080.EstimatedBytes, BurnEstimate: burnBvid, BurnProfile: DanmakuBurnProfile.BvidIntroOnly),
        ]);
        Assert.StartsWith("仅烧录 BV 号约 ", bvidSummary);
        Assert.Contains("–", bvidSummary);
        var bothSummary = MediaSize.FormatSelectionSummary([
            new SelectionSizeEntry(NormalBytes: v1080.EstimatedBytes, BurnEstimate: burnBoth, BurnProfile: DanmakuBurnProfile.RegularAndAdvanced),
        ]);
        Assert.StartsWith("普通+高级弹幕烧录约 ", bothSummary);
        var ffmpegSummary = MediaSize.FormatSelectionSummary([
            new SelectionSizeEntry(NormalBytes: v1080.EstimatedBytes, BurnEstimate: burnReg, BurnProfile: DanmakuBurnProfile.RegularOnly, BurnUnpredictable: true),
        ]);
        Assert.Contains("FFmpeg 质量模式烧录大小不定", ffmpegSummary);
    }

    [Fact]
    public void PlatformProfileProbeParsesNetscapeCookiesAndYoutubeXUsernames()
    {
        var netscape = """
            # Netscape HTTP Cookie File
            #HttpOnly_.youtube.com	TRUE	/	TRUE	0	SAPISID	abc123/xyz
            .youtube.com	TRUE	/	TRUE	100	EXPIRED	old
            .x.com	TRUE	/	TRUE	0	auth_token	tok999
            .x.com	TRUE	/	TRUE	0	ct0	csrf888
            """;
        var cookies = PlatformProfileProbe.ParseNetscapeCookies(netscape, now: 1_700_000_000L);
        Assert.Equal("abc123/xyz", cookies["SAPISID"]);
        Assert.False(cookies.ContainsKey("EXPIRED"));
        Assert.Equal("tok999", cookies["auth_token"]);
        Assert.Equal("csrf888", cookies["ct0"]);

        var hash = PlatformProfileProbe.BuildYoutubeSapisidHash("abc123/xyz", 1_700_000_000L);
        Assert.StartsWith("SAPISIDHASH 1700000000_", hash);
        Assert.Equal("SAPISIDHASH 1700000000_".Length + 40, hash.Length);

        var ytJson = """{"actions":[{"openPopupAction":{"popup":{"multiPageMenuRenderer":{"header":{"activeAccountHeaderRenderer":{"accountName":{"simpleText":"Rain Forest"},"channelHandle":{"simpleText":"@rainforest"}}}}}}}]}""";
        Assert.Equal("Rain Forest", PlatformProfileProbe.ParseYoutubeAccountMenuUsername(ytJson));

        var ytRunsJson = """{"activeAccountHeaderRenderer":{"accountName":{"runs":[{"text":"Channel "},{"text":"One"}]}}}""";
        Assert.Equal("Channel One", PlatformProfileProbe.ParseYoutubeAccountMenuUsername(ytRunsJson));

        Assert.Equal("@rain_x", PlatformProfileProbe.ParseXAccountUsername("""{"name":"Rain","screen_name":"rain_x"}"""));
        Assert.Equal("@rain_x", PlatformProfileProbe.ParseXAccountUsername("""{"name":"rain_x","screen_name":"rain_x"}"""));
        Assert.Equal("@only_handle", PlatformProfileProbe.ParseXAccountUsername("""{"screen_name":"only_handle"}"""));
        Assert.Null(PlatformProfileProbe.CleanUsername("Sign in"));
        Assert.Null(PlatformProfileProbe.CleanUsername("登录"));
        Assert.Null(PlatformProfileProbe.CleanUsername("Avatar image"));
    }

    [Fact]
    public void ExternalCookieAuthDetectionRejectsGuestCookiesAndParsesAllPlatformProfiles()
    {
        var now = 1_700_000_000L;
        // Douyin guest cookies (passport_csrf_token, ttwid, s_v_web_id) must NOT trigger login detection.
        BrowserCookie[] douyinGuest =
        [
            new(".douyin.com", "/", true, false, 0, "passport_csrf_token", "abc1234567890"),
            new(".douyin.com", "/", true, false, 0, "ttwid", "1%7Cguest_ttwid_token"),
            new(".douyin.com", "/", true, false, 0, "s_v_web_id", "verify_guest_12345"),
        ];
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Douyin, douyinGuest, now));
        Assert.Throws<BiliException>(() => YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Douyin, douyinGuest, now));

        BrowserCookie[] douyinAuthed = [.. douyinGuest, new(".douyin.com", "/", true, true, 0, "sessionid", "a1b2c3d4e5f67890")];
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Douyin, douyinAuthed, now));
        Assert.Contains("sessionid\ta1b2c3d4e5f67890", YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Douyin, douyinAuthed, now));

        // Pixiv guest PHPSESSID without "<uid>_" prefix must NOT trigger login detection.
        BrowserCookie[] pixivGuest = [new(".pixiv.net", "/", true, true, 0, "PHPSESSID", "9f8e7d6c5b4a3210fedcba9876543210")];
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Pixiv, pixivGuest, now));
        Assert.Throws<BiliException>(() => YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Pixiv, pixivGuest, now));

        BrowserCookie[] pixivAuthed = [new(".pixiv.net", "/", true, true, 0, "PHPSESSID", "12345678_aBcDeFgHiJkLmNoPqR")];
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Pixiv, pixivAuthed, now));
        Assert.Equal("12345678", PlatformProfileProbe.ExtractPixivUserId("12345678_aBcDeFgHiJkLmNoPqR"));
        Assert.Null(PlatformProfileProbe.ExtractPixivUserId("9f8e7d6c5b4a3210fedcba9876543210"));

        // Xiaohongshu guest cookies must NOT trigger strict detection.
        BrowserCookie[] xhsGuest =
        [
            new(".xiaohongshu.com", "/", true, false, 0, "a1", "guest_a1_1234567890"),
            new(".xiaohongshu.com", "/", true, false, 0, "webId", "guest_webid_1234567890"),
            new(".xiaohongshu.com", "/", true, true, 0, "web_session", "030037a1234567890abcdef1234567890"),
        ];
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Xiaohongshu, xhsGuest, now));
        BrowserCookie[] xhsAuthed = [new(".xiaohongshu.com", "/", true, true, 0, "web_session", "040069a1234567890abcdef1234567890")];
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Xiaohongshu, xhsAuthed, now));

        // Multi-platform profile parsers
        var ytAuth = PlatformProfileProbe.BuildYoutubeAuthorizationHeader(
            new Dictionary<string, string> { ["SAPISID"] = "s1", ["__Secure-1PAPISID"] = "s2", ["__Secure-3PAPISID"] = "s3" },
            now);
        Assert.NotNull(ytAuth);
        Assert.Contains("SAPISIDHASH ", ytAuth);
        Assert.Contains("SAPISID1PHASH ", ytAuth);
        Assert.Contains("SAPISID3PHASH ", ytAuth);
        Assert.Equal("@creator_handle", PlatformProfileProbe.ParseYoutubeHtmlUsername("""{"channelHandle":{"simpleText":"@creator_handle"}}"""));
        Assert.Equal("@alice_x", PlatformProfileProbe.ParseXHomeHtmlUsername("""window.__INITIAL_STATE__={"entities":{"users":{"entities":{"987654":{"name":"Alice","screen_name":"alice_x"}}}}}""", "u%3D987654"));
        Assert.Equal("抖音达人", PlatformProfileProbe.ParseDouyinAccountUsername("""{"message":"success","data":{"screen_name":"抖音达人","error_code":0}}"""));
        Assert.Null(PlatformProfileProbe.ParseDouyinAccountUsername("""{"message":"error","data":{"error_code":8,"screen_name":"ignored"}}"""));
        Assert.Equal("小红书薯队长", PlatformProfileProbe.ParseXiaohongshuAccountUsername("""{"success":true,"data":{"guest":false,"nickname":"小红书薯队长"}}"""));
        Assert.Null(PlatformProfileProbe.ParseXiaohongshuAccountUsername("""{"success":true,"data":{"guest":true,"nickname":"游客"}}"""));
        Assert.Equal("Jane Doe (@janedoe)", PlatformProfileProbe.ParseInstagramAccountUsername("""{"user":{"full_name":"Jane Doe","username":"janedoe"}}"""));
        Assert.Equal("PixivArtist", PlatformProfileProbe.ParsePixivAccountUsername("""{"error":false,"body":{"user_status":{"is_logged_in":true,"user_name":"PixivArtist"}}}"""));
        Assert.Null(PlatformProfileProbe.ParsePixivAccountUsername("""{"error":false,"body":{"user_status":{"is_logged_in":false,"user_name":"Ghost"}}}"""));
        Assert.Equal("PixivProfileName", PlatformProfileProbe.ParsePixivAccountUsername("""{"error":false,"body":{"userId":"12345678","name":"PixivProfileName"}}"""));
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
