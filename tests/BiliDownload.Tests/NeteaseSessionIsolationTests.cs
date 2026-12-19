using System.Net;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class NeteaseSessionIsolationTests
{
    private const string Account = """{"account":{"id":123},"profile":{"nickname":"candidate","vipType":1}}""";

    private sealed class Handler(Func<HttpRequestMessage, Task<HttpResponseMessage>> send) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct) =>
            send(request).WaitAsync(ct);
    }

    private static HttpResponseMessage Response(string body, string? cookie = null)
    {
        var response = new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(body) };
        if (cookie != null) response.Headers.TryAddWithoutValidation("Set-Cookie", cookie + "; Path=/; Secure");
        return response;
    }

    [Theory]
    [InlineData("account")]
    [InlineData("short")]
    [InlineData("playlist")]
    [InlineData("player")]
    [InlineData("audio")]
    [InlineData("exception")]
    public async Task UnauthorizedIsNeverReportedAsBiliRestrictionOrVip(string endpoint)
    {
        var calls = 0;
        using var client = new NeteaseClient(new Handler(request =>
        {
            calls++;
            if (endpoint == "exception")
                throw new HttpRequestException("Unauthorized", null, HttpStatusCode.Unauthorized);
            if (endpoint == "audio" && request.RequestUri!.Host != "m701.music.126.net")
                return Task.FromResult(Response("""{"data":[{"url":"https://m701.music.126.net/test.mp3","type":"mp3","br":128000}]}"""));
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.Unauthorized));
        }));
        client.RestoreSession("MUSIC_U=expired");
        var song = new MediaItem("ne:1", "title", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
            Netease: new("1", "artist", "album", "", 1000, 128000, 1));
        var root = Directory.CreateTempSubdirectory();
        try
        {
            Task request = endpoint switch
            {
                "short" => client.ExpandShortLinkAsync("https://163cn.tv/example"),
                "playlist" => client.ResolveAsync("https://music.163.com/playlist?id=123"),
                "player" or "audio" => client.FetchAsync(song, 128, root.FullName),
                _ => client.FetchAccountAsync()
            };
            var error = await Assert.ThrowsAsync<BiliException>(() => request);
            Assert.Equal(BiliErrorKind.NeteaseSession, error.Kind);
            Assert.Equal(401, error.HttpStatus);
            Assert.Equal(endpoint == "audio" ? 2 : 1, calls);
        }
        finally { root.Delete(recursive: true); }
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task LateCookiesCannotChangeNewSessionOrRestoreClearedAccount(bool signInAgain)
    {
        var response = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var client = new NeteaseClient(new Handler(request =>
        {
            Assert.Contains("MUSIC_U=old", Assert.Single(request.Headers.GetValues("Cookie")));
            return response.Task;
        }));
        client.RestoreSession("MUSIC_U=old");
        var oldGeneration = client.SessionGeneration;
        var pending = client.GetLyricsAsync("123");
        if (signInAgain) client.RestoreSession("MUSIC_U=new", "new");
        else client.ClearSession();
        var generation = client.SessionGeneration;
        Assert.True(generation > oldGeneration);
        response.SetResult(Response("""{"code":200,"nolyric":1}""", "MUSIC_U=stale"));
        Assert.Null(await pending);
        Assert.Equal(generation, client.SessionGeneration);
        Assert.Equal(signInAgain ? "MUSIC_U=new" : "", client.ExportCookieHeader());
        Assert.Equal(signInAgain ? SessionState.Saved : SessionState.Guest, client.SessionState);
    }

    [Theory]
    [InlineData(true, true)]
    [InlineData(false, true)]
    [InlineData(false, false)]
    public async Task LateAccountResponseCannotAdoptOrExpireANewerSession(bool validatingCandidate, bool valid)
    {
        var response = new TaskCompletionSource<HttpResponseMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var client = new NeteaseClient(new Handler(_ => response.Task));
        client.RestoreSession("MUSIC_U=old");
        var pending = validatingCandidate ? client.ValidateCookieHeaderAsync("MUSIC_U=candidate") : client.FetchAccountAsync();
        Assert.Equal("MUSIC_U=old", client.ExportCookieHeader());
        client.RestoreSession("MUSIC_U=new", "new");
        var generation = client.SessionGeneration;
        response.SetResult(Response(valid ? Account : "{}", "MUSIC_U=stale"));
        await Assert.ThrowsAsync<BiliException>(() => pending);
        Assert.Equal(generation, client.SessionGeneration);
        Assert.Equal("MUSIC_U=new", client.ExportCookieHeader());
        Assert.Equal("new", client.Nickname);
        Assert.Equal(0, client.UserId);
        Assert.Equal(SessionState.Saved, client.SessionState);
    }

    [Fact]
    public async Task VerificationUsesAnIsolatedCookieJarAndReturnsRefreshedCookies()
    {
        using var client = new NeteaseClient(new Handler(request =>
        {
            Assert.Equal("MUSIC_U=candidate", Assert.Single(request.Headers.GetValues("Cookie")));
            return Task.FromResult(Response(Account, "MUSIC_U=refreshed"));
        }));
        client.RestoreSession("MUSIC_U=old", "old");
        var generation = client.SessionGeneration;
        var cookies = client.Cookies;
        var verified = await client.VerifyCookieHeaderAsync("MUSIC_U=candidate");
        Assert.NotNull(verified);
        Assert.Equal(new NeteaseAccount("candidate", 123, 1), verified.Value.Account);
        Assert.Equal("MUSIC_U=refreshed", verified.Value.CookieHeader);
        Assert.Same(cookies, client.Cookies);
        Assert.Equal(generation, client.SessionGeneration);
        Assert.Equal("MUSIC_U=old", client.ExportCookieHeader());
        Assert.Equal("old", client.Nickname);
        Assert.Equal(SessionState.Saved, client.SessionState);

        var account = await client.ValidateCookieHeaderAsync("MUSIC_U=candidate");
        Assert.Equal(verified.Value.Account, account);
        Assert.Equal("MUSIC_U=refreshed", client.ExportCookieHeader());
        Assert.True(client.SessionGeneration > generation);
        Assert.Equal(123, client.UserId);
        Assert.Equal(SessionState.Authenticated, client.SessionState);
    }

    [Fact]
    public async Task FailedValidationDoesNotReplaceTheOriginalCookieContainer()
    {
        using var client = new NeteaseClient(new Handler(_ => Task.FromResult(Response("{}", "MUSIC_U=invalid"))));
        client.RestoreSession("MUSIC_U=old", "old");
        var generation = client.SessionGeneration;
        var cookies = client.Cookies;
        Assert.Null(await client.ValidateCookieHeaderAsync("MUSIC_U=candidate"));
        Assert.Same(cookies, client.Cookies);
        Assert.Equal(generation, client.SessionGeneration);
        Assert.Equal("MUSIC_U=old", client.ExportCookieHeader());
        Assert.Equal("old", client.Nickname);
    }
}
