using System.Text;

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

/// <summary>加密音频识别与解密入口（NCM / QMC / KWM / XM）。</summary>
public static class EncryptedAudio
{
    /// <summary>不支持的加密格式统一提示。</summary>
    public const string UnsupportedMessage = "暂不支持这种加密音频格式。";

    /// <summary>QMCv2（TEA 派生密钥）暂不支持提示。</summary>
    public const string QmcV2UnsupportedMessage = "暂不支持这种加密音频格式（QMCv2）。";

    private static readonly IEncryptedAudioDecoder[] Decoders =
    [
        new NcmAudioDecoder(),
        new QmcAudioDecoder(),
        new KwmAudioDecoder(),
        new XmAudioDecoder()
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
        var head = new byte[16];
        var read = input.Read(head, 0, head.Length);
        input.Position = originalPosition;
        var headSpan = head.AsSpan(0, read);

        foreach (var decoder in Decoders)
        {
            if (!decoder.CanDecode(fileName, headSpan)) continue;
            input.Position = originalPosition;
            return decoder.Decode(input, output, fileName);
        }

        throw new BiliException(UnsupportedMessage, BiliErrorKind.Unknown);
    }

    /// <summary>将整个文件读入内存（解码器需要尾部/偏移信息时使用）。</summary>
    internal static byte[] ReadAllBytes(Stream input)
    {
        if (input.CanSeek) input.Position = 0;
        using var memory = new MemoryStream();
        input.CopyTo(memory);
        return memory.ToArray();
    }

    internal static string ExtensionFromName(string? fileName, string fallback)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return fallback;
        var name = Path.GetFileName(fileName).ToLowerInvariant();
        return name switch
        {
            _ when name.EndsWith(".qmcflac", StringComparison.Ordinal) => ".flac",
            _ when name.EndsWith(".qmcogg", StringComparison.Ordinal) => ".ogg",
            _ when name.EndsWith(".tkm", StringComparison.Ordinal) => ".m4a",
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
}
