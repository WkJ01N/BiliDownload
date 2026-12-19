using System.Diagnostics;

namespace BiliDownload.Core;

/// <summary>单个本地加密音频文件的解锁结果。</summary>
public sealed record LocalUnlockFileResult(string SourcePath, string? OutputPath, string? Message)
{
    /// <summary>是否成功。</summary>
    public bool Success => OutputPath is not null;
}

/// <summary>本地加密音频批量解锁结果。</summary>
public sealed record LocalUnlockResult(IReadOnlyList<LocalUnlockFileResult> Files)
{
    /// <summary>成功数量。</summary>
    public int SuccessCount => Files.Count(file => file.Success);

    /// <summary>失败数量。</summary>
    public int FailureCount => Files.Count - SuccessCount;
    public int TotalCount { get; init; } = Files.Count;
    public bool Canceled { get; init; }
}

/// <summary>批量解锁的扫描阶段与当前文件进度。</summary>
public sealed record LocalUnlockProgress(int CompletedCount, int TotalCount, string? CurrentFile,
    bool IsScanning = false, double? CurrentFileFraction = null);

/// <summary>本地加密音频文件批量解锁（离线，不需要登录）。</summary>
public static class LocalAudioUnlock
{
    private const int BufferSize = 64 * 1024;
    private const int MaxScanDepth = 16;
    private const int MaxCandidateFiles = 10_000;
    private const int MaxScannedEntries = 100_000;
    private static readonly HashSet<string> KnownExtensions = new(EncryptedAudio.SelectableExtensions, StringComparer.OrdinalIgnoreCase);

    /// <summary>解锁一批本地加密音频文件到目标目录，并写入 NCM 元数据/封面标签。</summary>
    public static Task<LocalUnlockResult> UnlockAsync(IReadOnlyList<string> files, string directory,
        IProgress<LocalUnlockFileResult>? progress = null, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(files);
        ArgumentException.ThrowIfNullOrWhiteSpace(directory);
        return Task.Run(() =>
        {
            var results = new List<LocalUnlockFileResult>(files.Count);
            UnlockFiles(files, directory, results, progress, null, ct);
            return new LocalUnlockResult(results);
        }, ct);
    }

    /// <summary>扫描选中的文件和目录，批量解锁，取消时返回已经处理的结果。</summary>
    public static Task<LocalUnlockResult> UnlockPathsAsync(IReadOnlyList<string> paths, string directory,
        IProgress<LocalUnlockProgress>? progress = null, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(paths);
        ArgumentException.ThrowIfNullOrWhiteSpace(directory);
        return Task.Run(() =>
        {
            var results = new List<LocalUnlockFileResult>();
            var total = 0;
            try
            {
                ct.ThrowIfCancellationRequested();
                progress?.Report(new LocalUnlockProgress(0, 0, null, IsScanning: true));
                var files = FindFiles(paths, ct);
                total = files.Count;
                UnlockFiles(files, directory, results, null, progress, ct);
                return new LocalUnlockResult(results);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                return new LocalUnlockResult(results) { Canceled = true, TotalCount = total };
            }
        });
    }

    public static Task<LocalUnlockResult> UnlockPathsAsync(IReadOnlyList<string> paths, string directory,
        LocalAudioOptions options, string ffmpeg, IProgress<LocalUnlockProgress>? progress = null, CancellationToken ct = default) =>
        options is { Format: LocalAudioFormat.Original, WriteReplayGain: false }
            ? UnlockPathsAsync(paths, directory, progress, ct)
            : LocalAudioToolbox.ProcessPathsAsync(paths, directory, options, ffmpeg, true, progress, ct);

