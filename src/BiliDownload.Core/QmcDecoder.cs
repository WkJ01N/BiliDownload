using System.Buffers.Binary;
using System.Text;

namespace BiliDownload.Core;

/// <summary>
/// QQ 音乐 QMCv1 和带内嵌密钥的 QMCv2 解密。算法来源：docs/netease-research.md §B.2–B.3。
/// </summary>
public static class QmcDecoder
{
    public const string InvalidMessage = "无法解锁 QQ 音乐加密文件。文件可能已损坏或密钥无效。";

    private const int FirstSegmentSize = 0x80;
    private const int SegmentSize = 5120;
    private const int MaxQTagSize = 64 * 1024;
    private const int LegacyKeySizeLimit = 0x400;
    private const uint TeaDelta = 0x9E3779B9;
    private const int TeaCycles = 16;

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
    private static ReadOnlySpan<byte> EncV2Prefix => "QQMusic EncV2,Key:"u8;
    private static ReadOnlySpan<byte> EncV2MixKey1 => "386ZJY!@#*$%^&)("u8;
    private static ReadOnlySpan<byte> EncV2MixKey2 => "**#!(#$%&^a1cZ,T"u8;
    private static ReadOnlySpan<byte> SimpleKey => [0x69, 0x56, 0x46, 0x38, 0x2B, 0x20, 0x15, 0x0B];

    /// <summary>文件名是否属于 QMC 家族。</summary>
    public static bool IsQmcName(string? fileName)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return false;
        var extension = Path.GetExtension(fileName).ToLowerInvariant();
        return extension.StartsWith(".qmc", StringComparison.Ordinal)
               || extension.StartsWith(".bkc", StringComparison.Ordinal)
               || IsKeyedExtension(extension)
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
    public static void ApplyStaticCipher(Span<byte> audio) => ApplyStaticCipher(audio, 0);

