using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public class VideoCompressionTests
{
    [Fact]
    public void PlanCompressesHighBitrateH264MonotonicallyAcrossPresets()
    {
        var light = VideoCompressionPolicy.Plan(1920, 1080, 30, 8_000_000, "avc", VideoCompressionPreset.Light, preferHevc: true, hevcEncoderAvailable: true);
        var balanced = VideoCompressionPolicy.Plan(1920, 1080, 30, 8_000_000, "avc", VideoCompressionPreset.Balanced, preferHevc: true, hevcEncoderAvailable: true);
        var compact = VideoCompressionPolicy.Plan(1920, 1080, 30, 8_000_000, "avc", VideoCompressionPreset.Compact, preferHevc: true, hevcEncoderAvailable: true);

        Assert.True(light.ShouldCompress);
        Assert.True(balanced.ShouldCompress);
        Assert.True(compact.ShouldCompress);
        Assert.Equal(VideoCompressionCodec.Hevc, balanced.TargetCodec);
        Assert.True(light.TargetVideoBitrateBps > balanced.TargetVideoBitrateBps);
        Assert.True(balanced.TargetVideoBitrateBps > compact.TargetVideoBitrateBps);
        Assert.True(light.TargetVideoBitrateBps < 8_000_000u);
    }

    [Fact]
    public void PlanSkipsAlreadyCompactLowBitrateStreamToPreserveQuality()
    {
        var plan = VideoCompressionPolicy.Plan(1920, 1080, 30, 700_000, "hevc", VideoCompressionPreset.Balanced, preferHevc: true, hevcEncoderAvailable: true);
        Assert.False(plan.ShouldCompress);
        Assert.NotEmpty(plan.SkipReason);
    }

    [Fact]
    public void ShouldKeepCompressedOutputRejectsNonSavingsOrInflation()
    {
        Assert.True(VideoCompressionPolicy.ShouldKeepCompressedOutput(100_000_000, 62_000_000));
        Assert.False(VideoCompressionPolicy.ShouldKeepCompressedOutput(100_000_000, 99_500_000));
        Assert.False(VideoCompressionPolicy.ShouldKeepCompressedOutput(100_000_000, 105_000_000));
        Assert.False(VideoCompressionPolicy.ShouldKeepCompressedOutput(100_000_000, 0));
    }

    [Fact]
    public void BuildFfmpegArgumentsAlwaysCopiesAudioAndSetsFaststart()
    {
        var args = VideoCompressor.BuildFfmpegArguments("in.mp4", "out.mp4", "hevc_nvenc", VideoCompressionPreset.Balanced);
        var joined = string.Join(' ', args);
        Assert.Contains("-c:v hevc_nvenc", joined);
        Assert.Contains("-c:a copy", joined);
        Assert.Contains("-movflags +faststart", joined);
        Assert.Contains("-tag:v hvc1", joined);
    }

    [Fact]
    public void FormatSavingsAndOutputNameProduceExpectedStrings()
    {
        var savings = VideoCompressionPolicy.FormatSavings(100L * 1024 * 1024, 60L * 1024 * 1024);
        Assert.Contains("40.0%", savings);
        Assert.EndsWith("[已压缩].mp4", VideoCompressionPolicy.CompressedOutputFileName("C:\\Videos\\clip.mkv"));

        var range = VideoCompressionPolicy.EstimateCompressedRange(100L * 1024 * 1024, VideoCompressionPreset.Balanced, preferHevc: true);
        Assert.NotNull(range);
        Assert.True(range!.Value.LowBytes < range.Value.HighBytes);
        Assert.True(range.Value.HighBytes <= 100L * 1024 * 1024);
    }
}
