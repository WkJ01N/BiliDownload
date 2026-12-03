namespace BiliDownload.Core;

/// <summary>解密后的音频信息。</summary>
public sealed record DecodedAudio(
    string Extension,
    string Codec,
    int Bitrate,
    long AudioBytes,
    MusicTags Tags,
    byte[]? Cover,
    string CoverMime);

/// <summary>加密音频解码器统一接口。</summary>
public interface IEncryptedAudioDecoder
{
    string Name { get; }

    bool CanDecode(string? fileName, ReadOnlySpan<byte> head);

    DecodedAudio Decode(Stream input, Stream output, string? fileName);
}

/// <summary>加密音频识别与解密入口。</summary>
public static class EncryptedAudio
{
    /// <summary>不支持的加密格式统一提示。</summary>
    public const string UnsupportedMessage = "暂不支持这种加密音频格式。";

    public const string QmcKeyUnavailableMessage = "暂不支持这种 QQ 音乐加密格式（缺少内嵌密钥）。";

    /// <summary>文件选择器可显示的扩展名，包含可以明确报告原因的已知格式。</summary>
    public static IReadOnlyList<string> SelectableExtensions { get; } = Array.AsReadOnly(new[]
    {
        ".ncm", ".uc", ".qmc", ".qmc0", ".qmc2", ".qmc3", ".qmc4", ".qmc6", ".qmc8", ".qmcflac", ".qmcogg",
        ".mflac", ".mflac0", ".mflach", ".mgg", ".mgg0", ".mgg1", ".mggl", ".tkm",
        ".bkc", ".bkcmp3", ".bkcm4a", ".bkcflac", ".bkcwav", ".bkcape", ".bkcogg", ".bkcwma",
        ".666c6163", ".6d7033", ".6f6767", ".6d3461", ".776176", ".kwm", ".xm",
        ".kgm", ".kgma", ".vpr"
    });

    private const int BufferSize = 80 * 1024;

    private static readonly IEncryptedAudioDecoder[] Decoders =
    [
        new NcmAudioDecoder(),
        new KgmAudioDecoder(),
        new QmcAudioDecoder(),
        new KwmAudioDecoder(),
        new XmAudioDecoder(),
        new UcAudioDecoder()
    ];

    /// <summary>是否为受支持的加密音频文件。</summary>
    public static bool IsEncrypted(string? fileName, ReadOnlySpan<byte> head)
    {
        foreach (var decoder in Decoders)
        {
            if (decoder.CanDecode(fileName, head)) return true;
        }

        return false;
    }

    /// <summary>解密加密音频；明文写入 <paramref name="output"/>。</summary>
    public static DecodedAudio Unlock(Stream input, Stream output, string? fileName)
    {
        ArgumentNullException.ThrowIfNull(input);
        ArgumentNullException.ThrowIfNull(output);
        if (!input.CanSeek) throw new ArgumentException("需要可定位的音频文件流。", nameof(input));

        var originalPosition = input.Position;
        Span<byte> head = stackalloc byte[16];
        var read = input.ReadAtLeast(head, head.Length, false);
        input.Position = originalPosition;
        var headSpan = head[..read];

        foreach (var decoder in Decoders)
        {
            if (!decoder.CanDecode(fileName, headSpan)) continue;
            return decoder.Decode(input, output, fileName);
        }

        var extension = Path.GetExtension(fileName)?.ToLowerInvariant();
        var message = extension switch
        {
            ".mflach" => QmcKeyUnavailableMessage,
            _ => UnsupportedMessage
        };
        throw new BiliException(message, BiliErrorKind.Unknown);
    }

    internal delegate void AudioTransform(Span<byte> buffer, long offset);

    internal static string? CopyAudio(Stream input, Stream output, long length, string invalidMessage,
        AudioTransform? transform = null, bool requireAudioHeader = false)
    {
        if (length <= 0) throw new BiliException(invalidMessage, BiliErrorKind.Unknown);

        var buffer = new byte[(int)Math.Min(length, BufferSize)];
        string? extension = null;
        for (var offset = 0L; offset < length;)
        {
            var chunk = buffer.AsSpan(0, (int)Math.Min(buffer.Length, length - offset));
            if (input.ReadAtLeast(chunk, chunk.Length, false) != chunk.Length)
                throw new BiliException(invalidMessage, BiliErrorKind.Unknown);

            transform?.Invoke(chunk, offset);
            if (offset == 0)
            {
                extension = NcmDecoder.SniffExtension(chunk[..Math.Min(chunk.Length, 16)]);
                if (requireAudioHeader && extension is null)
                    throw new BiliException(invalidMessage, BiliErrorKind.Unknown);
            }

            output.Write(chunk);
            offset += chunk.Length;
        }

        return extension;
    }

