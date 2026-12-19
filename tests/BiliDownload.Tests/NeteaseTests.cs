using System.Buffers.Binary;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

/// <summary>
/// 网易云音乐功能单元测试：KAT 取自 docs/netease-research.md（不联网）。
/// </summary>
public sealed class NeteaseTests
{
    // ---------------------------------------------------------------------
    // 常量与测试样本
    // ---------------------------------------------------------------------

    private const string NcmCoreKeyHex = "687a4852416d736f356b496e62617857";
    private const string NcmMetaKeyHex = "2331346C6A6B5F215C5D2630553C2728";

    // docs/netease-research.md §A.5 KAT-3：357 字节自造 NCM 样本。
    private const string NcmKat3Base64 =
        "Q1RFTkZEQU0BcDAAAAAsztXraer7FFUNRb9h3RcdUIub1lm9WMe+MRfL++xYTe/JutsjGMF+hmi0pFY+fl3WAAAAUlVQQwgGGksnDA1EF0MODAcKBRpKWS4BSBJMJSkSClcyMQEkJCVRWwQMBlEzCigIDzVVW1o0ICEGVAUMECAyFSxWK1MpAFISFzoRJw4GJAlbJwxIEy8vVC1TOQwwFTIHKVYHMCEOISsNJyAEEAUQLygFITUPV1onWxZTWycTBCkSJSsMMSkvAjE7IUwhFEwPCEwJC1IJJ1JMNgUoNjtSMFIiDyIxAiUkCjAKDwwxOikyMAYvEwkHFxkGUBESJhQuOQIEWihIEiUHNCkvFQcUFisNVS8JVAAAAAABAAAAAAAAAAAdrtV6/ssKLKPNhuABzmRT1hZrcIZnfwxvsRENjcyWEQX7TtAc+WYmd3ogFcrKYh0D+GLEl6a726fSHd4Wvj5M";

    private const string WeapiKatJson = """{"ids":"[186016]","br":999000}""";
    private const string WeapiKatSecret = "0123456789abcdef";
    private const string WeapiKatParameters = "3v2E7NJu0Wb5B2vwixX9i46QLEecyyZvVoggV3lI2ky1Cb2CLg3hTs+aqQ8PKPsL";

    // 研究文档 §C.2 的 encSecKey KAT：secretKey 反转后左补零到 128 字节，再做 RSA-1024 无填充加密。
    private const string WeapiKatEncSecKey =
        "35701388baf89fed412e11269b9c76625d095ecaf17f03fa018abe19ea2d38b949debf242ee39a71ca1f6cda71b1b86a45aa909ee27f7e78e267d34e732f0de948206c3340a788d0003372183e2f753c1f78b66ac23d134ac1fc9b993156520ea826b8aa89a962d4491b4b8d7e08738e1da9b07aa39bf4a7ef0b1c210728cd52";

    private const string EapiKatUrl = "/api/song/enhance/player/url/v1";
    private const string EapiKatJson = """{"ids":"[186016]","level":"exhigh","encodeType":"flac","header":{"os":"pc","appver":"","osver":"","deviceId":"pyncm!","requestId":"12345678"}}""";
    private const string EapiKatMd5 = "f27570411e934f008150af1f669efc14";
    private const string EapiKatParams =
        "FA90B329E9614F79E79598F37DC2EDB487F00D1BC4C9B24CD57E6C318B9073569338432CD7D98D1A3626E997A2C531218543BC970F66310273D4660DAF94B6719C2FC721B3DDEEEAF7AD2C922A208A3D3AF14D08BA832D5BE8390E493266BD173385AA2E3A22FD1B251A53685F8EE155F0835C858BDC01808F0EF990AF23A107CAD14A8902E3F87A872A58ED8B7EDAA3F679463C1CC0AEE9BD884345695A053CF6B43031D37569A16E5D5B57EE5C07779E9C678DE3D8ADB2BE7AA31A9787960EADD93DAEBF0C976F3D35E1A4661E8212472AE32CCAD7145C2FA2D58C76C479AB0168B5BBDBB14665E511F69818102817";

    private static readonly byte[] NcmKeyData = Encoding.ASCII.GetBytes("0123456789abcdef");

    // ---------------------------------------------------------------------
    // NCM
    // ---------------------------------------------------------------------

    [Fact]
    public void NcmAesKatsMatchResearchDoc()
    {
        var zeros = new byte[16];
        Assert.Equal("ab5f68602d845323d4be90da5e3ba14ae74397b7406ef7c523c79202d73e2e8c",
            HexOf(NcmDecoder.EncryptEcb(Hex(NcmCoreKeyHex), zeros)));
        Assert.Equal("d8fd189af4e6b655d0fe90cf1dfe620ce98511001ca244743a088e6dbedc7342",
            HexOf(NcmDecoder.EncryptEcb(Hex(NcmMetaKeyHex), zeros)));

        Assert.Equal(HexOf(zeros),
            HexOf(NcmDecoder.DecryptEcb(Hex(NcmCoreKeyHex),
                Hex("ab5f68602d845323d4be90da5e3ba14ae74397b7406ef7c523c79202d73e2e8c"))));
    }

    [Fact]
    public void NcmKeyBoxKatMatchesResearchDoc()
    {
        var box = NcmDecoder.BuildKeyBox(NcmKeyData);
        Assert.Equal(256, box.Length);
        Assert.Equal("1dafd779face0c2babc48ceb0dc36a5cc60779639272691b77a80b1691d1880e", HexOf(box.AsSpan(0, 32)));
        Assert.Equal("fe35d02ff218dd056aa51662e95c42a9", HexOf(box.AsSpan(240, 16)));
        Assert.Throws<BiliException>(() => NcmDecoder.BuildKeyBox(ReadOnlySpan<byte>.Empty));
    }

    [Fact]
    public void NcmKat3DecodesResearchFixture()
    {
        var file = Convert.FromBase64String(NcmKat3Base64);
        Assert.Equal(357, file.Length);
        Assert.Equal("f0bb566bc637423d91353275cac6d79706712edc3416d0f586a778cd714bda47",
            HexOf(SHA256.HashData(file)));

        using var output = new MemoryStream();
        var decoded = NcmDecoder.Decode(new MemoryStream(file), output);

        Assert.Equal("fdeab9acf3710362bd2658cdc9a29e8f9c757fcf9811603a8c447cd1d9151108",
            HexOf(SHA256.HashData(output.ToArray())));
        Assert.Equal(64L, decoded.AudioBytes);
        Assert.Equal(".mp3", decoded.Extension);
        Assert.Equal("MP3", decoded.Codec);
        Assert.Equal("TestSong", decoded.Tags.Title);
        Assert.Equal("TestArtist", decoded.Tags.Artist);
        Assert.Equal("TestAlbum", decoded.Tags.Album);
        Assert.Null(decoded.Cover);
    }

    [Fact]
    public void NcmEncryptNcmRoundTripsWithMetadataAndCover()
    {
        var keyData = Encoding.ASCII.GetBytes("round-trip-key-01");
        var plain = Encoding.ASCII.GetBytes("fLaCfake-flac-audio-" + new string('x', 200));
        var metadata = """{"musicName":"晴天","artist":[["周杰伦",1]],"album":"叶惠美","format":"flac"}""";
        byte[] cover = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4];

        using var encrypted = new MemoryStream();
        NcmDecoder.EncryptNcm(new MemoryStream(plain), encrypted, keyData, metadata, cover);
        encrypted.Position = 0;

        using var output = new MemoryStream();
        var decoded = NcmDecoder.Decode(encrypted, output);

