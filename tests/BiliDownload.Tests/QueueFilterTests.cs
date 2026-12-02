using System.Threading.Channels;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class QueueFilterTests
{
    [Fact]
    public void SearchMatchesTermsAcrossTitleArtistAndFileNames()
    {
        var item = MakeTask(MakeSong(1), "", DownloadState.Completed) with
        {
            Item = MakeSong(1) with { Title = "晴天", PartTitle = "现场版" },
            FilePath = @"C:\TestLibrary\Published Mix.FLAC",
            OutputFileName = "响亮录音.flac",
            FinalFileName = "晴天 Ｖ２.flac",
        };

        Assert.True(new QueueFilter(" 晴   杰伦 v2　FlAc ", QueuePlatform.Netease).Matches(item));
        Assert.True(new QueueFilter("现场 响亮 pUbLiShEd", QueuePlatform.All).Matches(item));
        Assert.True(new QueueFilter(" \t\n", QueuePlatform.All).Matches(item));
        Assert.False(new QueueFilter("testlibrary", QueuePlatform.All).Matches(item));
        Assert.False(new QueueFilter("晴 找不到", QueuePlatform.All).Matches(item));
        Assert.False(new QueueFilter("晴", QueuePlatform.YouTube).Matches(item));
    }

    [Fact]
    public void PlatformSelectionIncludesYoutubeMusicAndUsesAudioTagArtist()
    {
        var bili = MakeTask(MakeSong(1) with { Netease = null }, "", DownloadState.Completed);
        var youtubeMusic = bili with
        {
            Item = bili.Item with { YoutubeId = "abc", Music = true },
            AudioOutput = new(new AudioTrack("audio", "AAC", 128, "", 2, 0, false, null, null, new("Different Title", "歌手名字")))
        };
        var x = bili with { Item = bili.Item with { X = new("100", "name", "key", "image", ".jpg") } };

        Assert.True(new QueueFilter("", QueuePlatform.Bilibili).Matches(bili));
        Assert.True(new QueueFilter("different 歌手", QueuePlatform.YouTube).Matches(youtubeMusic));
        Assert.True(new QueueFilter("", QueuePlatform.YouTube).Matches(youtubeMusic with { Item = youtubeMusic.Item with { YoutubeId = null } }));
        Assert.False(new QueueFilter("", QueuePlatform.Netease).Matches(youtubeMusic));
        Assert.True(new QueueFilter("", QueuePlatform.X).Matches(x));
        Assert.False(new QueueFilter("", QueuePlatform.Bilibili).Matches(x));
    }

    [Fact]
    public async Task BatchPauseResumeAndRetryAffectOnlyTheirTargetStates()
    {
        var root = Directory.CreateTempSubdirectory("bili-batch-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var output = Path.Combine(root.FullName, "output");
            var failed = MakeTask(MakeSong(3), output, DownloadState.Failed) with { FailureKind = BiliErrorKind.TrackChanged };
            var completed = MakeTask(MakeSong(4), output, DownloadState.Completed);
            var canceled = MakeTask(MakeSong(5), output, DownloadState.Canceled);
            foreach (var saved in new[] { failed, completed, canceled }) await store.SaveAsync(saved);

            using var media = new BiliClient();
            var fake = new GatedNetease();
            await using var queue = new DownloadQueue(media, store, Path.Combine(root.FullName, "cache"), () => "", fake);
            queue.UpdateLimits(1, 0);
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
            await queue.AddAsync([MakeSong(1), MakeSong(2)], 320, output);
            Assert.Equal("ne:1", await fake.Started.Reader.ReadAsync(timeout.Token));

            Assert.Equal(2, await queue.ApplyBatchAsync(QueueBatchAction.PauseAll));
            Assert.Equal(DownloadState.Failed, queue.Snapshot().Single(t => t.Id == failed.Id).State);
            Assert.Equal(DownloadState.Completed, queue.Snapshot().Single(t => t.Id == completed.Id).State);
            Assert.Equal(DownloadState.Canceled, queue.Snapshot().Single(t => t.Id == canceled.Id).State);
            Assert.All(store.Load().Where(t => t.Item.Id is "ne:1" or "ne:2"), t => Assert.Equal(DownloadState.Paused, t.State));

            Assert.Equal(2, await queue.ApplyBatchAsync(QueueBatchAction.ResumeAll));
            Assert.Equal("ne:1", await fake.Started.Reader.ReadAsync(timeout.Token));
            Assert.Equal(DownloadState.Failed, queue.Snapshot().Single(t => t.Id == failed.Id).State);
            Assert.Equal(0, await queue.ApplyBatchAsync(QueueBatchAction.ResumeAll));

            Assert.Equal(1, await queue.ApplyBatchAsync(QueueBatchAction.RetryFailed));
            var retried = store.Load().Single(t => t.Id == failed.Id);
            Assert.Equal(DownloadState.Queued, retried.State);
            Assert.Null(retried.FailureKind);
            Assert.Equal(0, await queue.ApplyBatchAsync(QueueBatchAction.RetryFailed));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    [Fact]
    public async Task ClearActionsDeleteRecordsAndCachesAndPreserveLocalFiles()
    {
        var root = Directory.CreateTempSubdirectory("bili-clear-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var output = Path.Combine(root.FullName, "track.flac");
            var lyrics = Path.ChangeExtension(output, ".lrc");
            await File.WriteAllTextAsync(output, "downloaded audio");
            await File.WriteAllTextAsync(lyrics, "downloaded lyrics");
            var canceled = MakeTask(MakeSong(1), root.FullName, DownloadState.Canceled);
            var completed = MakeTask(MakeSong(2), root.FullName, DownloadState.Completed) with { FilePath = output };
            var otherCompleted = MakeTask(MakeSong(3), root.FullName, DownloadState.Completed);
            var paused = MakeTask(MakeSong(4), root.FullName, DownloadState.Paused);
            var cache = Path.Combine(root.FullName, "cache");
            foreach (var task in new[] { canceled, completed, otherCompleted, paused })
            {
                await store.SaveAsync(task);
                Directory.CreateDirectory(Path.Combine(cache, task.Id.ToString("N")));
            }

            using var media = new BiliClient();
            await using var queue = new DownloadQueue(media, store, cache, () => "");
            var notifications = 0;
            queue.Changed += () => Interlocked.Increment(ref notifications);

            Assert.Equal(1, await queue.ApplyBatchAsync(QueueBatchAction.ClearCanceled));
            Assert.Equal(2, await queue.ApplyBatchAsync(QueueBatchAction.ClearCompleted));
            Assert.Equal(0, await queue.ApplyBatchAsync(QueueBatchAction.ClearCompleted));
            Assert.Equal(2, notifications);
            Assert.Equal(paused.Id, Assert.Single(queue.Snapshot()).Id);
            Assert.Equal(paused.Id, Assert.Single(store.Load()).Id);
            Assert.Equal(Path.Combine(cache, paused.Id.ToString("N")), Assert.Single(Directory.GetDirectories(cache)));
            Assert.Equal("downloaded audio", await File.ReadAllTextAsync(output));
            Assert.Equal("downloaded lyrics", await File.ReadAllTextAsync(lyrics));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    [Fact]
    public async Task RedownloadCompletedReusesRecordAndDestinationWithoutAddingAnActiveDuplicate()
    {
        var root = Directory.CreateTempSubdirectory("bili-redownload-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var output = Path.Combine(root.FullName, "歌单");
            var song = MakeSong(1) with { CollectionTitle = "歌单" };
            var original = MakeTask(song, output, DownloadState.Completed) with
            {
                Progress = 100,
                FilePath = Path.Combine(output, "歌曲.flac"),
                FinalFileName = "歌曲.flac",
                FormatId = "original-format",
                AudioOutput = new(NeteaseQuality.TrackFor(song, 320)),
            };
            var duplicate = original with { Id = Guid.NewGuid() };
            await store.SaveAsync(original);
            await store.SaveAsync(duplicate);

            using var media = new BiliClient();
            var fake = new GatedNetease();
            await using var queue = new DownloadQueue(media, store, Path.Combine(root.FullName, "cache"), () => "",
                fake, () => new AppSettings(root.FullName, AutoCollectionDirectory: true));
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));

            Assert.True(await queue.RedownloadCompletedAsync(original.Id));
            Assert.Equal(song.Id, await fake.Started.Reader.ReadAsync(timeout.Token));
            Assert.False(await queue.RedownloadCompletedAsync(original.Id));
            Assert.False(await queue.RedownloadCompletedAsync(duplicate.Id));

            var restarted = store.Load().Single(task => task.Id == original.Id);
            Assert.Equal(DownloadState.Downloading, restarted.State);
            Assert.Equal(original.Directory, restarted.Directory);
            Assert.Equal(original.Quality, restarted.Quality);
            Assert.Equal(original.AudioOutput, restarted.AudioOutput);
            Assert.Equal(original.FormatId, restarted.FormatId);
            Assert.Equal(original.FinalFileName, restarted.OutputFileName);
            Assert.Equal(0, restarted.Progress);
            Assert.Null(restarted.FilePath);
            Assert.Null(restarted.FinalFileName);
            Assert.Equal(2, queue.Snapshot().Count);
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    private static MediaItem MakeSong(int id) => new($"ne:{id}", "标题", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
        Netease: new(id.ToString(), "周杰伦", "", "", 0, 0, 0));

    private static DownloadTaskData MakeTask(MediaItem item, string directory, DownloadState state) =>
        new(Guid.NewGuid(), item, 320, directory, state);

    private sealed class GatedNetease : INeteaseService
    {
        public Channel<string> Started { get; } = Channel.CreateUnbounded<string>();

        public async Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string directory,
            Action<double>? progress, CancellationToken ct = default)
        {
            await Started.Writer.WriteAsync(item.Id, ct);
            await Task.Delay(Timeout.Infinite, ct);
            throw new InvalidOperationException("The synthetic transfer runs until canceled.");
        }
    }
}
