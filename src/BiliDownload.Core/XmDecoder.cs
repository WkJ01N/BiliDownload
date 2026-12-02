using System.Text;

namespace BiliDownload.Core;

/// <summary>虾米音乐 .xm 文件解密。算法来源：docs/netease-research.md §B.6。</summary>
public static class XmDecoder
{
    /// <summary>非法或未知类型的 XM 文件提示。</summary>
    public const string InvalidMessage = "无法识别的 XM 加密音频文件。";

    private static readonly byte[] Magic1 = Encoding.ASCII.GetBytes("ifmt");
    private static readonly byte[] Magic2 = [0xFE, 0xFE, 0xFE, 0xFE];

    /// <summary>文件头是否为 XM 魔数。</summary>
    public static bool IsXm(ReadOnlySpan<byte> head) =>
        head.Length >= 12 && head[..4].SequenceEqual(Magic1) && head[8..12].SequenceEqual(Magic2);

    /// <summary>解密 XM 文件，输出明文音频。</summary>
    public static DecodedAudio Decode(Stream input, Stream output)
    {
        var file = EncryptedAudio.ReadAllBytes(input);
        if (!IsXm(file)) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        var typeText = Encoding.ASCII.GetString(file, 4, 4);
        var extension = typeText switch
        {
            " WAV" => ".wav",
            "FLAC" => ".flac",
            " MP3" => ".mp3",
            " A4M" => ".m4a",
            _ => throw new BiliException(InvalidMessage, BiliErrorKind.Unknown)
        };

        var key = file[0x0F];
        var dataOffset = file[0x0C] | file[0x0D] << 8 | file[0x0E] << 16;
        var audio = file.AsSpan(0x10).ToArray();
        if (dataOffset < 0 || dataOffset > audio.Length) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);
        for (var current = dataOffset; current < audio.Length; current++)
        {
            audio[current] = (byte)((audio[current] - key) ^ 0xFF);
        }

        output.Write(audio);
        return new DecodedAudio(extension, NcmDecoder.CodecFromExtension(extension), 0, audio.Length,
            new MusicTags(""), null, "");
    }
}