    internal static DecodedAudio AudioResult(string extension, long length) =>
        new(extension, NcmDecoder.CodecFromExtension(extension), 0, length, new MusicTags(""), null, "");

    // The file entry points are seekable. Keep direct decoder calls on nonseekable streams bounded too.
    internal static FileStream? BufferUnseekable(Stream input)
    {
        if (input.CanSeek) return null;

        var temporary = new FileStream(Path.Combine(Path.GetTempPath(), Path.GetRandomFileName()),
            FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None, BufferSize, FileOptions.DeleteOnClose);
        try
        {
            input.CopyTo(temporary, BufferSize);
            return temporary;
        }
        catch
        {
            temporary.Dispose();
            throw;
        }
    }

    internal static string ExtensionFromName(string? fileName, string fallback)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return fallback;
        var name = Path.GetFileName(fileName).ToLowerInvariant();
        return name switch
        {
            _ when name.EndsWith(".qmcflac", StringComparison.Ordinal) => ".flac",
            _ when name.EndsWith(".qmcogg", StringComparison.Ordinal) => ".ogg",
            _ when name.EndsWith(".qmc2", StringComparison.Ordinal) || name.EndsWith(".qmc4", StringComparison.Ordinal) ||
                   name.EndsWith(".qmc6", StringComparison.Ordinal) || name.EndsWith(".qmc8", StringComparison.Ordinal) => ".ogg",
            _ when name.EndsWith(".tkm", StringComparison.Ordinal) => ".m4a",
            _ when name.EndsWith(".bkcmp3", StringComparison.Ordinal) => ".mp3",
            _ when name.EndsWith(".bkcm4a", StringComparison.Ordinal) => ".m4a",
            _ when name.EndsWith(".bkcflac", StringComparison.Ordinal) => ".flac",
            _ when name.EndsWith(".bkcwav", StringComparison.Ordinal) => ".wav",
            _ when name.EndsWith(".bkcape", StringComparison.Ordinal) => ".ape",
            _ when name.EndsWith(".bkcogg", StringComparison.Ordinal) => ".ogg",
            _ when name.EndsWith(".bkcwma", StringComparison.Ordinal) => ".wma",
            _ when name.EndsWith(".666c6163", StringComparison.Ordinal) => ".flac",
            _ when name.EndsWith(".6d7033", StringComparison.Ordinal) => ".mp3",
            _ when name.EndsWith(".6f6767", StringComparison.Ordinal) => ".ogg",
            _ when name.EndsWith(".6d3461", StringComparison.Ordinal) => ".m4a",
            _ when name.EndsWith(".776176", StringComparison.Ordinal) => ".wav",
            _ => fallback
        };
    }

    private sealed class NcmAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "NCM";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) => NcmDecoder.IsNcm(head);

        public DecodedAudio Decode(Stream input, Stream output, string? fileName) => NcmDecoder.Decode(input, output);
    }

    private sealed class QmcAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "QMC";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) => QmcDecoder.IsQmcName(fileName);

        public DecodedAudio Decode(Stream input, Stream output, string? fileName)
        {
            var name = Path.GetFileName(fileName ?? "");
            return QmcDecoder.Decode(input, output, name);
        }
    }

    private sealed class KgmAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "KGM";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) =>
            KgmDecoder.HasMagic(head) || KgmDecoder.IsKgmName(fileName);

        public DecodedAudio Decode(Stream input, Stream output, string? fileName) => KgmDecoder.Decode(input, output);
    }

    private sealed class KwmAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "KWM";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) =>
            KwmDecoder.IsKwm(head) ||
            (string.Equals(Path.GetExtension(fileName), ".kwm", StringComparison.OrdinalIgnoreCase) &&
             NcmDecoder.SniffExtension(head) == ".aac");

        public DecodedAudio Decode(Stream input, Stream output, string? fileName) => KwmDecoder.Decode(input, output);
    }

    private sealed class XmAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "XM";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) => XmDecoder.IsXm(head);

        public DecodedAudio Decode(Stream input, Stream output, string? fileName) => XmDecoder.Decode(input, output);
    }

    private sealed class UcAudioDecoder : IEncryptedAudioDecoder
    {
        public string Name => "UC";

        public bool CanDecode(string? fileName, ReadOnlySpan<byte> head) =>
            string.Equals(Path.GetExtension(fileName), ".uc", StringComparison.OrdinalIgnoreCase);

        public DecodedAudio Decode(Stream input, Stream output, string? fileName) => UcDecoder.Decode(input, output);
    }
}
