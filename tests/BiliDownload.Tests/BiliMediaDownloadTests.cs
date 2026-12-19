using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Text;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class BiliMediaDownloadTests : IDisposable
{
    private readonly string directory = Directory.CreateTempSubdirectory("bili-media-").FullName;
    private string PartPath => Path.Combine(directory, "video.part");

    [Fact]
    public void PrioritizesOfficialCdnsAndAddsUniqueMirrorsAfterBackups()
    {
        var urls = BiliMediaCdn.Prioritize("https://peer.mcdn.bilivideo.cn/v1/resource/1", [
            "https://down.szbdyd.com/v1/resource/1", "https://node.pcdn.example/v1/resource/1",
            "https://127.0.0.1/resource", "https://upos-test.bilivideo.com:8443/other", "https://cdn.example/video",
            "https://data.hdslb.com/video", "https://upos-test.bilivideo.com/upgcxcode/a%2Fb?sign=x%2Fy%2Bz",
            "https://upos-sz-mirrorcos.bilivideo.com/other", "https://upos-test.bilivideo.com/upgcxcode/a%2Fb?sign=x%2Fy%2Bz", " "
        ]);

        Assert.Equal(new[] { "upos-test.bilivideo.com", "upos-sz-mirrorcos.bilivideo.com", "data.hdslb.com", "cdn.example",
            "peer.mcdn.bilivideo.cn", "down.szbdyd.com", "node.pcdn.example", "upos-test.bilivideo.com",
            "upos-sz-mirrorali.bilivideo.com", "upos-sz-mirrorhw.bilivideo.com" }, urls.Select(uri => uri.Host));
        Assert.All(urls.TakeLast(2), uri => Assert.Equal("/upgcxcode/a%2Fb?sign=x%2Fy%2Bz", uri.PathAndQuery));
        Assert.Single(BiliMediaCdn.Prioritize("https://upos-test.bilivideo.com/v1/resource/1", []));
    }

    [Theory]
    [InlineData("localhost")]
    [InlineData("10.1.2.3")]
    [InlineData("127.1")]
    [InlineData("169.254.1.2")]
    [InlineData("[::ffff:192.168.1.1]")]
    [InlineData("[fe80::1]")]
    public void RejectsLocalMediaAtEntryAndRedirect(string host)
    {
        var target = new Uri($"https://{host}/a");
        Assert.Empty(BiliMediaCdn.Prioritize(target.AbsoluteUri, []));
        Assert.Null(BiliMediaCdn.ResolveRedirect(new Uri("https://cdn.example/a"), target));
    }

    [Fact]
    public void RequiresSafeHttpsDestinationsAndUpgradesOnlyStandardHttp()
    {
        var source = new Uri("https://cdn.example/dir/file?old=1");
        Assert.Equal("https://cdn.example/dir/file?new=2",
            BiliMediaCdn.ResolveRedirect(source, new Uri("?new=2", UriKind.Relative))?.AbsoluteUri);
        Assert.Equal("https://mirror.example/a?sig=x%2Fy",
            BiliMediaCdn.ResolveRedirect(source, new Uri("http://mirror.example:80/a?sig=x%2Fy"))?.AbsoluteUri);
        Assert.Null(BiliMediaCdn.ResolveRedirect(source, new Uri("http://mirror.example:443/a")));
        Assert.Null(BiliMediaCdn.ResolveRedirect(source, new Uri("https://user:pass@mirror.example/a")));
        Assert.Null(BiliMediaCdn.ResolveRedirect(source, new Uri("file:///c:/file")));
    }

    [Fact]
    public void MediaHandlerUsesBoundedConnectAndLeavesRedirectAndEncodingHandlingToCaller()
    {
        using var handler = Assert.IsType<SocketsHttpHandler>(NetworkSettings.CreateMediaHandler(null));
        Assert.Equal(TimeSpan.FromSeconds(12), handler.ConnectTimeout);
        Assert.False(handler.UseCookies);
        Assert.False(handler.AllowAutoRedirect);
        Assert.Equal(DecompressionMethods.None, handler.AutomaticDecompression);
    }

    [Theory]
    [InlineData(301)]
    [InlineData(302)]
    [InlineData(303)]
    [InlineData(307)]
    [InlineData(308)]
    public async Task RedirectKeepsRangeValidatorAndRequiredHeaders(int status)
    {
        await ExistingCheckpointAsync();
        var count = 0;
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            Assert.Equal("https://www.bilibili.com/", request.Headers.Referrer?.AbsoluteUri);
            Assert.Equal("https://www.bilibili.com", Assert.Single(request.Headers.GetValues("Origin")));
            Assert.Equal("identity", Assert.Single(request.Headers.AcceptEncoding).Value);
            Assert.NotEmpty(request.Headers.UserAgent);
            Assert.False(request.Headers.Contains("Cookie"));
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            Assert.Equal("\"stable\"", request.Headers.IfRange?.EntityTag?.Tag);
            if (++count == 1) return Redirect((HttpStatusCode)status, "http://mirror.example:80/video");
            Assert.Equal("https://mirror.example/video", request.RequestUri?.AbsoluteUri);
            return Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(2, count);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Theory]
    [InlineData("http://cdn.example:8080/node", 1)]
    [InlineData("/loop", 6)]
    public async Task UnsafeOrExcessiveRedirectsFallBackToNextCdn(string location, int redirectedRequests)
    {
        var calls = new List<string>();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            calls.Add(request.RequestUri!.Host);
            return request.RequestUri.Host == "backup.example" ? Ok("good") : Redirect(HttpStatusCode.Found, location);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(redirectedRequests, calls.Count(host => host == "cdn.example"));
        Assert.Equal("backup.example", calls.Last());
        Assert.Equal("good", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task ChangingTheLimitResizesTheNextReadWithoutReconnecting()
    {
        var sizes = new List<int>();
        var stream = new ObservedStream(sizes);
        using var downloader = new MediaDownloader(new Handler(_ => new HttpResponseMessage(HttpStatusCode.OK)
            { Content = new StreamContent(stream) }));
        var transfer = new DownloadTransfer(() => sizes.Count == 0 ? 0 : 2, _ => { });
        await downloader.DownloadPartAsync(new("v", "https://cdn.example/video", []), PartPath, _ => { }, default, transfer);
        Assert.Equal(65536, sizes[0]);
        Assert.Equal(1024, sizes[1]);
        Assert.Equal("AB", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task ResumesOnSameCdnAfterBodyIOExceptionWithoutTouchingBackup()
    {
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            Assert.Equal("cdn.example", request.RequestUri?.Host);
            if (++calls == 1)
            {
                Assert.Null(request.Headers.Range);
                return BrokenBody("ABC", 6);
            }
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            Assert.Equal("\"stable\"", request.Headers.IfRange?.EntityTag?.Tag);
            return Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(2, calls);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
        Assert.False(File.Exists(PartPath + ".json.tmp"));
    }

    [Fact]
    public async Task SameCdnReconnectWithoutProgressFallsBackWithOriginalCheckpoint()
    {
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            if (++calls == 1) return BrokenBody("ABC", 6);
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            Assert.Equal("\"stable\"", request.Headers.IfRange?.EntityTag?.Tag);
            if (request.RequestUri?.Host == "cdn.example") throw new IOException("Connection reset");
            return Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(3, calls);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Theory]
    [InlineData("broken")]
    [InlineData("empty")]
    [InlineData("range rejected")]
    [InlineData("range on full response")]
    [InlineData("encoded")]
    public async Task KeepsOldPartAndCheckpointUntilReplacementHasFirstByte(string failure)
    {
        var oldMetadata = await ExistingCheckpointAsync();
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            if (++calls == 1)
            {
                return failure switch
                {
                    "empty" => Ok(""),
                    "range rejected" => RangeRejected(3),
                    "range on full response" => new HttpResponseMessage(HttpStatusCode.OK)
                    {
                        Content = new StringContent("DEF") { Headers = { ContentRange = new(3, 5, 6) } }
                    },
                    "encoded" => EncodedBody(),
                    _ => BrokenBody("", 6)
                };
            }
            Assert.Equal("ABC", File.ReadAllText(PartPath));
            Assert.Equal(oldMetadata, File.ReadAllText(PartPath + ".json"));
            return Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(2, calls);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task StaleUnknownLengthRangeRestartsOnceWithoutDroppingCheckpoint(bool restartSucceeds)
    {
        var oldMetadata = await ExistingCheckpointAsync(unknownLength: true);
        var calls = new List<string>();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            calls.Add(request.RequestUri!.Host);
            Assert.Equal("ABC", File.ReadAllText(PartPath));
            Assert.Equal(oldMetadata, File.ReadAllText(PartPath + ".json"));
            if (calls.Count == 2)
            {
                Assert.Null(request.Headers.Range);
                Assert.Null(request.Headers.IfRange);
                return restartSucceeds ? Ok("NEW123") : BrokenBody("", 6);
            }
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            Assert.Equal("\"stable\"", request.Headers.IfRange?.EntityTag?.Tag);
            return calls.Count == 1 ? RangeRejected(3) : Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(restartSucceeds ? ["cdn.example", "cdn.example"] : new[] { "cdn.example", "cdn.example", "backup.example" }, calls);
        Assert.Equal(restartSucceeds ? "NEW123" : "ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task ExplicitChangedValidatorOnPartialResponseCannotCorruptCheckpoint()
    {
        var oldMetadata = await ExistingCheckpointAsync();
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(_ =>
        {
            if (++calls == 1) return Partial("BAD", 3, 6, "\"changed\"");
            Assert.Equal("ABC", File.ReadAllText(PartPath));
            Assert.Equal(oldMetadata, File.ReadAllText(PartPath + ".json"));
            return Partial("DEF", 3, 6);
        }));

        await DownloadAsync(downloader);

        Assert.Equal(2, calls);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task HeaderTimeoutRetriesAnotherSourceButExternalCancellationDoesNot()
    {
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(async (request, token) =>
        {
            calls++;
            if (request.RequestUri?.Host == "backup.example") return Ok("good");
            await Task.Delay(Timeout.InfiniteTimeSpan, token);
            throw new InvalidOperationException("The response should time out before headers arrive.");
        }), null, TimeSpan.FromMilliseconds(30), TimeSpan.FromSeconds(2));

        await DownloadAsync(downloader);

        Assert.Equal(2, calls);
        Assert.Equal("good", await File.ReadAllTextAsync(PartPath));

        using var cancel = new CancellationTokenSource();
        using var callerCanceled = new MediaDownloader(new Handler((_, token) =>
        {
            calls++;
            cancel.Cancel();
            token.ThrowIfCancellationRequested();
            return Task.FromResult(Ok("not read"));
        }));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => callerCanceled.DownloadPartAsync(
            new StreamPart("v", "https://cdn.example/video", ["https://backup.example/video"]),
            Path.Combine(directory, "cancel.part"), _ => { }, cancel.Token));
        Assert.Equal(3, calls);
    }

    [Fact]
    public async Task BodyReadIdleTimeoutFallsBackWithoutOverwritingOldCheckpoint()
    {
        var oldMetadata = await ExistingCheckpointAsync();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            if (request.RequestUri?.Host == "cdn.example")
                return new(HttpStatusCode.OK) { Content = new StreamContent(new StalledStream()) };
            Assert.Equal("ABC", File.ReadAllText(PartPath));
            Assert.Equal(oldMetadata, File.ReadAllText(PartPath + ".json"));
            return Partial("DEF", 3, 6);
        }), null, TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(30));

        await DownloadAsync(downloader);

        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task UnknownRangeTotalNeedsAValidatedContinuationEvenWhenContentLengthMatches()
    {
        var calls = 0;
        var progress = new List<double>();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            if (++calls == 1) return OpenRange("ABC", 0);
            Assert.DoesNotContain(1d, progress);
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            Assert.Equal("\"stable\"", request.Headers.IfRange?.EntityTag?.Tag);
            return Partial("DEF", 3, 6);
        }));

        await downloader.DownloadPartAsync(new("v", "https://cdn.example/video", []), PartPath, progress.Add, default,
            estimatedBytes: 3);
        Assert.Equal(2, calls);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
        Assert.Equal(1d, progress.Last());
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task UnconfirmedRangesCannotCompleteAndRetryIsBounded(bool validator)
    {
        var calls = 0;
        var progress = new List<double>();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            var offset = (int)(request.Headers.Range?.Ranges.Single().From ?? 0);
            Assert.Equal(calls++, offset);
            var response = OpenRange("A", offset);
            if (!validator) response.Headers.ETag = null;
            return response;
        }));

        var error = await Assert.ThrowsAsync<MediaTransferException>(() => downloader.DownloadPartAsync(
            new("v", "https://cdn.example/video", []), PartPath, progress.Add, default));
        Assert.Contains("总长度", error.Message);
        Assert.DoesNotContain(1d, progress);
        Assert.Equal(validator ? 4 : 1, calls);
        Assert.Equal(validator, File.Exists(PartPath));
    }

    [Fact]
    public async Task UnknownLengthCanUseMatchingKnownCheckpointButNotAChangedValidator()
    {
        await ExistingCheckpointAsync();
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
            var response = OpenRange(request.RequestUri!.Host == "cdn.example" ? "BAD" : "DEF", 3);
            if (request.RequestUri.Host == "cdn.example") response.Headers.ETag = new("\"changed\"");
            return response;
        }));
        await DownloadAsync(downloader);
        Assert.Equal("ABCDEF", await File.ReadAllTextAsync(PartPath));
    }

    [Fact]
    public async Task UnverifiableRangeFallsBackToCompleteChunkedResponse()
    {
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(request =>
        {
            if (++calls == 1)
            {
                var partial = OpenRange("BAD", 0);
                partial.Headers.ETag = null;
                return partial;
            }
            Assert.Equal("backup.example", request.RequestUri!.Host);
            Assert.Null(request.Headers.Range);
            var complete = Ok("GOOD");
            complete.Content.Headers.ContentLength = null;
            complete.Headers.TransferEncodingChunked = true;
            return complete;
        }));
        await DownloadAsync(downloader);
        Assert.Equal("GOOD", await File.ReadAllTextAsync(PartPath));
    }

    private static HttpResponseMessage OpenRange(string body, int offset)
    {
        var response = Partial(body, offset, offset + body.Length);
        response.Content.Headers.ContentRange = new ContentRangeHeaderValue(offset, offset + body.Length - 1);
        return response;
    }

    [Theory]
    [InlineData("dns", "DNS")]
    [InlineData("socketDns", "域名解析失败")]
    [InlineData("tls", "TLS 握手失败")]
    [InlineData("auth", "TLS 握手失败")]
    [InlineData("timeout", "响应超时")]
    [InlineData("socketTimeout", "响应超时")]
    [InlineData("canceled", "响应超时")]
    [InlineData("read", "读取超时")]
    [InlineData("eof", "提前结束")]
    [InlineData("httpEof", "提前结束")]
    [InlineData("short", "提前结束")]
    public async Task ReportsTransportStageWithoutExposingDiagnostics(string failure, string expected)
    {
        const string privateValue = "secret-signed-url";
        using var downloader = new MediaDownloader(new Handler(_ =>
        {
            var shortBody = Ok("ABC");
            shortBody.Content.Headers.ContentLength = 6;
            return failure switch
            {
                "dns" => throw new HttpRequestException(HttpRequestError.NameResolutionError, privateValue),
                "socketDns" => throw new HttpRequestException(privateValue, new SocketException((int)SocketError.HostNotFound)),
                "tls" => throw new HttpRequestException(HttpRequestError.SecureConnectionError, privateValue),
                "auth" => throw new IOException(privateValue, new AuthenticationException()),
                "timeout" => throw new TimeoutException(privateValue),
                "socketTimeout" => throw new HttpRequestException(privateValue, new SocketException((int)SocketError.TimedOut)),
                "canceled" => throw new TaskCanceledException(privateValue),
                "read" => new(HttpStatusCode.OK) { Content = new StreamContent(new StalledStream()) },
                "eof" => throw new IOException(privateValue, new EndOfStreamException()),
                "httpEof" => throw new HttpIOException(HttpRequestError.ResponseEnded, privateValue),
                _ => shortBody
            };
        }), null, TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50));
        var error = await Assert.ThrowsAsync<MediaTransferException>(() => downloader.DownloadPartAsync(
            new("v", "https://cdn.example/video", []), PartPath, _ => { }, default));
        Assert.Contains(expected, error.Message);
        Assert.DoesNotContain(privateValue, error.Message);
    }

    [Fact]
    public async Task FilesystemErrorsDoNotTriggerNetworkFailover()
    {
        Directory.CreateDirectory(PartPath);
        var calls = 0;
        using var downloader = new MediaDownloader(new Handler(_ => { calls++; return Ok("body"); }));

        var error = await Record.ExceptionAsync(() => DownloadAsync(downloader));

        Assert.True(error is IOException or UnauthorizedAccessException);
        Assert.IsNotType<MediaTransferException>(error);
        Assert.Equal(1, calls);
    }

    private Task DownloadAsync(MediaDownloader downloader, CancellationToken ct = default) => downloader.DownloadPartAsync(
        new StreamPart("v", "https://cdn.example/video", ["https://backup.example/video"]), PartPath, _ => { }, ct);

    private async Task<string> ExistingCheckpointAsync(bool unknownLength = false)
    {
        const string metadata = """{"Key":"v","ETag":"\"stable\"","Modified":null,"Total":6}""";
        var checkpoint = unknownLength ? metadata.Replace("\"Total\":6", "\"Total\":null") : metadata;
        await File.WriteAllTextAsync(PartPath, "ABC");
        await File.WriteAllTextAsync(PartPath + ".json", checkpoint);
        return checkpoint;
    }

    private static HttpResponseMessage Ok(string body) => new(HttpStatusCode.OK) { Content = new StringContent(body) };

    private static HttpResponseMessage EncodedBody()
    {
        var response = Ok("ABCDEF");
        response.Content.Headers.ContentEncoding.Add("gzip");
        return response;
    }

    private static HttpResponseMessage Partial(string data, int offset, int total, string etag = "\"stable\"")
    {
        var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = new StringContent(data) };
        response.Content.Headers.ContentRange = new ContentRangeHeaderValue(offset, offset + data.Length - 1, total);
        response.Headers.ETag = new EntityTagHeaderValue(etag);
        return response;
    }

    private static HttpResponseMessage Redirect(HttpStatusCode status, string location) => new(status)
    {
        Headers = { Location = new Uri(location, UriKind.RelativeOrAbsolute) }
    };

    private static HttpResponseMessage RangeRejected(int length)
    {
        var response = new HttpResponseMessage(HttpStatusCode.RequestedRangeNotSatisfiable);
        response.Content.Headers.ContentRange = new ContentRangeHeaderValue(length);
        return response;
    }

    private static HttpResponseMessage BrokenBody(string received, int total)
    {
        var response = new HttpResponseMessage(HttpStatusCode.OK)
            { Content = new StreamContent(new InterruptedStream(received)) };
        response.Headers.ETag = new EntityTagHeaderValue("\"stable\"");
        response.Content.Headers.ContentLength = total;
        return response;
    }

    private sealed class Handler(Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> send) : HttpMessageHandler
    {
        public Handler(Func<HttpRequestMessage, HttpResponseMessage> send) : this((request, _) => Task.FromResult(send(request))) { }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            send(request, cancellationToken);
    }

    private sealed class ObservedStream(List<int> sizes) : MemoryStream("AB"u8.ToArray())
    {
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            sizes.Add(buffer.Length);
            return base.ReadAsync(buffer[..1], cancellationToken);
        }
    }

    private sealed class InterruptedStream(string received) : MemoryStream(Encoding.UTF8.GetBytes(received))
    {
        public override bool CanSeek => false;

        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default) =>
            Position < Length ? base.ReadAsync(buffer, cancellationToken) : ValueTask.FromException<int>(new IOException("Socket disconnected"));
    }

    private sealed class StalledStream : MemoryStream
    {
        public override bool CanSeek => false;

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            await Task.Delay(Timeout.InfiniteTimeSpan, cancellationToken);
            return 0;
        }
    }

    public void Dispose() => Directory.Delete(directory, recursive: true);
}
