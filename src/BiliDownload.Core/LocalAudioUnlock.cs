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
}

/// <summary>本地加密音频文件批量解锁（离线，不需要登录）。</summary>
public static class LocalAudioUnlock
{
    private const int BufferSize = 64 * 1024;

    /// <summary>解锁一批本地加密音频文件到目标目录，并写入 NCM 元数据/封面标签。</summary>
    public static Task<LocalUnlockResult> UnlockAsync(IReadOnlyList<string> files, string directory,
        IProgress<LocalUnlockFileResult>? progress = null, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(files);
        ArgumentException.ThrowIfNullOrWhiteSpace(directory);
        return Task.Run(() => Unlock(files, directory, progress, ct), ct);
    }

    private static LocalUnlockResult Unlock(IReadOnlyList<string> files, string directory,
        IProgress<LocalUnlockFileResult>? progress, CancellationToken ct)
    {
        Directory.CreateDirectory(directory);
        var results = new List<LocalUnlockFileResult>(files.Count);
        foreach (var source in files)
        {
            ct.ThrowIfCancellationRequested();
            var result = UnlockOne(source, directory);
            results.Add(result);
            progress?.Report(result);
        }

        return new LocalUnlockResult(results);
    }

    private static LocalUnlockFileResult UnlockOne(string source, string directory)
    {
        var temporary = Path.Combine(directory, $".unlock-{Guid.NewGuid():N}.tmp");
        try
        {
            if (!File.Exists(source)) return new LocalUnlockFileResult(source, null, "文件不存在。");

            DecodedAudio decoded;
            using (var input = new FileStream(source, FileMode.Open, FileAccess.Read, FileShare.Read, BufferSize))
            using (var output = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None, BufferSize))
            {
                decoded = EncryptedAudio.Unlock(input, output, source);
            }

            var finalName = Path.GetFileNameWithoutExtension(source) + decoded.Extension;
            var outputPath = FileNaming.MoveUnique(temporary, directory, finalName);
            ApplyTags(outputPath, decoded);
            return new LocalUnlockFileResult(source, outputPath, null);
        }
        catch (BiliException exception)
        {
            return new LocalUnlockFileResult(source, null, exception.Message);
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

    private static void ApplyTags(string path, DecodedAudio decoded)
    {
        var tags = decoded.Tags;
        if (string.IsNullOrWhiteSpace(tags.Title) && string.IsNullOrWhiteSpace(tags.Artist)
            && string.IsNullOrWhiteSpace(tags.Album) && decoded.Cover is null) return;

        try
        {
            using var file = TagLib.File.Create(path);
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
        }
        catch (Exception exception) when (exception is not OperationCanceledException)
        {
            // 标签写入失败不影响音频解锁结果。
        }
    }

    private static void TryDelete(string path)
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
