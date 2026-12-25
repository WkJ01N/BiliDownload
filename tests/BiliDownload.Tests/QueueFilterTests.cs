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
    public void ApplyCombinesMultiPlatformSearchMediaTypeAndTaskState()
    {
        var item = MakeSong(1) with { Title = "演出现场", Netease = null };
        var bili = MakeTask(item, "", DownloadState.Downloading) with
        {
            CreatedAt = DateTimeOffset.UnixEpoch,
            OutputFileName = "live-Mix.M4A",
        };
        var song = MakeSong(2) with { Title = "另一场现场" };
        var netease = MakeTask(song, "", DownloadState.Queued) with
        {
            CreatedAt = DateTimeOffset.UnixEpoch.AddSeconds(1),
            OutputFileName = "Mix.flac",
        };
        var youtube = bili with { Item = item with { YoutubeId = "video", Music = true } };
        var wrongSearch = bili with { OutputFileName = "drums.flac" };
        var wrongType = bili with { OutputFileName = "Mix.mp4" };
        var wrongState = bili with { State = DownloadState.Paused };
        var criteria = new QueueFilterCriteria
        {
            Platforms = new HashSet<QueuePlatform> { QueuePlatform.Bilibili, QueuePlatform.Netease },
            Query = " ｍｉｘ　现场 ",
            MediaType = QueueMediaType.Audio,
            TaskState = QueueTaskStateFilter.Active,
        };

        Assert.Equal(new[] { netease, bili }, QueueFilter.Apply([bili, youtube, wrongSearch, wrongType, wrongState, netease], criteria));
        Assert.Equal(4, criteria.ActiveFilterCount);
    }

    [Fact]
    public void ApplyDistinguishesMediaFromSourceAndLegacyFileNames()
    {
        var item = MakeSong(1) with { Netease = null };
        var video = MakeTask(item, "", DownloadState.Completed) with { OutputFileName = "recording.mp4" };
        var extractedAudio = video with
        {
            AudioOutput = new(new AudioTrack("audio", "AAC", 128, "", 2, 0, false, null, null)),
        };
        var legacyAudio = video with { FilePath = @"C:\Audio\recording.AAC" };
        var youtubeMusic = video with { Item = item with { YoutubeId = "abc", Music = true } };
        var soundCloud = video with { Item = item with { ExternalPlatform = BridgePlatform.SoundCloud } };
        var xImage = video with { Item = item with { X = new("100", "name", "photo", "image", ".jpg") } };
        var xGif = video with { Item = item with { X = new("100", "name", "gif", "gif", ".mp4", ExportGif: true) } };
        var legacyImage = video with { FinalFileName = "cover.PnG" };
        var xMarkdown = video with { Item = item with { X = new("100", "name", "text", "markdown", ".md") } };
        var legacyDocument = video with { FilePath = "/documents/archive.MD" };
        var tasks = new[] { video, extractedAudio, legacyAudio, youtubeMusic, soundCloud, xImage, xGif, legacyImage, xMarkdown, legacyDocument };

        Assert.Equal(video, Assert.Single(QueueFilter.Apply(tasks, new() { MediaType = QueueMediaType.Video })));
        Assert.Equal(new[] { extractedAudio, legacyAudio, youtubeMusic, soundCloud }, QueueFilter.Apply(tasks, new() { MediaType = QueueMediaType.Audio }));
        Assert.Equal(new[] { xImage, xGif, legacyImage }, QueueFilter.Apply(tasks, new() { MediaType = QueueMediaType.Image }));
        Assert.Equal(new[] { xMarkdown, legacyDocument }, QueueFilter.Apply(tasks, new() { MediaType = QueueMediaType.Document }));
    }

    [Fact]
    public void ApplyCanSeparateYouTubeMusicWhileLegacyPlatformFiltersStillIncludeIt()
    {
        var source = MakeSong(1) with { Netease = null, YoutubeId = "video" };
        var video = MakeTask(source, "", DownloadState.Completed);
        var music = MakeTask(source with { YoutubeId = "music", Music = true }, "", DownloadState.Completed);
        var tasks = new[] { video, music };
        var youtube = new QueueFilterCriteria { Platforms = new HashSet<QueuePlatform> { QueuePlatform.YouTube } };

        Assert.Equal(QueuePlatform.YouTube, QueueFilter.PlatformOf(music));
        Assert.True(new QueueFilter(null, QueuePlatform.YouTube).Matches(music));
        Assert.Equal(tasks, QueueFilter.Apply(tasks, youtube));
        Assert.Equal(video, Assert.Single(QueueFilter.Apply(tasks, youtube with { SeparateYouTubeMusic = true })));
        Assert.Equal(music, Assert.Single(QueueFilter.Apply(tasks, new() { Platforms = new HashSet<QueuePlatform> { QueuePlatform.YouTubeMusic } })));
    }

    [Fact]
    public void ApplyUsesIndexedSearchTextOnlyForMatchingCandidates()
    {
        var song = MakeTask(MakeSong(1), "", DownloadState.Completed);
        var unrelated = MakeTask(MakeSong(2) with { Netease = null }, "", DownloadState.Completed);
        var tasks = new[] { song, unrelated };
        var criteria = new QueueFilterCriteria { Platforms = new HashSet<QueuePlatform> { QueuePlatform.Netease } };
        var lookups = new List<DownloadTaskData>();

        string SearchIndex(DownloadTaskData task)
        {
            lookups.Add(task);
            return QueueFilter.SearchText(task with { OutputFileName = "离线文件" });
        }

        Assert.Equal(song, Assert.Single(QueueFilter.Apply(tasks, criteria, null, SearchIndex)));
        Assert.Empty(lookups);
        Assert.Equal(song, Assert.Single(QueueFilter.Apply(tasks, criteria with { Query = "离线文件" }, null, SearchIndex)));
        Assert.Equal(song, Assert.Single(lookups));
    }

    [Fact]
    public void ApplySupportsEachTaskStateAndIncludesMergingInActive()
    {
        var tasks = Enum.GetValues<DownloadState>().Select(state => MakeTask(MakeSong(1), "", state)).ToArray();

        Assert.Equal(tasks, QueueFilter.Apply(tasks, new()));
        Assert.Equal(new[] { DownloadState.Queued, DownloadState.Downloading, DownloadState.Merging },
            QueueFilter.Apply(tasks, new() { TaskState = QueueTaskStateFilter.Active }).Select(task => task.State));
        Assert.Equal(DownloadState.Paused, Assert.Single(QueueFilter.Apply(tasks, new() { TaskState = QueueTaskStateFilter.Paused })).State);
        Assert.Equal(DownloadState.Failed, Assert.Single(QueueFilter.Apply(tasks, new() { TaskState = QueueTaskStateFilter.Failed })).State);
        Assert.Equal(DownloadState.Canceled, Assert.Single(QueueFilter.Apply(tasks, new() { TaskState = QueueTaskStateFilter.Canceled })).State);
    }

    [Fact]
    public void ApplyProbesFileStatusOnlyForMatchingCompletedTasks()
    {
        var available = MakeTask(MakeSong(1), "", DownloadState.Completed);
        var missing = MakeTask(MakeSong(2), "", DownloadState.Completed);
        var unknown = MakeTask(MakeSong(3), "", DownloadState.Completed);
        var unrelated = MakeTask(MakeSong(4) with { Netease = null }, "", DownloadState.Completed);
        var active = available with { State = DownloadState.Downloading };
        var tasks = new[] { active, available, missing, unknown, unrelated };
        var criteria = new QueueFilterCriteria { Platforms = new HashSet<QueuePlatform> { QueuePlatform.Netease } };

        var probed = new List<DownloadTaskData>();
        CompletedFileStatus Resolve(DownloadTaskData task)
        {
            probed.Add(task);
            return task == available ? CompletedFileStatus.Available
                : task == missing ? CompletedFileStatus.Missing : CompletedFileStatus.Unknown;
        }

        Assert.Equal(new[] { active, available, missing, unknown }, QueueFilter.Apply(tasks, criteria, Resolve));
        Assert.Empty(probed);
        Assert.Equal(available, Assert.Single(QueueFilter.Apply(tasks, criteria with { FileState = QueueFileStateFilter.Available }, Resolve)));
        Assert.Equal(new[] { available, missing, unknown }, probed);
        probed.Clear();
        Assert.Equal(missing, Assert.Single(QueueFilter.Apply(tasks, criteria with { FileState = QueueFileStateFilter.Missing }, Resolve)));
        Assert.Equal(new[] { available, missing, unknown }, probed);
    }

    [Fact]
    public void ApplyChecksLocalFilesWhenNoResolverIsProvided()
    {
        var path = Path.GetTempFileName();
        try
        {
            var available = MakeTask(MakeSong(1), "", DownloadState.Completed) with { FilePath = path };
            var missing = MakeTask(MakeSong(2), "", DownloadState.Completed) with { FilePath = path + ".missing" };
            var noPath = MakeTask(MakeSong(3), "", DownloadState.Completed);
            var tasks = new[] { available, missing, noPath };

            Assert.Equal(available, Assert.Single(QueueFilter.Apply(tasks, new() { FileState = QueueFileStateFilter.Available })));
            Assert.Equal(new[] { missing, noPath }, QueueFilter.Apply(tasks, new() { FileState = QueueFileStateFilter.Missing }));
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public void ApplySortsByTimestampNormalizedTitleOrProgress()
    {
        var oldest = MakeTask(MakeSong(1) with { Title = "Ｂｅｔａ" }, "", DownloadState.Downloading) with
        {
            CreatedAt = DateTimeOffset.UnixEpoch,
            Progress = 60,
        };
        var middle = MakeTask(MakeSong(2) with { Title = "  alpha  " }, "", DownloadState.Downloading) with
        {
            CreatedAt = oldest.CreatedAt.AddSeconds(1),
            Progress = 90,
        };
        var newest = MakeTask(MakeSong(3) with { Title = "Alpha" }, "", DownloadState.Downloading) with
        {
            CreatedAt = oldest.CreatedAt.AddSeconds(2),
            Progress = 60,
        };
        var tasks = new[] { oldest, newest, middle };

        Assert.Equal(new[] { newest, middle, oldest }, QueueFilter.Apply(tasks, new()));
        Assert.Equal(new[] { oldest, middle, newest }, QueueFilter.Apply(tasks, new() { SortOrder = QueueSortOrder.Oldest }));
        Assert.Equal(new[] { newest, middle, oldest }, QueueFilter.Apply(tasks, new() { SortOrder = QueueSortOrder.TitleAsc }));
        Assert.Equal(new[] { middle, newest, oldest }, QueueFilter.Apply(tasks, new() { SortOrder = QueueSortOrder.ProgressDesc }));
    }

    [Fact]
    public void CriteriaCountEachActiveDimensionOnceAndTreatAllAsUnrestricted()
    {
        var criteria = new QueueFilterCriteria
        {
            Platforms = new HashSet<QueuePlatform> { QueuePlatform.All, QueuePlatform.Netease },
            Query = " \t　",
        };
        var bili = MakeTask(MakeSong(1) with { Netease = null }, "", DownloadState.Completed);
        Assert.True(criteria.IsEmpty);
        Assert.False(criteria.HasActiveFilters);
        Assert.Equal(0, criteria.ActiveFilterCount);
        Assert.Equal(bili, Assert.Single(QueueFilter.Apply([bili], criteria)));

        criteria = criteria with
        {
            Platforms = new HashSet<QueuePlatform> { QueuePlatform.Bilibili, QueuePlatform.Netease },
            Query = "词",
            MediaType = QueueMediaType.Audio,
            TaskState = QueueTaskStateFilter.Active,
            FileState = QueueFileStateFilter.Available,
            SortOrder = QueueSortOrder.Oldest,
        };
        Assert.False(criteria.IsEmpty);
        Assert.True(criteria.HasActiveFilters);
        Assert.Equal(5, criteria.ActiveFilterCount);

        var sortOnly = new QueueFilterCriteria { SortOrder = QueueSortOrder.SizeDesc };
        Assert.False(sortOnly.HasActiveFilters);
        Assert.Equal(0, sortOnly.ActiveFilterCount);
        Assert.False(sortOnly.IsDefault);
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
