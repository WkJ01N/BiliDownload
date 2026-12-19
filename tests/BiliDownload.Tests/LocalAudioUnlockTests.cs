using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class LocalAudioUnlockTests
{
    [Fact]
    public void FailedOptionalTagsNeverPublishPartiallyModifiedAudio()
    {
        var directory = Directory.CreateTempSubdirectory();
        try
        {
            var audio = Path.Combine(directory.FullName, "decoded.mp3");
            File.WriteAllText(audio, "original");
            Assert.False(LocalAudioUnlock.TryTagCopy(audio, default, copy =>
            {
                File.WriteAllText(copy, "truncated");
                throw new IOException();
            }));
            Assert.Equal("original", File.ReadAllText(audio));
            using var stop = new CancellationTokenSource();
            Assert.ThrowsAny<OperationCanceledException>(() => LocalAudioUnlock.TryTagCopy(audio, stop.Token, copy =>
            {
                File.WriteAllText(copy, "changed");
                stop.Cancel();
            }));
            Assert.Equal("original", File.ReadAllText(audio));
            Assert.Single(directory.GetFiles());
        }
        finally { directory.Delete(true); }
    }

    [Fact]
    public async Task RecursivelyFindsEncryptedFormatsAndDeduplicatesOverlappingSelections()
    {
        var workspace = Directory.CreateTempSubdirectory();
        try
        {
            var input = workspace.CreateSubdirectory("input");
            var album = input.CreateSubdirectory("album.ncm").CreateSubdirectory("disc");
            var output = Path.Combine(workspace.FullName, "output");
            var cache = Path.Combine(album.FullName, "cached.UC");
            var qq = Path.Combine(album.FullName, "legacy.qmc42");
            var unavailable = Path.Combine(input.FullName, "unsupported.mflach");
            var ordinary = Path.Combine(album.FullName, "ordinary.mp3");
            var plainCache = await WriteCacheAsync(cache);
            var plainQq = "ID3sample QQ audio with no embedded key"u8.ToArray();
            var encryptedQq = plainQq.ToArray();
            QmcDecoder.ApplyStaticCipher(encryptedQq);
            await File.WriteAllBytesAsync(qq, encryptedQq);
            await File.WriteAllBytesAsync(unavailable, [0]);
            await File.WriteAllBytesAsync(ordinary, plainQq);
            var progress = new List<LocalUnlockProgress>();

            var result = await LocalAudioUnlock.UnlockPathsAsync(
                [cache, input.FullName, album.FullName, cache.ToUpperInvariant(), ordinary],
                output, new InlineProgress<LocalUnlockProgress>(progress.Add));

            Assert.False(result.Canceled);
            Assert.Equal(3, result.TotalCount);
            Assert.Equal(2, result.SuccessCount);
            var failure = Assert.Single(result.Files, file => !file.Success);
            Assert.Equal(unavailable, failure.SourcePath);
            Assert.Equal(EncryptedAudio.QmcKeyUnavailableMessage, failure.Message);
            Assert.Equal(plainCache, await File.ReadAllBytesAsync(Path.Combine(output, "cached.flac")));
            Assert.Equal(plainQq, await File.ReadAllBytesAsync(Path.Combine(output, "legacy.mp3")));
            Assert.Equal(2, Directory.GetFiles(output).Length);
            Assert.True(progress[0].IsScanning);
            Assert.Equal(new LocalUnlockProgress(0, 3, cache), progress[1]);
            Assert.Equal(new LocalUnlockProgress(3, 3, null), progress[^1]);
        }
        finally { workspace.Delete(recursive: true); }
    }

    [Fact]
    public void ScanStopsAtDepthSixteenButHonorsExplicitlySelectedRoots()
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            var atLimit = root;
            for (var depth = 0; depth < 16; depth++) atLimit = atLimit.CreateSubdirectory("d");
            var deeper = atLimit.CreateSubdirectory("d");
            var included = Path.Combine(atLimit.FullName, "included.uc");
            var excluded = Path.Combine(deeper.FullName, "excluded.uc");
            File.WriteAllBytes(included, []);
            File.WriteAllBytes(excluded, []);

            Assert.Equal([included], LocalAudioUnlock.FindFiles([root.FullName], default));
            Assert.Equal([included, excluded], LocalAudioUnlock.FindFiles([root.FullName, deeper.FullName], default));
        }
        finally { root.Delete(recursive: true); }
    }

    [Fact]
    public void ScanStopsAtTenThousandDistinctCandidateFiles()
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            var candidates = Enumerable.Range(0, 10_001).Select(i => Path.Combine(root.FullName, $"track{i}.uc")).ToArray();
            // A missing selected file is still reported as a candidate so the UI can explain the failure.
            var files = LocalAudioUnlock.FindFiles([candidates[0], .. candidates], default);

            Assert.Equal(10_000, files.Count);
            Assert.Equal(candidates[..10_000], files);
        }
        finally { root.Delete(); }
    }

    [Fact]
    public async Task CancellationDuringAFilePreservesCompletedResultsAndDeletesStaging()
    {
        var workspace = Directory.CreateTempSubdirectory();
        try
        {
            var first = Path.Combine(workspace.FullName, "first.uc");
            var large = Path.Combine(workspace.FullName, "large.uc");
            var next = Path.Combine(workspace.FullName, "next.uc");
            var output = Path.Combine(workspace.FullName, "output");
            var firstBytes = await WriteCacheAsync(first);
            await WriteCacheAsync(large, length: 256 * 1024);
            await WriteCacheAsync(next);
            using var cts = new CancellationTokenSource();
            var progress = new InlineProgress<LocalUnlockProgress>(update =>
            {
                if (update.CurrentFile == large && update.CurrentFileFraction is > 0 and < 1)
                    cts.Cancel();
            });

            var result = await LocalAudioUnlock.UnlockPathsAsync([first, large, next], output, progress, cts.Token);

            Assert.True(result.Canceled);
            Assert.Equal(3, result.TotalCount);
            var completed = Assert.Single(result.Files);
            Assert.Equal(first, completed.SourcePath);
            Assert.Equal(completed.OutputPath, Assert.Single(Directory.GetFiles(output)));
            Assert.Equal(firstBytes, await File.ReadAllBytesAsync(completed.OutputPath!));
            Assert.Equal(256 * 1024, new FileInfo(large).Length);
            Assert.True(File.Exists(next));
        }
        finally { workspace.Delete(recursive: true); }
    }

    [Fact]
    public async Task CancellationAtScanStartDoesNotCreateTheOutputDirectory()
    {
        var workspace = Directory.CreateTempSubdirectory();
        try
        {
            var output = Path.Combine(workspace.FullName, "output");
            using var cts = new CancellationTokenSource();
            var progress = new InlineProgress<LocalUnlockProgress>(update =>
            {
                if (update.IsScanning) cts.Cancel();
            });

            var result = await LocalAudioUnlock.UnlockPathsAsync([workspace.FullName], output, progress, cts.Token);

            Assert.True(result.Canceled);
            Assert.Empty(result.Files);
            Assert.False(Directory.Exists(output));
        }
        finally { workspace.Delete(recursive: true); }
    }

    [Fact]
    public async Task WritesNcmTagsBeforePublishingDecodedFile()
    {
        var workspace = Directory.CreateTempSubdirectory();
        try
        {
            var source = Path.Combine(workspace.FullName, "song.ncm");
            var output = Path.Combine(workspace.FullName, "output");
            var mp3 = new byte[427];
            "ID3\u0003"u8.CopyTo(mp3);
            new byte[] { 0xFF, 0xFB, 0x90, 0x64 }.CopyTo(mp3, 10);
            using (var encrypted = File.Create(source))
            using (var audio = new MemoryStream(mp3))
                NcmDecoder.EncryptNcm(audio, encrypted, "0123456789abcdef"u8,
                    """{"musicName":"测试曲目","artist":[["歌手",1]],"album":"测试专辑","format":"mp3"}""");

            var result = await LocalAudioUnlock.UnlockPathsAsync([source], output);

            var decoded = Assert.Single(result.Files);
            Assert.True(decoded.Success, decoded.Message);
            Assert.Equal(decoded.OutputPath, Assert.Single(Directory.GetFiles(output)));
            using var tags = TagLib.File.Create(decoded.OutputPath!, TagLib.ReadStyle.None);
            Assert.Equal("测试曲目", tags.Tag.Title);
            Assert.Equal("歌手", Assert.Single(tags.Tag.Performers));
            Assert.Equal("测试专辑", tags.Tag.Album);
        }
        finally { workspace.Delete(recursive: true); }
    }

    private static async Task<byte[]> WriteCacheAsync(string path, int length = 64)
    {
        var plain = new byte[length];
        "fLaC"u8.CopyTo(plain);
        var encrypted = plain.Select(value => (byte)(value ^ 0xA3)).ToArray();
        await File.WriteAllBytesAsync(path, encrypted);
        return plain;
    }

    private sealed class InlineProgress<T>(Action<T> report) : IProgress<T>
    {
        public void Report(T value) => report(value);
    }
}
