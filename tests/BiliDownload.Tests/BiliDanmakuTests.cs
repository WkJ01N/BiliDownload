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
