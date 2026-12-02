using System.Text;

namespace BiliDownload.Core;

/// <summary>
/// QQ 音乐 .qmc*/.tkm/.bkc*/QQ 十六进制扩展名 解密（QMCv1 静态密码）。
/// 算法来源：docs/netease-research.md §B.2。带 QTag/尾部 key 及 QMCv2 EncV2（TEA 派生）的文件暂不支持，会给出明确提示。
/// </summary>
public static class QmcDecoder
{
    private const byte FirstSegmentSize = 0x80;
    private const int SegmentSize = 5120;

    private const string StaticCipherBoxHex =
        "77 48 32 73 DE F2 C0 C8 95 EC 30 B2 51 C3 E1 A0 9E E6 9D CF FA 7F 14 D1 CE B8 DC C3 4A 67 93 D6 " +
        "28 C2 91 70 CA 8D A2 A4 F0 08 61 90 7E 6F A2 E0 EB AE 3E B6 67 C7 92 F4 91 B5 F6 6C 5E 84 40 F7 " +
        "F3 1B 02 7F D5 AB 41 89 28 F4 25 CC 52 11 AD 43 68 A6 41 8B 84 B5 FF 2C 92 4A 26 D8 47 6A 7C 95 " +
        "61 CC E6 CB BB 3F 47 58 89 75 C3 75 A1 D9 AF CC 08 73 17 DC AA 9A A2 16 41 D8 A2 06 C6 8B FC 66 " +
        "34 9F CF 18 23 A0 0A 74 E7 2B 27 70 92 E9 AF 37 E6 8C A7 BC 62 65 9C C2 08 C9 88 B3 F3 43 AC 74 " +
        "2C 0F D4 AF A1 C3 01 64 95 4E 48 9F F4 35 78 95 7A 39 D6 6A A0 6D 40 E8 4F A8 EF 11 1D F3 1B 3F " +
        "3F 07 DD 6F 5B 19 30 19 FB EF 0E 37 F0 0E CD 16 49 FE 53 47 13 1A BD A4 F1 40 19 60 0E ED 68 09 " +
        "06 5F 4D CF 3D 1A FE 20 77 E4 D9 DA F9 A4 2B 76 1C 71 DB 00 BC FD 0C 6C A5 47 F7 F6 00 79 4A 11";

    private static readonly byte[] StaticCipherBox = ParseHex(StaticCipherBoxHex);
    private static readonly byte[] EncV2Prefix = Encoding.ASCII.GetBytes("QQMusic EncV2,Key:");

