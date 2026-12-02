using System.Globalization;
using System.Numerics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace BiliDownload.Core;

/// <summary>网易云 weapi 加密。协议参考 docs/netease-research.md §C.2。</summary>
public static class WeapiCrypto
{
    // 常量来自 docs/netease-research.md §C.2 / §E.3（Binaryify NeteaseCloudMusicApi）。
    private const string Iv = "0102030405060708";
    private const string PresetKey = "0CoJUm6Qyw8W8jud";
    private const string Base62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private const string ModulusHex =
        "E0B509F6259DF8642DBC35662901477DF22677EC152B5FF68ACE615BB7B725152B3AB17A876AEA8A5AA76D2E417629EC4EE341F56135FCCF695280104E0312ECBDA92557C93870114AF6C9D05C4F7F0C3685B7A46BEE255932575CCE10B424D813CFE4875D3E82047B97DDEF52741D546B8E289DC6935B3ECE0462DB0A22B8E7";
    private const long Exponent = 65537;
    private static readonly BigInteger Modulus = BigInteger.Parse("0" + ModulusHex, NumberStyles.HexNumber);
    private static readonly UTF8Encoding Utf8 = new(false);
    private static readonly RandomNumberGenerator Rng = RandomNumberGenerator.Create();

    /// <summary>用随机 secretKey 加密，返回 (params, encSecKey)。</summary>
    public static (string Params, string EncSecKey) Encrypt(string json) => Encrypt(json, NewSecretKey());

    /// <summary>用随机 secretKey 加密键值对（值会按字符串写入 JSON）。</summary>
    public static (string Params, string EncSecKey) Encrypt(IReadOnlyDictionary<string, string> data) =>
        Encrypt(JsonSerializer.Serialize(data), NewSecretKey());

    public static (string Params, string EncSecKey) Encrypt(IReadOnlyDictionary<string, string> data, string secretKey) =>
        Encrypt(JsonSerializer.Serialize(data), secretKey);

    /// <summary>固定 secretKey 的加密入口（测试用，可确定性复现 KAT）。</summary>
    public static (string Params, string EncSecKey) Encrypt(string json, string secretKey)
    {
        if (secretKey.Length != 16) throw new ArgumentException("weapi secretKey 必须是 16 个字符。", nameof(secretKey));
        var first = Convert.ToBase64String(AesEncrypt(Utf8.GetBytes(json), PresetKey));
        var parameters = Convert.ToBase64String(AesEncrypt(Utf8.GetBytes(first), secretKey));
        return (parameters, RsaEncryptSecret(secretKey));
    }

    /// <summary>从 base62 字符集随机生成 16 字符 secretKey。</summary>
    public static string NewSecretKey()
    {
        var buffer = new byte[16];
        Rng.GetBytes(buffer);
        var chars = new char[16];
        for (var i = 0; i < chars.Length; i++) chars[i] = Base62[buffer[i] % Base62.Length];
        return new string(chars);
    }

    /// <summary>按研究文档对 secretKey 做 RSA-1024 公钥"无填充"加密（128 字节，小写 hex）。</summary>
    public static string RsaEncryptSecret(string secretKey)
    {
        var keyBytes = Utf8.GetBytes(secretKey);
        var block = new byte[128];
        var length = Math.Min(keyBytes.Length, block.Length);
        // secretKey 反转后左补 0 到 128 字节：反转字节位于大端数组的低位（末尾）。
        for (var i = 0; i < length; i++) block[block.Length - length + i] = keyBytes[keyBytes.Length - 1 - i];
        var value = new BigInteger(block, isUnsigned: true, isBigEndian: true);
        var encrypted = BigInteger.ModPow(value, Exponent, Modulus);
        var raw = encrypted.ToByteArray(isUnsigned: true, isBigEndian: true);
        var result = new byte[128];
        Buffer.BlockCopy(raw, 0, result, 128 - raw.Length, raw.Length);
        return Convert.ToHexString(result).ToLowerInvariant();
    }

    /// <summary>反向解密 params（测试/诊断用）：先 secretKey 再 presetKey。</summary>
    public static string DecryptParams(string parameters, string secretKey)
    {
        var first = AesDecrypt(Convert.FromBase64String(parameters), secretKey);
        return Utf8.GetString(AesDecrypt(Convert.FromBase64String(Utf8.GetString(first)), PresetKey));
    }

    /// <summary>从 Cookie 头中读取 __csrf。</summary>
    public static string CsrfToken(string? cookieHeader)
    {
        if (string.IsNullOrWhiteSpace(cookieHeader)) return "";
        var match = System.Text.RegularExpressions.Regex.Match(cookieHeader, @"(?:^|;\s*)__csrf=([^;]*)",
            System.Text.RegularExpressions.RegexOptions.IgnoreCase);
        return match.Success ? match.Groups[1].Value : "";
    }

    private static byte[] AesEncrypt(byte[] input, string key)
    {
        using var aes = Aes.Create();
        aes.Key = Utf8.GetBytes(key);
        aes.IV = Utf8.GetBytes(Iv);
        aes.Mode = CipherMode.CBC;
        aes.Padding = PaddingMode.PKCS7;
        using var encryptor = aes.CreateEncryptor();
        return encryptor.TransformFinalBlock(input, 0, input.Length);
    }

    private static byte[] AesDecrypt(byte[] input, string key)
    {
        using var aes = Aes.Create();
        aes.Key = Utf8.GetBytes(key);
        aes.IV = Utf8.GetBytes(Iv);
        aes.Mode = CipherMode.CBC;
        aes.Padding = PaddingMode.PKCS7;
        using var decryptor = aes.CreateDecryptor();
        return decryptor.TransformFinalBlock(input, 0, input.Length);
    }
}

/// <summary>网易云 eapi 加密。协议参考 docs/netease-research.md §C.3。</summary>
public static class EapiCrypto
{
    public const string Key = "e82ckenh8dichen8";
    public const string Joiner = "-36cd479b6b5-";
    private static readonly UTF8Encoding Utf8 = new(false);

    /// <summary>
    /// 生成 eapi params。url 使用 /api/ 路径（发送到 /eapi/ 路径），json 为明文请求体。
    /// </summary>
    public static string Encrypt(string url, string json)
    {
        var digest = Convert.ToHexString(MD5.HashData(Utf8.GetBytes("nobody" + url + "use" + json + "md5forencrypt")))
            .ToLowerInvariant();
        var payload = url + Joiner + json + Joiner + digest;
        using var aes = Aes.Create();
        aes.Key = Utf8.GetBytes(Key);
        aes.Mode = CipherMode.ECB;
        aes.Padding = PaddingMode.PKCS7;
        using var encryptor = aes.CreateEncryptor();
        var payloadBytes = Utf8.GetBytes(payload);
        return Convert.ToHexString(encryptor.TransformFinalBlock(payloadBytes, 0, payloadBytes.Length))
            .ToUpperInvariant();
    }
}
