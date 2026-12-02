using System.Net;
using System.Text;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class NeteaseLyricsTests
{
    [Fact]
    public void MergeMatchesMillisecondsAndExpandsMultipleTimestamps()
    {
        const string original = "[ti:标题]\r\n[00:03.200][00:01.2]原文\r\n[00:02]独白\r\n[00:01.20]原文\r\n";
        const string translation = "[00:01.200]Translation\n[00:04.3]Extra line\n[00:03.20]Translation\n";
        const string expected = "[ti:标题]\n[00:01.200]原文 / Translation\n[00:02.000]独白\n[00:03.200]原文 / Translation\n[00:04.300]Extra line\n";

        Assert.Equal(expected, NeteaseLyrics.Merge(original, translation));
    }

    [Theory]
    [InlineData(null)]
    [InlineData(" ")]
    [InlineData("[ar:Anonymous]\n没有时间戳")]
    [InlineData("[00:01.500] \n")]
    public void MergeKeepsOriginalUnchangedWithoutTimedTranslations(string? translation)
    {
        const string original = "[00:01.50]保留原文\r\n";
        Assert.Equal(original, NeteaseLyrics.Merge(original, translation));
    }

    [Fact]
    public async Task FetchesOriginalAndTranslationFromLyricEndpoint()
    {
        using var handler = new MockLyricsHandler(request =>
        {
            Assert.Equal(HttpMethod.Get, request.Method);
            Assert.Equal("https://music.163.com/api/song/lyric?id=186016&lv=1&tv=-1", request.RequestUri?.AbsoluteUri);
            return """{"code":200,"lrc":{"lyric":"[00:01.20]原文\n"},"tlyric":{"lyric":"[00:01.200]Translation\n"}}""";
        });
        using var client = new NeteaseClient(handler);

        Assert.Equal("[00:01.200]原文 / Translation\n", await client.GetLyricsAsync("186016"));
    }

    [Theory]
    [InlineData("""{"code":200,"lrc":{"lyric":"[00:01.20]原文\r\n"},"tlyric":null}""", "[00:01.20]原文\r\n")]
    [InlineData("""{"code":200,"nolyric":true,"lrc":{"lyric":"[00:00]纯音乐"}}""", null)]
    [InlineData("""{"code":200,"lrc":null}""", null)]
    public async Task HandlesMissingTranslationsAndLyrics(string json, string? expected)
    {
        using var client = new NeteaseClient(new MockLyricsHandler(_ => json));
        Assert.Equal(expected, await client.GetLyricsAsync("186016"));
    }

    private sealed class MockLyricsHandler(Func<HttpRequestMessage, string> response) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(response(request), Encoding.UTF8, "application/json")
            });
    }
}
