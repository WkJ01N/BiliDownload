using System.Text;

namespace BiliDownload.Core;

/// <summary>虾米音乐 .xm 文件解密。算法来源：docs/netease-research.md §B.6。</summary>
public static class XmDecoder
{
    /// <summary>非法或未知类型的 XM 文件提示。</summary>
    public const string InvalidMessage = "无法识别的 XM 加密音频文件。";
    private const int HeaderSize = 0x10;

    private static readonly byte[] Magic1 = Encoding.ASCII.GetBytes("ifmt");
    private static readonly byte[] Magic2 = [0xFE, 0xFE, 0xFE, 0xFE];

    /// <summary>文件头是否为 XM 魔数。</summary>
    public static bool IsXm(ReadOnlySpan<byte> head) =>
        head.Length >= 12 && head[..4].SequenceEqual(Magic1) && head[8..12].SequenceEqual(Magic2);

    /// <summary>解密 XM 文件，输出明文音频。</summary>
    public static DecodedAudio Decode(Stream input, Stream output)
    {
        using var bufferedInput = EncryptedAudio.BufferUnseekable(input);
        input = bufferedInput ?? input;
        input.Position = 0;
        Span<byte> head = stackalloc byte[HeaderSize];
        if (input.ReadAtLeast(head, head.Length, false) != head.Length || !IsXm(head))
            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        var typeText = Encoding.ASCII.GetString(head[4..8]);
        var extension = typeText switch
        {
            " WAV" => ".wav",
            "FLAC" => ".flac",
            " MP3" => ".mp3",
            " A4M" => ".m4a",
            _ => throw new BiliException(InvalidMessage, BiliErrorKind.Unknown)
        };

        var key = head[0x0F];
        var dataOffset = head[0x0C] | head[0x0D] << 8 | head[0x0E] << 16;
        var audioLength = input.Length - HeaderSize;
        if (dataOffset > audioLength) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        EncryptedAudio.CopyAudio(input, output, audioLength, InvalidMessage,
            (chunk, offset) =>
            {
                var start = (int)Math.Clamp(dataOffset - offset, 0L, chunk.Length);
                for (var i = start; i < chunk.Length; i++) chunk[i] = unchecked((byte)((chunk[i] - key) ^ 0xFF));
            });
        return EncryptedAudio.AudioResult(extension, audioLength);
    }
}
