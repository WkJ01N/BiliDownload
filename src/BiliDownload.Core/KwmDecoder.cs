using System.Buffers.Binary;
using System.Globalization;
using System.Text;

namespace BiliDownload.Core;

/// <summary>酷我音乐 .kwm 文件解密。算法来源：docs/netease-research.md §B.5。</summary>
public static class KwmDecoder
{
    /// <summary>非法 KWM 文件提示。</summary>
    public const string InvalidMessage = "不是有效的 KWM 文件。";
    private const int HeaderSize = 0x400;

    private static readonly byte[] Magic1 = Encoding.ASCII.GetBytes("yeelion-kuwo-tme");
    private static readonly byte[] Magic2 = BuildMagic2();
    private static readonly byte[] PredefinedKey = Encoding.ASCII.GetBytes("MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk");

    /// <summary>文件头是否为 KWM 魔数。</summary>
    public static bool IsKwm(ReadOnlySpan<byte> head) =>
        head.Length >= 16 && (head[..16].SequenceEqual(Magic1) || head[..16].SequenceEqual(Magic2));

    /// <summary>解密 KWM 文件，输出明文音频；非 KWM 但属于明文 AAC 时直接原样输出。</summary>
    public static DecodedAudio Decode(Stream input, Stream output)
    {
        using var bufferedInput = EncryptedAudio.BufferUnseekable(input);
        input = bufferedInput ?? input;
        input.Position = 0;
        Span<byte> head = stackalloc byte[16];
        if (input.ReadAtLeast(head, head.Length, false) != head.Length)
            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        if (!IsKwm(head))
        {
            if (NcmDecoder.SniffExtension(head) != ".aac")
                throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

            input.Position = 0;
            var length = input.Length;
            EncryptedAudio.CopyAudio(input, output, length, InvalidMessage);
            return EncryptedAudio.AudioResult(".aac", length);
        }

        if (input.Length <= HeaderSize) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);
        input.Position = 0x18;
        Span<byte> fileKey = stackalloc byte[8];
        if (input.ReadAtLeast(fileKey, fileKey.Length, false) != fileKey.Length)
            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);
        var keyValue = BinaryPrimitives.ReadUInt64LittleEndian(fileKey);
        var keyText = keyValue.ToString(CultureInfo.InvariantCulture);
        var keyMask = new byte[32];
        for (var i = 0; i < keyMask.Length; i++) keyMask[i] = (byte)(PredefinedKey[i] ^ keyText[i % keyText.Length]);

        input.Position = HeaderSize;
        var audioLength = input.Length - HeaderSize;
        var extension = EncryptedAudio.CopyAudio(input, output, audioLength, InvalidMessage,
            (chunk, offset) =>
            {
                for (var i = 0; i < chunk.Length; i++) chunk[i] ^= keyMask[(int)((offset + i) % keyMask.Length)];
            }) ?? ".mp3";
        return EncryptedAudio.AudioResult(extension, audioLength);
    }

    private static byte[] BuildMagic2()
    {
        var magic = new byte[16];
        Encoding.ASCII.GetBytes("yeelion-kuwo").CopyTo(magic, 0);
        return magic;
    }
}
