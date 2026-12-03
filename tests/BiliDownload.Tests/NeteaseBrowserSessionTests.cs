using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class NeteaseBrowserSessionTests
{
    [Fact]
    public void BrowserSessionKeepsScopedCookiesAndPrefersMusicDomain()
    {
        var header = NeteaseSession.FromBrowserCookies([
            Cookie("music.163.com", "MUSIC_U", "music-token%2B"),
            Cookie(".163.com", "MUSIC_U", "parent-token"),
            Cookie(".music.163.com", "__csrf", "csrf-value", expires: 110),
            Cookie(".music.163.com", "NMTID", "expired", expires: 100),
            Cookie("music.163.com", "analytics", "other-path", path: "/path"),
            Cookie("example.com", "NMTID", "foreign"),
            Cookie("h5.music.163.com", "NMTID", "child-domain"),
            Cookie("163.com", "NMTID", "parent-host-only")
        ], now: 100);

        Assert.Equal("MUSIC_U=music-token%2B; __csrf=csrf-value", header);
    }

    [Fact]
    public void BrowserSessionPrefersHostOnlyOverBothDomainCookies()
    {
        var header = NeteaseSession.FromBrowserCookies([
            Cookie(".music.163.com", "MUSIC_U", "subdomain-token"),
            Cookie("MUSIC.163.COM", "MUSIC_U", "host-token"),
            Cookie("y.music.163.com", "MUSIC_U", "alternate-token"),
            Cookie(".163.com", "MUSIC_U", "parent-token")
        ]);

        Assert.Equal("MUSIC_U=host-token", header);
    }

    [Fact]
    public void BrowserSessionUsesMusicAlternateHostAndKeepsItsCsrf()
    {
        var header = NeteaseSession.FromBrowserCookies([
            Cookie(".163.com", "NMTID", "shared"),
            Cookie("music.163.com", "MUSIC_U", "expired", expires: 100),
            Cookie("music.163.com", "__csrf", "primary-csrf"),
            Cookie(".y.music.163.com", "MUSIC_U", "alternate-domain-token"),
            Cookie("y.music.163.com", "MUSIC_U", "alternate-host-token"),
            Cookie("y.music.163.com", "__csrf", "alternate-csrf"),
            Cookie("y.music.163.com", "MUSIC_U", "wrong-path", path: "/login"),
            Cookie("h5.music.163.com", "MUSIC_U", "foreign-host-token")
        ], now: 100);

        Assert.Equal("NMTID=shared; MUSIC_U=alternate-host-token; __csrf=alternate-csrf", header);
    }

    [Fact]
    public void BrowserSessionRequiresLiveMusicAuthCookie()
    {
        var exception = Assert.Throws<BiliException>(() => NeteaseSession.FromBrowserCookies([
            Cookie("music.163.com", "MUSIC_U", "expired", expires: 100),
            Cookie("music.163.com", "MUSIC_U", "another-path", path: "/login"),
            Cookie("music.163.com.example.com", "MUSIC_U", "foreign"),
            Cookie("music.163.com", "MUSIC_A", "anonymous"),
            Cookie(".163.com", "NMTID", "test; MUSIC_U=injected"),
            Cookie(".163.com", "MUSIC_U", "")
        ], now: 100));

        Assert.Equal(BiliErrorKind.NeteaseSession, exception.Kind);
    }

    private static BrowserCookie Cookie(string domain, string name, string value, long expires = 0, string path = "/") =>
        new(domain, path, true, true, expires, name, value);
}
