namespace BiliDownload.Core;

/// <summary>网易云音乐 .uc 缓存文件解密。</summary>
public static class UcDecoder
{
    public const string InvalidMessage = "无法识别网易云音乐缓存中的音频。文件可能已损坏。";

    public static DecodedAudio Decode(Stream input, Stream output)
    {
        using var bufferedInput = EncryptedAudio.BufferUnseekable(input);
        input = bufferedInput ?? input;
        if (bufferedInput != null) input.Position = 0;
        var length = input.Length - input.Position;
        var extension = EncryptedAudio.CopyAudio(input, output, length, InvalidMessage,
            static (chunk, _) =>
            {
                for (var i = 0; i < chunk.Length; i++) chunk[i] ^= 0xA3;
            }, requireAudioHeader: true);
        return EncryptedAudio.AudioResult(extension!, length);
    }
}
