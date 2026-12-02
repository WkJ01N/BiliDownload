using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class CompletedFileTests
{
    [Fact]
    public void DetectsMovedAndDeletedFilesAtTheirRecordedPath()
    {
        var directory = Directory.CreateTempSubdirectory("bili-completed-file-");
        try
        {
            var original = Path.Combine(directory.FullName, "track.flac");
            var moved = Path.Combine(directory.FullName, "renamed.flac");
            File.WriteAllText(original, "audio");
            Assert.Equal(CompletedFileStatus.Available, CompletedFile.Check(original));
            File.Move(original, moved);
            Assert.Equal(CompletedFileStatus.Missing, CompletedFile.Check(original));
            Assert.Equal(CompletedFileStatus.Available, CompletedFile.Check(moved));
            File.Delete(moved);
            Assert.Equal(CompletedFileStatus.Missing, CompletedFile.Check(moved));
            Assert.Equal(CompletedFileStatus.Missing, CompletedFile.Check(directory.FullName));
        }
        finally { directory.Delete(recursive: true); }
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData(" ")]
    [InlineData("bad\0path")]
    public void TreatsUnusableLegacyPathsAsMissing(string? path) =>
        Assert.Equal(CompletedFileStatus.Missing, CompletedFile.Check(path));
}
