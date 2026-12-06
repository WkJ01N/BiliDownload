using System.Net;
using System.Text;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class NeteaseSearchTests
{
    [Fact]
    public async Task SearchSongsPostsPlainFormAndPreservesPlaybackCapAcrossPages()
    {
        var offsets = new List<int>();
        using var client = new NeteaseClient(new MockSearchHandler((request, form) =>
        {
            Assert.Equal("https://music.163.com/api/cloudsearch/pc", request.RequestUri!.AbsoluteUri);
            Assert.Equal(HttpMethod.Post, request.Method);
            Assert.Equal("application/x-www-form-urlencoded", request.Content!.Headers.ContentType!.MediaType);
            Assert.Equal("晴天 & 现场", form["s"]);
            Assert.Equal("1", form["type"]);
            Assert.Equal("3", form["limit"]);
            Assert.Equal(4, form.Count);
            var offset = int.Parse(form["offset"]);
            offsets.Add(offset);
            return offset == 0
                ? """
                  {"code":200,"result":{"songCount":4,"songs":[
                    {"id":42,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美","picUrl":"http://p1.music.126.net/a.jpg"},"dt":269000,
                     "hr":{"br":2000000},"privilege":{"plLevel":"higher","pl":320000,"maxBrLevel":"jymaster"}},
                    {"id":43,"name":"不可播放","privilege":{"st":-200}},
                    null]}}
                  """
                : """
                  {"code":200,"result":{"songCount":4,"songs":[
                    {"id":44,"name":"现场版","artists":[{"name":"周杰伦"}],"album":{"name":"现场专辑"},"duration":200000,
                     "privilege":{"plLevel":"none","maxBrLevel":"lossless"}}]}}
                  """;
        }));

        var first = await client.SearchAsync(" 晴天 & 现场 ", NeteaseSearchKind.Song, limit: 3);
        var song = Assert.Single(first.Songs);
        Assert.Empty(first.Collections);
        Assert.Equal("ne:42", song.Id);
        Assert.Equal("晴天", song.Title);
        Assert.Equal("周杰伦", song.Netease!.Artist);
        Assert.Equal("叶惠美", song.Netease.Album);
        Assert.Equal(269000, song.Netease.DurationMs);
        Assert.Equal("https://p1.music.126.net/a.jpg?param=500y500", song.Cover);
        Assert.Equal("https://music.163.com/song?id=42", song.PageUrl);
        Assert.Equal(192000, song.Netease.MaxBitrate);
        Assert.Equal(new[] { 128, 192 }, NeteaseQuality.Variants(song).Select(variant => variant.Quality));
        var next = Assert.IsType<int>(first.NextOffset);
        Assert.Equal(3, next);

        var second = await client.SearchAsync("晴天 & 现场", NeteaseSearchKind.Song, next, 3);
        var laterSong = Assert.Single(second.Songs);
        Assert.Equal(4, laterSong.Index);
        Assert.Equal(999000, laterSong.Netease!.MaxBitrate);
        Assert.Null(second.NextOffset);
        Assert.Equal(new[] { 0, 3 }, offsets);
    }

    [Theory]
    [InlineData(NeteaseSearchKind.Album, "10", "/album?id=16", "/weapi/v1/album/16")]
    [InlineData(NeteaseSearchKind.Playlist, "1000", "/playlist?id=16", "/api/v6/playlist/detail")]
    public async Task SearchCollectionUsesTypedResultsAndExistingCatalogResolver(NeteaseSearchKind kind,
        string type, string collectionPath, string detailPath)
    {
        var album = kind == NeteaseSearchKind.Album;
        using var client = new NeteaseClient(new MockSearchHandler((request, form) =>
        {
            if (request.RequestUri!.AbsolutePath == "/api/cloudsearch/pc")
            {
                Assert.Equal(type, form["type"]);
                Assert.Equal("5", form["offset"]);
                return album
                    ? """
                      {"code":200,"result":{"albumCount":20,"more":false,"albums":[
                        {"id":16,"name":"音乐集","artists":[{"name":"原唱"}],"picUrl":"http://p1.music.126.net/album.jpg","size":2}]}}
                      """
                    : """
                      {"code":200,"result":{"playlistCount":20,"more":false,"playlists":[
                        {"id":"16","name":"音乐集","creator":{"nickname":"原唱"},"coverImgUrl":"http://p1.music.126.net/playlist.jpg","trackCount":2}]}}
                      """;
            }

            Assert.Equal(detailPath, request.RequestUri.AbsolutePath);
            return album
                ? """
                  {"code":200,"album":{"name":"音乐集"},"songs":[{"id":1,"name":"第一首"},{"id":2,"name":"第二首"}]}
                  """
                : """
                  {"code":200,"playlist":{"name":"音乐集","trackIds":[{"id":2},{"id":1}],
                    "tracks":[{"id":1,"name":"第一首"},{"id":2,"name":"第二首"}]}}
                  """;
        }));

        var page = await client.SearchAsync("音乐集", kind, offset: 5);
        var collection = Assert.Single(page.Collections);
        Assert.Empty(page.Songs);
        Assert.Null(page.NextOffset);
        Assert.Equal("16", collection.Id);
        Assert.Equal("音乐集", collection.Title);
        Assert.Equal("原唱", collection.Subtitle);
        Assert.Equal(2, collection.TrackCount);
        Assert.StartsWith("https://p1.music.126.net/", collection.Cover);
        Assert.Equal("https://music.163.com" + collectionPath, collection.Url);

        var catalog = Assert.Single(await client.ResolveAsync(collection.Url));
        Assert.Equal(album ? new[] { "ne:1", "ne:2" } : new[] { "ne:2", "ne:1" }, catalog.Items.Select(item => item.Id));
        Assert.All(catalog.Items, item => Assert.Equal(collection.Title, item.CollectionTitle));
    }

    [Fact]
    public async Task SearchArtistsPaginatesAndOpensTheArtistsSongs()
    {
        using var client = new NeteaseClient(new MockSearchHandler((request, form) =>
        {
            if (request.RequestUri!.AbsolutePath == "/api/cloudsearch/pc")
            {
                Assert.Equal(HttpMethod.Post, request.Method);
                Assert.Equal("100", form["type"]);
                Assert.Equal("歌手", form["s"]);
                Assert.Equal("2", form["limit"]);
                return form["offset"] == "0"
                    ? """
                      {"code":200,"result":{"artistCount":3,"artists":[
                        {"id":"16","name":"原唱","alias":["艺名"],"picUrl":"http://p1.music.126.net/artist.jpg","musicSize":7},
                        {"id":0,"name":"无效"}]}}
                      """
                    : """
                      {"code":200,"result":{"artistCount":3,"artists":[
                        {"id":18,"name":"其他歌手","img1v1Url":"https://p1.music.126.net/fallback.jpg"}]}}
                      """;
            }

            Assert.Equal(HttpMethod.Get, request.Method);
            Assert.Equal("https://music.163.com/api/artist/top/song?id=16", request.RequestUri.AbsoluteUri);
            return """
                   {"code":200,"artist":{"name":"原唱"},"songs":[
                     {"id":1,"name":"第一首","ar":[{"name":"原唱"}]},
                     {"id":2,"name":"不可播放","privilege":{"st":-200}}]}
                   """;
        }));

        var page = await client.SearchAsync("歌手", NeteaseSearchKind.Artist, limit: 2);
        var artist = Assert.Single(page.Collections);
        Assert.Empty(page.Songs);
        Assert.Equal(new NeteaseSearchCollection("16", "原唱", "艺名", "https://p1.music.126.net/artist.jpg?param=500y500",
            "https://music.163.com/artist?id=16", 7), artist);
        Assert.Equal(2, page.NextOffset);

        var next = await client.SearchAsync("歌手", NeteaseSearchKind.Artist, page.NextOffset!.Value, limit: 2);
        Assert.Equal("https://p1.music.126.net/fallback.jpg?param=500y500", Assert.Single(next.Collections).Cover);
        Assert.Null(next.NextOffset);

        var catalog = Assert.Single(await client.ResolveAsync(artist.Url));
        Assert.Equal(artist.Title, catalog.Title);
        var track = Assert.Single(catalog.Items);
        Assert.Equal("ne:1", track.Id);
        Assert.Equal("ne:artist:16", track.PlaylistId);
        Assert.Null(track.CollectionTitle);
    }

    [Theory]
    [InlineData("""{"code":200,"result":{"songs":[],"hasMore":true}}""")]
    [InlineData("""{"code":200,"result":{}}""")]
    [InlineData("""{"code":200,"result":null}""")]
    public async Task EmptySearchDoesNotOfferAnotherPage(string response)
    {
        var requests = 0;
        using var client = new NeteaseClient(new MockSearchHandler((_, _) =>
        {
            requests++;
            return response;
        }));

        var blank = await client.SearchAsync("  ", NeteaseSearchKind.Song);
        Assert.Empty(blank.Songs);
        Assert.Equal(0, requests);

        var page = await client.SearchAsync("找不到", NeteaseSearchKind.Song);
        Assert.Equal(1, requests);
        Assert.Empty(page.Songs);
        Assert.Empty(page.Collections);
        Assert.Null(page.NextOffset);
    }

    private sealed class MockSearchHandler(Func<HttpRequestMessage, IReadOnlyDictionary<string, string>, string> respond)
        : HttpMessageHandler
    {
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var text = request.Content == null ? "" : await request.Content.ReadAsStringAsync(cancellationToken);
            var form = text.Split('&', StringSplitOptions.RemoveEmptyEntries)
                .Select(pair => pair.Split('=', 2))
                .ToDictionary(pair => WebUtility.UrlDecode(pair[0]), pair => WebUtility.UrlDecode(pair[1]));
            return new(HttpStatusCode.OK)
            {
                Content = new StringContent(respond(request, form), Encoding.UTF8, "application/json")
            };
        }
    }
}
