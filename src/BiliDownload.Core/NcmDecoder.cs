using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace BiliDownload.Core;

/// <summary>网易云音乐 .ncm 本地文件解密。算法严格按 docs/netease-research.md §A 实现。</summary>
public static class NcmDecoder
{
    /// <summary>文件损坏或非 NCM 时的统一中文错误。</summary>
    public const string DamagedMessage = "无法解析这个 NCM 文件：文件可能损坏或格式不受支持。";

    private const string Magic = "CTENFDAM";
    private const string KeyPrefix = "neteasecloudmusic";
    private const string MetaPrefix = "163 key(Don't modify):";
    private const byte KeyXor = 0x64;
    private const byte MetaXor = 0x63;
    private const int KeyPrefixLength = 17;

    private static readonly byte[] CoreKey = Convert.FromHexString("687a4852416d736f356b496e62617857");
    private static readonly byte[] MetaKey = Convert.FromHexString("2331346C6A6B5F215C5D2630553C2728");
    private static readonly byte[] MetaPrefixBytes = Encoding.ASCII.GetBytes(MetaPrefix);
    private static readonly byte[] PngSignature = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];

    /// <summary>文件头是否为 NCM 魔数。</summary>
    public static bool IsNcm(ReadOnlySpan<byte> head) => head.Length >= 8 && head[..8].SequenceEqual("CTENFDAM"u8);

    /// <summary>解密 NCM，明文音频写入 <paramref name="output"/>，返回音频与元数据。</summary>
    public static DecodedAudio Decode(Stream input, Stream output)
    {
        try
        {
            return DecodeCore(input, output);
        }
        catch (EndOfStreamException)
        {
            throw Damaged();
        }
        catch (CryptographicException)
        {
            throw Damaged();
        }
        catch (FormatException)
        {
            throw Damaged();
        }
        catch (JsonException)
        {
            throw Damaged();
        }
        catch (ArgumentException)
        {
            throw Damaged();
        }
    }

    /// <summary>按 keyData 构建 256 字节 keyBox（KSA + 二次映射）。</summary>
    public static byte[] BuildKeyBox(ReadOnlySpan<byte> keyData)
    {
        if (keyData.Length == 0) throw Damaged();
        var box = new byte[256];
        for (var i = 0; i < 256; i++) box[i] = (byte)i;
        var j = 0;
        for (var i = 0; i < 256; i++)
        {
            j = (box[i] + j + keyData[i % keyData.Length]) & 0xFF;
            (box[i], box[j]) = (box[j], box[i]);
        }

        var result = new byte[256];
        for (var i = 0; i < 256; i++)
        {
            var ii = (i + 1) & 0xFF;
            var si = box[ii];
            var sj = box[(ii + si) & 0xFF];
            result[i] = box[(si + sj) & 0xFF];
        }

        return result;
    }

    /// <summary>AES-128-ECB + PKCS7 加密（测试 KAT 与 NCM 编码用）。</summary>
    public static byte[] EncryptEcb(ReadOnlySpan<byte> key, ReadOnlySpan<byte> data)
    {
        using var aes = Aes.Create();
        aes.Mode = CipherMode.ECB;
        aes.Padding = PaddingMode.PKCS7;
        aes.Key = key.ToArray();
        using var encryptor = aes.CreateEncryptor();
        return encryptor.TransformFinalBlock(data.ToArray(), 0, data.Length);
    }

    /// <summary>AES-128-ECB + PKCS7 解密（NCM 解码与测试用）。</summary>
    public static byte[] DecryptEcb(ReadOnlySpan<byte> key, ReadOnlySpan<byte> data)
    {
        using var aes = Aes.Create();
        aes.Mode = CipherMode.ECB;
        aes.Padding = PaddingMode.PKCS7;
        aes.Key = key.ToArray();
        using var decryptor = aes.CreateDecryptor();
        return decryptor.TransformFinalBlock(data.ToArray(), 0, data.Length);
    }

    /// <summary>
    /// 构造 NCM 文件（供测试做往返校验）。<paramref name="metadataJson"/> 为 null 时写入 0 长度的 meta 段。
    /// </summary>
    public static void EncryptNcm(Stream plainAudio, Stream output, ReadOnlySpan<byte> keyData,
        string? metadataJson = null, ReadOnlySpan<byte> cover = default, int coverFrameLength = 0, byte coverVersion = 1)
    {
        if (keyData.Length == 0) throw new ArgumentException("keyData 不能为空", nameof(keyData));

        output.Write("CTENFDAM"u8);
        output.WriteByte(0x01);
        output.WriteByte(0x70);

        var keyPlain = new byte[KeyPrefixLength + keyData.Length];
        Encoding.ASCII.GetBytes(KeyPrefix).CopyTo(keyPlain, 0);
        keyData.CopyTo(keyPlain.AsSpan(KeyPrefixLength));
        var keyBlob = EncryptEcb(CoreKey, keyPlain);
        for (var i = 0; i < keyBlob.Length; i++) keyBlob[i] ^= KeyXor;
        WriteUInt32(output, (uint)keyBlob.Length);
        output.Write(keyBlob);

        if (metadataJson is null)
        {
            WriteUInt32(output, 0);
        }
        else
        {
            var metaCipher = EncryptEcb(MetaKey, Encoding.UTF8.GetBytes("music:" + metadataJson));
            var metaText = MetaPrefix + Convert.ToBase64String(metaCipher);
            var metaBlob = Encoding.ASCII.GetBytes(metaText);
            for (var i = 0; i < metaBlob.Length; i++) metaBlob[i] ^= MetaXor;
            WriteUInt32(output, (uint)metaBlob.Length);
            output.Write(metaBlob);
        }

        WriteUInt32(output, 0); // CRC（解码时不校验）
        output.WriteByte(coverVersion);
        var imageLength = cover.Length;
        var frameLength = Math.Max(coverFrameLength, imageLength);
        WriteUInt32(output, (uint)frameLength);
        WriteUInt32(output, (uint)imageLength);
        var total = Math.Max(frameLength, imageLength);
        if (total > 0)
        {
            var coverBuffer = new byte[total];
            cover.CopyTo(coverBuffer);
            output.Write(coverBuffer);
        }

        var keyBox = BuildKeyBox(keyData);
        var buffer = new byte[64 * 1024];
        long offset = 0;
        int read;
        while ((read = plainAudio.Read(buffer, 0, buffer.Length)) > 0)
        {
            for (var i = 0; i < read; i++) buffer[i] ^= keyBox[(int)((offset + i) & 0xFF)];
            output.Write(buffer, 0, read);
            offset += read;
        }
    }

    private static DecodedAudio DecodeCore(Stream input, Stream output)
    {
        var magic = new byte[8];
        input.ReadExactly(magic);
        if (!magic.AsSpan().SequenceEqual("CTENFDAM"u8)) throw Damaged();
        input.ReadExactly(new byte[2]); // 版本号，忽略

        var keyLength = ReadUInt32(input);
        if (keyLength == 0 || keyLength > 1 * 1024 * 1024) throw Damaged();
        var keyBlob = new byte[keyLength];
        input.ReadExactly(keyBlob);
        for (var i = 0; i < keyBlob.Length; i++) keyBlob[i] ^= KeyXor;

        var keyPlain = DecryptEcb(CoreKey, keyBlob);
        if (keyPlain.Length < KeyPrefixLength) throw Damaged();
        if (!keyPlain.AsSpan(0, KeyPrefixLength).SequenceEqual(Encoding.ASCII.GetBytes(KeyPrefix))) throw Damaged();
        var keyData = keyPlain.AsSpan(KeyPrefixLength).ToArray();
        if (keyData.Length == 0) throw Damaged();
        var keyBox = BuildKeyBox(keyData);

        var metaLength = ReadUInt32(input);
        string? metadataJson = null;
        string metadataLabel = "";
        if (metaLength > 0)
        {
            if (metaLength > 16 * 1024 * 1024) throw Damaged();
            (metadataJson, metadataLabel) = ReadMetadata(input, metaLength);
        }

        _ = ReadUInt32(input); // CRC
        input.ReadExactly(new byte[1]); // 封面版本

        var coverFrameLength = ReadUInt32(input);
        var imageLength = ReadUInt32(input);
        var total = Math.Max(coverFrameLength, imageLength);
        if (total > 64 * 1024 * 1024) throw Damaged();
        byte[] coverBuffer;
        if (total > 0)
        {
            coverBuffer = new byte[total];
            input.ReadExactly(coverBuffer);
        }
        else
        {
            coverBuffer = [];
        }

        var (cover, coverMime) = ExtractCover(coverBuffer, coverFrameLength, imageLength);
        var (tags, metaFormat, metaBitrate) = ParseMetadata(metadataJson, metadataLabel);

        var buffer = new byte[64 * 1024];
        long audioBytes = 0;
        byte[]? head = null;
        int read;
        while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
        {
            for (var i = 0; i < read; i++) buffer[i] ^= keyBox[(int)((audioBytes + i) & 0xFF)];
            if (head is null && read > 0)
            {
                var peek = Math.Min(read, 16);
                head = buffer.AsSpan(0, peek).ToArray();
            }

            output.Write(buffer, 0, read);
            audioBytes += read;
        }

        if (audioBytes <= 0) throw Damaged();
        var extension = ExtensionFromFormat(metaFormat) ?? SniffExtension(head) ?? ".mp3";
        return new DecodedAudio(extension, CodecFromExtension(extension), metaBitrate, audioBytes, tags, cover, coverMime);
    }

    private static (string? Json, string Label) ReadMetadata(Stream input, uint length)
    {
        var blob = new byte[length];
        input.ReadExactly(blob);
        for (var i = 0; i < blob.Length; i++) blob[i] ^= MetaXor;
        if (blob.Length < MetaPrefixBytes.Length) throw Damaged();
        if (!blob.AsSpan(0, MetaPrefixBytes.Length).SequenceEqual(MetaPrefixBytes)) throw Damaged();
        var base64 = Encoding.ASCII.GetString(blob, MetaPrefixBytes.Length, blob.Length - MetaPrefixBytes.Length);
        var cipher = Convert.FromBase64String(base64);
        var plain = DecryptEcb(MetaKey, cipher);
        var text = Encoding.UTF8.GetString(plain).Trim('\uFEFF', '\0', ' ', '\r', '\n', '\t');
        var colon = text.IndexOf(':');
        if (colon is > 0 and < 16 && text[..colon].All(char.IsLetter))
        {
            return (text[(colon + 1)..], text[..colon]);
        }

        return (text, "");
    }

    private static (MusicTags Tags, string? Format, int Bitrate) ParseMetadata(string? json, string label)
    {
        if (string.IsNullOrWhiteSpace(json)) return (new MusicTags(""), null, 0);
        using var document = JsonDocument.Parse(json);
        var root = document.RootElement;
        if (root.ValueKind == JsonValueKind.Array)
        {
            if (root.GetArrayLength() == 0) return (new MusicTags(""), null, 0);
            root = root[0];
        }

        if (root.ValueKind != JsonValueKind.Object) return (new MusicTags(""), null, 0);
        if (label.Equals("dj", StringComparison.OrdinalIgnoreCase)
            && root.TryGetProperty("mainMusic", out var main)
            && main.ValueKind == JsonValueKind.Object)
        {
            var innerTags = BuildTags(main);
            return (innerTags.Tags, innerTags.Format, innerTags.Bitrate);
        }

        return BuildTags(root);
    }

    private static (MusicTags Tags, string? Format, int Bitrate) BuildTags(JsonElement root)
    {
        var title = ReadString(root, "musicName");
        if (title.Length == 0) title = ReadString(root, "name");
        var album = ReadString(root, "album");
        var format = ReadString(root, "format");
        if (format.Length == 0) format = null;

        var artists = new List<string>();
        if (root.TryGetProperty("artist", out var artistElement) && artistElement.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in artistElement.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Array && item.GetArrayLength() > 0)
                {
                    var name = item[0].ValueKind == JsonValueKind.String ? item[0].GetString() : null;
                    if (!string.IsNullOrWhiteSpace(name)) artists.Add(name);
                }
                else if (item.ValueKind == JsonValueKind.String)
                {
                    var name = item.GetString();
                    if (!string.IsNullOrWhiteSpace(name)) artists.Add(name);
                }
            }
        }

        var coverUrl = ReadString(root, "albumPic");
        if (coverUrl.Length == 0) coverUrl = ReadString(root, "picUrl");
        if (coverUrl.Length > 0) coverUrl = UpgradeCoverUrl(coverUrl);

        var bitrate = 0;
        if (root.TryGetProperty("bitrate", out var bitrateElement) && bitrateElement.ValueKind == JsonValueKind.Number
            && bitrateElement.TryGetInt32(out var parsed)) bitrate = parsed;

        var tags = new MusicTags(title, string.Join(" / ", artists), album, coverUrl);
        return (tags, format, bitrate);
    }

    internal static string UpgradeCoverUrl(string coverUrl)
    {
        var text = coverUrl.Trim();
        if (text.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
        {
            text = "https://" + text[7..];
        }

        if (!text.Contains("param=", StringComparison.Ordinal))
            text += text.Contains('?') ? "&param=500y500" : "?param=500y500";
        return text;
    }

    private static string ReadString(JsonElement root, string name) =>
        root.TryGetProperty(name, out var element) && element.ValueKind == JsonValueKind.String
            ? element.GetString() ?? ""
            : "";

    private static (byte[]? Cover, string Mime) ExtractCover(byte[] buffer, uint frameLength, uint imageLength)
    {
        if (imageLength == 0 || imageLength > buffer.Length) return (null, "");
        var cover = buffer.AsSpan(0, (int)imageLength).ToArray();
        var mime = SniffImageMime(cover);
        if (mime.Length > 0) return (cover, mime);
        if (frameLength > 0 && frameLength + (long)imageLength <= buffer.Length)
        {
            var fallback = buffer.AsSpan((int)frameLength, (int)imageLength).ToArray();
            var fallbackMime = SniffImageMime(fallback);
            if (fallbackMime.Length > 0) return (fallback, fallbackMime);
        }

        return (null, "");
    }

    /// <summary>按文件头嗅探图片 MIME，无法识别返回空字符串。</summary>
    public static string SniffImageMime(ReadOnlySpan<byte> head)
    {
        if (head.Length >= 3 && head[0] == 0xFF && head[1] == 0xD8 && head[2] == 0xFF) return "image/jpeg";
        if (head.Length >= 8 && head[..8].SequenceEqual(PngSignature)) return "image/png";
        if (head.Length >= 6 && head[..6].SequenceEqual("GIF89a"u8)) return "image/gif";
        if (head.Length >= 6 && head[..6].SequenceEqual("GIF87a"u8)) return "image/gif";
        if (head.Length >= 12 && head[..4].SequenceEqual("RIFF"u8) && head[8..12].SequenceEqual("WEBP"u8)) return "image/webp";
        return "";
    }

    /// <summary>按音频头嗅探扩展名。</summary>
    public static string? SniffExtension(ReadOnlySpan<byte> head)
    {
        if (head.Length == 0) return null;
        if (head.Length >= 3 && head[0] == (byte)'I' && head[1] == (byte)'D' && head[2] == (byte)'3') return ".mp3";
        if (head.Length >= 4 && head[..4].SequenceEqual("fLaC"u8)) return ".flac";
        if (head.Length >= 4 && head[..4].SequenceEqual("OggS"u8)) return ".ogg";
        if (head.Length >= 8 && head[4..8].SequenceEqual("ftyp"u8)) return ".m4a";
        if (head.Length >= 4 && head[..4].SequenceEqual("RIFF"u8)) return ".wav";
        if (head.StartsWith("MAC "u8)) return ".ape";
        if (head.StartsWith("FRM8"u8)) return ".dff";
        ReadOnlySpan<byte> asfPrefix = [0x30, 0x26, 0xB2, 0x75];
        if (head.Length >= 8 && head.StartsWith(asfPrefix)) return ".wma";
        if (head.Length >= 2 && head[0] == 0xFF && (head[1] & 0xF6) == 0xF0) return ".aac";
        if (head.Length >= 2 && head[0] == 0xFF && (head[1] & 0xE0) == 0xE0) return ".mp3";
        return null;
    }

    /// <summary>格式名（meta.format 或响应类型）转扩展名。</summary>
    public static string? ExtensionFromFormat(string? format)
    {
        if (string.IsNullOrWhiteSpace(format)) return null;
        return format.Trim().TrimStart('.').ToLowerInvariant() switch
        {
            "mp3" or "mpeg" => ".mp3",
            "flac" => ".flac",
            "wav" or "wave" => ".wav",
            "m4a" or "mp4" or "aac" => ".m4a",
            "ogg" or "opus" => ".ogg",
            "ape" => ".ape",
            _ => null
        };
    }

    /// <summary>扩展名转编解码器名称。</summary>
    public static string CodecFromExtension(string extension) => extension.ToLowerInvariant() switch
    {
        ".mp3" => "MP3",
        ".flac" => "FLAC",
        ".wav" => "PCM",
        ".m4a" => "AAC",
        ".ogg" => "OGG",
        ".aac" => "AAC",
        ".ape" => "APE",
        ".wma" => "WMA",
        ".dff" => "DFF",
        _ => "Unknown"
    };

    private static BiliException Damaged() => new(DamagedMessage, BiliErrorKind.Unknown);

    private static uint ReadUInt32(Stream input)
    {
        var buffer = new byte[4];
        input.ReadExactly(buffer);
        return (uint)(buffer[0] | buffer[1] << 8 | buffer[2] << 16 | buffer[3] << 24);
    }

    private static void WriteUInt32(Stream output, uint value)
    {
        output.WriteByte((byte)(value & 0xFF));
        output.WriteByte((byte)((value >> 8) & 0xFF));
        output.WriteByte((byte)((value >> 16) & 0xFF));
        output.WriteByte((byte)((value >> 24) & 0xFF));
    }
}
