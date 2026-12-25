using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public class HomeQuickPipelineTests
{
    [Fact]
    public void RapidTripleTapDuringAsyncPasteBuffersParseThenAutoDownload()
    {
        var baseCtx = new HomeQuickTapContext(
            InputBlank: true,
            Pasting: false,
            PreparingParse: false,
            Parsing: false,
            Estimating: false,
            CanDownload: false,
            InputMatchesParsed: false,
            PendingIntent: HomeQuickPendingIntent.None);

        Assert.Equal(HomeQuickTapDecision.StartPaste, HomeQuickPipeline.DecideTap(baseCtx));
        Assert.Equal(HomeQuickTapDecision.BufferAutoParse, HomeQuickPipeline.DecideTap(baseCtx with { Pasting = true }));
        Assert.Equal(
            HomeQuickTapDecision.ArmAutoDownload,
            HomeQuickPipeline.DecideTap(baseCtx with { Pasting = true, PendingIntent = HomeQuickPendingIntent.AutoParse }));
        Assert.Equal(
            HomeQuickTapDecision.AlreadyArmedFeedback,
            HomeQuickPipeline.DecideTap(baseCtx with { Pasting = true, PendingIntent = HomeQuickPendingIntent.AutoDownload }));
    }

    [Fact]
    public void ParsingAndEstimationAllowThirdTapToArmAutoDownloadIdempotently()
    {
        var parsingCtx = new HomeQuickTapContext(
            InputBlank: false,
            Pasting: false,
            PreparingParse: false,
            Parsing: true,
            Estimating: false,
            CanDownload: false,
            InputMatchesParsed: false,
            PendingIntent: HomeQuickPendingIntent.None);

        Assert.Equal(HomeQuickTapDecision.ArmAutoDownload, HomeQuickPipeline.DecideTap(parsingCtx));
        Assert.Equal(
            HomeQuickTapDecision.AlreadyArmedFeedback,
            HomeQuickPipeline.DecideTap(parsingCtx with { PendingIntent = HomeQuickPendingIntent.AutoDownload }));
        Assert.Equal(
            HomeQuickTapDecision.ArmAutoDownload,
            HomeQuickPipeline.DecideTap(parsingCtx with { Parsing = false, Estimating = true, InputMatchesParsed = true }));
    }

    [Fact]
    public void SecondaryFabModeDistinguishesCancelQueuedFromCloseResults()
    {
        Assert.Equal(
            HomeSecondaryFabMode.CancelQueuedDownload,
            HomeQuickPipeline.ResolveSecondaryFabMode(true, true, false, true));
        Assert.Equal(
            HomeSecondaryFabMode.None,
            HomeQuickPipeline.ResolveSecondaryFabMode(true, false, true, true));
        Assert.Equal(
            HomeSecondaryFabMode.CloseResults,
            HomeQuickPipeline.ResolveSecondaryFabMode(false, false, true, false));
    }

    [Fact]
    public void AutoDownloadTriggerChecksMatchingKeyAndIdleReadyState()
    {
        Assert.False(HomeQuickPipeline.ShouldTriggerAutoDownload(true, "k1", "k1", false, true, true, false));
        Assert.False(HomeQuickPipeline.ShouldTriggerAutoDownload(true, "k1", "k2", false, false, true, false));
        Assert.True(HomeQuickPipeline.ShouldTriggerAutoDownload(true, "k1", "k1", false, false, true, false));
        Assert.True(HomeQuickPipeline.ShouldTriggerAutoDownload(true, null, "k1", false, false, true, false));
        Assert.False(HomeQuickPipeline.ShouldTriggerAutoDownload(true, "k1", "k1", false, false, true, true));
    }

    [Fact]
    public void PageFootersHonorHomeCheersDistinctCycleAndNoMiddleDot()
    {
        Assert.Equal("哔哩哔哩 ( ゜- ゜)つロ 干杯~", PageFooters.HomeCheersText);
        Assert.DoesNotContain('·', PageFooters.HomeCheersText);

        var rng = new Random(7);
        for (var i = 0; i < PageFooters.QueueTips.Count; i++)
            Assert.NotEqual(i, PageFooters.NextDistinctIndex(i, PageFooters.QueueTips.Count, rng));
        for (var i = 0; i < PageFooters.QueueKaomojis.Count; i++)
            Assert.NotEqual(i, PageFooters.NextDistinctIndex(i, PageFooters.QueueKaomojis.Count, rng));

        foreach (var tip in PageFooters.QueueTips)
            Assert.DoesNotContain('·', tip);
        foreach (var face in PageFooters.QueueKaomojis)
        {
            Assert.DoesNotContain('·', face);
            Assert.DoesNotContain("干杯", face);
        }
        foreach (var face in PageFooters.CompletedKaomojis)
            Assert.DoesNotContain('·', face);

        var companion = PageFooters.CompletedCompanionLabel(9);
        Assert.Equal("已帮你保存 9 个文件", companion);
        Assert.DoesNotContain('·', companion);
    }
}
