using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class ScrollScrubberTests
{
    [Fact]
    public void ScrollScrubberMath_ProgressAndIndexMapping()
    {
        Assert.Equal(0.0, ScrollScrubberMath.ComputeProgress(0, 1000), 4);
        Assert.Equal(0.5, ScrollScrubberMath.ComputeProgress(500, 1000), 4);
        Assert.Equal(1.0, ScrollScrubberMath.ComputeProgress(1200, 1000), 4);
        Assert.Equal(0.0, ScrollScrubberMath.ComputeProgress(100, 0), 4);

        Assert.Equal(0, ScrollScrubberMath.ProgressToIndex(0.0, 50));
        Assert.Equal(49, ScrollScrubberMath.ProgressToIndex(1.0, 50));
        Assert.Equal(0, ScrollScrubberMath.ProgressToIndex(0.5, 1));
    }

    [Fact]
    public void ScrollScrubberMath_LinearFocusDialAndWheel()
    {
        Assert.Equal(0.25, ScrollScrubberMath.LinearProgress(-50, 200, 0.5), 4);
        Assert.Equal(0.75, ScrollScrubberMath.LinearProgress(50, 200, 0.5), 4);

        Assert.Equal(0.7, ScrollScrubberMath.FocusDialProgress(-52, 260, 0.5), 4);
        Assert.Equal(0.3, ScrollScrubberMath.FocusDialProgress(52, 260, 0.5), 4);

        Assert.Equal(0.46, ScrollScrubberMath.NudgeByWheel(0.50, 120, 0.04), 4);
        Assert.Equal(0.54, ScrollScrubberMath.NudgeByWheel(0.50, -120, 0.04), 4);

        // Option A horizontal camera dial: dragging left advances 0 -> 1 with zero deadband
        Assert.True(ScrollScrubberMath.FocusDialHorizontalProgress(-70, 280, 0.5) > 0.70);
        Assert.True(ScrollScrubberMath.FocusDialHorizontalProgress(70, 280, 0.5) < 0.30);
        Assert.True(ScrollScrubberMath.FocusDialHorizontalProgress(-1, 280, 0.5) > 0.5);

        Assert.Equal("Linear", AppSettings.NormalizeQuickScrubberStyle("Arc"));
        Assert.Equal("FocusDial", AppSettings.NormalizeQuickScrubberStyle("FocusDial"));
        Assert.Equal("Radial", AppSettings.NormalizeQuickScrubberStyle("Radial"));
        Assert.True(new AppSettings("C:\\out").QuickScrubberKeepOpen);

        var landmarks = ScrollScrubberMath.SampleDialLandmarks(30, i => ($"L{i}", $"#{i + 1}"));
        Assert.Equal(7, landmarks.Count);
        Assert.Equal(0.0, landmarks[0].Progress, 4);
        Assert.Equal(1.0, landmarks[^1].Progress, 4);
        Assert.Equal(4, new AppSettings("C:\\out").DownloadThreadsPerTask);
    }

    [Fact]
    public void ScrollScrubberMath_FormatBubbles()
    {
        var now = new DateTimeOffset(2026, 6, 15, 14, 30, 0, TimeSpan.FromHours(8));
        Assert.StartsWith("今天 ", ScrollScrubberMath.FormatTimeBubble(now.AddMinutes(-5), now));
        Assert.StartsWith("昨天 ", ScrollScrubberMath.FormatTimeBubble(now.AddDays(-1), now));
        Assert.Equal("3月2日", ScrollScrubberMath.FormatTimeBubble(new DateTimeOffset(2026, 3, 2, 10, 0, 0, TimeSpan.FromHours(8)), now));
        Assert.Equal("2025年11月", ScrollScrubberMath.FormatTimeBubble(new DateTimeOffset(2025, 11, 20, 10, 0, 0, TimeSpan.FromHours(8)), now));

        Assert.Equal("未知大小", ScrollScrubberMath.FormatSizeBubble(null));
        Assert.Equal("未知大小", ScrollScrubberMath.FormatSizeBubble(0));
        var tenMb = ScrollScrubberMath.FormatSizeBubble(10L * 1024 * 1024);
        Assert.Contains("MiB", tenMb);
        Assert.DoesNotContain("约", tenMb);
        Assert.Equal("512 KiB", MediaSize.Format(512L * 1024));

        Assert.Equal("A", ScrollScrubberMath.FormatTitleInitial("  apple"));
        Assert.Equal("#", ScrollScrubberMath.FormatTitleInitial("12345"));
        Assert.Equal("B", ScrollScrubberMath.FormatTitleInitial("哔哩哔哩干杯"));
        Assert.Equal("Z", ScrollScrubberMath.FormatTitleInitial("周杰伦 - 晴天"));
    }

    [Fact]
    public void PageFooters_KaomojisHaveNoMiddleDotsAndCorrectCheers()
    {
        Assert.Equal("哔哩哔哩 ( ゜- ゜)つロ 干杯~", PageFooters.HomeCheersText);
        Assert.DoesNotContain(PageFooters.QueueKaomojis, k => k.Contains("干杯"));
        Assert.DoesNotContain(PageFooters.CompletedKaomojis, k => k.Contains("干杯"));
        foreach (var text in PageFooters.QueueKaomojis.Concat(PageFooters.CompletedKaomojis).Concat(PageFooters.QueueTips))
        {
            Assert.DoesNotContain('·', text);
            Assert.DoesNotContain('・', text);
            Assert.DoesNotContain('･', text);
        }
    }
}