    internal static IReadOnlyList<string> FindFiles(IReadOnlyList<string> paths, CancellationToken ct,
        Func<string, bool>? isCandidate = null)
    {
        isCandidate ??= static path => KnownExtensions.Contains(Path.GetExtension(path)) || QmcDecoder.IsQmcName(path);
        var files = new List<string>();
        var seenFiles = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var seenDirectories = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var pendingDirectories = new Stack<(string Path, int Depth)>();
        var options = new EnumerationOptions { IgnoreInaccessible = true, AttributesToSkip = FileAttributes.ReparsePoint };
        var scanned = 0;

        void AddFile(string path)
        {
            if (isCandidate(path) && seenFiles.Add(path))
                files.Add(path);
        }

        foreach (var path in paths)
        {
            ct.ThrowIfCancellationRequested();
            if (files.Count == MaxCandidateFiles || scanned++ == MaxScannedEntries) break;
            if (string.IsNullOrWhiteSpace(path)) continue;
            string fullPath;
            try { fullPath = Path.TrimEndingDirectorySeparator(Path.GetFullPath(path)); }
            catch (Exception error) when (error is ArgumentException or IOException or NotSupportedException) { continue; }

            FileAttributes attributes;
            try { attributes = File.GetAttributes(fullPath); }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                AddFile(fullPath);
                continue;
            }

            if (!attributes.HasFlag(FileAttributes.Directory))
            {
                AddFile(fullPath);
                continue;
            }
            if (attributes.HasFlag(FileAttributes.ReparsePoint)) continue;

            pendingDirectories.Push((fullPath, 0));
            while (pendingDirectories.TryPop(out var next))
            {
                ct.ThrowIfCancellationRequested();
                if (seenDirectories.TryGetValue(next.Path, out var previousDepth) && previousDepth <= next.Depth) continue;
                seenDirectories[next.Path] = next.Depth;
                try
                {
                    foreach (var item in new DirectoryInfo(next.Path).EnumerateFileSystemInfos("*", options))
                    {
                        ct.ThrowIfCancellationRequested();
                        if (scanned++ == MaxScannedEntries) return files;
                        if (item is DirectoryInfo)
                        {
                            if (next.Depth < MaxScanDepth) pendingDirectories.Push((item.FullName, next.Depth + 1));
                        }
                        else
                        {
                            AddFile(item.FullName);
                            if (files.Count == MaxCandidateFiles) return files;
                        }
                    }
                }
                catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }
            }
        }
        return files;
    }

    private static void UnlockFiles(IReadOnlyList<string> files, string directory, List<LocalUnlockFileResult> results,
        IProgress<LocalUnlockFileResult>? progress, IProgress<LocalUnlockProgress>? batchProgress, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        if (files.Count != 0) Directory.CreateDirectory(directory);
        foreach (var source in files)
        {
            ct.ThrowIfCancellationRequested();
            var current = new LocalUnlockProgress(results.Count, files.Count, source);
            batchProgress?.Report(current);
            Action<double>? fileProgress = batchProgress == null ? null :
                fraction => batchProgress.Report(current with { CurrentFileFraction = fraction });
            var result = UnlockOne(source, directory, fileProgress, ct);
            results.Add(result);
            progress?.Report(result);
        }
        batchProgress?.Report(new LocalUnlockProgress(results.Count, files.Count, null));
    }

    private static LocalUnlockFileResult UnlockOne(string source, string directory, Action<double>? progress, CancellationToken ct)
    {
        var temporary = Path.Combine(directory, $".unlock-{Guid.NewGuid():N}.tmp");
        try
        {
            ct.ThrowIfCancellationRequested();
            var decoded = DecodeToFile(source, temporary, progress, ct);
            var warning = ApplyTags(temporary, decoded, ct);
            ct.ThrowIfCancellationRequested();
            var finalName = Path.GetFileNameWithoutExtension(source) + decoded.Extension;
            var outputPath = FileNaming.MoveUnique(temporary, directory, finalName);
            return new LocalUnlockFileResult(source, outputPath, warning);
        }
        catch (BiliException exception)
        {
            return new LocalUnlockFileResult(source, null, exception.Message);
        }
        catch (FileNotFoundException)
        {
            return new LocalUnlockFileResult(source, null, "文件不存在。");
        }
        catch (IOException)
        {
            return new LocalUnlockFileResult(source, null, "文件读取或写入失败，请检查目录权限和磁盘空间。");
        }
        catch (UnauthorizedAccessException)
        {
            return new LocalUnlockFileResult(source, null, "没有权限读取或写入文件。");
        }
        finally
        {
            TryDelete(temporary);
        }
    }

    internal static DecodedAudio DecodeToFile(string source, string temporary, Action<double>? progress, CancellationToken ct)
    {
        using var input = Open(source, FileMode.Open, FileAccess.Read, ct);
        var length = input.Length;
        long lastUpdate = 0;
        using var output = Open(temporary, FileMode.CreateNew, FileAccess.Write, ct, progress == null ? null : bytes =>
        {
            if (length <= 0) return;
            var now = Stopwatch.GetTimestamp();
            if (lastUpdate != 0 && Stopwatch.GetElapsedTime(lastUpdate, now) < TimeSpan.FromMilliseconds(125)) return;
            lastUpdate = now;
            progress(Math.Min(1, (double)bytes / length));
        });
        return EncryptedAudio.Unlock(input, output, source);
    }

    internal static string? ApplyTags(string path, DecodedAudio decoded, CancellationToken ct)
    {
        var tags = decoded.Tags;
        if (string.IsNullOrWhiteSpace(tags.Title) && string.IsNullOrWhiteSpace(tags.Artist)
            && string.IsNullOrWhiteSpace(tags.Album) && decoded.Cover is null) return null;

        return TryTagCopy(path, ct, copy =>
        {
            using var file = TagLib.File.Create(new StagedAudio(copy, decoded.Extension, ct));
            if (!string.IsNullOrWhiteSpace(tags.Title)) file.Tag.Title = tags.Title;
            if (!string.IsNullOrWhiteSpace(tags.Artist))
                file.Tag.Performers = tags.Artist.Split(" / ", StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            if (!string.IsNullOrWhiteSpace(tags.Album)) file.Tag.Album = tags.Album;
            if (decoded.Cover is { Length: > 0 } cover)
            {
                var pictures = file.Tag.Pictures.Where(picture => picture.Type != TagLib.PictureType.FrontCover).ToList();
                pictures.Insert(0, new TagLib.Picture(new TagLib.ByteVector(cover))
                {
                    Type = TagLib.PictureType.FrontCover,
                    MimeType = decoded.CoverMime,
                    Description = "Cover"
                });
                file.Tag.Pictures = pictures.ToArray();
            }

            file.Save();
        }) ? null : "未能写入音频标签，已保留原始音频。";
    }

    // An unsupported container may fail after TagLib has already modified the stream.
    internal static bool TryTagCopy(string path, CancellationToken ct, Action<string> edit)
    {
        var staging = path + "." + Guid.NewGuid().ToString("N") + ".tags";
        try
        {
            using (var input = Open(path, FileMode.Open, FileAccess.Read, ct))
            using (var output = Open(staging, FileMode.CreateNew, FileAccess.Write, ct))
                input.CopyTo(output, BufferSize);
            ct.ThrowIfCancellationRequested();
            edit(staging);
            ct.ThrowIfCancellationRequested();
            if (new FileInfo(staging).Length == 0) return false;
            File.Move(staging, path, true);
            return true;
        }
        catch (Exception exception) when (exception is not (OperationCanceledException or OutOfMemoryException))
        {
            ct.ThrowIfCancellationRequested();
            return false;
        }
        finally { TryDelete(staging); }
    }

    private static Stream Open(string path, FileMode mode, FileAccess access, CancellationToken ct, Action<long>? progress = null) =>
        new UnlockStream(new FileStream(path, mode, access, access == FileAccess.Read ? FileShare.Read : FileShare.None, BufferSize), ct, progress);

    private sealed class StagedAudio(string path, string extension, CancellationToken ct) : TagLib.File.IFileAbstraction
    {
        public string Name => path + extension;
        public Stream ReadStream => Open(path, FileMode.Open, FileAccess.Read, ct);
        public Stream WriteStream => Open(path, FileMode.Open, FileAccess.ReadWrite, ct);
        public void CloseStream(Stream stream) => stream.Dispose();
    }

    private sealed class UnlockStream(FileStream file, CancellationToken ct, Action<long>? progress) : Stream
    {
        public override bool CanRead => file.CanRead;
        public override bool CanSeek => file.CanSeek;
        public override bool CanWrite => file.CanWrite;
        public override long Length => file.Length;
        public override long Position { get => file.Position; set => Seek(value, SeekOrigin.Begin); }

        public override void Flush() { ct.ThrowIfCancellationRequested(); file.Flush(); }
        public override long Seek(long offset, SeekOrigin origin) { ct.ThrowIfCancellationRequested(); return file.Seek(offset, origin); }
        public override void SetLength(long value) { ct.ThrowIfCancellationRequested(); file.SetLength(value); }

        public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));
        public override int Read(Span<byte> buffer)
        {
            ct.ThrowIfCancellationRequested();
            return file.Read(buffer);
        }

        public override void Write(byte[] buffer, int offset, int count) => Write(buffer.AsSpan(offset, count));
        public override void Write(ReadOnlySpan<byte> buffer)
        {
            ct.ThrowIfCancellationRequested();
            file.Write(buffer);
            progress?.Invoke(file.Position);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) file.Dispose();
            base.Dispose(disposing);
        }
    }

    internal static void TryDelete(string path)
    {
        try
        {
            if (File.Exists(path)) File.Delete(path);
        }
        catch (IOException)
        {
        }
        catch (UnauthorizedAccessException)
        {
        }
    }
}
