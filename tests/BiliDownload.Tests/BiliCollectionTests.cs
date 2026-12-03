using System.Collections.Concurrent;
using System.Net;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class BiliCollectionTests
{
    private const string FirstVideo = "BV1xx411c7mD";
    private const string SecondVideo = "BV1Fc411x7xF";
    private const string Nav = """{"code":-101,"data":{"isLogin":false,"wbi_img":{"img_url":"https://i0.hdslb.com/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/4932caff0ff746eab6f01bf08b70ac45.png"}}}""";

    [Theory]
    [InlineData("https://space.bilibili.com/100/favlist?ftype=create&fid=501", BiliCollectionKind.Favorites, 100, 501)]
    [InlineData("https://www.bilibili.com/medialist/detail/ml501", BiliCollectionKind.Favorites, 0, 501)]
    [InlineData("https://space.bilibili.com/100/lists/502?type=season", BiliCollectionKind.Season, 100, 502)]
    [InlineData("https://space.bilibili.com/100/lists/502", BiliCollectionKind.Season, 100, 502)]
    [InlineData("https://space.bilibili.com/100/channel/collectiondetail/?sid=502", BiliCollectionKind.Season, 100, 502)]
    [InlineData("https://space.bilibili.com/100/lists/503?foo=1&type=series", BiliCollectionKind.Series, 100, 503)]
    [InlineData("https://space.bilibili.com/100/channel/seriesdetail?ctype=0&sid=503", BiliCollectionKind.Series, 100, 503)]
    [InlineData("https://space.bilibili.com/100", BiliCollectionKind.Submissions, 100, 100)]
    [InlineData("https://space.bilibili.com/100/video", BiliCollectionKind.Submissions, 100, 100)]
    [InlineData("https://space.bilibili.com/100/upload/video/", BiliCollectionKind.Submissions, 100, 100)]
    public void RecognizesAndCanonicalizesCollectionLinks(string url, BiliCollectionKind kind, long owner, long id)
    {
        var link = Assert.IsType<BiliCollectionLink>(LinkParser.ParseBiliCollection(new Uri(url)));
        Assert.Equal(new BiliCollectionLink(kind, id, owner), link);
        Assert.Equal(link, LinkParser.ParseBiliCollection(new Uri(link.Canonical)));
        Assert.Equal(link.Canonical, Assert.Single(ClipboardPolicy.Links("分享链接 " + url)));
    }

    [Theory]
    [InlineData("https://space.bilibili.com.evil.test/100/video")]
    [InlineData("https://space.bilibili.com:444/100/video")]
    [InlineData("https://space.bilibili.com/100/lists/502?type=unknown")]
    [InlineData("https://space.bilibili.com/100/lists/-1")]
    [InlineData("https://space.bilibili.com/0/favlist?fid=501")]
    [InlineData("https://space.bilibili.com/100/favlist?fid=0")]
    [InlineData("https://space.bilibili.com/100/upload/audio")]
    public void IgnoresUnsupportedCollectionLinks(string url) =>
        Assert.Null(LinkParser.ParseBiliCollection(new Uri(url)));

    [Fact]
    public async Task EpisodeCatalogUsesSeasonTitleForItsCollection()
    {
        using var client = new BiliClient(new MockHttp(request =>
        {
            var path = request.RequestUri!.AbsolutePath;
            var title = path switch
            {
                "/pgc/view/web/season" => "番剧标题",
                "/pugv/view/web/season" => "课程标题",
                _ => throw new InvalidOperationException(path)
            };
            return $$$"""{"code":0,"data":{"title":"{{{title}}}","episodes":[{"id":11,"cid":101,"title":"01","long_title":"第一集"}]}}""";
        }));

        foreach (var (path, kind, title) in new[]
        {
            ("bangumi", MediaKind.Bangumi, "番剧标题"),
            ("cheese", MediaKind.Course, "课程标题")
        })
        {
            var catalog = Assert.Single(await client.ResolveAsync($"https://www.bilibili.com/{path}/play/ep11"));
            var item = Assert.Single(catalog.Items);
            Assert.Equal(kind, item.Kind);
            Assert.Equal(title, item.CollectionTitle);
            Assert.Equal(title, FileNaming.CollectionDirectoryName(item));
            Assert.Equal($"{title}-01 第一集.mp4", FileNaming.Render(item, "{collection}-{part}"));
        }
    }

    [Fact]
    public async Task FavoritesPaginateAndKeepVideoPartsDownloadable()
    {
        var handler = new MockHttp(request =>
        {
            var uri = request.RequestUri!;
            var parameters = BiliClient.ParseQuery(uri);
            if (uri.AbsolutePath.EndsWith("/view"))
                return parameters.TryGetValue("bvid", out var bvid) ? View(bvid, 11, 12) : View(SecondVideo, 21);
            Assert.Equal("/x/v3/fav/resource/list", uri.AbsolutePath);
            Assert.Equal("501", parameters["media_id"]);
            Assert.Equal("20", parameters["ps"]);
            Assert.Equal("https://space.bilibili.com/100/favlist?fid=501", request.Headers.Referrer?.AbsoluteUri);
            return parameters["pn"] == "1"
                ? """{"code":0,"data":{"info":{"title":"收藏夹示例","media_count":21},"medias":[{"bvid":"BV1xx411c7mD","type":2,"attr":0},{"bvid":"BV1Fc411x7xF","type":21},{"id":7,"type":2,"attr":9}],"has_more":true}}"""
                : """{"code":0,"data":{"medias":[{"id":22,"type":2}],"has_more":false}}""";
        });
        using var client = new BiliClient(handler);
        var router = Router(client);
        var page = Assert.Single(await router.ResolveAsync("https://space.bilibili.com/100/favlist?fid=501"));
        Assert.Equal("收藏夹示例", page.Title);
        Assert.Null(page.TargetItemId);
        Assert.Equal(new long[] { 11, 12 }, page.Items.Select(item => item.Cid));
        Assert.Equal(new[] { 1, 2 }, page.Items.Select(item => item.Index));
        Assert.All(page.Items, item =>
        {
            Assert.Equal(2, item.PartCount);
            Assert.Equal(page.Title, item.CollectionTitle);
            Assert.Equal(page.More!.Id, item.PlaylistId);
        });
        Assert.EndsWith("?p=2", page.Items[1].CanonicalPageUrl());
        Assert.EndsWith(" P2 分集2.mp4", FileNaming.Render(page.Items[1]));

        var last = await router.PageAsync(Assert.IsType<PlaylistCursor>(page.More), default);
        Assert.Null(last.More);
        Assert.Equal(page.Title, last.Title);
        Assert.Equal(21, Assert.Single(last.Items).Cid);
        var viewRequests = handler.Urls.Where(uri => uri.AbsolutePath.EndsWith("/view")).ToArray();
        Assert.Equal(2, viewRequests.Length);
        Assert.Equal("22", BiliClient.ParseQuery(viewRequests[1])["aid"]);
    }

    [Fact]
    public async Task SeasonUsesServerPaginationAndSkipsAnUnavailableFirstPage()
    {
        using var client = new BiliClient(new MockHttp(request =>
        {
            var path = request.RequestUri!.AbsolutePath;
            var parameters = BiliClient.ParseQuery(request.RequestUri);
            if (path.EndsWith("/view"))
                return parameters["bvid"] == FirstVideo ? """{"code":62002}""" : View(SecondVideo, 21);
            Assert.Equal("/x/polymer/web-space/seasons_archives_list", path);
            Assert.Equal("100", parameters["mid"]);
            Assert.Equal("502", parameters["season_id"]);
            Assert.Equal("30", parameters["page_size"]);
            return parameters["page_num"] == "1"
                ? """{"code":0,"data":{"meta":{"name":"合集示例"},"page":{"page_size":1,"total":2},"archives":[{"bvid":"BV1xx411c7mD"}]}}"""
                : """{"code":0,"data":{"page":{"page_size":1,"total":2},"archives":[{"bvid":"BV1Fc411x7xF"}]}}""";
        }));
        var page = Assert.Single(await client.ResolveAsync("https://space.bilibili.com/100/channel/collectiondetail?sid=502"));
        Assert.Equal("合集示例", page.Title);
        Assert.Equal(SecondVideo, Assert.Single(page.Items).Bvid);
        Assert.Null(page.More);
    }

    [Fact]
    public async Task SeriesMetadataIsCachedInExistingCursor()
    {
        var handler = new MockHttp(request =>
        {
            var uri = request.RequestUri!;
            var parameters = BiliClient.ParseQuery(uri);
            if (uri.AbsolutePath.EndsWith("/view")) return View(parameters["bvid"], parameters["bvid"] == FirstVideo ? 11 : 22);
            if (uri.AbsolutePath == "/x/series/series")
            {
                Assert.Equal("503", parameters["series_id"]);
                return """{"code":0,"data":{"meta":{"name":"系列标题"}}}""";
            }
            Assert.Equal("/x/series/archives", uri.AbsolutePath);
            Assert.Equal("100", parameters["mid"]);
            Assert.Equal("503", parameters["series_id"]);
            Assert.Equal("30", parameters["ps"]);
            return parameters["pn"] == "1"
                ? """{"code":0,"data":{"page":{"size":1,"total":2},"archives":[{"bvid":"BV1xx411c7mD"}]}}"""
                : """{"code":0,"data":{"page":{"size":1,"total":2},"archives":[{"bvid":"BV1Fc411x7xF"}]}}""";
        });
        using var client = new BiliClient(handler);
        var first = Assert.Single(await client.ResolveAsync("https://space.bilibili.com/100/lists/503?type=series"));
        Assert.Equal("系列标题", first.Title);
        var more = Assert.IsType<PlaylistCursor>(first.More);
        Assert.Equal(2, more.Start);
        var last = await client.PageAsync(more);
        Assert.Null(last.More);
        Assert.Equal(first.Title, Assert.Single(last.Items).CollectionTitle);
        Assert.Single(handler.Urls, uri => uri.AbsolutePath == "/x/series/series");
    }

    [Fact]
    public async Task SubmissionListUsesWbiAndExistingCursor()
    {
        var handler = new MockHttp(request =>
        {
            var uri = request.RequestUri!;
            var parameters = BiliClient.ParseQuery(uri);
            if (uri.AbsolutePath.EndsWith("/nav")) return Nav;
            if (uri.AbsolutePath.EndsWith("/view")) return View(parameters["bvid"], parameters["bvid"] == FirstVideo ? 11 : 22);
            Assert.Equal("/x/space/wbi/arc/search", uri.AbsolutePath);
            Assert.Equal("100", parameters["mid"]);
            Assert.Equal("30", parameters["ps"]);
            Assert.Equal("pubdate", parameters["order"]);
            Assert.Equal(32, parameters["w_rid"].Length);
            Assert.Equal("https://space.bilibili.com/100/video", request.Headers.Referrer?.AbsoluteUri);
            return parameters["pn"] == "1"
                ? """{"code":0,"data":{"page":{"ps":1,"count":2},"list":{"vlist":[{"bvid":"BV1xx411c7mD","author":"作者"}]}}}"""
                : """{"code":0,"data":{"page":{"ps":1,"count":2},"list":{"vlist":[{"bvid":"BV1Fc411x7xF","author":"作者"}]}}}""";
        });
        using var client = new BiliClient(handler);
        var router = Router(client);
        var first = Assert.Single(await router.ResolveAsync("https://space.bilibili.com/100/upload/video"));
        Assert.Equal("作者的投稿", first.Title);
        var last = await router.PageAsync(Assert.IsType<PlaylistCursor>(first.More), default);
        Assert.Equal("作者的投稿", last.Title);
        Assert.Equal(22, Assert.Single(last.Items).Cid);
        Assert.Null(last.More);
        Assert.Single(handler.Urls, uri => uri.AbsolutePath.EndsWith("/nav"));
    }

    [Fact]
    public async Task PrivateFavoritesUseTheExistingLoginRecovery()
    {
        using var client = new BiliClient(new MockHttp(_ => """{"code":-403,"message":"无权限访问"}"""));
        var error = await Assert.ThrowsAsync<BiliException>(() => client.ResolveAsync("https://space.bilibili.com/100/favlist?fid=501"));
        Assert.Equal(BiliErrorKind.LoginRequired, error.Kind);
        Assert.Equal(-403, error.ApiCode);
    }

    private static MediaRouter Router(BiliClient client) => new(client, new(() => null, "", () => null), () => false);

    private static string View(string bvid, params long[] cids)
    {
        var parts = string.Join(",", cids.Select((cid, index) => $$"""{"cid":{{cid}},"part":"分集{{index + 1}}"}"""));
        return $$$"""{"code":0,"data":{"aid":1,"bvid":"{{{bvid}}}","title":"分集示例","pages":[{{{parts}}}]}}""";
    }

    private sealed class MockHttp(Func<HttpRequestMessage, string> respond) : HttpMessageHandler
    {
        public ConcurrentQueue<Uri> Urls { get; } = new();

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            Urls.Enqueue(request.RequestUri!);
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(respond(request)) });
        }
    }
}