        Assert.True(output.ToArray().SequenceEqual(plain));
        Assert.Equal(".flac", decoded.Extension);
        Assert.Equal("FLAC", decoded.Codec);
        Assert.Equal("晴天", decoded.Tags.Title);
        Assert.Equal("周杰伦", decoded.Tags.Artist);
        Assert.Equal("叶惠美", decoded.Tags.Album);
        Assert.Equal(string.Empty, decoded.Tags.Cover);
        Assert.NotNull(decoded.Cover);
        Assert.True(decoded.Cover!.SequenceEqual(cover));
        Assert.Equal("image/png", decoded.CoverMime);
    }

    [Fact]
    public void NcmStreamsPaddedArtworkAndHandlesRepeatedShortReads()
    {
        var plain = "fLaCsmall-test-payload"u8.ToArray();
        using var encoded = new MemoryStream();
        NcmDecoder.EncryptNcm(new MemoryStream(plain), encoded, NcmKeyData, coverFrameLength: 4097);
        using var shortReads = new OneByteStream(encoded.ToArray());
        using var output = new MemoryStream();
        var result = NcmDecoder.Decode(shortReads, output);
        Assert.Equal(".flac", result.Extension);
        Assert.Null(result.Cover);
        Assert.Equal(plain, output.ToArray());
        using var truncated = new MemoryStream(encoded.ToArray()[..^(plain.Length + 1)]);
        Assert.Throws<BiliException>(() => NcmDecoder.Decode(truncated, Stream.Null));
    }

    private sealed class OneByteStream(byte[] data) : MemoryStream(data)
    {
        public override int Read(byte[] buffer, int offset, int count) => base.Read(buffer, offset, Math.Min(1, count));
    }

    [Fact]
    public void NcmEncryptNcmRoundTripsWithoutMetadata()
    {
        var plain = Encoding.ASCII.GetBytes("ID3fake-mp3-audio-" + new string('y', 100));
        using var encrypted = new MemoryStream();
        NcmDecoder.EncryptNcm(new MemoryStream(plain), encrypted, NcmKeyData);
        encrypted.Position = 0;

        using var output = new MemoryStream();
        var decoded = NcmDecoder.Decode(encrypted, output);

        Assert.True(output.ToArray().SequenceEqual(plain));
        Assert.Equal(".mp3", decoded.Extension);
        Assert.Equal(string.Empty, decoded.Tags.Title);
        Assert.Null(decoded.Cover);
        Assert.Equal(string.Empty, decoded.CoverMime);
    }

    [Fact]
    public void NcmCorruptFileThrowsDamagedMessage()
    {
        Assert.True(NcmDecoder.IsNcm("CTENFDAM"u8));
        Assert.False(NcmDecoder.IsNcm("NOTNECTAR"u8));

        var corrupt = new MemoryStream(Encoding.ASCII.GetBytes("CTENFDAM"));
        var error = Assert.Throws<BiliException>(() => NcmDecoder.Decode(corrupt, new MemoryStream()));
        Assert.Equal(NcmDecoder.DamagedMessage, error.Message);
    }

    // ---------------------------------------------------------------------
    // QMC
    // ---------------------------------------------------------------------

    [Fact]
    public void QmcStaticMaskMatchesResearchKat()
    {
        Assert.Equal("C34AD6CA9067F752D8A166629F5B0900",
            Convert.ToHexString(Enumerable.Range(0, 16).Select(i => QmcDecoder.StaticMask(i)).ToArray()));
        Assert.Equal("C300095B9F6266A1D852F76790CAD64A",
            Convert.ToHexString(Enumerable.Range(0, 16).Select(i => QmcDecoder.StaticMask(0x7FF0 + i)).ToArray()));
    }

    [Fact]
    public void QmcStaticCipherRoundTrips()
    {
        var data = Enumerable.Range(0, 256).Select(i => (byte)i).ToArray();
        var cipher = data.ToArray();
        QmcDecoder.ApplyStaticCipher(cipher);
        Assert.False(cipher.SequenceEqual(data));
        QmcDecoder.ApplyStaticCipher(cipher);
        Assert.True(cipher.SequenceEqual(data));
    }

    // Fixed synthetic known answers computed from unlock-music's QMCv2 format.
    private const string QmcMapKeyHex = "172a3d506376899cafc2d5e8fb0e2134475a6d8093a6b9cc";
    private const string QmcMapKeyText = "Fyo9UGN2iZxeCyXmIMRhK2F5Ka3j8rSHBQ/yC3TVeyGR/hY/CaXESQ==";
    private const string QmcMapEncV2KeyText =
        "UVFNdXNpYyBFbmNWMixLZXk6/UgKbjocHn4C40+xwLuC/zxN7DZpfQMTrpqPn7/P83zSxnHY90PV9qorqc7Yn2RG" +
        "0F4VOavFByTS7qivWSTBTQXiKDQbyJxBAfVPtuSKxz5fbthcgCVprQ==";
    private const string QmcRc4KeyText =
        "Eluk7TeAyRMJQRU0LWVZ9AOIog+GJbZLU9jhLLSIW+a7Ow/sjQvuusiV4figNbIOXqA0UogW9ct+/8GN95sbqtJ" +
        "pMcmyoppzbhBqUe1tuz6d3OTteAPpt/VQTLeLR5JDGNqi8VPtJ7BCZpmYigqjJF2EUtPMqEl9/F2c0QqSJllfQcl" +
        "CT2alZ5ewsVKej3L0r08vw/o5iaO+ks4vMk2+80JP8Ic0mS/plYO3KzFZczjgEVSiQBJE2gHrjQ/dCivW9eD0Paz" +
        "TExKLswLg9k2d0h7ygF7oKzz6RMmHkweOeLMsaIKou0sAnsrIhz9GsuVLQa6ql0XLd2jNZWlBD072bXCXqppMN" +
        "3X78/TDSqVpOP7Jpg1ol+q3C9vbWC8fJfzBmbNJAoRHKN4sl7gPtyCF1URTNbP5p1KGtOH6FePSQP2o8OyzPBnKOTimHy7HjU9R";
    private const string KgmV3HeaderHex =
        "7cd532eb86027f4ba8afa68e0fff991440000000030000000100000000000000000000000000000000000000" +
        "000102030405060708090a0b0c0d0e0f00000000";

    [Theory]
    [InlineData(QmcMapKeyText, false)]
    [InlineData(QmcMapEncV2KeyText, true)]
    public void QmcV2MapKnownAnswerAndRoundTrip(string keyText, bool qTag)
    {
        var key = QmcDecoder.DeriveKey(keyText);
        Assert.Equal(Hex(QmcMapKeyHex), key);
        var audio = AudioFixture("OggS"u8);
        var encrypted = audio.ToArray();
        QmcDecoder.ApplyMapCipher(encrypted, key);
        Assert.Equal("49e7e3096fd37a3639336fe3de65592627db7d05d1595bc7e0bba60713ca0ef2",
            HexOf(SHA256.HashData(encrypted)));

        using var input = new MemoryStream(QmcWithFooter(encrypted, keyText, qTag));
        using var output = new MemoryStream();
        var decoded = EncryptedAudio.Unlock(input, output, "song.MGG1");
        Assert.Equal(".ogg", decoded.Extension);
        Assert.Equal(audio.Length, decoded.AudioBytes);
        Assert.Equal(audio, output.ToArray());
    }

    [Fact]
    public void QmcV2Rc4KnownAnswerAndRoundTripAcrossSegments()
    {
        var key = QmcDecoder.DeriveKey(QmcRc4KeyText);
        Assert.Equal(Enumerable.Range(0, 320).Select(i => (byte)((i * 73 + 17) % 255 + 1)), key);
        var audio = AudioFixture("fLaC"u8);
        var encrypted = audio.ToArray();
        QmcDecoder.ApplyRc4Cipher(encrypted, key);

        // Independently verify segment 0 (>= 0x80) and segment 1 (5120) use & 0x1FF skip (not % key.Length).
        uint hash = 1;
        foreach (var b in key)
        {
            if (b == 0) continue;
            var next = unchecked(hash * b);
            if (next <= hash) break;
            hash = next;
        }
        var state0 = Enumerable.Range(0, key.Length).Select(i => unchecked((byte)i)).ToArray();
        for (int i = 0, j = 0; i < key.Length; i++)
        {
            j = (state0[i] + j + key[i]) % key.Length;
            (state0[i], state0[j]) = (state0[j], state0[i]);
        }
        var seg1Raw = (long)(hash / (2.0 * key[1]) * 100.0);
        Assert.NotEqual((int)(seg1Raw % key.Length), (int)(seg1Raw & 0x1FF));
        var s = state0.ToArray();
        int a = 0, c = 0;
        var skip = (int)(seg1Raw & 0x1FF);
        for (var i = 0; i <= skip; i++)
        {
            a = (a + 1) % s.Length;
            c = (s[a] + c) % s.Length;
            (s[a], s[c]) = (s[c], s[a]);
        }
        var expectedByte5120 = (byte)(audio[5120] ^ s[(s[a] + s[c]) % s.Length]);
        Assert.Equal(expectedByte5120, encrypted[5120]);
        Assert.StartsWith("b18d7c22a0cbee476a81aaead266451003bb8c732679f069e3763d31a2719b",
            HexOf(SHA256.HashData(encrypted)));

        using var input = new MemoryStream(QmcWithFooter(encrypted, QmcRc4KeyText, false));
        using var output = new MemoryStream();
        var decoded = EncryptedAudio.Unlock(input, output, "song.mflac0");
        Assert.Equal(".flac", decoded.Extension);
        Assert.Equal(audio.Length, decoded.AudioBytes);
        Assert.Equal(audio, output.ToArray());
    }

    [Fact]
    public void QmcV2RejectsCorruptFooter()
    {
        var file = QmcWithFooter(new byte[64], "!invalid base64!", true);
        using var output = new MemoryStream();
        var error = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(file), output, "song.mflac"));
        Assert.Equal(QmcDecoder.InvalidMessage, error.Message);
        Assert.Equal(0, output.Length);

        file.AsSpan(file.Length - 8, 4).Fill(0xff);
        error = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(file), output, "song.mflac"));
        Assert.Equal(QmcDecoder.InvalidMessage, error.Message);
        Assert.Equal(0, output.Length);
    }

    [Fact]
    public void QmcSTagIsRejected()
    {
        var file = new byte[32];
        Encoding.ASCII.GetBytes("STag").CopyTo(file, 28);
        var error = Assert.Throws<BiliException>(() =>
            QmcDecoder.Decode(new MemoryStream(file), new MemoryStream(), "song.qmc0"));
        Assert.Equal(EncryptedAudio.QmcKeyUnavailableMessage, error.Message);
    }

    [Fact]
    public void QmcV2RejectsTruncatedEncV2Key()
    {
        var raw = Encoding.ASCII.GetBytes("QQMusic EncV2,Key:" + "aaaaaaaa");
        var keyText = Convert.ToBase64String(raw);
        var error = Assert.Throws<BiliException>(() => QmcDecoder.DeriveKey(keyText));
        Assert.Equal(QmcDecoder.InvalidMessage, error.Message);
    }

    [Fact]
    public void QmcFileNamesAreDetected()
    {
        Assert.True(QmcDecoder.IsQmcName("song.qmc0"));
        Assert.True(QmcDecoder.IsQmcName("song.qmcflac"));
        Assert.True(QmcDecoder.IsQmcName("song.qmcogg"));
        Assert.True(QmcDecoder.IsQmcName("song.tkm"));
        Assert.True(QmcDecoder.IsQmcName("song.bkcflac"));
        Assert.True(QmcDecoder.IsQmcName("song.bkcmp3"));
        Assert.True(QmcDecoder.IsQmcName("song.666c6163"));
        Assert.True(QmcDecoder.IsQmcName("song.MFLAC"));
        Assert.True(QmcDecoder.IsQmcName("song.mflac0"));
        Assert.True(QmcDecoder.IsQmcName("song.mgg"));
        Assert.True(QmcDecoder.IsQmcName("song.mgg0"));
        Assert.True(QmcDecoder.IsQmcName("song.mgg1"));
        Assert.True(QmcDecoder.IsQmcName("song.mggl"));
        Assert.False(QmcDecoder.IsQmcName("song.mp3"));
        Assert.False(QmcDecoder.IsQmcName("bkc_demo.mp3"));
    }

    [Fact]
    public void EapiHandlesUnicodePayloadWithoutTruncation()
    {
        const string url = "/api/song/enhance/player/url/v1";
        const string json = """{"title":"晴天","artist":"周杰伦"}""";
        var encryptedHex = EapiCrypto.Encrypt(url, json);
        var plain = Encoding.UTF8.GetString(NcmDecoder.DecryptEcb(
            Encoding.UTF8.GetBytes(EapiCrypto.Key),
            Convert.FromHexString(encryptedHex)));
        var expectedDigest = HexOf(MD5.HashData(Encoding.UTF8.GetBytes("nobody" + url + "use" + json + "md5forencrypt")));
        Assert.Equal($"{url}{EapiCrypto.Joiner}{json}{EapiCrypto.Joiner}{expectedDigest}", plain);
    }

    [Fact]
    public void EncryptedAudioUnlocksPlaintextAacKwm()
    {
        byte[] aac = [0xFF, 0xF1, 0x50, 0x80, 0x02, 0x00, 0xFC, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09];
        Assert.True(EncryptedAudio.IsEncrypted("track.kwm", aac));
        using var output = new MemoryStream();
        var decoded = EncryptedAudio.Unlock(new MemoryStream(aac), output, "track.kwm");
        Assert.Equal(".aac", decoded.Extension);
        Assert.True(output.ToArray().SequenceEqual(aac));
    }

    // ---------------------------------------------------------------------
    // KWM / XM
    // ---------------------------------------------------------------------

    [Fact]
    public void KwmRoundTrips()
    {
        const ulong keyValue = 123456789;
        var keyText = "123456789";
        var predef = Encoding.ASCII.GetBytes("MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk");

        var plain = AudioFixture("ID3"u8);
        var file = new byte[0x400 + plain.Length];
        Encoding.ASCII.GetBytes("yeelion-kuwo-tme").CopyTo(file, 0);
        for (var i = 0; i < 8; i++) file[0x18 + i] = (byte)(keyValue >> (8 * i));
        for (var i = 0; i < plain.Length; i++)
        {
            // 解码端把十进制密钥循环补齐到 32 字节，再按 i % 32 循环异或；加密样本必须使用同一规则。
            var pad = keyText[(i % 32) % keyText.Length];
            file[0x400 + i] = (byte)(plain[i] ^ predef[i % 32] ^ pad);
        }

        Assert.True(KwmDecoder.IsKwm(file));
        using var output = new MemoryStream();
        var decoded = KwmDecoder.Decode(new MemoryStream(file), output);
        Assert.True(output.ToArray().SequenceEqual(plain));
        Assert.Equal(".mp3", decoded.Extension);
    }

    [Fact]
    public void KwmInvalidFileIsRejected()
    {
        var file = new byte[0x400];
        var error = Assert.Throws<BiliException>(() =>
            KwmDecoder.Decode(new MemoryStream(file), new MemoryStream()));
        Assert.Equal(KwmDecoder.InvalidMessage, error.Message);
    }

    [Fact]
    public void XmRoundTrips()
    {
        var plain = AudioFixture("ID3"u8);
        const byte key = 0x5A;
        var file = new byte[0x10 + plain.Length];
        Encoding.ASCII.GetBytes("ifmt").CopyTo(file, 0);
        Encoding.ASCII.GetBytes(" MP3").CopyTo(file, 4);
        file[8] = file[9] = file[10] = file[11] = 0xFE;
        file[12] = 0;
        file[13] = 0;
        file[14] = 0;
        file[15] = key;
        for (var i = 0; i < plain.Length; i++) file[0x10 + i] = (byte)(((plain[i] ^ 0xFF) + key) & 0xFF);

        Assert.True(XmDecoder.IsXm(file));
        using var output = new MemoryStream();
        var decoded = XmDecoder.Decode(new MemoryStream(file), output);
        Assert.True(output.ToArray().SequenceEqual(plain));
        Assert.Equal(".mp3", decoded.Extension);
    }

    [Fact]
    public void XmUnknownTypeIsRejected()
    {
        var file = new byte[0x20];
        Encoding.ASCII.GetBytes("ifmt").CopyTo(file, 0);
        Encoding.ASCII.GetBytes(" XM!").CopyTo(file, 4);
        file[8] = file[9] = file[10] = file[11] = 0xFE;
        var error = Assert.Throws<BiliException>(() =>
            XmDecoder.Decode(new MemoryStream(file), new MemoryStream()));
        Assert.Equal(XmDecoder.InvalidMessage, error.Message);
    }

    // ---------------------------------------------------------------------
    // EncryptedAudio 路由器
    // ---------------------------------------------------------------------

    [Fact]
    public void EncryptedAudioRecognizesSupportedFormats()
    {
        Assert.True(EncryptedAudio.IsEncrypted("song.ncm", "CTENFDAM"u8));
        Assert.True(EncryptedAudio.IsEncrypted("song.qmcflac", ReadOnlySpan<byte>.Empty));
        Assert.True(EncryptedAudio.IsEncrypted("song.UC", ReadOnlySpan<byte>.Empty));
        Assert.True(EncryptedAudio.IsEncrypted("song.kwm", Encoding.ASCII.GetBytes("yeelion-kuwo-tme")));
        Assert.False(EncryptedAudio.IsEncrypted("song.mp3", "ID3"u8));
        Assert.False(EncryptedAudio.IsEncrypted("song.ncm", ReadOnlySpan<byte>.Empty));
    }

    [Fact]
    public void EncryptedAudioRejectsUnsupportedFormats()
    {
        var error = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(new byte[32]), new MemoryStream(), "song.mp3"));
        Assert.Equal(EncryptedAudio.UnsupportedMessage, error.Message);

        var damaged = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(Encoding.ASCII.GetBytes("CTENFDAM")), new MemoryStream(), "bad.ncm"));
        Assert.Equal(NcmDecoder.DamagedMessage, damaged.Message);
    }

    [Theory]
    [InlineData("ID3", ".mp3")]
    [InlineData("fLaC", ".flac")]
    [InlineData("OggS", ".ogg")]
    public void NeteaseUcRoundTripsAndSniffsAudio(string header, string extension)
    {
        var audio = AudioFixture(Encoding.ASCII.GetBytes(header));
        var encrypted = audio.Select(value => (byte)(value ^ 0xA3)).ToArray();
        using var output = new MemoryStream();
        var decoded = EncryptedAudio.Unlock(new MemoryStream(encrypted), output, "track.UC");
        Assert.Equal(extension, decoded.Extension);
        Assert.Equal(audio.Length, decoded.AudioBytes);
        Assert.Equal(audio, output.ToArray());
    }

    [Theory]
    [InlineData(".kgm")]
    [InlineData(".kgma")]
    [InlineData(".VPR")]
    public void KugouV3KnownAnswerAcrossChunks(string extension)
    {
        var header = Hex(KgmV3HeaderHex);
        var ciphertext = AudioFixture(Hex("90e659ae"));
        if (extension == ".VPR")
        {
            Hex("0528bc96e9e45a4391aabdd07af53631").CopyTo(header, 0);
            byte[] vprDiff = [0x25, 0xDF, 0xE8, 0xA6, 0x75, 0x1E, 0x75, 0x0E, 0x2F, 0x80, 0xF3, 0x2D, 0xB8, 0xB6, 0xE3, 0x11, 0x00];
            for (var i = 0; i < ciphertext.Length; i++)
            {
                var d = vprDiff[i % vprDiff.Length];
                ciphertext[i] ^= (byte)(d ^ (d << 4));
            }
        }
        using var input = new MemoryStream([.. header, .. ciphertext]);
        using var output = new MemoryStream();

        var decoded = EncryptedAudio.Unlock(input, output, "song" + extension);

        Assert.Equal(".flac", decoded.Extension);
        Assert.Equal(ciphertext.Length, decoded.AudioBytes);
        Assert.Equal("1c5ca9f33f6474727397d9287820be3f6b0bc0d07348b3315da360fcab1db0fc",
            HexOf(SHA256.HashData(output.ToArray())));
    }

    [Fact]
    public void KugouVprRejectsPlainKgmCiphertextWithoutVprDiff()
    {
        var header = Hex(KgmV3HeaderHex);
        Hex("0528bc96e9e45a4391aabdd07af53631").CopyTo(header, 0);
        var kgmCiphertext = AudioFixture(Hex("90e659ae"));
        using var output = new MemoryStream();
        Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream([.. header, .. kgmCiphertext]), output, "song.vpr"));
    }

    [Fact]
    public void NetworkSettingsAcceptsSocks5hAndExternalLinksAcceptExtraXhsShortRoutes()
    {
        Assert.Equal("socks5h://127.0.0.1:1080", NetworkSettings.ValidateProxyAddress("socks5h://127.0.0.1"));
        Assert.Equal("socks5h://127.0.0.1:7891", NetworkSettings.ValidateProxyAddress("socks5h://127.0.0.1:7891"));
        var xhs = ExternalMediaLink.Parse("https://xhslink.com/o/AbC123");
        Assert.NotNull(xhs);
        Assert.Equal(BridgePlatform.Xiaohongshu, xhs!.Platform);
        Assert.True(xhs.IsShort);
    }

    [Fact]
    public void KugouV5ReportsMissingDatabaseKey()
    {
        var header = Hex(KgmV3HeaderHex);
        header[0x14] = 5;
        using var output = new MemoryStream();
        var error = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(header), output, "song.kgm"));
        Assert.Equal(KgmDecoder.DatabaseKeyMessage, error.Message);
        Assert.Equal(0, output.Length);
    }

    [Fact]
    public void KugouCorruptHeaderDoesNotProduceAudio()
    {
        using var output = new MemoryStream();
        var error = Assert.Throws<BiliException>(() =>
            EncryptedAudio.Unlock(new MemoryStream(new byte[32]), output, "song.kgma"));
        Assert.Equal(KgmDecoder.InvalidMessage, error.Message);
        Assert.Equal(0, output.Length);
    }

    [Fact]
    public async Task LocalUnlockContinuesAfterDamagedCacheWithoutLeavingPartialOutput()
    {
        var directory = Directory.CreateTempSubdirectory();
        try
        {
            var damaged = Path.Combine(directory.FullName, "bad.uc");
            var valid = Path.Combine(directory.FullName, "good.uc");
            var destination = Path.Combine(directory.FullName, "output");
            await File.WriteAllBytesAsync(damaged, new byte[32]);
            var audio = AudioFixture("fLaC"u8);
            await File.WriteAllBytesAsync(valid, audio.Select(value => (byte)(value ^ 0xA3)).ToArray());

            var result = await LocalAudioUnlock.UnlockAsync([damaged, valid], destination);

            Assert.Equal(1, result.FailureCount);
            Assert.Equal(1, result.SuccessCount);
            Assert.Equal(UcDecoder.InvalidMessage, result.Files[0].Message);
            var output = Assert.Single(Directory.GetFiles(destination));
            Assert.Equal(Path.Combine(destination, "good.flac"), output);
            Assert.Equal(audio, await File.ReadAllBytesAsync(output));
        }
        finally
        {
            directory.Delete(true);
        }
    }

    // ---------------------------------------------------------------------
    // weapi / eapi
    // ---------------------------------------------------------------------

    [Fact]
    public void WeapiKatMatchesResearchDoc()
    {
        var (parameters, encSecKey) = WeapiCrypto.Encrypt(WeapiKatJson, WeapiKatSecret);
        Assert.Equal(WeapiKatParameters, parameters);
        Assert.Equal(WeapiKatEncSecKey, encSecKey);
        Assert.Equal(256, encSecKey.Length);

        // 固定 secretKey 下 params 可逆，roundtrip 必须还原原 JSON。
        Assert.Equal(WeapiKatJson, WeapiCrypto.DecryptParams(parameters, WeapiKatSecret));
    }

    [Fact]
    public void WeapiRandomSecretStillRoundTrips()
    {
        var secret = WeapiCrypto.NewSecretKey();
        Assert.Equal(16, secret.Length);
        var (parameters, _) = WeapiCrypto.Encrypt(WeapiKatJson, secret);
        Assert.Equal(WeapiKatJson, WeapiCrypto.DecryptParams(parameters, secret));
    }

    [Fact]
    public void WeapiCsrfTokenIsExtracted()
    {
        Assert.Equal("csrf-value", WeapiCrypto.CsrfToken("MUSIC_U=x; __csrf=csrf-value; NMTID=y"));
        Assert.Equal("", WeapiCrypto.CsrfToken(null));
        Assert.Equal("", WeapiCrypto.CsrfToken("MUSIC_U=x"));
    }

    [Fact]
    public void EapiKatMatchesResearchDoc()
    {
        var digestMaterial = "nobody" + EapiKatUrl + "use" + EapiKatJson + "md5forencrypt";
        Assert.Equal(EapiKatMd5, HexOf(MD5.HashData(Encoding.UTF8.GetBytes(digestMaterial))));

        Assert.Equal(EapiKatParams, EapiCrypto.Encrypt(EapiKatUrl, EapiKatJson));
    }

    // ---------------------------------------------------------------------
    // 链接解析
    // ---------------------------------------------------------------------

    [Theory]
    [InlineData("https://music.163.com/song?id=186016", "186016")]
    [InlineData("https://music.163.com/#/song?id=186016", "186016")]
    [InlineData("https://y.music.163.com/m/song?id=186016&userid=123456", "186016")]
    [InlineData("https://music.163.com/song/186016", "186016")]
    [InlineData("https://music.163.com/m/song?id=186016", "186016")]
    public void NeteaseLinkParsesSongForms(string url, string songId)
    {
        var link = NeteaseLink.Parse(new Uri(url));
        Assert.NotNull(link);
        Assert.Equal(songId, link!.SongId);
        Assert.False(link.Short);
    }

    [Fact]
    public void NeteaseLinkParsesPlaylistAlbumAndArtist()
    {
        Assert.Equal("3778678", NeteaseLink.Parse(new Uri("https://music.163.com/playlist?id=3778678"))!.PlaylistId);
        Assert.Equal("18905", NeteaseLink.Parse(new Uri("https://music.163.com/#/album?id=18905"))!.AlbumId);
        Assert.Equal("6452", NeteaseLink.Parse(new Uri("https://music.163.com/artist?id=6452"))!.ArtistId);
        Assert.Equal("6452", NeteaseLink.Parse(new Uri("https://music.163.com/artist/6452"))!.ArtistId);
    }

    [Fact]
    public void NeteaseShortLinksAreDetected()
    {
        Assert.True(NeteaseLink.IsShort(new Uri("https://163cn.tv/abcDEF")));
        var link = NeteaseLink.Parse(new Uri("https://163cn.tv/abcDEF"));
        Assert.NotNull(link);
        Assert.True(link!.Short);
        Assert.True(link.HasTarget);
    }

    [Fact]
    public void NeteaseLinkRejectsForeignHosts()
    {
        Assert.Null(NeteaseLink.Parse(new Uri("https://example.com/song?id=186016")));
        Assert.Null(NeteaseLink.Parse(new Uri("https://music.163.com.evil.com/song?id=186016")));
        Assert.Null(NeteaseLink.Parse(new Uri("ftp://music.163.com/song?id=186016")));
    }

    [Fact]
    public void LinkParserExtractsNeteaseShareText()
    {
        const string share = "分享单曲: 《晴天》 https://y.music.163.com/m/song?id=186016&userid=123456 (@网易云音乐)";
        Assert.Empty(LinkParser.Extract(share));
        var links = LinkParser.ExtractSupported(share);
        var uri = Assert.Single(links);
        Assert.Equal("y.music.163.com", uri.Host);
        Assert.Single(ClipboardPolicy.Links(share));
    }

    [Fact]
    public void LinkParserStillHandlesBilibiliLinks()
    {
        Assert.Single(LinkParser.Extract("https://www.bilibili.com/video/BV1xx411c7mD"));
        var bare = LinkParser.Extract("BV1xx411c7mD");
        Assert.Equal("https://www.bilibili.com/video/BV1xx411c7mD", Assert.Single(bare).AbsoluteUri);
    }

    // ---------------------------------------------------------------------
    // 音质
    // ---------------------------------------------------------------------

    [Fact]
    public void NeteaseQualityLevelsMatchDesign()
    {
        Assert.Equal(new[] { 128, 192, 320, 999, 1900, 2000 }, NeteaseQuality.Levels.Select(l => l.Code).ToArray());
        Assert.Equal(new[] { "标准", "高品", "极高", "无损", "Hi-Res", "母带" },
            NeteaseQuality.Levels.Select(l => l.Label).ToArray());
        Assert.False(NeteaseQuality.LevelFor(128).Vip);
        Assert.True(NeteaseQuality.LevelFor(999).Vip);
        Assert.Equal("flac", NeteaseQuality.LevelFor(999).Container);
        Assert.Equal("exhigh", NeteaseQuality.LevelFor(320).Level);
        Assert.Equal(320, NeteaseQuality.LevelFor(500).Code);
    }

    [Fact]
    public void NeteaseQualityVariantsRespectMaxBitrate()
    {
        Assert.Equal(new[] { 128, 192, 320, 999 },
            NeteaseQuality.Variants(SongItem(999000)).Select(v => v.Quality).ToArray());
        Assert.Equal(new[] { 128, 192 },
            NeteaseQuality.Variants(SongItem(192000)).Select(v => v.Quality).ToArray());
        Assert.Equal(new[] { 128 },
            NeteaseQuality.Variants(SongItem(100000)).Select(v => v.Quality).ToArray());
        Assert.Equal(6, NeteaseQuality.Variants(SongItem(2000000)).Count);
        Assert.Equal(6, NeteaseQuality.Variants(SongItem(0)).Count);
    }

    [Fact]
    public void NeteaseQualityDefaultCodePrefersExhigh()
    {
        Assert.Equal(320, NeteaseQuality.DefaultCode(SongItem(999000)));
        Assert.Equal(320, NeteaseQuality.DefaultCode(SongItem(2000000)));
        Assert.Equal(192, NeteaseQuality.DefaultCode(SongItem(192000)));
        Assert.Equal(128, NeteaseQuality.DefaultCode(SongItem(100000)));
        Assert.Equal(320, NeteaseQuality.DefaultCode(SongItem(0)));
    }

    [Fact]
    public void NeteaseQualityTrackForBuildsAudioTrack()
    {
        var track = NeteaseQuality.TrackFor(SongItem(999000), 999);
        Assert.Equal("FLAC", track.Codec);
        Assert.Equal(999, track.Bitrate);
        Assert.Equal(".flac", track.Extension);
        Assert.Equal("晴天", track.Tags?.Title);
        Assert.Equal("周杰伦", track.Tags?.Artist);
        Assert.Equal(269d, track.Duration, 3);

        Assert.Equal(".flac", NeteaseQuality.ExtensionFor(999));
        Assert.Equal(".mp3", NeteaseQuality.ExtensionFor(320));
        Assert.Equal(10760000L, NeteaseQuality.EstimatedBytes(269, 320));
        Assert.Null(NeteaseQuality.EstimatedBytes(0, 320));
        Assert.Equal(999, NeteaseQuality.CapKbps(999000));
        Assert.Equal(320, NeteaseQuality.CapKbps(320));
    }

    // ---------------------------------------------------------------------
    // 会话与 cookie
    // ---------------------------------------------------------------------

    [Fact]
    public void NeteaseSessionValidatesAuthCookie()
    {
        Assert.True(NeteaseSession.HasAuthCookie("MUSIC_U=abc; __csrf=def"));
        Assert.False(NeteaseSession.HasAuthCookie("NMTID=abc"));
        Assert.False(NeteaseSession.HasAuthCookie(null));

        Assert.Equal("MUSIC_U=abc; __csrf=def", NeteaseSession.Validate("Cookie: MUSIC_U=abc; __csrf=def"));
        Assert.Contains("MUSIC_U=abc", NeteaseSession.Validate("MUSIC_U=abc"));

        var error = Assert.Throws<BiliException>(() => NeteaseSession.Validate("NMTID=abc"));
        Assert.Equal(BiliErrorKind.NeteaseSession, error.Kind);
    }

    [Fact]
    public void NeteaseSessionImportsNetscapeCookiesFiltered()
    {
        var netscape =
            "# Netscape HTTP Cookie File\n" +
            ".music.163.com\tTRUE\t/\tFALSE\t4102444800\tMUSIC_U\tabc123\n" +
            ".music.163.com\tTRUE\t/\tFALSE\t4102444800\t__csrf\tcsrf-value\n" +
            "example.com\tTRUE\t/\tFALSE\t4102444800\tOTHER\tnope\n";
        var header = NeteaseSession.FromNetscape(netscape);
        Assert.Contains("MUSIC_U=abc123", header);
        Assert.Contains("__csrf=csrf-value", header);
        Assert.DoesNotContain("OTHER", header);

        var withChinese = NeteaseSession.FromCookieHeader("MUSIC_U=abc; __csrf=def");
        Assert.Equal("MUSIC_U=abc; __csrf=def", withChinese);
    }

    [Fact]
    public void NeteaseSessionExpiredCookiesAreSkipped()
    {
        var expired =
            "# Netscape HTTP Cookie File\n" +
            ".music.163.com\tTRUE\t/\tFALSE\t1000000000\tMUSIC_U\tabc\n";
        Assert.Throws<BiliException>(() => NeteaseSession.FromNetscape(expired));
    }

    [Fact]
    public void NeteaseSessionMergePrefersLaterValues()
    {
        var merged = NeteaseSession.Merge("MUSIC_U=old; a=1", "MUSIC_U=new; b=2");
        Assert.Contains("MUSIC_U=new", merged);
        Assert.Contains("a=1", merged);
        Assert.Contains("b=2", merged);
        Assert.DoesNotContain("MUSIC_U=old", merged);
    }

    // ---------------------------------------------------------------------
    // 客户端会话（不联网）
    // ---------------------------------------------------------------------

    [Fact]
    public void NeteaseClientRestoresAndExportsSession()
    {
        using var client = new NeteaseClient(new StubHandler());
        client.RestoreSession("MUSIC_U=token-value; __csrf=csrf-value; NMTID=nmtid");
        Assert.Equal(SessionState.Saved, client.SessionState);
        Assert.True(client.IsLoggedIn);

        var header = client.ExportCookieHeader();
        Assert.Contains("MUSIC_U=token-value", header);
        Assert.Equal("csrf-value", WeapiCrypto.CsrfToken(header));

        client.ClearSession();
        Assert.Equal(SessionState.Guest, client.SessionState);
        Assert.Equal(string.Empty, client.ExportCookieHeader());
    }

    [Fact]
    public async Task NeteaseClientRejectsInputWithoutNeteaseLink()
    {
        using var client = new NeteaseClient(new StubHandler());
        var error = await Assert.ThrowsAsync<BiliException>(() => client.ResolveAsync("hello"));
        Assert.Contains("网易云音乐链接", error.Message);
    }

    [Fact]
    public void NeteaseClientRestoreWithoutAuthCookieStaysGuest()
    {
        using var client = new NeteaseClient(new StubHandler());
        client.RestoreSession("NMTID=only-nmtid");
        Assert.Equal(SessionState.Guest, client.SessionState);
        Assert.False(client.IsLoggedIn);
    }

    // ---------------------------------------------------------------------
    // MediaRouter 路由（不联网）
    // ---------------------------------------------------------------------

    [Fact]
    public async Task MediaRouterRoutesNeteaseItems()
    {
        using var bili = new BiliClient(new StubHandler());
        using var netease = new NeteaseClient(new StubHandler());
        var router = new MediaRouter(bili, new YoutubeEngine(() => null, "bridge.py", () => null), () => false, netease);
        var item = SongItem(999000);

        var variants = await ((IMediaService)router).GetVariantsAsync(item);
        Assert.Equal(4, variants.Count);
        Assert.Equal(new[] { 128, 192, 320, 999 }, variants.Select(v => v.Quality).ToArray());

        Assert.Empty(await router.AudioAsync(item));

        var planError = await Assert.ThrowsAsync<InvalidOperationException>(
            () => ((IMediaService)router).GetPlanAsync(item, 320));
        Assert.Contains("网易云音乐", planError.Message);

        var output = new AudioOutput(NeteaseQuality.TrackFor(item, 320), 0);
        await Assert.ThrowsAsync<InvalidOperationException>(
            () => ((IAudioPlanSource)router).AudioPlanAsync(item, output, CancellationToken.None));
    }

    // ---------------------------------------------------------------------
    // BiliErrorKind / AuthRecovery / 文件名
    // ---------------------------------------------------------------------

    [Fact]
    public void NeteaseErrorKindsAndRecoveryCopy()
    {
        Assert.True(Enum.IsDefined(typeof(BiliErrorKind), BiliErrorKind.NeteaseSession));
        Assert.True(Enum.IsDefined(typeof(BiliErrorKind), BiliErrorKind.NeteaseVip));

        Assert.True(AuthRecovery.NeedsLogin(BiliErrorKind.NeteaseSession, SessionState.Guest));
        Assert.False(AuthRecovery.NeedsLogin(BiliErrorKind.NeteaseVip, SessionState.Guest));
        Assert.Contains("网易云音乐登录已过期", AuthRecovery.Message(BiliErrorKind.NeteaseSession, SessionState.Guest));
        Assert.Contains("VIP", AuthRecovery.Message(BiliErrorKind.NeteaseVip, SessionState.Guest));
    }

    [Fact]
    public void FileNamingUsesArtistAndTitleForNetease()
    {
        var item = SongItem();
        Assert.Equal("周杰伦 - 晴天.mp3", FileNaming.Render(item, extension: ".mp3"));
        Assert.Equal("03 周杰伦 - 晴天.flac",
            FileNaming.Render(SongItem(2000000, "ne:playlist:3778678", 3), extension: ".flac"));
        Assert.Equal("我的晴天.mp3", FileNaming.Render(item, custom: "我的晴天", extension: ".mp3"));
        Assert.Equal("1-晴天.mp3", FileNaming.Render(item, template: "{index}-{title}", extension: ".mp3"));
    }

    // ---------------------------------------------------------------------
    // 辅助
    // ---------------------------------------------------------------------

    private static MediaItem SongItem(int maxBitrate = 2000000, string? playlistId = null, int index = 1) => new(
        "ne:186016", "晴天", "周杰伦", "https://p1.music.126.net/cover.jpg", MediaKind.Video,
        0, "", 0, 0, index, "https://music.163.com/song?id=186016",
        PartCount: 1, YoutubeId: null, PlaylistId: playlistId, Music: true, X: null,
        Netease: new NeteaseSong("186016", "周杰伦", "叶惠美", "https://p1.music.126.net/cover.jpg", 269000, maxBitrate, 0));

    private static byte[] Hex(string value) => Convert.FromHexString(value);

    private static string HexOf(ReadOnlySpan<byte> value) => Convert.ToHexString(value).ToLowerInvariant();

    private static byte[] AudioFixture(ReadOnlySpan<byte> header)
    {
        var payload = new byte[163_853];
        for (var i = 0; i < payload.Length; i++) payload[i] = (byte)(i * 31 + 7);
        header.CopyTo(payload);
        return payload;
    }

    private static byte[] QmcWithFooter(byte[] encrypted, string keyText, bool qTag)
    {
        var key = Encoding.ASCII.GetBytes(qTag ? keyText + ",123456,2" : keyText);
        var file = new byte[encrypted.Length + key.Length + (qTag ? 8 : 4)];
        encrypted.CopyTo(file, 0);
        key.CopyTo(file, encrypted.Length);
        var trailer = file.AsSpan(encrypted.Length + key.Length);
        if (qTag)
        {
            BinaryPrimitives.WriteInt32BigEndian(trailer, key.Length);
            "QTag"u8.CopyTo(trailer[4..]);
        }
        else BinaryPrimitives.WriteInt32LittleEndian(trailer, key.Length);
        return file;
    }

    [Theory]
    [InlineData(true, 320)]
    [InlineData(false, 192)]
    public async Task NeteaseClientRejectsTrialUrlAndDegradesToPlayableLevel(bool levelReported, int expectedQuality)
    {
        var temp = Path.Combine(Path.GetTempPath(), "netease-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(temp);
        try
        {
            var seenCdnCookie = false;
            var sawRedirect = false;
            var mp3Bytes = MinimalMp3();
            using var handler = new DelegateHandler(req =>
            {
                var uri = req.RequestUri!.AbsoluteUri;
                if (uri.Contains("/api/song/enhance/player/url/v1", StringComparison.Ordinal))
                {
                    if (uri.Contains("level=lossless", StringComparison.Ordinal))
                        return JsonResponse("""{"code":200,"data":[{"url":"http://m701.music.126.net/trial.mp3","br":128000,"type":"mp3","level":"standard","code":200,"freeTrialInfo":{"start":0,"end":30}}]}""");
                    if (uri.Contains("level=exhigh", StringComparison.Ordinal))
                        return JsonResponse(levelReported
                            ? """{"code":200,"data":[{"url":"http://m701.music.126.net/full-redirect.mp3","br":192000,"type":"mp3","level":"exhigh","code":200,"freeTrialInfo":null}]}"""
                            : """{"code":200,"data":[{"url":"http://m701.music.126.net/full-redirect.mp3","br":192000,"type":"mp3","code":200,"freeTrialInfo":null}]}""");
                }
                if (uri.Contains("/weapi/song/enhance/player/url", StringComparison.Ordinal))
                    return JsonResponse("""{"code":200,"data":[{"url":null,"code":404}]}""");
                if (uri == "https://m701.music.126.net/full-redirect.mp3")
                {
                    seenCdnCookie |= req.Headers.Contains("Cookie");
                    sawRedirect = true;
                    var redirect = new HttpResponseMessage(HttpStatusCode.Found);
                    redirect.Headers.Location = new Uri("https://m801.music.126.net/final.mp3");
                    return redirect;
                }
                if (uri == "https://m801.music.126.net/final.mp3")
                {
                    seenCdnCookie |= req.Headers.Contains("Cookie");
                    return new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(mp3Bytes) };
                }
                return JsonResponse("""{"code":200,"data":[]}""");
            });
            using var client = new NeteaseClient(handler);
            var download = await client.FetchAsync(SongItem(999000), 999, temp);
            Assert.True(sawRedirect);
            Assert.False(seenCdnCookie);
            Assert.EndsWith(".mp3", download.Path, StringComparison.OrdinalIgnoreCase);
            Assert.Equal("MP3", download.Track.Codec);
            Assert.Equal(expectedQuality, download.Quality);
            Assert.Equal(mp3Bytes.Length, new FileInfo(download.Path).Length);
        }
        finally { if (Directory.Exists(temp)) Directory.Delete(temp, true); }
    }

    [Fact]
    public async Task NeteaseClientRetriesThreeTransientFailuresAndAppendsPartialResponse()
    {
        var temp = Directory.CreateTempSubdirectory("netease-range-").FullName;
        try
        {
            const int offset = 170;
            const string etag = "\"audio-revision\"";
            var bytes = MinimalMp3();
            var ranges = new List<string?>();
            var progress = new List<double>();
            using var client = new NeteaseClient(new DelegateHandler(request =>
            {
                if (request.RequestUri!.Host == "music.163.com")
                    return PlayerDownloadResponse("https://m701.music.126.net/audio.mp3", bytes.Length);

                ranges.Add(request.Headers.Range?.ToString());
                Assert.Equal("identity", request.Headers.AcceptEncoding.ToString());
                Assert.False(request.Headers.Contains("Cookie"));
                Assert.Equal(ranges.Count > 1 ? etag : null, request.Headers.IfRange?.ToString());
                if (ranges.Count == 1)
                {
                    var content = new StreamContent(new InterruptedDownloadStream(bytes[..offset]));
                    content.Headers.ContentLength = bytes.Length;
                    return new HttpResponseMessage(HttpStatusCode.OK) { Content = content, Headers = { ETag = new(etag) } };
                }
                if (ranges.Count < 4) return new HttpResponseMessage(HttpStatusCode.ServiceUnavailable);
                return PartialAudio(bytes, offset, etag);
            }));

            var download = await client.FetchAsync(SongItem(), 320, temp, progress.Add);

            Assert.Equal(new[] { null, $"bytes={offset}-", $"bytes={offset}-", $"bytes={offset}-" }, ranges);
            Assert.Equal(bytes, await File.ReadAllBytesAsync(download.Path));
            Assert.Equal(1d, progress[^1]);
            Assert.Single(Directory.GetFiles(temp));
        }
        finally { Directory.Delete(temp, true); }
    }

    [Theory]
    [InlineData("resume")]
    [InlineData("416")]
    [InlineData("wrong-offset")]
    [InlineData("ignored-range")]
    [InlineData("new-checksum")]
    public async Task NeteaseClientResumesAcrossSignedUrlsAndResetsUnusableRanges(string scenario)
    {
        var temp = Directory.CreateTempSubdirectory("netease-range-").FullName;
        try
        {
            const int offset = 170;
            var bytes = MinimalMp3();
            var replacement = bytes.ToArray();
            replacement[20] = 0x34;
            var ranges = new List<string?>();
            var resolutions = 0;
            using var pause = new CancellationTokenSource();
            using var client = new NeteaseClient(new DelegateHandler(request =>
            {
                if (request.RequestUri!.Host == "music.163.com")
                {
                    var checksum = scenario == "new-checksum" && resolutions == 1 ? new string('b', 32) : new string('a', 32);
                    return PlayerDownloadResponse($"https://m701.music.126.net/audio.mp3?token=signed-{++resolutions}", bytes.Length, checksum);
                }

                ranges.Add(request.Headers.Range?.ToString());
                Assert.Null(request.Headers.IfRange);
                Assert.Equal($"?token=signed-{resolutions}", request.RequestUri.Query);
                if (ranges.Count == 1)
                {
                    var content = new ByteArrayContent(bytes[..offset]);
                    content.Headers.ContentLength = bytes.Length;
                    return new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
                }
                if (ranges.Count == 2)
                {
                    if (scenario == "resume") return PartialAudio(bytes, offset);
                    if (scenario == "416") return new HttpResponseMessage(HttpStatusCode.RequestedRangeNotSatisfiable);
                    if (scenario == "wrong-offset") return PartialAudio(replacement, offset + 1);
                }
                return new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(replacement) };
            }));

            await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
                client.FetchAsync(SongItem(), 320, temp, _ => pause.Cancel(), pause.Token));
            var partial = Path.Combine(temp, "song.mp3.part");
            Assert.Equal(offset, new FileInfo(partial).Length);
            Assert.False(File.Exists(Path.Combine(temp, "song.mp3")));
            Assert.DoesNotContain("signed-1", await File.ReadAllTextAsync(partial + ".json"));

            var download = await client.FetchAsync(SongItem(), 320, temp);

            Assert.Equal(2, resolutions);
            var expected = scenario switch
            {
                "416" or "wrong-offset" => new[] { null, $"bytes={offset}-", null },
                "new-checksum" => new string?[] { null, null },
                _ => new[] { null, $"bytes={offset}-" }
            };
            Assert.Equal(expected, ranges);
            Assert.Equal(scenario == "resume" ? bytes : replacement, await File.ReadAllBytesAsync(download.Path));
            Assert.Single(Directory.GetFiles(temp));
        }
        finally { Directory.Delete(temp, true); }
    }

    [Theory]
    [InlineData("https://localhost/media")]
    [InlineData("https://music.163.com.example/media")]
    [InlineData("https://user@m701.music.126.net/media")]
    [InlineData("https://m701.music.126.net:8443/media")]
    public async Task RejectsUnexpectedMediaRedirectBeforeSendingRequest(string location)
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            var requests = 0;
            using var client = new NeteaseClient(new DelegateHandler(request =>
            {
                if (request.RequestUri!.Host == "music.163.com")
                    return PlayerDownloadResponse("https://m701.music.126.net/audio.mp3", 10);
                requests++;
                return new HttpResponseMessage(HttpStatusCode.Redirect) { Headers = { Location = new Uri(location) } };
            }));
            await Assert.ThrowsAsync<BiliException>(() => client.FetchAsync(SongItem(), 320, root.FullName));
            Assert.Equal(1, requests);
            Assert.Empty(root.GetFiles());
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public async Task UnvalidatedPartialRestartsAndRejectsSmallerFullResponse()
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            var audio = MinimalMp3();
            var calls = 0;
            using var pause = new CancellationTokenSource();
            using var client = new NeteaseClient(new DelegateHandler(request =>
            {
                if (request.RequestUri!.Host == "music.163.com")
                    return PlayerDownloadResponse("https://m701.music.126.net/audio.mp3", audio.Length);
                Assert.Null(request.Headers.Range);
                var content = new ByteArrayContent(audio[..100]);
                if (++calls == 1) content.Headers.ContentLength = audio.Length;
                return new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
            }));
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
                client.FetchAsync(SongItem(), 320, root.FullName, _ => pause.Cancel(), pause.Token));
            await Assert.ThrowsAsync<BiliException>(() => client.FetchAsync(SongItem(), 320, root.FullName));
            Assert.Equal(2, calls);
            Assert.False(File.Exists(Path.Combine(root.FullName, "song.mp3")));
            Assert.Equal(100, new FileInfo(Path.Combine(root.FullName, "song.mp3.part")).Length);
        }
        finally { root.Delete(true); }
    }

    private static HttpResponseMessage PlayerDownloadResponse(string url, int size, string? md5 = null) =>
        JsonResponse(JsonSerializer.Serialize(new
        {
            code = 200,
            data = new[] { new { url, size, md5, br = 320000, type = "mp3", level = "exhigh", code = 200 } }
        }));

    private static HttpResponseMessage PartialAudio(byte[] bytes, int offset, string? etag = null)
    {
        var content = new ByteArrayContent(bytes[offset..]);
        content.Headers.ContentRange = new ContentRangeHeaderValue(offset, bytes.Length - 1, bytes.Length);
        var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
        if (etag != null) response.Headers.ETag = new EntityTagHeaderValue(etag);
        return response;
    }

    private sealed class InterruptedDownloadStream(byte[] firstBytes) : MemoryStream(firstBytes)
    {
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default) =>
            Position == Length ? ValueTask.FromException<int>(new IOException("Mock connection failure")) :
                base.ReadAsync(buffer, cancellationToken);
    }

    [Fact]
    public async Task NeteaseClientThrowsVipWhenOnlyTrialAvailable()
    {
        var temp = Path.Combine(Path.GetTempPath(), "netease-trial-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(temp);
        try
        {
            using var handler = new DelegateHandler(_ => JsonResponse(
                """{"code":200,"data":[{"url":"https://m701.music.126.net/trial.mp3","br":128000,"type":"mp3","level":"standard","code":200,"freeTrialInfo":{"start":0,"end":30}}]}"""));
            using var client = new NeteaseClient(handler);
            var error = await Assert.ThrowsAsync<BiliException>(() => client.FetchAsync(SongItem(999000), 320, temp));
            Assert.Equal(BiliErrorKind.NeteaseVip, error.Kind);
        }
        finally { if (Directory.Exists(temp)) Directory.Delete(temp, true); }
    }

    [Fact]
    public async Task NeteaseClientQrUsesWeapiAndCarriesCookiesBetweenRequests()
    {
        const string key = "key+/=";
        var requests = new List<(string Path, Task<string> Body)>();
        using var handler = new DelegateHandler(request =>
        {
            Assert.Equal(HttpMethod.Post, request.Method);
            Assert.Equal("music.163.com", request.RequestUri!.Host);
            Assert.Equal("https://music.163.com/", request.Headers.Referrer!.AbsoluteUri);
            Assert.Equal("https://music.163.com", Assert.Single(request.Headers.GetValues("Origin")));
            Assert.Equal("application/x-www-form-urlencoded", request.Content!.Headers.ContentType!.MediaType);
            var path = request.RequestUri.AbsolutePath;
            requests.Add((path, request.Content.ReadAsStringAsync()));

            var cookie = Assert.Single(request.Headers.GetValues("Cookie"));
            if (path == "/weapi/login/qrcode/unikey")
            {
                Assert.Contains("__remember_me=true", cookie);
                Assert.Contains("NMTID=", cookie);
                var response = JsonResponse("""{"code":200,"unikey":"key+/="}""");
                response.Headers.TryAddWithoutValidation("Set-Cookie", "NMTID=qr-session; Path=/; Secure");
                return response;
            }

            Assert.Equal("/weapi/login/qrcode/client/login", path);
            Assert.Contains("NMTID=qr-session", cookie);
            var confirmed = JsonResponse("""{"code":803,"nickname":"扫码用户","userId":123}""");
            confirmed.Headers.TryAddWithoutValidation("Set-Cookie", "MUSIC_U=qr-auth; Path=/; Secure; HttpOnly");
            return confirmed;
        });
        using var client = new NeteaseClient(handler);

        var login = await client.CreateQrLoginAsync();
        Assert.Equal(key, login.Key);
        Assert.Equal("https://music.163.com/login?codekey=key%2B%2F%3D", login.Content);
        var result = await client.PollQrLoginAsync(login.Key);
        Assert.Equal(NeteaseQrState.Confirmed, result.State);
        Assert.Contains("MUSIC_U=qr-auth", result.CookieHeader);
        Assert.Equal(123, result.UserId);
        Assert.Equal(["/weapi/login/qrcode/unikey", "/weapi/login/qrcode/client/login"], requests.Select(r => r.Path));

        foreach (var request in requests)
        {
            var form = (await request.Body).Split('&').Select(part => part.Split('=', 2))
                .ToDictionary(pair => pair[0], pair => WebUtility.UrlDecode(pair[1]), StringComparer.Ordinal);
            Assert.Equal(2, form.Count);
            Assert.NotEmpty(Convert.FromBase64String(form["params"]));
            Assert.Matches("^[a-f0-9]{256}$", form["encSecKey"]);
        }
    }

    [Theory]
    [InlineData(null)]
    [InlineData("qr-key")]
    public void NeteaseQrWeapiPayloadUsesTypedParameters(string? key)
    {
        using var payload = JsonDocument.Parse(NeteaseClient.QrLoginPayload(key));
        var root = payload.RootElement;
        Assert.Equal(1, root.GetProperty("type").GetInt32());
        Assert.True(root.GetProperty("noCheckToken").GetBoolean());
        if (key != null) Assert.Equal(key, root.GetProperty("key").GetString());
        else Assert.False(root.TryGetProperty("key", out _));
    }

    [Theory]
    [InlineData("""{"code":8821,"message":"验证失败"}""")]
    [InlineData("""{"code":400,"message":"请切换其他登录方式"}""")]
    [InlineData("""{"code":400,"msg":"请升级版本再试"}""")]
    [InlineData("""{"code":400,"message":"","msg":"请升级新版本再试"}""")]
    public async Task NeteaseClientQrRiskResponseRequiresWebLogin(string json)
    {
        using var client = new NeteaseClient(new DelegateHandler(_ => JsonResponse(json)));

        var error = await Assert.ThrowsAsync<BiliException>(() => client.CreateQrLoginAsync());
        Assert.Equal(BiliErrorKind.NeteaseWebLoginRequired, error.Kind);
        var poll = await client.PollQrLoginAsync("qr-key");
        Assert.Equal(NeteaseQrState.WebLoginRequired, poll.State);
        Assert.Contains("网页登录", poll.Message);
        Assert.Equal(error.Message, poll.Message);
        Assert.Null(poll.CookieHeader);
    }

    [Fact]
    public async Task NeteaseClientQrReloginPrefersFreshJsonCookie()
    {
        using var handler = new DelegateHandler(_ => JsonResponse(
            """{"code":803,"cookie":"MUSIC_U=new-token; __csrf=new-csrf","nickname":"新用户","userId":42}"""));
        using var client = new NeteaseClient(handler);
        client.RestoreSession("MUSIC_U=old-token; __csrf=old-csrf", "旧用户");
        var poll = await client.PollQrLoginAsync("qr-key");
        Assert.Equal(NeteaseQrState.Confirmed, poll.State);
        Assert.Contains("MUSIC_U=new-token", poll.CookieHeader);
        Assert.DoesNotContain("MUSIC_U=old-token", poll.CookieHeader);

        var blankPageUrl = SongItem() with { PageUrl = "" };
        Assert.Equal("https://music.163.com/song?id=186016", blankPageUrl.CanonicalPageUrl());
    }

    [Fact]
    public async Task NeteaseClientPlaylistUsesApiEndpoint()
    {
        var paths = new List<string>();
        using var handler = new DelegateHandler(req =>
        {
            paths.Add(req.RequestUri!.AbsolutePath);
            if (req.RequestUri.AbsolutePath == "/api/v6/playlist/detail")
                return JsonResponse("""{"code":200,"playlist":{"name":"测试歌单","trackIds":[{"id":186016}],"tracks":[{"id":186016,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美","picUrl":"http://p1.music.126.net/a.jpg"},"dt":269000,"fee":0,"st":0}]}}""");
            return JsonResponse("""{"code":404}""");
        });
        using var client = new NeteaseClient(handler);
        var catalogs = await client.ResolveAsync("https://music.163.com/playlist?id=3778678");
        var catalog = Assert.Single(catalogs);
        Assert.Equal("测试歌单", catalog.Title);
        Assert.Single(catalog.Items);
        Assert.Contains("/api/v6/playlist/detail", paths);
    }

    [Fact]
    public void LegacySettingsDisableOptionalDownloadExtras()
    {
        var settings = JsonSerializer.Deserialize<AppSettings>("""{"DownloadDirectory":"D:/Music"}""")!;
        Assert.False(settings.SaveNeteaseLyrics);
        Assert.False(settings.EmbedNeteaseLyrics);
        Assert.False(settings.DownloadVideoSubtitles);
    }

    [Theory]
    [InlineData(false, false, false, false, false)]
    [InlineData(true, false, false, false, false)]
    [InlineData(false, true, false, false, false)]
    [InlineData(true, true, false, false, false)]
    [InlineData(true, true, true, false, false)]
    [InlineData(true, true, false, true, false)]
    [InlineData(true, true, false, true, true)]
    public async Task DownloadQueueNeteaseDowngradePublishesOptionalLyricsWithActualAudioName(
        bool saveLyrics, bool embedLyrics, bool failLyrics, bool groupCollections, bool nameFromTemplate)
    {
        var root = Path.Combine(Path.GetTempPath(), "netease-queue-" + Guid.NewGuid().ToString("N"));
        // Exercise both the real-extension tag staging file and the .lrc in a deep collection.
        var downloadRoot = Path.Combine(root, nameFromTemplate ? new string('d', 224 - root.Length) : "out");
        var outputDir = groupCollections ? Path.Combine(downloadRoot, "歌单_现场_录音") : downloadRoot;
        Directory.CreateDirectory(root);
        try
        {
            const string lyrics = "[00:01.23]晴天\n[00:01.23]晴朗的一天\n";
            var item = SongItem(999000, playlistId: "ne:playlist:123") with { CollectionTitle = "歌单:现场/录音" };
            var mp3Bytes = MinimalMp3();
            var actualStem = nameFromTemplate ? "晴天 - 极高" : "周杰伦 - 晴天";
            var existingSidecar = Path.Combine(outputDir, actualStem + ".lrc");
            if (saveLyrics)
            {
                Directory.CreateDirectory(outputDir);
                File.WriteAllText(existingSidecar, "已有歌词");
            }
            var lyricRequests = 0;
            var stubNetease = new StubNeteaseService(work =>
            {
                var file = Path.Combine(work, "song.mp3");
                File.WriteAllBytes(file, mp3Bytes);
                var track = new AudioTrack("ne:186016-exhigh", "MP3", 320, "zh", 2, 1, false, mp3Bytes.Length, mp3Bytes.Length,
                    new MusicTags("晴天", "周杰伦", "叶惠美", ""), "mp3", false);
                return new NeteaseDownload(file, track);
            }, songId =>
            {
                Interlocked.Increment(ref lyricRequests);
                return failLyrics ? throw new HttpRequestException("lyric request failed") : lyrics;
            });
            using var bili = new BiliClient(new StubHandler());
            var router = new MediaRouter(bili, new YoutubeEngine(() => null, "bridge.py", () => null), () => false);
            var store = new TaskStore(root);
            await using var queue = new DownloadQueue(router, store, Path.Combine(root, "cache"),
                () => Path.Combine(root, "missing-ffmpeg.exe"), stubNetease,
                () => new AppSettings(downloadRoot, SaveNeteaseLyrics: saveLyrics, EmbedNeteaseLyrics: embedLyrics,
                    AutoCollectionDirectory: groupCollections));
            var flacOutput = new AudioOutput(NeteaseQuality.TrackFor(item, 999), 0);
            await queue.AddAsync([item], 999, downloadRoot,
                new Dictionary<string, string> { [item.Id] = nameFromTemplate ? "晴天 - 无损.flac" : "周杰伦 - 晴天.flac" },
                flacOutput.Track.Id, flacOutput, fileNameTemplate: nameFromTemplate ? "{title} - {quality}" : null);

            var deadline = DateTime.UtcNow.AddSeconds(10);
            DownloadTaskData? task = null;
            while (DateTime.UtcNow < deadline)
            {
                task = Assert.Single(queue.Snapshot());
                if (task.State is DownloadState.Completed or DownloadState.Failed) break;
                await Task.Delay(50);
            }
            Assert.NotNull(task);
            Assert.Equal(DownloadState.Completed, task!.State);
            Assert.Equal(999, task.Quality);
            Assert.Equal("ne:186016-exhigh", task.AudioOutput?.Track.Id);
            Assert.Equal(0, await queue.EnqueueAsync([item], 999, downloadRoot, audio: flacOutput));
            Assert.Equal(0, await queue.EnqueueAsync([item with { Id = "other-playlist:186016" }], 999, downloadRoot));
            var lyricStatus = failLyrics ? DownloadExtraStatus.Failed : DownloadExtraStatus.Saved;
            var expected = saveLyrics || embedLyrics ? new DownloadExtraResults(
                LyricsFile: saveLyrics ? lyricStatus : DownloadExtraStatus.NotRequested,
                EmbeddedLyrics: embedLyrics ? lyricStatus : DownloadExtraStatus.NotRequested) : null;
            Assert.Equal(expected, task.Extras);
            Assert.Equal(expected, Assert.Single(store.Load()).Extras);
            if (failLyrics) Assert.Contains("附加内容保存失败", task.Message);
            Assert.NotNull(task.FilePath);
            Assert.Equal(outputDir, task.Directory);
            Assert.Equal(outputDir, Path.GetDirectoryName(task.FilePath));
            Assert.All(Directory.GetFiles(outputDir), path => Assert.True(path.Length < 260));
            Assert.EndsWith(".mp3", task.FilePath!, StringComparison.OrdinalIgnoreCase);
            Assert.True(File.Exists(task.FilePath));
            Assert.Equal(saveLyrics || embedLyrics ? 1 : 0, Volatile.Read(ref lyricRequests));
            if (saveLyrics) Assert.Equal("已有歌词", File.ReadAllText(existingSidecar));
            var hasNewSidecar = saveLyrics && !failLyrics;
            Assert.Equal(actualStem + (hasNewSidecar ? " (1).mp3" : ".mp3"), task.FinalFileName);
            if (hasNewSidecar)
                Assert.Equal(lyrics, File.ReadAllText(Path.ChangeExtension(task.FilePath!, ".lrc")));
            Assert.Equal((saveLyrics ? 1 : 0) + (hasNewSidecar ? 1 : 0), Directory.GetFiles(outputDir, "*.lrc").Length);
            using var tagged = TagLib.File.Create(task.FilePath!, TagLib.ReadStyle.None);
            if (embedLyrics && !failLyrics) Assert.Equal(lyrics, tagged.Tag.Lyrics);
            else Assert.True(string.IsNullOrEmpty(tagged.Tag.Lyrics));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            if (Directory.Exists(root)) try { Directory.Delete(root, true); } catch (IOException) { }
        }
    }

    [Theory]
    [InlineData(0, DownloadState.Completed)]
    [InlineData(192, DownloadState.Completed)]
    [InlineData(320, DownloadState.Paused)]
    public async Task RestoredDowngradeDeduplicatesBySongRequestedQualityAndEncoder(int rate, DownloadState state)
    {
        var root = Directory.CreateTempSubdirectory("bili-identity-");
        try
        {
            var song = SongItem();
            var store = new TaskStore(root.FullName);
            var actual = new AudioOutput(NeteaseQuality.TrackFor(song, 128), rate);
            var requested = new AudioOutput(NeteaseQuality.TrackFor(song, 999), rate);
            await store.SaveAsync(new(Guid.NewGuid(), song, 999, root.FullName, State: state, AudioOutput: actual));
            using var bili = new BiliClient(new StubHandler());
            await using var queue = new DownloadQueue(bili, store, Path.Combine(root.FullName, "work"), () => "");
            var alias = song with { Id = "alternate-id", PlaylistId = "ne:playlist:12" };
            Assert.Equal(0, await queue.EnqueueAsync([alias], 999, root.FullName, audio: requested));
            Assert.Equal(1, await queue.EnqueueAsync([song], 128, root.FullName, audio: actual));
            Assert.Equal(1, await queue.EnqueueAsync([song], 999, root.FullName,
                audio: requested with { Mp3Kbps = rate == 0 ? 320 : 0 }));
            if (rate != 0)
                Assert.Equal(1, await queue.EnqueueAsync([song], 999, root.FullName,
                    audio: requested with { Mp3Kbps = 128 }));
            var other = song with { Netease = song.Netease! with { SongId = "42" } };
            Assert.Equal(1, await queue.EnqueueAsync([other], 999, root.FullName, audio: requested));
            Assert.Equal(state == DownloadState.Completed ? 1 : 0,
                await queue.EnqueueAsync([alias], 999, root.FullName, audio: requested, allowCompletedDuplicate: true));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    private static byte[] MinimalMp3()
    {
        // Minimal ID3v2.3 header (10 bytes, size=0) + one MPEG1 Layer3 128kbps 44.1kHz stereo frame (417 bytes).
        var data = new byte[10 + 417];
        data[0] = (byte)'I'; data[1] = (byte)'D'; data[2] = (byte)'3'; data[3] = 3;
        data[10] = 0xFF; data[11] = 0xFB; data[12] = 0x90; data[13] = 0x00;
        return data;
    }

    private static HttpResponseMessage JsonResponse(string json) => new(HttpStatusCode.OK)
    {
        Content = new StringContent(json, Encoding.UTF8, "application/json")
    };

    private sealed class DelegateHandler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(respond(request));
    }

    private sealed class StubNeteaseService(Func<string, NeteaseDownload> fetch, Func<string, string?>? lyrics = null) : INeteaseService
    {
        public Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
            Action<double>? progress, CancellationToken ct = default) => Task.FromResult(fetch(workDirectory));
        public Task<string?> GetLyricsAsync(string songId, CancellationToken ct = default) => Task.FromResult(lyrics?.Invoke(songId));
    }

    /// <summary>返回固定 JSON 的 HttpMessageHandler，用于不联网的客户端构造。</summary>
    private sealed class StubHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(
            HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("{}", Encoding.UTF8, "application/json")
            });
    }
}
