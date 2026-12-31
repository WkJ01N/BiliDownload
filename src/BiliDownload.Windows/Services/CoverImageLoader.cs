using BiliDownload.Core;
using Microsoft.UI.Xaml.Media.Imaging;
using System.Collections.Concurrent;
using System.Runtime.InteropServices.WindowsRuntime;
using Windows.Graphics.Imaging;
using Windows.Storage;
using Windows.Storage.Streams;

namespace BiliDownload_Windows.Services;

internal static class CoverImageLoader
{
    private const int MaxCachedCovers = 128;
    private const int MaxCoverBytes = 8 * 1024 * 1024;
    private const string BrowserUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static readonly Lazy<HttpClient> client = new(() =>
    {
        var handler = NetworkSettings.CreateHandler(() => App.Services.Settings.EffectiveNetwork, allowAutoRedirect: true);
        var http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(10) };
        http.DefaultRequestHeaders.TryAddWithoutValidation("User-Agent", BrowserUa);
        http.DefaultRequestHeaders.TryAddWithoutValidation("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8");
        return http;
    });

    private static readonly ConcurrentDictionary<string, byte[]> cache = new(StringComparer.Ordinal);
    private static readonly ConcurrentQueue<string> cacheOrder = new();

    public static string? ExternalReferer(string host)
    {
        var normalized = host.TrimEnd('.').ToLowerInvariant();
        if (normalized is "pximg.net" or "pixiv.net" || normalized.EndsWith(".pximg.net") || normalized.EndsWith(".pixiv.net"))
            return "https://www.pixiv.net/";
        if (normalized == "xhscdn.com" || normalized.EndsWith(".xhscdn.com"))
            return "https://www.xiaohongshu.com/";
        if (normalized is "douyinpic.com" or "douyincdn.com" or "byteimg.com" ||
            normalized.EndsWith(".douyinpic.com") || normalized.EndsWith(".douyincdn.com") || normalized.EndsWith(".byteimg.com"))
            return "https://www.douyin.com/";
        if (normalized is "cdninstagram.com" or "fbcdn.net" || normalized.EndsWith(".cdninstagram.com") || normalized.EndsWith(".fbcdn.net"))
            return "https://www.instagram.com/";
        if (normalized is "redd.it" or "redditmedia.com" || normalized.EndsWith(".redd.it") || normalized.EndsWith(".redditmedia.com"))
            return "https://www.reddit.com/";
        if (normalized == "bcbits.com" || normalized.EndsWith(".bcbits.com"))
            return "https://bandcamp.com/";
        return null;
    }

    public static BitmapImage? Create(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return null;
        var normalized = url.StartsWith("//", StringComparison.Ordinal) ? "https:" + url : url;
        if (!Uri.TryCreate(normalized, UriKind.Absolute, out var uri)) return null;
        var referer = ExternalReferer(uri.Host);
        if (referer == null) return new BitmapImage(uri);

        var bitmap = new BitmapImage();
        _ = LoadWithRefererAsync(bitmap, uri, referer);
        return bitmap;
    }

    private static async Task LoadWithRefererAsync(BitmapImage target, Uri uri, string referer)
    {
        try
        {
            var key = uri.AbsoluteUri;
            if (!cache.TryGetValue(key, out var bytes))
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, uri);
                req.Headers.TryAddWithoutValidation("Referer", referer);
                using var resp = await client.Value.SendAsync(req, HttpCompletionOption.ResponseHeadersRead);
                if (!resp.IsSuccessStatusCode) return;
                if (resp.Content.Headers.ContentLength is > MaxCoverBytes) return;
                bytes = await resp.Content.ReadAsByteArrayAsync();
                if (bytes.Length == 0 || bytes.Length > MaxCoverBytes) return;
                if (cache.TryAdd(key, bytes))
                {
                    cacheOrder.Enqueue(key);
                    while (cache.Count > MaxCachedCovers && cacheOrder.TryDequeue(out var oldest))
                        cache.TryRemove(oldest, out _);
                }
            }
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(bytes.AsBuffer());
            stream.Seek(0);
            await target.SetSourceAsync(stream);
        }
        catch
        {
            // Cover preview is best-effort; fallback placeholder remains visible on network failure.
        }
    }

    public static async Task<(int Width, int Height, byte[] Rgba)> DecodeUgoiraFrameAsync(
        string filePath,
        int maxDimension,
        CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var file = await StorageFile.GetFileFromPathAsync(filePath).AsTask(ct);
        using var stream = await file.OpenReadAsync().AsTask(ct);
        var decoder = await BitmapDecoder.CreateAsync(stream).AsTask(ct);
        var srcW = (int)decoder.PixelWidth;
        var srcH = (int)decoder.PixelHeight;
        var dstW = srcW;
        var dstH = srcH;
        if (srcW > maxDimension || srcH > maxDimension)
        {
            var scale = (double)maxDimension / Math.Max(srcW, srcH);
            dstW = Math.Max(1, (int)Math.Round(srcW * scale));
            dstH = Math.Max(1, (int)Math.Round(srcH * scale));
        }
        var transform = new BitmapTransform
        {
            ScaledWidth = (uint)dstW,
            ScaledHeight = (uint)dstH,
            InterpolationMode = BitmapInterpolationMode.Linear,
        };
        var pixelData = await decoder.GetPixelDataAsync(
            BitmapPixelFormat.Rgba8,
            BitmapAlphaMode.Premultiplied,
            transform,
            ExifOrientationMode.RespectExifOrientation,
            ColorManagementMode.DoNotColorManage).AsTask(ct);
        return (dstW, dstH, pixelData.DetachPixelData());
    }
}