    public static void ApplyStaticCipher(Span<byte> audio, long offset)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(offset);
        for (var i = 0; i < audio.Length; i++) audio[i] ^= StaticMask(offset + i);
    }

    /// <summary>QMCv2 Map 流密码（异或流，加解密相同）。</summary>
    public static void ApplyMapCipher(Span<byte> audio, ReadOnlySpan<byte> key) => ApplyMapCipher(audio, key, 0);

    public static void ApplyMapCipher(Span<byte> audio, ReadOnlySpan<byte> key, long offset)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(offset);
        if (key.Length == 0) throw new ArgumentException("QMC 密钥不能为空", nameof(key));
        for (var i = 0; i < audio.Length; i++)
        {
            var position = offset + i;
            if (position > 0x7FFF) position %= 0x7FFF;
            var index = (int)((position * position + 71214) % key.Length);
            var shift = ((index & 7) + 4) % 8;
            audio[i] ^= (byte)(((key[index] << shift) | (key[index] >> shift)) & 0xFF);
        }
    }

    /// <summary>QMCv2 RC4 分段流密码（异或流，加解密相同）。</summary>
    public static void ApplyRc4Cipher(Span<byte> audio, ReadOnlySpan<byte> key) => ApplyRc4Cipher(audio, key, 0);

    public static void ApplyRc4Cipher(Span<byte> audio, ReadOnlySpan<byte> key, long offset)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(offset);
        if (key.Length == 0) throw new ArgumentException("QMC 密钥不能为空", nameof(key));
        new Rc4Cipher(key.ToArray()).Apply(audio, offset);
    }

    /// <summary>由尾部 Base64 文本派生 QMCv2 密钥，包含 EncV2 封装。</summary>
    public static byte[] DeriveKey(string keyText)
    {
        if (string.IsNullOrWhiteSpace(keyText)) throw Invalid();
        try
        {
            var raw = Convert.FromBase64String(keyText.Trim().TrimEnd('\0'));
            if (raw.AsSpan().StartsWith(EncV2Prefix))
            {
                var firstLayer = DecryptTencentTea(raw.AsSpan(EncV2Prefix.Length), EncV2MixKey1);
                var innerKey = DecryptTencentTea(firstLayer, EncV2MixKey2);
                raw = Convert.FromBase64String(Encoding.ASCII.GetString(innerKey).TrimEnd('\0'));
            }

            const int prefixLength = 8;
            if (raw.Length < prefixLength + 16) throw Invalid();
            var prefix = raw.AsSpan(0, prefixLength);
            Span<byte> teaKey = stackalloc byte[16];
            for (var i = 0; i < prefixLength; i++)
            {
                teaKey[i * 2] = SimpleKey[i];
                teaKey[i * 2 + 1] = prefix[i];
            }

            var suffix = DecryptTencentTea(raw.AsSpan(prefixLength), teaKey);
            suffix.CopyTo(raw.AsSpan(prefixLength));
            return raw.AsSpan(0, prefixLength + suffix.Length).ToArray();
        }
        catch (FormatException)
        {
            throw Invalid();
        }
    }

    /// <summary>解密 QMC 文件，输出明文音频。</summary>
    public static DecodedAudio Decode(Stream input, Stream output, string? fileName)
    {
        using var bufferedInput = EncryptedAudio.BufferUnseekable(input);
        input = bufferedInput ?? input;
        var extension = Path.GetExtension(fileName ?? "").ToLowerInvariant();
        if (extension == ".mflach") throw KeyUnavailable();
        var (audioLength, key) = ReadFooter(input, IsKeyedExtension(extension));
        EncryptedAudio.AudioTransform transform = key switch
        {
            null => ApplyStaticCipher,
            { Length: > 300 } => new Rc4Cipher(key).Apply,
            _ => (chunk, offset) => ApplyMapCipher(chunk, key, offset)
        };

        input.Position = 0;
        var audioExtension = EncryptedAudio.CopyAudio(input, output, audioLength, InvalidMessage,
            transform, requireAudioHeader: key is not null) ?? EncryptedAudio.ExtensionFromName(fileName, ".mp3");
        return EncryptedAudio.AudioResult(audioExtension, audioLength);
    }

    private static (long AudioLength, byte[]? Key) ReadFooter(Stream input, bool requiresKey)
    {
        var length = input.Length;
        if (length < 16) throw Invalid();
        Span<byte> footer = stackalloc byte[8];
        input.Position = length - footer.Length;
        if (input.ReadAtLeast(footer, footer.Length, false) != footer.Length) throw Invalid();

        var marker = footer[4..];
        if (marker.SequenceEqual("STag"u8)) throw KeyUnavailable();

        var hasQTag = marker.SequenceEqual("QTag"u8);
        var footerSize = hasQTag ? 8 : 4;
        var keySize = hasQTag
            ? BinaryPrimitives.ReadUInt32BigEndian(footer)
            : BinaryPrimitives.ReadUInt32LittleEndian(marker);
        if (!hasQTag && (keySize == 0 || keySize >= LegacyKeySizeLimit))
        {
            if (requiresKey) throw Invalid();
            return (length, null);
        }

        var audioLength = length - footerSize - keySize;
        if (keySize is 0 or > MaxQTagSize || audioLength <= 0) throw Invalid();

        var keyText = new byte[(int)keySize];
        input.Position = audioLength;
        if (input.ReadAtLeast(keyText, keyText.Length, false) != keyText.Length) throw Invalid();

        var keyEnd = hasQTag ? keyText.AsSpan().IndexOf((byte)',') : keyText.Length;
        if (keyEnd <= 0) throw Invalid();
        return (audioLength, DeriveKey(Encoding.ASCII.GetString(keyText, 0, keyEnd)));
    }

    private static bool IsKeyedExtension(string extension) =>
        extension is ".mflac" or ".mflac0" or ".mgg" or ".mgg0" or ".mgg1" or ".mggl";

    // Tencent TEA chains the current ciphertext with the previous decrypted intermediate block.
    private static byte[] DecryptTencentTea(ReadOnlySpan<byte> input, ReadOnlySpan<byte> key)
    {
        if (input.Length < 16 || input.Length % 8 != 0) throw Invalid();

        var key0 = BinaryPrimitives.ReadUInt32BigEndian(key);
        var key1 = BinaryPrimitives.ReadUInt32BigEndian(key[4..]);
        var key2 = BinaryPrimitives.ReadUInt32BigEndian(key[8..]);
        var key3 = BinaryPrimitives.ReadUInt32BigEndian(key[12..]);
        var plain = new byte[input.Length];
        ulong previousCiphertext = 0;
        ulong previousMixed = 0;
        for (var offset = 0; offset < input.Length; offset += 8)
        {
            var ciphertext = BinaryPrimitives.ReadUInt64BigEndian(input[offset..]);
            var mixed = DecryptTeaBlock(ciphertext ^ previousMixed, key0, key1, key2, key3);
            BinaryPrimitives.WriteUInt64BigEndian(plain.AsSpan(offset), mixed ^ previousCiphertext);
            previousCiphertext = ciphertext;
            previousMixed = mixed;
        }

        var bodyStart = 1 + (plain[0] & 7) + 2;
        var bodyEnd = plain.Length - 7;
        if (bodyStart > bodyEnd || plain.AsSpan(bodyEnd).IndexOfAnyExcept((byte)0) >= 0) throw Invalid();
        return plain.AsSpan(bodyStart, bodyEnd - bodyStart).ToArray();
    }

    private static ulong DecryptTeaBlock(ulong block, uint key0, uint key1, uint key2, uint key3)
    {
        unchecked
        {
            var left = (uint)(block >> 32);
            var right = (uint)block;
            var sum = TeaDelta * TeaCycles;
            for (var cycle = 0; cycle < TeaCycles; cycle++)
            {
                right -= ((left << 4) + key2) ^ (left + sum) ^ ((left >> 5) + key3);
                left -= ((right << 4) + key0) ^ (right + sum) ^ ((right >> 5) + key1);
                sum -= TeaDelta;
            }
            return ((ulong)left << 32) | right;
        }
    }

    private sealed class Rc4Cipher
    {
        private readonly byte[] _key;
        private readonly byte[] _state;
        private readonly byte[] _scratch;
        private readonly uint _hash = 1;

        public Rc4Cipher(byte[] key)
        {
            _key = key;
            _state = new byte[key.Length];
            _scratch = new byte[key.Length];
            for (var i = 0; i < key.Length; i++) _state[i] = unchecked((byte)i);

            var j = 0;
            for (var i = 0; i < key.Length; i++)
            {
                j = (_state[i] + j + key[i]) % key.Length;
                (_state[i], _state[j]) = (_state[j], _state[i]);
            }

            foreach (var value in key)
            {
                if (value == 0) continue;
                var next = unchecked(_hash * value);
                if (next <= _hash) break;
                _hash = next;
            }
        }

        public void Apply(Span<byte> audio, long offset)
        {
            if (offset < FirstSegmentSize)
            {
                var firstLength = Math.Min(audio.Length, FirstSegmentSize - (int)offset);
                for (var i = 0; i < firstLength; i++)
                {
                    var index = GetSegmentKey(offset + i);
                    if (index >= 0) audio[i] ^= _key[index];
                }
                audio = audio[firstLength..];
                offset += firstLength;
            }

            while (!audio.IsEmpty)
            {
                var withinSegment = (int)(offset % SegmentSize);
                var length = Math.Min(audio.Length, SegmentSize - withinSegment);
                var skip = withinSegment + Math.Max(0, GetSegmentKey(offset / SegmentSize));
                ApplySegment(audio[..length], skip);
                audio = audio[length..];
                offset += length;
            }
        }

        private void ApplySegment(Span<byte> audio, int skip)
        {
            _state.CopyTo(_scratch, 0);
            var j = 0;
            var k = 0;
            var length = _scratch.Length;
            for (var i = -skip; i < audio.Length; i++)
            {
                j = (j + 1) % length;
                k = (_scratch[j] + k) % length;
                (_scratch[j], _scratch[k]) = (_scratch[k], _scratch[j]);
                if (i >= 0) audio[i] ^= _scratch[(_scratch[j] + _scratch[k]) % length];
            }
        }

        private int GetSegmentKey(long id)
        {
            var seed = _key[(int)(id % _key.Length)];
            if (seed == 0) return -1;
            var index = (long)(_hash / ((id + 1.0) * seed) * 100);
            return (int)(index % _key.Length);
        }
    }

    private static BiliException Invalid() => new(InvalidMessage, BiliErrorKind.Unknown);

    private static BiliException KeyUnavailable() => new(EncryptedAudio.QmcKeyUnavailableMessage, BiliErrorKind.Unknown);

    private static byte[] ParseHex(string text) => Convert.FromHexString(text.Replace(" ", ""));
}
