using System.Net;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class VideoSubtitlesTests
{
    [Fact]
    public void FormatsSortedCuesAndSkipsInvalidRows()
    {
        using var captions = JsonDocument.Parse("""
            {"body":[
              {"from":3661.009,"to":3662,"content":"后一条"},
              {"from":0.0015,"to":2.051,"content":"第一行\r\n\r\n 第二行 "},
              {"from":1,"to":0,"content":"倒序"},
              {"from":1,"to":2,"content":"   "},
              {"from":-2,"to":3,"content":"非法时间"},
              null
            ]}
            """);

        Assert.Equal("1\n00:00:00,002 --> 00:00:02,051\n第一行\n第二行\n\n" +
                     "2\n01:01:01,009 --> 01:01:02,000\n后一条\n\n", VideoSubtitles.ToSrt(captions.RootElement));
    }

    [Fact]
    public void ReturnsNullWhenThereAreNoCues()
    {
        using var captions = JsonDocument.Parse("""{"body":[]}""");
        Assert.Null(VideoSubtitles.ToSrt(captions.RootElement));
    }

    [Fact]
    public async Task BiliUsesPartIdAndFallsBackFromUnavailableChineseToEnglish()
    {
        var handler = new CaptionHandler();
        using var client = new BiliClient(handler);
        var part = new MediaItem("video:99", "视频", "第 2 集", "", MediaKind.Video, 22, "BV1MU411S7iJ", 99, 0, 2, "");

        var srt = await client.GetSubtitlesAsync(part);

        Assert.Equal("1\n00:00:00,000 --> 00:00:01,250\nEnglish\n\n", srt);
        Assert.Equal(4, handler.Urls.Count);
        Assert.Contains("cid=99", handler.Urls[1].Query);
        Assert.Contains("w_rid=", handler.Urls[1].Query);
        Assert.Equal("/zh.json", handler.Urls[2].AbsolutePath);
        Assert.Equal("/en.json", handler.Urls[3].AbsolutePath);
    }

    private sealed class CaptionHandler : HttpMessageHandler
    {
        public List<Uri> Urls { get; } = [];

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var url = request.RequestUri!;
            Urls.Add(url);
            var json = url.AbsolutePath switch
            {
                "/x/web-interface/nav" => """
                    {"code":0,"data":{"wbi_img":{
                      "img_url":"https://i0.hdslb.com/0123456789abcdef0123456789abcdef.png",
                      "sub_url":"https://i0.hdslb.com/fedcba9876543210fedcba9876543210.png"}}}
                    """,
                "/x/player/wbi/v2" => """
                    {"code":0,"data":{"subtitle":{"lan":"ja","subtitles":[
                      {"lan":"ja","subtitle_url":"//aisubtitle.hdslb.com/ja.json"},
                      {"lan":"en-US","subtitle_url":"//aisubtitle.hdslb.com/en.json"},
                      {"lan":"ai-zh","subtitle_url":"https://invalid.example/zh.json"},
                      {"lan":"zh-Hant","subtitle_url":"//aisubtitle.hdslb.com/zh.json"}
                    ]}}}
                    """,
                "/en.json" => """{"body":[{"from":0,"to":1.25,"content":"English"}]}""",
                _ => null
            };
            return Task.FromResult(json == null ? new HttpResponseMessage(HttpStatusCode.NotFound) :
                new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(json) });
        }
    }
}
