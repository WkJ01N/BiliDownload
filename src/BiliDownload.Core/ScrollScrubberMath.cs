using System.Globalization;

namespace BiliDownload.Core;

public readonly record struct ScrollScrubIndicator(string Primary, string Secondary);
public readonly record struct DialLandmark(double Progress, string Primary, string Secondary = "");

public static class ScrollScrubberMath
{
    private static readonly CompareInfo ZhPinyinCompare = CultureInfo.GetCultureInfo("zh-CN").CompareInfo;

    // Standard GB2312 / zh-CN Pinyin initial boundary characters (A..Z, excluding I/U/V).
    private static readonly (char Letter, string Boundary)[] PinyinBoundaries =
    [
        ('A', "啊"), ('B', "芭"), ('C', "擦"), ('D', "搭"), ('E', "蛾"),
        ('F', "发"), ('G', "噶"), ('H', "哈"), ('J', "击"), ('K', "喀"),
        ('L', "拉"), ('M', "妈"), ('N', "拿"), ('O', "哦"), ('P', "啪"),
        ('Q', "期"), ('R', "然"), ('S', "撒"), ('T', "塌"), ('W', "挖"),
        ('X', "昔"), ('Y', "压"), ('Z', "匝"),
    ];

    public static double ComputeProgress(double verticalOffset, double scrollableHeight)
    {
        if (!double.IsFinite(verticalOffset) || !double.IsFinite(scrollableHeight) || scrollableHeight <= 0.5)
            return 0.0;
        return Math.Clamp(verticalOffset / scrollableHeight, 0.0, 1.0);
    }

    public static int ProgressToIndex(double progress, int count)
    {
        if (count <= 1) return 0;
        var clamped = double.IsFinite(progress) ? Math.Clamp(progress, 0.0, 1.0) : 0.0;
        return Math.Clamp((int)Math.Round(clamped * (count - 1)), 0, count - 1);
    }

    public static double LinearProgress(double dragOffsetY, double trackHeight, double startProgress)
    {
        if (!double.IsFinite(trackHeight) || trackHeight <= 1.0) return Math.Clamp(startProgress, 0.0, 1.0);
        return Math.Clamp(startProgress + dragOffsetY / trackHeight, 0.0, 1.0);
    }

    public static double FocusDialProgress(double dragOffsetY, double pixelsPerFullTravel, double startProgress)
    {
        if (!double.IsFinite(pixelsPerFullTravel) || pixelsPerFullTravel <= 1.0) return Math.Clamp(startProgress, 0.0, 1.0);
        return Math.Clamp(startProgress - dragOffsetY / pixelsPerFullTravel, 0.0, 1.0);
    }

    /// <summary>
    /// Option A camera zoom dial horizontal spin: dragging LEFT (deltaX &lt; 0) scrolls deeper (0 -> 1);
    /// dragging RIGHT (deltaX &gt; 0) scrolls back up (1 -> 0).
    /// </summary>
    public static double FocusDialHorizontalProgress(double dragOffsetX, double pixelsPerFullTravel, double startProgress)
    {
        if (!double.IsFinite(pixelsPerFullTravel) || pixelsPerFullTravel <= 1.0) return Math.Clamp(startProgress, 0.0, 1.0);
        return Math.Clamp(startProgress - dragOffsetX / pixelsPerFullTravel, 0.0, 1.0);
    }

    public static double NudgeByWheel(double currentProgress, int wheelDelta, double stepPerNotch = 0.04)
    {
        if (wheelDelta == 0) return Math.Clamp(currentProgress, 0.0, 1.0);
        var notches = wheelDelta / 120.0;
        return Math.Clamp(currentProgress - notches * stepPerNotch, 0.0, 1.0);
    }

    public static IReadOnlyList<DialLandmark> SampleDialLandmarks(int count, Func<int, (string Primary, string Secondary)> labelAt)
    {
        if (count <= 0) return [];
        var stops = count <= 4 ? count : count <= 12 ? 5 : 7;
        if (stops == 1)
        {
            var (p, s) = labelAt(0);
            return [new DialLandmark(0.0, p, s)];
        }
        var result = new DialLandmark[stops];
        for (var i = 0; i < stops; i++)
        {
            var progress = (double)i / (stops - 1);
            var idx = ProgressToIndex(progress, count);
            var (p, s) = labelAt(idx);
            result[i] = new DialLandmark(progress, p, s);
        }
        return result;
    }

    public static string FormatTimeBubble(DateTimeOffset timestamp, DateTimeOffset? now = null)
    {
        if (timestamp == default) return "较早记录";
        var localNow = (now ?? DateTimeOffset.Now).ToLocalTime();
        var local = timestamp.ToLocalTime();
        var dayDiff = (localNow.Date - local.Date).Days;
        if (dayDiff == 0) return $"今天 {local:HH:mm}";
        if (dayDiff == 1) return $"昨天 {local:HH:mm}";
        if (local.Year == localNow.Year) return $"{local.Month}月{local.Day}日";
        return $"{local.Year}年{local.Month}月";
    }

    public static string FormatTimeShort(DateTimeOffset timestamp, DateTimeOffset? now = null)
    {
        if (timestamp == default) return "较早";
        var localNow = (now ?? DateTimeOffset.Now).ToLocalTime();
        var local = timestamp.ToLocalTime();
        var dayDiff = (localNow.Date - local.Date).Days;
        if (dayDiff == 0) return "今天";
        if (dayDiff == 1) return "昨天";
        if (local.Year == localNow.Year) return $"{local.Month}/{local.Day}";
        return $"{local:yy}/{local.Month}";
    }

    public static string FormatSizeBubble(long? bytes) =>
        bytes is > 0 ? MediaSize.Format(bytes.Value) : "未知大小";

    public static string FormatTitleInitial(string? title)
    {
        if (string.IsNullOrWhiteSpace(title)) return "#";
        foreach (var ch in title)
        {
            if (char.IsWhiteSpace(ch)) continue;
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z'))
                return char.ToUpperInvariant(ch).ToString();
            if (ch >= '0' && ch <= '9')
                return "#";
            if (ch >= 0x4E00 && ch <= 0x9FFF)
                return ChinesePinyinInitial(ch);
        }
        return "#";
    }

    public static string ChinesePinyinInitial(char ch)
    {
        var single = ch.ToString();
        if (ZhPinyinCompare.Compare(single, PinyinBoundaries[0].Boundary, CompareOptions.None) < 0)
            return "#";
        for (var i = PinyinBoundaries.Length - 1; i >= 0; i--)
        {
            if (ZhPinyinCompare.Compare(single, PinyinBoundaries[i].Boundary, CompareOptions.None) >= 0)
                return PinyinBoundaries[i].Letter.ToString();
        }
        return "#";
    }
}
