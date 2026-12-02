using System.Globalization;
using System.Text;

namespace BiliDownload.Core;

/// <summary>酷我音乐 .kwm 文件解密。算法来源：docs/netease-research.md §B.5。</summary>
public static class KwmDecoder
{
    /// <summary>非法 KWM 文件提示。</summary>
    public const string InvalidMessage = "不是有效的 KWM 文件。";

    private static readonly byte[] Magic1 = Encoding.ASCII.GetBytes("yeelion-kuwo-tme");
    private static readonly byte[] Magic2 = BuildMagic2();
    private static readonly byte[] PredefinedKey = Encoding.ASCII.GetBytes("MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk");

    /// <summary>文件头是否为 KWM 魔数。</summary>
    public static bool IsKwm(ReadOnlySpan<byte> head) =>
        head.Length >= 16 && (head[..16].SequenceEqual(Magic1) || head[..16].SequenceEqual(Magic2));

    /// <summary>解密 KWM 文件，输出明文音频；非 KWM 但属于明文 AAC 时直接原样输出。</summary>
    public static DecodedAudio Decode(Stream input, Stream output)
    {
        var file = EncryptedAudio.ReadAllBytes(input);
        if (file.Length < 16) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        if (!IsKwm(file))
        {
            // 部分 .kwm 实际是明文 AAC，按原样输出。
            var aacSniff = NcmDecoder.SniffExtension(file.AsSpan(0, Math.Min(file.Length, 16)));
            if (aacSniff == ".aac")
            {
                output.Write(file);
                return new DecodedAudio(".aac", "AAC", 0, file.Length, new MusicTags(""), null, "");
            }

            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);
        }

        if (file.Length < 0x400) throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        var fileKey = file.AsSpan(0x18, 8);
        ulong keyValue = 0;
        for (var i = 7; i >= 0; i--) keyValue = (keyValue << 8) | fileKey[i];
        var keyText = keyValue.ToString(CultureInfo.InvariantCulture);
        var keyMask = new byte[32];
        if (keyText.Length > 32)
        {
            for (var i = 0; i < 32; i++) keyMask[i] = (byte)(PredefinedKey[i] ^ keyText[i]);
        }
        else
        {
            var builder = new StringBuilder(32);
            while (builder.Length < 32) builder.Append(keyText);
            for (var i = 0; i < 32; i++) keyMask[i] = (byte)(PredefinedKey[i] ^ builder[i]);
        }

        var audio = file.AsSpan(0x400).ToArray();
        for (var i = 0; i < audio.Length; i++) audio[i] ^= keyMask[i % 32];

        var extension = NcmDecoder.SniffExtension(audio.AsSpan(0, Math.Min(audio.Length, 16))) ?? ".mp3";
        output.Write(audio);
        return new DecodedAudio(extension, NcmDecoder.CodecFromExtension(extension), 0, audio.Length,
            new MusicTags(""), null, "");
    }

    private static byte[] BuildMagic2()
    {
        var magic = new byte[16];
        Encoding.ASCII.GetBytes("yeelion-kuwo").CopyTo(magic, 0);
        return magic;
    }
}
