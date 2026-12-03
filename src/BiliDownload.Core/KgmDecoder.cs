using System.Buffers.Binary;
using System.Security.Cryptography;

namespace BiliDownload.Core;

/// <summary>酷狗 KGM、KGMA 和 VPR 加密版本 3（密钥槽 1）解密。</summary>
public static class KgmDecoder
{
    public const string InvalidMessage = "酷狗 KGM/VPR 文件已损坏或音频格式无法识别。";
    public const string DatabaseKeyMessage = "酷狗 KGM/VPR v5 需要客户端数据库中的密钥，暂不支持离线解锁。";

    private const int HeaderSize = 0x3C;
    private static readonly byte[] KgmMagic = Convert.FromHexString("7CD532EB86027F4BA8AFA68E0FFF9914");
    private static readonly byte[] VprMagic = Convert.FromHexString("0528BC96E9E45A4391AABDD07AF53631");
    private static readonly byte[] SlotKey = [0x6C, 0x2C, 0x2F, 0x27];
    private static readonly byte[] VprMaskDiff =
    [
        0x25, 0xDF, 0xE8, 0xA6, 0x75, 0x1E, 0x75, 0x0E,
        0x2F, 0x80, 0xF3, 0x2D, 0xB8, 0xB6, 0xE3, 0x11,
        0x00
    ];

    public static bool IsKgmName(string? fileName) =>
        Path.GetExtension(fileName)?.ToLowerInvariant() is ".kgm" or ".kgma" or ".vpr";

    public static bool HasMagic(ReadOnlySpan<byte> head) => head.StartsWith(KgmMagic) || head.StartsWith(VprMagic);

    public static DecodedAudio Decode(Stream input, Stream output)
    {
        using var bufferedInput = EncryptedAudio.BufferUnseekable(input);
        input = bufferedInput ?? input;
        input.Position = 0;
        Span<byte> header = stackalloc byte[HeaderSize];
        if (input.ReadAtLeast(header, header.Length, false) != header.Length || !HasMagic(header))
            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        var version = BinaryPrimitives.ReadUInt32LittleEndian(header[0x14..]);
        if (version != 3)
        {
            var message = version == 5 ? DatabaseKeyMessage : $"暂不支持酷狗 KGM/VPR 加密版本 {version}。";
            throw new BiliException(message, BiliErrorKind.Unknown);
        }

        var slot = BinaryPrimitives.ReadUInt32LittleEndian(header[0x18..]);
        if (slot != 1) throw new BiliException($"暂不支持酷狗 KGM/VPR 密钥槽 {slot}。", BiliErrorKind.Unknown);

        var audioStart = BinaryPrimitives.ReadUInt32LittleEndian(header[0x10..]);
        if (audioStart < HeaderSize || audioStart >= input.Length)
            throw new BiliException(InvalidMessage, BiliErrorKind.Unknown);

        // Unlock Music CLI's v3 cipher uses a reordered MD5 digest for each of its two tables.
        var isVpr = header.StartsWith(VprMagic);
        var slotMask = KugouDigest(SlotKey, 16);
        var fileMask = KugouDigest(header[0x2C..], 17);
        fileMask[16] = 0x6B;

        input.Position = audioStart;
        var length = input.Length - audioStart;
        var extension = EncryptedAudio.CopyAudio(input, output, length, InvalidMessage, (chunk, offset) =>
        {
            for (var index = 0; index < chunk.Length; index++)
            {
                var position = offset + index;
                var value = chunk[index] ^ fileMask[(int)(position % fileMask.Length)];
                value ^= value << 4;
                value ^= slotMask[(int)(position % slotMask.Length)];
                var plain = value ^ position ^ (position >> 8) ^ (position >> 16) ^ (position >> 24);
                if (isVpr) plain ^= VprMaskDiff[(int)(position % VprMaskDiff.Length)];
                chunk[index] = (byte)plain;
            }
        }, requireAudioHeader: true);
        return EncryptedAudio.AudioResult(extension!, length);
    }

    private static byte[] KugouDigest(ReadOnlySpan<byte> key, int length)
    {
        Span<byte> digest = stackalloc byte[16];
        MD5.HashData(key, digest);
        var mask = new byte[length];
        for (var offset = 0; offset < digest.Length; offset += 2)
            digest.Slice(14 - offset, 2).CopyTo(mask.AsSpan(offset));
        return mask;
    }
}
