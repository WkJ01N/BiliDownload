using System.Text.Json;
namespace BiliDownload.Core;
public static class MediaSize {
    public static long? Estimate(JsonElement data, JsonElement video) {
        if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("dash", out var dash) || dash.ValueKind != JsonValueKind.Object) return null;
        var duration = dash.TryGetProperty("duration", out var d) && d.ValueKind == JsonValueKind.Number && d.TryGetDouble(out var seconds) ? seconds : data.Num("timelength") / 1000.0;
        var bandwidth = video.Num("bandwidth");
        if (bandwidth <= 0 || duration <= 0 || !double.IsFinite(duration)) return null;
        if (dash.TryGetProperty("audio", out var audio) && audio.ValueKind == JsonValueKind.Array && audio.GetArrayLength() > 0) {
            var aac = audio.EnumerateArray().Where(a => a.Str("codecs").StartsWith("mp4a")).ToArray();
            if (aac.Length == 0 || aac.Max(a => a.Num("bandwidth")) <= 0) return null;
            var audioRate = aac.Max(a => a.Num("bandwidth"));
            if (audioRate > long.MaxValue - bandwidth) return null;
            bandwidth += audioRate;
        }
        var bytes = duration * bandwidth / 8;
        return bytes > 0 && bytes < long.MaxValue ? (long)Math.Ceiling(bytes) : null;
    }
    public static long? Progressive(JsonElement durl) {
        if (durl.ValueKind != JsonValueKind.Array || durl.GetArrayLength() == 0) return null;
        long total = 0;
        foreach (var part in durl.EnumerateArray()) {
            var bytes = part.Num("size");
            if (bytes <= 0 || bytes > long.MaxValue - total) return null;
            total += bytes;
        }
        return total;
    }
    public static string Format(long? bytes) => bytes is > 0
        ? bytes >= 1073741824L ? $"{bytes / 1073741824.0:F2} GiB"
        : bytes >= 1048576L ? $"{bytes / 1048576.0:F1} MiB"
        : $"{Math.Max(1.0, bytes.Value / 1024.0):F0} KiB"
        : "大小未知";
}
