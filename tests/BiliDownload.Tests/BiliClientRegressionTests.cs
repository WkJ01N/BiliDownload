using System.Net;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class BiliClientRegressionTests
{
    [Theory]
    [InlineData(false, 401)]
    [InlineData(true, 401)]
    [InlineData(false, -101)]
    public async Task OldLoginErrorDoesNotExpireNewLogin(bool shortLink, int code)
    {
        var pending = new PendingResponse();
        using var client = new BiliClient(pending);
        client.ConfirmLogin();
        var before = client.SessionGeneration;
        Task request = shortLink ? client.ResolveAsync("https://b23.tv/old") : client.ApiAsync("https://api.bilibili.com/test");
        await pending.Started.Task.WaitAsync(TimeSpan.FromSeconds(3));
        client.ConfirmLogin();
        Assert.True(client.SessionGeneration > before);
        pending.Response.SetResult(code == 401 ? new HttpResponseMessage(HttpStatusCode.Unauthorized) : Json("""{"code":-101}"""));

        var error = await Assert.ThrowsAsync<BiliException>(() => request);
        Assert.Equal(BiliErrorKind.LoginRequired, error.Kind);
        Assert.Equal(SessionState.Authenticated, client.SessionState);
    }

    [Theory]
    [InlineData(true, SessionState.Guest)]
    [InlineData(false, SessionState.Saved)]
    public async Task StaleNavigationResultCannotChangeClearedOrRestoredSession(bool wasLoggedIn, SessionState expected)
    {
        var pending = new PendingResponse();
        using var client = new BiliClient(pending);
        client.ConfirmLogin();
        var request = client.ApiAsync("https://api.bilibili.com/x/web-interface/nav");
        await pending.Started.Task.WaitAsync(TimeSpan.FromSeconds(3));
        if (wasLoggedIn) client.ClearSession();
        else client.RestoreSession();
        pending.Response.SetResult(Json(wasLoggedIn
            ? """{"code":0,"data":{"isLogin":true}}"""
            : """{"code":-101,"data":{"isLogin":false,"wbi_img":{}}}"""));

        await request;
        Assert.Equal(expected, client.SessionState);
    }

    [Fact]
    public async Task MixedCaseCheeseLinkUsesCourseEndpointAndCanonicalUrl()
    {
        using var client = new BiliClient(new Handler(uri =>
        {
            Assert.Equal("/pugv/view/web/season?ep_id=42", uri.PathAndQuery);
            return Json("""{"code":0,"result":{"title":"课程","episodes":[{"id":42}]}}""");
        }));
        var catalog = Assert.Single(await client.ResolveAsync("https://www.bilibili.com/ChEeSe/play/EP42"));
        var course = Assert.Single(catalog.Items);
        Assert.Equal(MediaKind.Course, course.Kind);
        Assert.Equal("https://www.bilibili.com/cheese/play/ep42", course.PageUrl);
        Assert.Equal(course.Id, catalog.TargetItemId);
    }

    [Fact]
    public async Task OversizedCaptionFallsBackToNextCandidate()
    {
        var candidates = new List<string>();
        using var client = new BiliClient(new Handler(uri =>
        {
            if (uri.Host == "aisubtitle.hdslb.com") candidates.Add(uri.AbsolutePath);
            return uri.AbsolutePath switch
            {
                "/x/web-interface/nav" => Json("""
                    {"code":0,"data":{"wbi_img":{
                      "img_url":"https://i0.hdslb.com/0123456789abcdef0123456789abcdef.png",
                      "sub_url":"https://i0.hdslb.com/fedcba9876543210fedcba9876543210.png"}}}
                    """),
                "/x/player/wbi/v2" => Json("""
                    {"code":0,"data":{"subtitle":{"subtitles":[
                      {"lan":"zh","subtitle_url":"//aisubtitle.hdslb.com/large"},
                      {"lan":"en","subtitle_url":"//aisubtitle.hdslb.com/small"}]}}}
                    """),
                "/large" => Json("""{"body":[{"from":0,"to":1,"content":"oversized"}]}""".PadRight(4 * 1024 * 1024 + 1)),
                "/small" => Json("""{"body":[{"from":0,"to":1,"content":"hello"}]}"""),
                _ => throw new InvalidOperationException(uri.AbsolutePath)
            };
        }));
        var item = new MediaItem("video:1", "video", "", "", MediaKind.Video, 1, "", 1, 0, 1, "");

        var srt = await client.GetSubtitlesAsync(item);
        Assert.Equal(["/large", "/small"], candidates);
        Assert.Equal("1\n00:00:00,000 --> 00:00:01,000\nhello\n\n", srt);
    }

    private static HttpResponseMessage Json(string json) => new(HttpStatusCode.OK) { Content = new StringContent(json) };

    private sealed class Handler(Func<Uri, HttpResponseMessage> respond) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct) =>
            Task.FromResult(respond(request.RequestUri!));
    }

    private sealed class PendingResponse : HttpMessageHandler
    {
        internal TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal TaskCompletionSource<HttpResponseMessage> Response { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            Started.TrySetResult();
            return Response.Task.WaitAsync(ct);
        }
    }
}