    /// <summary>文件名是否属于 QMC 家族。</summary>
    public static bool IsQmcName(string? fileName)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return false;
        var name = Path.GetFileName(fileName).ToLowerInvariant();
        var extension = Path.GetExtension(name);
        return extension.StartsWith(".qmc", StringComparison.Ordinal)
               || extension.StartsWith(".bkc", StringComparison.Ordinal)
               || extension is ".tkm"
               || extension is ".666c6163" or ".6d7033" or ".6f6767" or ".6d3461" or ".776176";
    }

    /// <summary>QMCv1 静态密码 mask（测试 KAT 用）。</summary>
    public static byte StaticMask(long offset)
    {
        if (offset > 0x7FFF) offset %= 0x7FFF;
        var index = (int)((offset * offset + 27) & 0xFF);
        return StaticCipherBox[index];
    }

    /// <summary>QMCv1 静态密码为异或流，加密与解密相同。</summary>
    public static void ApplyStaticCipher(Span<byte> audio)
    {
        for (var i = 0; i < audio.Length; i++) audio[i] ^= StaticMask(i);
    }

    /// <summary>QMCv2 Map 流密码（异或流，加解密相同）。</summary>
    public static void ApplyMapCipher(Span<byte> audio, ReadOnlySpan<byte> key)
    {
        if (key.Length == 0) throw new ArgumentException("QMC 密钥不能为空", nameof(key));
        for (var i = 0; i < audio.Length; i++)
        {
            var offset = (long)i;
            if (offset > 0x7FFF) offset %= 0x7FFF;
            var index = (int)((offset * offset + 71214) % key.Length);
            audio[i] ^= Rotate(key[index], index & 7);
        }
    }

    /// <summary>QMCv2 RC4 分段流密码（异或流，加解密相同）。</summary>
    public static void ApplyRc4Cipher(Span<byte> audio, ReadOnlySpan<byte> key)
    {
        if (key.Length == 0) throw new ArgumentException("QMC 密钥不能为空", nameof(key));
        var length = key.Length;
        var state = new byte[length];
        for (var i = 0; i < length; i++) state[i] = (byte)i;
        var j = 0;
        for (var i = 0; i < length; i++)
        {
            j = (state[i] + j + key[i % length]) % length;
            (state[i], state[j]) = (state[j], state[i]);
        }

        var hash = 1u;
        for (var i = 0; i < length; i++)
        {
            var value = key[i];
            if (value == 0) continue;
            var next = (uint)((hash * (ulong)value) & 0xFFFFFFFF);
            if (next == 0 || next <= hash) break;
            hash = next;
        }

        var first = Math.Min(audio.Length, (int)FirstSegmentSize);
        var offset = 0;
        for (var i = 0; i < first; i++) audio[i] ^= key[GetSegmentKey(key, hash, offset + i)];
        if (first >= audio.Length) return;

        offset = first;
        var segment = offset / SegmentSize;
        var skip = offset % SegmentSize + GetSegmentKey(key, hash, segment);
        var scratch = (byte[])state.Clone();
        var sj = 0;
        var sk = 0;
        var outputIndex = first;
        for (var step = -skip; step < audio.Length - first; step++)
        {
            sj = (sj + 1) % length;
            sk = (scratch[sj] + sk) % length;
            (scratch[sk], scratch[sj]) = (scratch[sj], scratch[sk]);
            if (step >= 0) audio[outputIndex++] ^= scratch[(scratch[sj] + scratch[sk]) % length];
        }
    }

    /// <summary>由尾部 key 文本派生密钥（base64；EncV2 前缀暂不支持）。</summary>
    public static byte[] DeriveKey(string keyText)
    {
        if (string.IsNullOrWhiteSpace(keyText))
            throw new BiliException(EncryptedAudio.UnsupportedMessage, BiliErrorKind.Unknown);
        byte[] raw;
        try
        {
            raw = Convert.FromBase64String(keyText.Trim());
        }
        catch (FormatException)
        {
            throw new BiliException(EncryptedAudio.UnsupportedMessage, BiliErrorKind.Unknown);
        }

        if (raw.Length >= EncV2Prefix.Length && raw.AsSpan(0, EncV2Prefix.Length).SequenceEqual(EncV2Prefix))
            throw new BiliException(EncryptedAudio.QmcV2UnsupportedMessage, BiliErrorKind.Unknown);
        if (raw.Length < 16)
            throw new BiliException(EncryptedAudio.UnsupportedMessage, BiliErrorKind.Unknown);
        return raw;
    }

    /// <summary>解密 QMC 文件，输出明文音频。</summary>
    public static DecodedAudio Decode(Stream input, Stream output, string? fileName)
    {
        var file = EncryptedAudio.ReadAllBytes(input);
        if (file.Length < 16)
            throw new BiliException(EncryptedAudio.UnsupportedMessage, BiliErrorKind.Unknown);

        var name = Path.GetFileName(fileName ?? "").ToLowerInvariant();
        var tailText = file.Length >= 4 ? Encoding.ASCII.GetString(file, file.Length - 4, 4) : "";

        if (tailText == "STag")
        {
            // 只有 STag 没有密钥，属于不支持的新格式。
            throw new BiliException(EncryptedAudio.UnsupportedMessage, BiliErrorKind.Unknown);
        }

        if (tailText == "QTag")
        {
            // QTag 尾部密钥必须经过 QmcDeriveKey（TEA）派生，属于暂未实现的 QMCv2 能力。
            throw new BiliException(EncryptedAudio.QmcV2UnsupportedMessage, BiliErrorKind.Unknown);
        }

        var keySize = ReadUInt32LittleEndian(file, file.Length - 4);
        if (keySize is > 0 and < 0x400)
        {
            // 老式尾部 key 同样需要 QmcDeriveKey（TEA）派生；与 QTag 一样明确提示而不是输出错误音频。
            throw new BiliException(EncryptedAudio.QmcV2UnsupportedMessage, BiliErrorKind.Unknown);
        }

        // 无尾部密钥：整文件按 QMCv1 静态密码异或（offset 从 0 开始）。
        var audio = file.AsSpan().ToArray();
        ApplyStaticCipher(audio);

        var extension = NcmDecoder.SniffExtension(audio.AsSpan(0, Math.Min(audio.Length, 16)))
                        ?? EncryptedAudio.ExtensionFromName(name, ".mp3");
        output.Write(audio);
        return new DecodedAudio(extension, NcmDecoder.CodecFromExtension(extension), 0, audio.Length,
            new MusicTags(""), null, "");
    }

    private static byte Rotate(byte value, int bits)
    {
        var shift = (bits + 4) % 8;
        return shift == 0 ? value : (byte)(((value << shift) | (value >> (8 - shift))) & 0xFF);
    }

    private static int GetSegmentKey(ReadOnlySpan<byte> key, uint hash, long id)
    {
        var seed = key[(int)(id % key.Length)];
        var denominator = (double)(id + 1) * seed;
        if (denominator == 0) return 0;
        var index = (long)(hash / denominator * 100);
        return (int)(index % key.Length);
    }

    private static uint ReadUInt32LittleEndian(byte[] buffer, int offset) =>
        (uint)(buffer[offset] | buffer[offset + 1] << 8 | buffer[offset + 2] << 16 | buffer[offset + 3] << 24);

    private static uint ReadUInt32BigEndian(byte[] buffer, int offset) =>
        (uint)(buffer[offset] << 24 | buffer[offset + 1] << 16 | buffer[offset + 2] << 8 | buffer[offset + 3]);

    private static byte[] ParseHex(string text) => Convert.FromHexString(text.Replace(" ", ""));
}
