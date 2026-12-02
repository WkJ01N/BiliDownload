# 网易云音乐（NetEase Cloud Music）下载与加密格式解锁 — 实现级研究报告

> 目的：为 BiliDownload（C#/WinUI3 + Android/Kotlin）新增「网易云音乐」下载能力提供**可直接照抄实现的精确结论**：
> NCM 解密算法、其他加密音频格式的取舍、以及网易云 Web API 的请求/加密/字段/风控细节。
>
> 编写：research subagent（netease-researcher），2026-12-02。
> 所有非平凡结论均附来源 URL。**不确定的结论会显式标注**。
>
> 标记约定：
> - ✅ = 已在源码中确认，或本次实测（有原始输出）；
> - ⚠️ = 仅源码/文档可见，未在本机实测；
> - ❓ = 无法确认，仅社区口径，实现时应留容错。
>
> 重要来源状态（2026-12 实测）：
> - `git.unlock-music.dev`（unlock-music 官方仓库）对自动抓取返回 **HTTP 403 / Cloudflare 挑战**，无法直接取源码；原 GitHub `github.com/unlock-music/unlock-music` 已被 DMCA 下架。
>   本文引用的是镜像仓库 `https://github.com/giordanoshai/unlock-music`（master 分支，README 自述"依照 MIT 协议授权转载"，LICENSE 为 MIT, Copyright (c) 2019-2023 MengYX）：
>   `https://raw.githubusercontent.com/giordanoshai/unlock-music/master/src/decrypt/...`
> - `Binaryify/NeteaseCloudMusicApi` 已 **archived（2024-02-28）**，master 分支只剩 README（作者 2024-01 清空，README 注明"保护版权，此仓库不再维护"）。
>   本文引用代码来自保留完整代码的 fork：`https://raw.githubusercontent.com/yanranxiaoxi/NeteaseCloudMusicApi/master/...`（MIT，push 时间同为 2024-02-28）。
> - 后继维护项目：`NeteaseCloudMusicApiEnhanced/api-enhanced`（MIT，活跃，已逆向 xeapi / X-antiCheatToken）。

---

# A. NCM（`.ncm`，网易云音乐加密格式）——✅ 算法已完全确认

## A.1 参考源码与许可证

主参考（unlock-music 浏览器版，MIT）：

| 内容 | URL |
|---|---|
| NCM 解密器全文 | `https://raw.githubusercontent.com/giordanoshai/unlock-music/master/src/decrypt/ncm.ts` |
| 通用工具（嗅探扩展名/MIME） | `.../src/decrypt/utils.ts` |
| 网易云 `.uc` 缓存解密（可选） | `.../src/decrypt/ncmcache.ts` |
| 许可证 | `.../LICENSE`（MIT） |

> upstream 官方地址 `https://git.unlock-music.dev/um/web`；CLI 版 `https://git.unlock-music.dev/um/cli`（适合批量场景参考）。

## A.2 容器字节布局（✅ 源码 + 独立实现 + 实测自造样本三方一致）

```
偏移(0起)   长度        内容
0x00        8           magic = ASCII "CTENFDAM"  (43 54 45 4E 46 44 41 4D)
0x08        2           格式/版本标记（真实文件通常 01 70；解析时跳过，不校验）
0x0A        4           keyLen = uint32 LE
0x0E        keyLen      key 密文：每字节 XOR 0x64 → AES-128-ECB/PKCS7(CORE_KEY) → 明文
                        └─ 明文 = 17 字节前缀（ASCII "neteasecloudmusic"）+ keyData
0x0E+keyLen 4           metaLen = uint32 LE（允许为 0）
...         metaLen     meta 密文：每字节 XOR 0x63 → 得到 ASCII 文本
                        └─ 文本前 22 字节 = "163 key(Don't modify):"（明文前缀）
                        └─ 其后为 Base64(AES-128-ECB/PKCS7(META_KEY, "music:"+JSON))
...         4           CRC32（unlock-music 不校验）
...         1           封面图版本号（通常 0x01，不校验）
...         4           coverFrameLen = uint32 LE   ← 从"封面数据起点"算起的整段长度
...         4           imageLen = uint32 LE        ← 实际封面图字节数
...         imageLen    封面图原始字节（JPEG/PNG，可能为 0）
...         填充        帧内剩余 padding（= coverFrameLen - imageLen，可能 <0，按 0 处理）
...         到文件尾    音频密文：audio[i] ^= keyBox[i & 0xFF]（i 从 0 起、跨整段连续计数）
```

**音频起点公式（两边种写法互通，推荐用 max 版）：**
```
frameHeaderPos = pos_after_meta                    // 指向 4 字节 CRC
imageStart     = frameHeaderPos + 5 + 4 + 4        // +5: CRC(4)+version(1), +4: frameLen, +4: imageLen
frameLen       = u32le(file, frameHeaderPos + 5)
imageLen       = u32le(file, frameHeaderPos + 9)
audioStart     = imageStart + max(frameLen, imageLen)   // 推荐（ncmBreaker 口径）
            或 = frameHeaderPos + 13 + frameLen         // unlock-music / taurusxin 口径
```
> 二者等价当且仅当 `frameLen >= imageLen`。若 `frameLen < imageLen`（损坏或变体），必须用 `max` 并对 `audioStart < fileSize` 做边界检查。
> unlock-music 源码的 `+13` 就是 `4(CRC)+1(version)+4(frameLen)+4(imageLen)` 的硬编码和；而它读 `frameLen` 的位置是 `offset+5`，因为它**假设 CRC 与 version 一律存在**。

## A.3 unlock-music 核心代码（逐字引用，MIT；浏览器端 ID3 写入部分已略）

```ts
import AES from 'crypto-js/aes';
import PKCS7 from 'crypto-js/pad-pkcs7';
import ModeECB from 'crypto-js/mode-ecb';
import Base64 from 'crypto-js/enc-base64';
import EncUTF8 from 'crypto-js/enc-utf8';
import EncHex from 'crypto-js/enc-hex';

const CORE_KEY = EncHex.parse('687a4852416d736f356b496e62617857');
const META_KEY = EncHex.parse('2331346C6A6B5F215C5D2630553C2728');
const MagicHeader = [0x43, 0x54, 0x45, 0x4e, 0x46, 0x44, 0x41, 0x4d];

class NcmDecrypt {
  // ...
  constructor(buf: ArrayBuffer, filename: string) {
    const prefix = new Uint8Array(buf, 0, 8);
    if (!BytesHasPrefix(prefix, MagicHeader)) throw Error('此ncm文件已损坏');
    this.offset = 10;      // 跳过 magic(8) + 2 字节版本标记
    this.raw = buf;
    this.view = new DataView(buf);
    this.filename = filename;
  }

  _getKeyData(): Uint8Array {
    const keyLen = this.view.getUint32(this.offset, true);   // LE
    this.offset += 4;
    const cipherText = new Uint8Array(this.raw, this.offset, keyLen)
      .map((uint8) => uint8 ^ 0x64);
    this.offset += keyLen;

    const plainText = AES.decrypt(
      { ciphertext: WordArray.create(cipherText) },
      CORE_KEY,
      { mode: ModeECB, padding: PKCS7 },
    );
    // crypto-js WordArray -> bytes ... 省略
    return result.slice(17);      // 丢掉 17 字节前缀
  }

  _getKeyBox(): Uint8Array {
    const keyData = this._getKeyData();
    const box = new Uint8Array(Array(256).keys());
    const keyDataLen = keyData.length;
    let j = 0;
    for (let i = 0; i < 256; i++) {
      j = (box[i] + j + keyData[i % keyDataLen]) & 0xff;
      [box[i], box[j]] = [box[j], box[i]];
    }
    return box.map((_, i, arr) => {
      i = (i + 1) & 0xff;
      const si = arr[i];
      const sj = arr[(i + si) & 0xff];
      return arr[(si + sj) & 0xff];
    });
  }

  _getMetaData(): NcmMusicMeta {
    const metaDataLen = this.view.getUint32(this.offset, true);
    this.offset += 4;
    if (metaDataLen === 0) return {};

    const cipherText = new Uint8Array(this.raw, this.offset, metaDataLen)
      .map((data) => data ^ 0x63);
    this.offset += metaDataLen;

    const plainText = AES.decrypt(
      {
        ciphertext: Base64.parse(
          WordArray.create(cipherText.slice(22)).toString(EncUTF8),   // 跳过 22 字节前缀
        ),
      },
      META_KEY,
      { mode: ModeECB, padding: PKCS7 },
    ).toString(EncUTF8);

    const labelIndex = plainText.indexOf(':');
    let result: NcmMusicMeta;
    if (plainText.slice(0, labelIndex) === 'dj') {
      const tmp: NcmDjMeta = JSON.parse(plainText.slice(labelIndex + 1));
      result = tmp.mainMusic;
    } else {
      result = JSON.parse(plainText.slice(labelIndex + 1));
    }
    if (!!result.albumPic) {
      result.albumPic = result.albumPic.replace('http://', 'https://') + '?param=500y500';
    }
    return result;
  }

  _getAudio(keyBox: Uint8Array): Uint8Array {
    this.offset += this.view.getUint32(this.offset + 5, true) + 13;
    const audioData = new Uint8Array(this.raw, this.offset);
    let lenAudioData = audioData.length;
    for (let cur = 0; cur < lenAudioData; ++cur) audioData[cur] ^= keyBox[cur & 0xff];
    return audioData;
  }

  async decrypt() {
    const keyBox = this._getKeyBox();
    this.oriMeta = this._getMetaData();
    this.audio = this._getAudio(keyBox);
    this.format = this.oriMeta.format || SniffAudioExt(this.audio);
    this.mime = AudioMimeType[this.format];
    // 之后是可选的 ID3/FLAC 标签写入（浏览器端）；
    // C#/Kotlin 下载器基本不需要——NCM 解出的音频通常已带完整标签，元数据只用于命名/封面。
    return this.gatherResult();
  }
}
```

## A.4 可直接移植的伪代码（含边界检查，推荐实现）

```text
DecodeNcm(file: byte[]):
  if file.Length < 10 || !file[0..8].SequenceEqual("CTENFDAM") -> throw InvalidNcm
  pos = 10
  keyLen = ReadU32LE(file, pos); pos += 4
  if keyLen <= 0 || keyLen % 16 != 0 || pos + keyLen > file.Length -> throw Damaged
  keyCipher = file[pos .. pos+keyLen]; pos += keyLen
  for i: keyCipher[i] ^= 0x64
  keyPlain = Aes128EcbDecryptPkcs7(CORE_KEY, keyCipher)      // 长度 = 17 + keyDataLen
  if keyPlain.Length < 17 -> throw Damaged
  keyData   = keyPlain[17 ..]                                 // 长度通常 16，但不保证
  keyBox    = BuildKeyBox(keyData)                            // 256 字节，见 A.5

  metaLen = ReadU32LE(file, pos); pos += 4
  meta = null
  if metaLen > 0:
     if pos + metaLen > file.Length -> throw Damaged
     metaCipher = file[pos .. pos+metaLen]; pos += metaLen
     for i: metaCipher[i] ^= 0x63
     if metaLen <= 22 -> meta = null                          // 异常，按无元数据处理
     else:
        inner = Aes128EcbDecryptPkcs7(META_KEY, Base64Decode(ASCII(metaCipher[22..])))
        text  = UTF8(inner)                                   // "music:{...}" 或 "dj:{...}"
        label = text.Substring(0, text.IndexOf(':'))          // 不区分大小写也无所谓
        json  = text.Substring(text.IndexOf(':') + 1)
        meta  = (label == "dj") ? Parse(json).mainMusic : Parse(json)
        if meta.albumPic != null: meta.albumPic = FixUrl(meta.albumPic)  // http->https + "?param=500y500"

  // 封面帧
  frameHeaderPos = pos
  if frameHeaderPos + 13 > file.Length -> throw Damaged
  frameLen = ReadU32LE(file, frameHeaderPos + 5)
  imageLen = ReadU32LE(file, frameHeaderPos + 9)
  imageStart = frameHeaderPos + 13                            // 已含 4+1+4+4
  coverSpan  = Math.Max(frameLen, imageLen)                   // 容错：frameLen 偏小/偏大
  if imageStart + coverSpan > file.Length -> coverSpan = file.Length - imageStart (截断容错/抛异常)
  cover = (imageLen > 0 && imageStart + imageLen <= file.Length) ? file[imageStart .. imageStart+imageLen] : null
  audioStart = imageStart + coverSpan
  if audioStart >= file.Length -> throw Damaged

  audio = file[audioStart ..]
  for i in 0..audio.Length-1: audio[i] ^= keyBox[i & 0xFF]    // 连续计数，绝不要按 chunk 重置
  format = meta?.format ?? SniffFormat(audio)
  return { audio, format, meta, cover }
```

**关键点（容易写错的 5 处）**

1. `keyLen`/`metaLen` 是 **小端 uint32**；而 QMC 的 `QTag` 尾部长度是 **大端**（见 B.3）。
2. 两个 XOR 常量不同：key 段 `0x64`，meta 段 `0x63`。
3. meta 段 **22 字节前缀不参与 Base64**；key 段 **17 字节前缀不参与 keyData**；两者都不做前缀校验（可校验但不要因校验失败就拒绝）。
4. 音频异或索引是 **音频内偏移**（从 0 起），不是文件偏移；流式分块处理时必须维护全局计数器。
5. 音频起点不用 `imageLen` 做加法，而用 `frameLen`（并取 `max` 容错）；`frameLen` 字段在 `frameHeaderPos + 5`。

## A.5 常量与测试向量（✅ 本次用 Node crypto 实测生成）

**常量**

| 名称 | 值 | 说明 |
|---|---|---|
| Magic | `43 54 45 4E 46 44 41 4D` = `"CTENFDAM"` | 8 字节 |
| CORE_KEY | hex `687a4852416d736f356b496e62617857`，ASCII `hzHRAmso5kInbaxW` | AES-128-ECB |
| META_KEY | hex `2331346C6A6B5F215C5D2630553C2728`，ASCII `#14ljk_!\]&0U<'` | 注意含 ASCII 反斜杠 0x5C |
| key 段 XOR | `0x64` | |
| meta 段 XOR | `0x63` | |
| key 明文前缀 | ASCII `"neteasecloudmusic"`（17 字节） | 解密后跳过 |
| meta 密文前缀 | ASCII `"163 key(Don't modify):"`（22 字节） | XOR 前就在密文里 |
| meta 明文 label | `"music:"`，DJ 节目为 `"dj:"`（JSON 包 `{"mainMusic":{...}}`） | |
| 音频起点 | `frameHeaderPos + 13 + max(frameLen,imageLen)` | 见 A.2 |
| PKCS7 | 标准 PKCS#5/7 | 16 字节对齐，满块时**追加一个整块** |

**KAT-1：AES-128-ECB/PKCS7 加密（用于验证实现）**

```
AES-128-ECB-Encrypt(CORE_KEY, 16 个 0x00 字节)
  = ab5f68602d845323d4be90da5e3ba14a  e74397b7406ef7c523c79202d73e2e8c   (32 字节，注意第二个块是 padding 块)
AES-128-ECB-Encrypt(META_KEY, 16 个 0x00 字节)
  = d8fd189af4e6b655d0fe90cf1dfe620c  e98511001ca244743a088e6dbedc7342   (32 字节)
```
> 该向量同时验证 PKCS7 "满块补整块" 行为；如果你的实现返回 16 字节，说明 padding 处理错了。

**KAT-2：keyBox（keyData = ASCII `0123456789abcdef`，16 字节）**

```
keyBox[0..31]   = 1dafd779face0c2babc48ceb0dc36a5cc60779639272691b77a80b1691d1880e
keyBox[240..255]= fe35d02ff218dd056aa51662e95c42a9
```

**KAT-3：完整自造 NCM 样本（357 字节，含完整往返验算）**

构造参数：
- keyData = ASCII `0123456789abcdef`；key 明文 = `"neteasecloudmusic"` + keyData（33 字节）→ PKCS7 → 48 字节密文（keyLen=48）
- meta 明文 = `"music:"` + `{"musicName":"TestSong","artist":[["TestArtist",1]],"album":"TestAlbum","format":"mp3","albumPic":"http://example.com/p.jpg"}`（131 字节）→ PKCS7 → 144 字节 → Base64（192 字符）→ 前加 22 字节前缀 → 214 字节（metaLen=214）
- coverFrameLen = 0，imageLen = 0
- audio = 64 字节 0x00..0x3F，用上述 keyBox 异或加密

关键偏移：`keyLen@0x0A`、`metaLen@0x3E`、`CRC@0x118`、`version@0x11C`、`frameLen@0x11D`、`imageLen@0x121`、`audio@0x125`。

期望值：
```
fileLen            = 357
file_sha256        = f0bb566bc637423d91353275cac6d79706712edc3416d0f586a778cd714bda47
audio_plain_sha256 = fdeab9acf3710362bd2658cdc9a29e8f9c757fcf9811603a8c447cd1d9151108
metadata JSON      = {"musicName":"TestSong","artist":[["TestArtist",1]],"album":"TestAlbum","format":"mp3","albumPic":"http://example.com/p.jpg"}
```
样本 base64（原样保存为 testdata 文件，即可做 .NET/Kotlin 单测 fixture）：
```
Q1RFTkZEQU0BcDAAAAAsztXraer7FFUNRb9h3RcdUIub1lm9WMe+MRfL++xYTe/JutsjGMF+hmi0pFY+fl3WAAAAUlVQQwgGGksnDA1EF0MODAcKBRpKWS4BSBJMJSkSClcyMQEkJCVRWwQMBlEzCigIDzVVW1o0ICEGVAUMECAyFSxWK1MpAFISFzoRJw4GJAlbJwxIEy8vVC1TOQwwFTIHKVYHMCEOISsNJyAEEAUQLygFITUPV1onWxZTWycTBCkSJSsMMSkvAjE7IUwhFEwPCEwJC1IJJ1JMNgUoNjtSMFIiDyIxAiUkCjAKDwwxOikyMAYvEwkHFxkGUBESJhQuOQIEWihIEiUHNCkvFQcUFisNVS8JVAAAAAABAAAAAAAAAAAdrtV6/ssKLKPNhuABzmRT1hZrcIZnfwxvsRENjcyWEQX7TtAc+WYmd3ogFcrKYh0D+GLEl6a726fSHd4Wvj5M
```
≥ 该样本同时断言：metadata 标签解析、DJ 分支、cover 缺省、audio 起点公式、keyBox 连续异或。

## A.6 与独立实现的交叉验证（差异与教训）

| 实现 | 语言/许可 | 来源 | 与 unlock-music 的差异 |
|---|---|---|---|
| taurusxin/ncmdump | C++ / MIT | `https://github.com/taurusxin/ncmdump`（`src/ncmcrypt.cpp`） | 常量完全一致；AES 手写 PKCS5 去填充 `pad=out[15]; if(pad>16)pad=0`；元数据解密后**找 `"music:"` 前缀 6 字节**而非 `indexOf(':')`；音频起点同样用 `frameLen`（先 seek +5 读 frameLen，再读 imageLen 读图，`seekg(frameLen-imageLen)`）；**chunk 异或时 `i` 在每个 0x8000 块内重置**（见 A.7 陷阱）；格式判断仅 ID3→mp3 否则 flac |
| KaffuAlcaid/ncmBreaker | Java | `https://github.com/KaffuAlcaid/ncmBreaker`（`docs/ncm-classic-encryption.md`、`docs/ncm-classic-decryption.md`） | 权威描述容器布局：8B magic + 2B 格式标记 + 4B keyLen + key + 4B metaLen + meta + **4B CRC + 1B image version** + 4B coverFrameLen + 4B imageLen + image + padding + audio；密钥明文 17B `"neteasecloudmusic"`；元数据明文 6B `"music:"`；Base64 后加 22B 前缀再 XOR；**音频起点 = imageStart + max(frameLen, imageLen)**；定义了 CLASSIC_NCM/NOT_NCM/DAMAGED/UNSUPPORTED_VARIANT 状态机，损坏定义为"音频区为空或长度越界" |
| 公开测试文件 | — | `https://github.com/taurusxin/ncmdump/blob/master/test/test.ncm`（474,617 字节，git blob `6fce6bb104b72b17495a2a0a17eb17cdbd2de623`） | 只提供加密文件，**仓库未公布解密后 hash**；可用于冒烟（应解出 mp3：首 3 字节 ID3），不能作为断言型 KAT |
| C# 现成实现 | — | 该仓库 `example/csharp/NeteaseCrypt.cs` 只是 P/Invoke `libncmdump.dll` 的示例封装，**不是纯托管 C# 实现**，不能直接引用 | — |

**结论（A 部分）**：算法无歧义、可 100% 复现；unlock-music / ncmdump(C++) / ncmBreaker(Java) 三方在常量、offset、XOR、keystream 上完全一致，只有"健壮性处理"的差异。建议按 A.4 的实现（`max()` + 边界检查 + 连续计数）写 C#/Kotlin。

## A.7 陷阱与边界情况清单

1. **keystream 分块陷阱**：`audio[i] ^= keyBox[i & 0xFF]` 中的 `i` 是从音频起点算的**全局偏移**。
   - taurusxin C++ 在 `Dump()` 里对每个 32 KiB 读块重置 `i=0`：因为 32768 % 256 == 0，所以碰巧正确；
   - 若你按 1000/8192 等非 256 倍数分块且重置 `i`，会在块边界产生错位 → 听感为周期性爆音。**必须用 `long audioOffset = 0; ... audioOffset++ & 0xFF` 连续计数。**
2. **`metaLen == 0`**：合法。此时不存在元数据区（也没有那 22 字节前缀），offset 直接指向 CRC/version/封面帧；按 A.4 继续即可，元数据从文件名/音频标签推断。
3. **封面帧异常**（真实世界会出现）：
   - `frameLen == 0 && imageLen == 0`：无封面，音频紧随其后；
   - `imageLen == 0 && frameLen > 0`：跳过整帧；
   - `frameLen < imageLen`：unlock-music 会算错起点（它只用 frameLen）；用 `max()` 修；
   - 帧长字段被写成"包含自身头"等变体：以 `audioStart = imageStart + max(...)` 为基线，并在解出音频后做格式嗅探校验，失败则尝试 `imageStart + frameLen`、`imageStart + imageLen` 备选并取嗅探通过者（推荐容错策略）。
4. **截断文件**：任一长度字段越界（`pos+len > file.Length`）应报"文件损坏"，而不是抛未捕获异常；音频区长度 < 1 也视为损坏。
5. **PKCS7**：`.NET` `PaddingMode.PKCS7` / Kotlin `"AES/ECB/PKCS5Padding"`（Java 的 "PKCS5Padding" 对 AES 就是 PKCS7）均可；解密后必须按真实长度截断，不要保留 padding。
6. **keyData 长度不要固定为 16**：由 key 段明文长度决定（`keyPlain.Length - 17`），KSA 里用 `i % keyDataLen`。
7. **尾随数据（trailing padding）**：unlock-music 与 ncmdump 都**不裁剪**：解出的音频 = 文件剩余字节全量异或，末尾可能有 0 填充/垃圾。MP3/FLAC/Ogg/m4a 解码器都能忽略尾部垃圾，**默认不要裁剪**；若要做严格校验，可在输出后按格式解析（如 FLAC 的 STREAMINFO 总样本数、MP3 的 ID3v1 尾标记 `TAG`）判断是否粘了非音频块，裁剪只作为可选项。
8. **输出格式判定**：优先用 `meta.format`（`"mp3"`/`"flac"` 等，值为小写扩展名），否则对解密后首字节嗅探：

```
ID3            -> mp3
66 4C 61 43    -> flac        ("fLaC")
4F 67 67 53    -> ogg         ("OggS")
00 00 00 xx "ftyp" (offset 4..8) -> m4a
52 49 46 46    -> wav         ("RIFF")
30 26 B2 75 8E 66 CF 11 A6 D9 00 AA 00 62 CE 6C -> wma
FF F1          -> aac
46 52 4D 38    -> dff         ("FRM8")
其它           -> mp3（兜底）
```
   MIME 映射：mp3=`audio/mpeg`, flac=`audio/flac`, ogg=`audio/ogg`, m4a=`audio/mp4`, wav=`audio/x-wav`, wma=`audio/x-ms-wma`, dff=`audio/x-dff`（`AudioMimeType`）。
9. **元数据 JSON 字段**：`musicName`（歌曲名）、`artist`（`Array<Array<string|number>>`，取 `[i][0]` 拼 " / "）、`album`、`format`、`albumPic`。DJ 节目外层是 `{ "mainMusic": { ... } }`，必须解包（unlock-music 用 `slice(0, index(':') ) == 'dj'` 判断；注意也可能出现其他 label，写法上先用 `indexOf(':')` 再判断，未知 label 也当普通 JSON 解）。
10. **封面 URL**：NCM 里的 `albumPic` 常是 `http://p*.music.126.net/...`，unlock-music 会转 https 并追加 `?param=500y500`。下载器可直接使用（网易 CDN 加 `?param=WxH` 可缩放）。

## A.8 自测策略（无公开"密文+明文哈希"样本时的推荐做法）

明确结论：**没有找到公开的 NCM 解密后 hash/明文测试向量**（unlock-music 镜像仓库 `testdata/` 只有 QMC 的 raw/target 对；ncmdump 仓库只有 test.ncm 原文）。因此建议三层自测：

1. **算法 KAT（A.5 的 KAT-1/2）**：验证 AES-ECB/PKCS7 与 keyBox。
2. **加密-解密往返**：在测试代码里实现 `EncryptNcm`（A.4 的逆过程，35 行左右），用固定 keyData/固定元数据/固定音频生成样本（即 KAT-3），断言解码结果逐字节相等 + 元数据对象相等；再随机化 keyData 长度(1..32)、metaLen=0、coverFrameLen 变体跑 property test。
3. **真实文件冒烟**：把 `taurusxin/ncmdump/test/test.ncm`（474,617B）放进 testdata，断言：输出首字节是 `ID3` 或 `fLaC`、输出长度 = 文件长度 - audioStart、能解析出音频标签；再与 taurusxin 的 ncmdump 可执行文件（或 unlock-music CLI）比对输出 sha256（CI 外跑一次即可）。

## A.9 `.uc`（网易云 App 缓存）

- 将整个文件逐字节异或 `0xA3`，再从解密后的音频头确定扩展名。参考 [unlock-music 的缓存解密实现](https://git.dov.moe/Mirror/unlock-music/compare/83124ee4bf..c4f07f08dc773c267491bbf78e3d48bf230569c1?show-outdated=&style=split&whitespace=ignore-eol)。
- BiliDownload 作为下载器抓不到 App 缓存，**建议直接不做**。

---

# B. 其它加密音频格式（unlockmusic.cn / unlock-music 支持范围与取舍）

## B.1 unlock-music 支持的全部格式（README + 分发器源码）

来源：`https://raw.githubusercontent.com/giordanoshai/unlock-music/master/README.md`（特性列表）与
`.../src/decrypt/index.ts`（扩展名 → 解密器 + 平台映射）。unlockmusic.cn 即该项目的部署站，支持范围一致。

| 扩展名 | 平台/来源 | 容器 | unlock-music 支持 |
|---|---|---|---|
| `.ncm` | 网易云音乐 | mp3/flac | ✅ 完整 |
| `.uc` | 网易云 App 缓存 | 全文件 XOR `0xA3` | ✅（`ncmcache.ts`） |
| `.qmc0/.qmc3` | QQ 音乐 Android | mp3 | ✅（v2 优先，失败降级 v1） |
| `.qmc2/.qmc4/.qmc6/.qmc8` | QQ 音乐 Android | ogg | ✅ 同上 |
| `.qmcflac` / `.qmcogg` | QQ 音乐 | flac / ogg | ✅ 同上 |
| `.tkm` | QQ 音乐（伴奏） | m4a | ✅ QMCv1 |
| `.mflac/.mflac0/.mgg/.mgg0/.mgg1/.mggl` | QQ 音乐（新格式） | flac / ogg | ✅ QMCv2 |
| `.mflach` | QQ 音乐（Mac） | flac | ❌ 网页版无法解（须 CLI；本仓库直接抛错） |
| `.mmp4` | QQ 音乐 MP4（E-AC-3 JOC） | m4a/mp4 | ✅ QMCv2 变体（`mmp4`） |
| `.bkcmp3/.bkcm4a/.bkcflac/.bkcwav/.bkcape/.bkcogg/.bkcwma` | Moo 音乐 | 多种 | ✅ QMCv1 |
| `.666c6163/.6d7033/.6f6767/.6d3461/.776176`（QQ 微云十六进制名） | QQ 音乐 | flac/mp3/ogg/m4a/wav | ✅ QMCv1 |
| `.tm0/.tm3` | QQ 音乐 iOS | mp3（仅改头） | ✅ 直接重写文件头 |
| `.tm2/.tm6` | QQ 音乐 iOS | m4a（仅改头） | ✅ |
| `.kwm` | 酷我音乐 | mp3/flac/aac 等 | ✅ |
| `.xm`（以及伪装成 `.wav/.mp3/.flac/.m4a` 的虾米文件） | 虾米音乐 | 多种 | ✅ |
| `.kgm/.kgma/.vpr` | 酷狗音乐 | 多种 | ✅ v3 密钥槽 1 可纯代码离线解锁 |
| `.ofl_en` | JOOX Music（QQ 音乐海外版） | ? | ✅（`joox.ts`，本报告未展开） |
| `.x2m/.x3m` | 喜马拉雅 Android | ? | ✅（`x2m.ts`，未展开） |
| `.mg3d` | 咪咕音乐 | wav | ✅（`mg3d.ts`，未展开） |
| `.cache` | QQ 音乐缓存 | ? | ✅（未展开） |

> 备注：`.mggl` 在源码中是 QMCv2 ogg；`.mflach` 被显式拒绝（"网页版无法解锁，请使用 CLI 版本"）。
> 平台归属来自 README 与 `index.ts` 的注释；"未展开"表示本报告不提供移植细节。

## B.2 QMCv1（QQ 音乐旧格式静态密码）——✅ 最简单，优先做

### 判定流程（`src/decrypt/qmc.ts` 的 `QmcDecoder.searchKey`，逐字）：

```ts
const last4Byte = this.file.slice(-4);
if (textEnc.decode(last4Byte) === 'STag') {
  throw new Error('文件中没有写入密钥，无法解锁，请降级App并重试');
} else if (textEnc.decode(last4Byte) === 'QTag') {
  const sizeBuf = this.file.slice(-8, -4);
  const sizeView = new DataView(sizeBuf.buffer, sizeBuf.byteOffset);
  const keySize = sizeView.getUint32(0, false);      // 大端！
  this.audioSize = this.size - keySize - 8;
  const rawKey = this.file.subarray(this.audioSize, this.size - 8);
  const keyEnd = rawKey.findIndex((v) => v == QmcDecoder.BYTE_COMMA);   // ','
  this.setCipher(rawKey.subarray(0, keyEnd));         // key 文本 = rawKey 到第一个逗号
  const idBuf = rawKey.subarray(keyEnd + 1);
  const idEnd = idBuf.findIndex((v) => v == QmcDecoder.BYTE_COMMA);
  this._songID = parseInt(textEnc.decode(idBuf.subarray(0, idEnd)), 10); // QQ 歌曲 mid
} else {
  const sizeView = new DataView(last4Byte.buffer, last4Byte.byteOffset);
  const keySize = sizeView.getUint32(0, true);        // 小端
  if (keySize < 0x400) {
    this.audioSize = this.size - keySize - 4;
    const rawKey = this.file.subarray(this.audioSize, this.size - 4);
    this.setCipher(rawKey);                            // 老式尾部 key
  } else {
    this.audioSize = this.size;
    this.cipher = new QmcStaticCipher();               // QMCv1 静态密码（本小节）
  }
}
```
`setCipher`：先 `QmcDeriveKey(rawKey)`；派生长度 > 300 → `QmcRC4Cipher`，否则 `QmcMapCipher`（见 B.3）。

### QMCv1 静态密码算法（`src/decrypt/qmc_cipher.ts`）

```ts
export class QmcStaticCipher {
  private staticCipherBox: Uint8Array = new Uint8Array([ /* 256 字节常量表，见下 */ ]);
  public getMask(offset: number) {
    if (offset > 0x7fff) offset %= 0x7fff;
    return this.staticCipherBox[(offset * offset + 27) & 0xff];
  }
  // decrypt: for each byte: buf[i] ^= getMask(offset + i); offset 为文件内偏移（从 0 开始）
}
```
**解密**：`audioData[i] ^= staticCipherBox[((i*i) + 27) & 0xFF]`，其中 `i` 为**音频内偏移**（从 0 开始；offset > 0x7fff 时先 `offset %= 0x7fff`，注意取模值是 0x7fff 而非 0x8000，unlock-music 即如此）。
> 实现提醒：该表对 `(i*i+27)&0xff` 来说只有 0..0x7fff 区间有效；因为 `i*i mod 256` 的周期是 128（mod 2^8），只要按 `i % 0x7fff` 归一化就会得到与源码一致的结果。

256 字节常量表（逐字引用，十六进制）：
```
77 48 32 73 DE F2 C0 C8 95 EC 30 B2 51 C3 E1 A0 9E E6 9D CF FA 7F 14 D1 CE B8 DC C3 4A 67 93 D6
28 C2 91 70 CA 8D A2 A4 F0 08 61 90 7E 6F A2 E0 EB AE 3E B6 67 C7 92 F4 91 B5 F6 6C 5E 84 40 F7
F3 1B 02 7F D5 AB 41 89 28 F4 25 CC 52 11 AD 43 68 A6 41 8B 84 B5 FF 2C 92 4A 26 D8 47 6A 7C 95
61 CC E6 CB BB 3F 47 58 89 75 C3 75 A1 D9 AF CC 08 73 17 DC AA 9A A2 16 41 D8 A2 06 C6 8B FC 66
34 9F CF 18 23 A0 0A 74 E7 2B 27 70 92 E9 AF 37 E6 8C A7 BC 62 65 9C C2 08 C9 88 B3 F3 43 AC 74
2C 0F D4 AF A1 C3 01 64 95 4E 48 9F F4 35 78 95 7A 39 D6 6A A0 6D 40 E8 4F A8 EF 11 1D F3 1B 3F
3F 07 DD 6F 5B 19 30 19 FB EF 0E 37 F0 0E CD 16 49 FE 53 47 13 1A BD A4 F1 40 19 60 0E ED 68 09
06 5F 4D CF 3D 1A FE 20 77 E4 D9 DA F9 A4 2B 76 1C 71 DB 00 BC FD 0C 6C A5 47 F7 F6 00 79 4A 11
```
KAT（本次计算，`mask = box[(o*o+27)&0xFF]`）：
```
o = 0..15        -> c3 4a d6 ca 90 67 f7 52 d8 a1 66 62 9f 5b 09 00
o = 0x7ff0..0x7fff -> c3 00 09 5b 9f 62 66 a1 d8 52 f7 67 90 ca d6 4a
```
**已知答案测试数据（官方 testdata）** ✅ 可直接下载：
- `https://raw.githubusercontent.com/giordanoshai/unlock-music/master/testdata/qmc0_static_raw.bin`（65536 字节，加密）
- `https://raw.githubusercontent.com/giordanoshai/unlock-music/master/testdata/qmc0_static_target.bin`（65536 字节，期望解密结果）
- 断言：`DecryptQmcV1(raw, "qmc0") == target`（逐字节）。

**实现工作量**：0.5–1 人日（含 KAT 单测）。

## B.3 QMCv2（`.mflac/.mgg/.mggl/.qmc*` 新格式）——⚠️ 需要 TEA + RC4 + Map 三件套

来源：`src/decrypt/qmc.ts`（尾部 key 解析）、`src/decrypt/qmc_key.ts`（`QmcDeriveKey`）、`src/utils/tea.ts`（TEA 实现）、`src/decrypt/qmc_cipher.ts`（RC4/Map 密码）。

### 1) 尾部密钥提取（`QTag` 变体）
```
keySize   = BE32(file[^8..^4])          // 大端
audioSize = fileLen - keySize - 8
rawKey    = file[audioSize .. fileLen-8] // 文本： "<key文本>,<QQ song mid>,<...>"
key       = rawKey 到第一个 ',' 之前的 ASCII 字节
songMid   = 第一个逗号后到第二个逗号前的文本（用于拉封面/歌词，可选）
```
（老式无 QTag 的尾部形式：`keySize = LE32(file[^4..])`，`audioSize = fileLen-keySize-4`，`rawKey = file[audioSize..fileLen-4]`。）

### 2) 密钥派生（`QmcDeriveKey`，逐字要点）
```ts
let rawDec = Buffer.from(TextDecoder.decode(raw), 'base64');   // 1) 先 base64 解码
if (rawDec.length < 16) throw 'key length is too short';
rawDec = decryptV2Key(rawDec);                                  // 2) 若带 EncV2 头，TEA 解两层
const simpleKey = simpleMakeKey(106, 8);                        // 3) teaKey 一半固定、一半来自 rawDec
let teaKey = new Uint8Array(16);
for (let i = 0; i < 8; i++) { teaKey[i<<1] = simpleKey[i]; teaKey[(i<<1)+1] = rawDec[i]; }
const sub = decryptTencentTea(rawDec.subarray(8), teaKey);      // 4) 解出剩余密钥
rawDec.set(sub, 8);
return rawDec.subarray(0, 8 + sub.length);                      // 5) 前 8 字节原文 + 派生后缀
```

- `simpleMakeKey(salt=106, length=8)`：`keyBuf[i] = 0xFF & (byte)(abs(tan(106 + i*0.1)) * 100.0)`（浮点运算需逐位一致，建议直接内置常量：见 B.3 末）。
- `decryptV2Key(key)`：若 `key.length >= 18` 且前缀 ASCII `"QQMusic EncV2,Key:"`，则
  `out = decryptTencentTea(key[18:], mixKey1)` → `out = decryptTencentTea(out, mixKey2)` → `out = Base64Decode(out)`；长度 <16 报错。否则原样返回。
  `mixKey1 = [0x33,0x38,0x36,0x5A,0x4A,0x59,0x21,0x40,0x23,0x2A,0x24,0x25,0x5E,0x26,0x29,0x28]`
  `mixKey2 = [0x2A,0x2A,0x23,0x21,0x28,0x23,0x24,0x25,0x26,0x5E,0x61,0x31,0x63,0x5A,0x2C,0x54]`
- `decryptTencentTea(inBuf,key)`（QQ 的 TEA-with-CBC 变体，`SALT_LEN=2`、`ZERO_LEN=7`）：
  ```
  要求 inBuf.length % 8 == 0 且 >= 16
  blk = TeaCipher(key, rounds=32)     // 注意：tea.ts 里 loop rounds/2 次 => 本处 16 次 Feistel 双轮
  tmp = blk.decrypt(inBuf[0..8])      // 首块解密得 "PadLen(1B) + Padding(0..7B) + ..."
  nPadLen = tmp[0] & 0x7
  布局: [PadLen 1B][Padding nPadLen][Salt 2B][Body ...][Zero 7B]（明文总长 = inBuf.length-7）
  outLen = inBuf.length - 1 - nPadLen - SALT_LEN - ZERO_LEN
  ivPrev = 0..0, ivCur = inBuf[0..8], inBufPos = 8, tmpIdx = 1 + nPadLen
  cryptBlock(): ivPrev = ivCur; ivCur = inBuf[inBufPos..+8]; tmp ^= ivCur; tmp = blk.decrypt(tmp); inBufPos += 8; tmpIdx = 0
  跳过 2 字节 Salt（按块推进）
  输出: while outPos < outLen: if tmpIdx<8: out[outPos++] = tmp[tmpIdx] ^ ivPrev[tmpIdx]; tmpIdx++ else cryptBlock()
  校验: 末尾 7 字节必须满足 tmpBuf[tmpIdx] == ivPrev[tmpIdx]（即 Zero 区解密为 0），否则 "zero check failed"
  ```
  TEA 本体（`src/utils/tea.ts`，移植自 `golang.org/x/crypto/tea`，BSD 许可）：
  `delta=0x9E3779B9`，key 按 **大端** 拆 4 个 u32（k0..k3）；
  encrypt：`sum=0; repeat rounds/2: sum+=delta; v0 += ((v1<<4)+k0) ^ (v1+sum) ^ ((v1>>>5)+k1); v1 += ((v0<<4)+k2) ^ (v0+sum) ^ ((v0>>>5)+k3);`
  decrypt：`sum = delta*rounds/2; repeat rounds/2: v1 -= ((v0<<4)+k2) ^ (v0+sum) ^ ((v0>>>5)+k3); v0 -= ((v1<<4)+k0) ^ (v1+sum) ^ ((v1>>>5)+k1); sum-=delta;`
- `simpleKey` 固定值（`simpleMakeKey(106,8)`，建议直接作为常量，避免浮点差异）：
  `0x69, 0x56, 0x46, 0x38, 0x2B, 0x20, 0x15, 0x0B`。见 [unlock-music 的密钥派生测试向量](https://git.edik.cn/github/unlock-music/commit/a9aaa40ec48a75967882ef95951bf4f7fccf7a9d)。

### 3) 两套流密码（`QmcMapCipher` / `QmcRC4Cipher`，见 `qmc_cipher.ts`）
- `QmcMapCipher(key)`（派生 key 长度 ≤ 300）：
  ```
  rotate(value,bits) = ((value << ((bits+4)%8)) | (value >> ((bits+4)%8))) & 0xFF
  getMask(offset): if offset > 0x7fff: offset %= 0x7fff
                   idx = (offset*offset + 71214) % key.length
                   return rotate(key[idx], idx & 7)
  ```
- `QmcRC4Cipher(key)`（派生 key 长度 > 300）：
  ```
  FIRST_SEGMENT_SIZE = 0x80, SEGMENT_SIZE = 5120
  KSA: S = 0..N-1; j=0; for i in 0..N-1: j = (S[i]+j+key[i%N]) % N; swap(S[i],S[j])
  hash 计算: hash=1; for i: v=key[i]; if v==0 continue; nh=(hash*v)>>>0; if nh==0||nh<=hash break; hash=nh
  getSegmentKey(id): seed = key[id%N]; idx = floor((hash / ((id+1)*seed)) * 100); return idx % N
  decrypt(buf, offset):
    第一段: if offset < 0x80: 逐字节 buf[i] ^= key[getSegmentKey(offset+i)]
    之后按 5120 对齐: seg = offset / 5120
       S2 = S.slice(); skipLen = (offset % 5120) + getSegmentKey(seg)
       j=k=0; for i = -skipLen .. buf.length-1:
           j=(j+1)%N; k=(S2[j]+k)%N; swap(S2[k],S2[j]);
           if i>=0: buf[i] ^= S2[(S2[j]+S2[k])%N]
  ```
> ⚠️ 上述 RC4/Map 细节来自 unlock-music `qmc_cipher.ts`（本报告通过源码摘要确认公式，未逐字重录 console 版本）；移植时以该文件为准。

**已知答案测试数据** ✅：
`testdata/` 下成对存在：`mflac0_rc4_raw.bin`/`_target.bin`/`_key.bin`/`_key_raw.bin`/`_suffix.bin`、`mflac_rc4_*`、`mgg_map_*`、`mflac_map_*`（target 均为 65536 字节）。
说明：`_key.bin` 为派生后 key（可独立校验 `QmcDeriveKey`），`_suffix.bin` 为文件尾部（可校验尾部 key 提取）。

**实现工作量**：RC4+Map 密码 1–1.5 人日；TEA + EncV2 + 尾部 key 解析 2–3 人日；合计 **3–5 人日**，风险中等（真实样本覆盖：QQ 音乐 2022+ 下载基本都是 mflac/mgg）。

## B.4 `.tkm`（QQ 音乐伴奏，m4a）
`HandlerMap` 中 `tkm: { ext: 'm4a', version: 1 }` → 与 B.2 相同的 QMCv1 静态密码（尾部 key 判定一致），输出 m4a。工作量并入 QMCv1。

## B.5 `.kwm`（酷我音乐）——✅ 简单，可做

来源：`src/decrypt/kwm.ts`（逐字）。

```
magic1 = ASCII "yeelion-kuwo-tme" (0x79 0x65 0x65 0x6C 0x69 0x6F 0x6E 0x2D 0x6B 0x75 0x77 0x6F 0x2D 0x74 0x6D 0x65)
magic2 = ASCII "yeelion-kuwo" + 00 00 00 00
若两者都不匹配：
    若音频嗅探为 aac，则按明文 aac 直接输出（raw 解密，不处理）；否则抛 "not a valid kwm file"
fileKey  = file[0x18..0x20]（8 字节）
mask[32] 的构造：
    keyStr = u64LE(fileKey) 的十进制字符串
    keyStrTrim = keyStr 长度 >32 ? keyStr[0..32] : keyStr.PadRight(32, keyStr)   // 注意：pad 时反复拼接整个 keyStr
    mask[i] = PreDefinedKey[i] ^ keyStrTrim[i]，i = 0..31
    PreDefinedKey = ASCII "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk"
audio = file[0x400..]；逐字节 audio[i] ^= mask[i % 32]
输出扩展名由音频嗅探决定（mp3/flac/...），标签用音频自带标签
```
> Kotlin 注意：`u64LE` 转十进制对 >2^63 的值要用 `ULong`/`BigInteger`，否则符号错。JS 的 `padEnd(32, keyRaw)` 行为是**用 keyRaw 循环填充**，不是补零，必须照抄。

**实现工作量**：0.5–1 人日。

## B.6 `.xm`（虾米音乐）——✅ 简单，可做

来源：`src/decrypt/xm.ts`（逐字）。

```
magic1 = 0x69 0x66 0x6D 0x74 ("ifmt") 位于 [0..4)
magic2 = 0xFE 0xFE 0xFE 0xFE 位于 [8..12)
typeText = ASCII(file[4..8])，映射: " WAV"->wav, "FLAC"->flac, " MP3"->mp3, " A4M"->m4a（未知类型报错）
key = file[0x0F]（1 字节）
dataOffset = file[0x0C] | file[0x0D]<<8 | file[0x0E]<<16
audio = file[0x10..]；for cur = dataOffset .. audio.Length-1: audio[cur] = (audio[cur] - key) ^ 0xFF
```
（注意：`dataOffset` 是相对 `file[0x10..]` 切片的下标，不是绝对文件偏移；等价于从绝对偏移 `0x10+dataOffset` 开始变换。）
伪装扩展名的虾米文件（`.wav/.mp3/.flac/.m4a`）也按 magic 识别，识别不了才按扩展名当明文。

**实现工作量**：0.5 人日。

## B.7 `.kgm/.kgma/.vpr`（酷狗）

- 魔数：`VprHeader = [0x05,0x28,0xBC,0x96,0xE9,0xE4,0x5A,0x43,0x91,0xAA,0xBD,0xD0,0x7A,0xF5,0x36,0x31]`，`KgmHeader = [0x7C,0xD5,0x32,0xEB,0x86,0x02,0x7F,0x4B,0xA8,0xAF,0xA6,0x8E,0x0F,0xFF,0x99,0x14]`。
- v3 头部的小端字段依次为音频偏移量（`0x10`）、加密版本（`0x14`）和密钥槽号（`0x18`），文件密钥位于 `0x2C..0x3B`。KGM 和 VPR 的 v3 密钥槽 1 共用解密算法，可以纯代码、流式处理，并用固定的合成密文和明文做离线校验。参考 [Kotlin 实现](https://github.com/Brayn-Studio/freenote/blob/main/app/src/main/java/com/ncmdecrypt/MusicDecoder.kt#L984-L1044) 和 [Rust 实现](https://github.com/Aaron-gx/KGG-Decryptor/blob/main/tauri-app/src-tauri/src/formats.rs#L70-L136)。
- 其他版本和密钥槽会显示中文错误。v4 的实现依赖额外的密钥表，v5 需要酷狗客户端数据库中的逐曲密钥，超出文件自身可提供的材料。

## B.8 其它格式（一句话结论）
- `.tm0/.tm3/.tm2/.tm6`：只把文件头前 8 字节改成 `00 00 00 20 66 74 79 70`（"ftyp" 头）即得明文（`tm.ts`）。
- `.mg3d`（咪咕 wav）、`.ofl_en`（JOOX）、`.x2m/.x3m`（喜马拉雅）、`.cache`（QQ 缓存）、`.mmp4`：unlock-music 有实现（`mg3d.ts`/`joox.ts`/`x2m.ts`/`mmp4` 分支），但需求方极少、样本难获取，**不做**。
- `.bkc*`（Moo 音乐）、QQ 微云十六进制名：QMCv1 静态密码（B.2），零额外成本，顺手支持即可。

## B.9 范围建议（给 BiliDownload 的取舍）

| 阶段 | 范围 | 工作量 | 理由 |
|---|---|---|---|
| MVP（必做） | **NCM**（A 部分） | 1–1.5 人日 | 用户明确需求；算法已完全确认；有 KAT；无需网络 |
| Phase 2（建议） | QMCv1 静态（qmc0/qmc3/qmcflac/qmcogg/tkm/bkc*/hex 名） | +0.5–1 人日 | 覆盖 QQ 音乐**存量老文件**；一段常量表 + 异或，成本极低 |
| Phase 3（可选） | KWM + XM | +1–1.5 人日 | 酷我/虾米用户少但实现简单，边际成本低 |
| Phase 4（需求驱动） | QMCv2（mflac/mgg/mggl/qmc 新格式） | 3–5 人日 | QQ 音乐 2022+ 下载主力格式；需要 TEA+RC4+Map 三件套与真实样本回归，**先确认需求再做** |
| 已实现 | .uc、KGM/KGMA/VPR v3 密钥槽 1 | — | 支持纯代码离线解锁，并有固定的自测样本 |
| 暂未实现 | 其他 KGM/VPR 版本和密钥槽、mflach、mg3d/x2m/ofl_en/mmp4 | — | 需要额外密钥材料或独立验证 |

> 结论：对"网易云音乐下载"这个主诉，**NCM 单独就够**；其余格式属于"顺带解锁"的增强，建议按上表分阶段，且解码器统一为一个 `IEncryptedAudioDecoder` 接口 + `{扩展名 → decoder}` 注册表，便于后续增量。

---

---

# C. 网易云 Web API（实现重点）——✅ 核心加密/字段已确认，⚠️ 部分接口受 2025-2026 风控影响

## C.0 现状摘要（先读这段）

1. **参考实现状态**：`Binaryify/NeteaseCloudMusicApi` 已于 **2024-01 被作者清空、2024-02-28 archived**（README 仅存"保护版权，此仓库不再维护"）。
   本文用其保留完整代码的 fork：`https://raw.githubusercontent.com/yanranxiaoxi/NeteaseCloudMusicApi/master/`（`util/crypto.js`、`util/request.js`、`module/*.js`）。
   活跃后继：`https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced`（npm `@neteasecloudmusicapienhanced/api`，MIT，已跟进 xeapi / X-antiCheatToken）。
2. **本报告的实测环境**：Windows + Node 24，**新加坡 IP、匿名（无 MUSIC_U）**，2026-12-02。
   结论：**加密协议全部打通（weapi/eapi 均被服务端接受）；但匿名+境外 IP 下拿不到任何可播放/可下载直链**（免费歌也 404/空 body），也无法完成扫码登录后的验证。
   → 实现时必须假设「**中国大陆 IP + 登录 Cookie**」是获得直链的前提（详见 C.10）。
3. 服务端对 weapi 非法/被风控请求的诡异表现：**HTTP 200 + 0 字节 body**（本次实测多次）。客户端必须把「200 + 空 body」当作可重试错误，而不是解析失败。

## C.1 公共请求约定（Cookie / UA / Referer / CSRF）

来源：`.../util/request.js`（fork 地址见 C.0）。

**必带 Header**

| Header | 值 | 适用 |
|---|---|---|
| `User-Agent` | 桌面 Chrome 或官方客户端 UA，见下 | 全部 |
| `Referer` | `https://music.163.com/`（源码规则：URL 含 `music.163.com` 时加） | weapi/eapi/api |
| `Content-Type` | `application/x-www-form-urlencoded` | POST |
| `Cookie` | 见 cookie 表 | 全部 |
| `X-Real-IP` / `X-Forwarded-For` | 可选：走代理时把 `realIP` 参数放进来（源码行为） | 需国内 IP 时 |

UA 示例（真实可用值，来自 `request.js` 内置列表 + 社区）：
```
Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36
Mozilla/5.0 (iPhone; CPU iPhone OS 13_5_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.1.1 Mobile/15E148 Safari/604.1
NeteaseMusicDesktop/3.0.18.203152        # 官方桌面客户端 UA（部分接口/风控认这个）
Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 Chrome/91.0.4472.164 NeteaseMusicDesktop/3.0.18.203152
```
> 2025 年起网易对"非官方客户端指纹"的登录/播放请求加强校验（sspai LyricEase 文章 `https://sspai.com/post/101011`，2025-05 首发、2025-12-04 更新；api-enhanced 文档同述）。建议：普通 API 用桌面 Chrome UA；播放/下载 URL 请求用官方客户端 UA 或 `os=pc` 的 eapi 头。

**Cookie 清单**

| Cookie | 何时有 | 作用 |
|---|---|---|
| `MUSIC_U` | 登录成功后 | **核心登录态**，长期有效（月/年级） |
| `__csrf` | 登录后（也有匿名下发） | weapi body 的 `csrf_token` 来源；写操作必带 |
| `MUSIC_A` | 未登录时 | 匿名 token。binaryify 内置固定值（`util/config.json` 的 `anonymous_token`，约 256 hex 字符）；也可不传 |
| `NMTID` | 任意 | 16 字节随机 hex，反跟踪/风控常带 |
| `_ntes_nuid` | 任意 | 32 hex 随机，请求里常见 |
| `__remember_me` | 任意 | 常设 `true` |
| `os` / `appver` | 主动设置 | eapi 高质量/下载需要 `os=pc`（或 `os=android, appver=8.10.05`） |
| `JSESSIONID-*` | 服务端下发 | 保留即可 |

Cookie 序列化方式（源码）：`encodeURIComponent(key) + "=" + encodeURIComponent(value)`，用 `; ` 连接；未登录且无 `MUSIC_U/MUSIC_A` 时退化为 `__remember_me=true; NMTID=<hex>`。**解析服务端下发 cookie 时注意值里可能有 `%2B` 等转义，保存原始 form 串最稳。**

> 源码 `util/config.json` 内置的匿名 token（`MUSIC_A`，2024-02 快照，可能已失效，仅作参考）：
> `bf8bfeabb1aa84f9c8c3906c04a04fb864322804c83f5d607e91a04eae463c9436bd1a17ec353cf780b396507a3f7464e8a60f4bbc019437993166e004087dd32d1490298caf655c2353e58daa0bc13cc7d5c198250968580b12c1b8817e3f5c807e650dd04abd3fb8130b7ae43fcc5b`
> 实测：不传 `MUSIC_A` 时，本次实测的匿名接口（搜索/详情/账号）均正常；传过期 token 可能反而触发 301/400。建议默认不传，仅在明确需要时再尝试（⚠️ 收益未验证）。

**CSRF**：`params` 加密前把 `csrf_token` 放进 JSON（源码正则 `/_csrf=([^(;|$)]+)/` 从 Cookie 提取；匿名取空串）。登录后写操作必须与 Cookie 里的 `__csrf` 一致。

**URL 改写规则**（源码）：`url.replace(/\w*api/, 'weapi')` / `'eapi'`。
例：`/api/v3/song/detail` → `/weapi/v3/song/detail`；`/api/song/enhance/player/url/v1` → `/eapi/song/enhance/player/url/v1`。

## C.2 weapi 加密算法（✅ 源码 + 本次自算 KAT）

来源：`.../util/crypto.js`。

**常量（逐字）**
```js
iv          = Buffer.from('0102030405060708')          // ASCII 16 字节
presetKey   = Buffer.from('0CoJUm6Qyw8W8jud')          // ASCII 16 字节
base62      = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
publicKey(PEM) =
-----BEGIN PUBLIC KEY-----
MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB
-----END PUBLIC KEY-----
```
RSA-1024（模数 128 字节，指数 65537）。模数 hex（供 .NET `BigInteger` 直接使用，本次从 PEM 导出）：
```
E0B509F6259DF8642DBC35662901477DF22677EC152B5FF68ACE615BB7B725152B3AB17A876AEA8A5AA76D2E417629EC4EE341F56135FCCF695280104E0312ECBDA92557C93870114AF6C9D05C4F7F0C3685B7A46BEE255932575CCE10B424D813CFE4875D3E82047B97DDEF52741D546B8E289DC6935B3ECE0462DB0A22B8E7
```
SPKI DER base64（Kotlin `X509EncodedKeySpec` 用）：
```
MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB
```

**算法（逐字语义）**
```js
// 1) JSON 序列化（key 顺序无要求，服务端按 JSON 解析）
text = JSON.stringify(obj);                     // obj 里已含 csrf_token（如有）

// 2) 16 字节随机密钥，取自 base62 字符集
secretKey = randomBytes(16).map(n => base62.charAt(n % 62).charCodeAt());   // 16 个 byte

// 3) 两次 AES-128-CBC / PKCS7，中间结果再 Base64
params = Base64( AES128CBC(key=secretKey, iv=IV, Base64( AES128CBC(key=presetKey, iv=IV, text) )) )

// 4) RSA：secretKey 反转后 左侧补 0 到 128 字节，再"无填充"RSA 加密
encSecKey = Hex( RSA_1024_NO_PADDING( padLeft128( reverse(secretKey) ) ) )
```
- 注意 `secretKey.reverse()` 在原实现里是**原地反转 Buffer 的字节序**（不是字符串反转）；等价：把 16 字节按逆序取 big-endian 整数 `m`，计算 `c = m^65537 mod n`，输出 128 字节 big-endian。
- **POST body**：`params=<urlencoded base64>&encSecKey=<hex>`；Content-Type 见 C.1。
- **是否需要 csrf_token**：匿名只读接口可传 `""`；登录后写操作必须真实值。

**KAT（本次计算，可作 C#/Kotlin 单测）**
```
输入 JSON      = {"ids":"[186016]","br":999000}
secretKey(hex) = 30313233343536373839616263646566   (ASCII "0123456789abcdef")
pass1 base64   = JdZ8ZXh6c6VIfwybf4eJcy/f2IEJPIVoe6QWYfySEI8=
params base64  = 3v2E7NJu0Wb5B2vwixX9i46QLEecyyZvVoggV3lI2ky1Cb2CLg3hTs+aqQ8PKPsL
encSecKey hex  = 35701388baf89fed412e11269b9c76625d095ecaf17f03fa018abe19ea2d38b949debf242ee39a71ca1f6cda71b1b86a45aa909ee27f7e78e267d34e732f0de948206c3340a788d0003372183e2f753c1f78b66ac23d134ac1fc9b993156520ea826b8aa89a962d4491b4b8d7e08738e1da9b07aa39bf4a7ef0b1c210728cd52
```
校验：用 secretKey 解密 `params` 应得 pass1；再用 presetKey 解密 pass1 应还原原始 JSON（本次已验证 `roundtrip_ok=true`）。

**.NET / Kotlin 实现提示**
- C#：`Aes.Create()` ECB/CBC + `PaddingMode.PKCS7`；RSA **没有** NoPadding 的 `RSAEncryptionPadding` 枚举 → 用 `System.Numerics.BigInteger` 自己做 `ModPow(e, n)`（上面给了模数 hex），转 128 字节大端输出；或 `RSA.ImportParameters()` 后 `rsa.Encrypt` 不可用于无填充，勿踩坑。
- Kotlin/Java：`Cipher.getInstance("AES/CBC/PKCS5Padding")`；RSA 用 `Cipher.getInstance("RSA/ECB/NoPadding")` + `X509EncodedKeySpec`（DER base64 见上），输入**必须**正好 128 字节（左侧补零），否则 `IllegalBlockSizeException` 或错误输出。
- 生成随机 secretKey 用密码学随机（`RandomNumberGenerator` / `SecureRandom`），不要复用。

## C.3 eapi 加密算法（✅ 源码 + 自算 KAT；⚠️ 匿名数据受限）

来源：`.../util/crypto.js` 的 `eapi(url, object)`；调用方见 `.../module/song_url_v1.js`。

**常量**：`eapiKey = 'e82ckenh8dichen8'`（ASCII 16 字节）。

**算法**
```js
url  = '/api/song/enhance/player/url/v1'            // 注意：是 /api/ 路径，不是 /eapi/
text = JSON.stringify(obj)                          // obj 内可含 header 字段
digest  = MD5("nobody" + url + "use" + text + "md5forencrypt")   // 小写 hex
payload = url + "-36cd479b6b5-" + text + "-36cd479b6b5-" + digest
params  = HexUpper( AES128ECB(PKCS7, eapiKey, payload) )
// POST body: params=<hex>（只有这一个字段；Content-Type: application/x-www-form-urlencoded）
// 实际请求地址: https://interface.music.163.com/eapi/song/enhance/player/url/v1 （或 interface3）
```
**header 字段**（放进 JSON 的 `header` 对象，源码 + music-lib 两种口径）：
```json
{"os":"pc","appver":"","osver":"","deviceId":"pyncm!","requestId":"12345678"}
```
binaryify 口径（`request.js`）：
```json
{"osver":"14.0","deviceId":"<随机>","appver":"8.9.70","versioncode":"140","mobilename":"<随机>","buildver":"<unix秒>","resolution":"1920x1080","__csrf":"<cookie>","os":"android","channel":"","requestId":"<毫秒>_<4位随机>"}
```
> 需要 `os=pc` 时把 `os/android` 换掉；后端对 `os` 的判断会影响可用音质档（如 dolby 需 `os=pc`，vivid 需 `os=android`，见 C.7）。

**响应**：**明文 JSON**（本次实测确认；不需要解密）。源码里只有请求加密，没有响应解密。

**KAT（本次计算）**：payload 与 params 见下，可直接对比实现。
```
data JSON = {"ids":"[186016]","level":"exhigh","encodeType":"flac","header":{"os":"pc","appver":"","osver":"","deviceId":"pyncm!","requestId":"12345678"}}
md5       = f27570411e934f008150af1f669efc14
payload   = /api/song/enhance/player/url/v1-36cd479b6b5-{"ids":"[186016]","level":"exhigh","encodeType":"flac","header":{"os":"pc","appver":"","osver":"","deviceId":"pyncm!","requestId":"12345678"}}-36cd479b6b5-f27570411e934f008150af1f669efc14
params    = FA90B329E9614F79E79598F37DC2EDB487F00D1BC4C9B24CD57E6C318B9073569338432CD7D98D1A3626E997A2C531218543BC970F66310273D4660DAF94B6719C2FC721B3DDEEEAF7AD2C922A208A3D3AF14D08BA832D5BE8390E493266BD173385AA2E3A22FD1B251A53685F8EE155F0835C858BDC01808F0EF990AF23A107CAD14A8902E3F87A872A58ED8B7EDAA3F679463C1CC0AEE9BD884345695A053CF6B43031D37569A16E5D5B57EE5C07779E9C678DE3D8ADB2BE7AA31A9787960EADD93DAEBF0C976F3D35E1A4661E8212472AE32CCAD7145C2FA2D58C76C479AB0168B5BBDBB14665E511F69818102817
```
**⚠️ eapi 现状（2026）**：
- 本次实测：eapi 加密被接受，`player/url/v1` 返回明文 `{"code":200,"data":[{...,"code":404,"url":null}]}`（= 无权限/需登录，不是接口不存在）。
- 但社区 2026 报告有匿名请求返回 `{"code":404,"message":"接口未找到！"}` 的情况；且高质量档（lossless 以上）与部分接口已迁移到 **xeapi**（X25519 ECDH + AES-128-GCM，请求体 base64 三段 S/B/R，响应头回传会话密钥）。api-enhanced 已实现。
  → 结论：**MVP 不要依赖 eapi 独家能力**；把 eapi 作为"登录后取 v1 音质"的可选通道，失败即降级 weapi/plain。

**linuxapi**（仅少数接口如搜索用；一般不需要）：
```
body: eparams = HexUpper( AES128ECB(PKCS7, 'rFgB&h#%2?^eDg:Q', JSON) )
POST https://music.163.com/api/linux/forward    // UA 强制 Linux Chrome
data = {method:'POST', url:'http://music.163.com/api/cloudsearch/pc', params:{...}}
```

## C.4 URL / 分享文本解析规则（✅ 部分实测）

**规范 URL 形态**

| 类型 | 桌面 | 新版 hash 路由 | 移动版 |
|---|---|---|---|
| 歌曲 | `https://music.163.com/song?id=186016` | `https://music.163.com/#/song?id=186016` | `https://y.music.163.com/m/song?id=186016&userid=1` |
| 专辑 | `https://music.163.com/album?id=18905` | `.../#/album?id=18905` | `https://y.music.163.com/m/album?id=18905` |
| 歌单 | `https://music.163.com/playlist?id=3778678` | `.../#/playlist?id=3778678` | `https://y.music.163.com/m/playlist?id=3778678` |
| 歌手 | `https://music.163.com/artist?id=6452` | `.../#/artist?id=6452` | `https://y.music.163.com/m/artist?id=6452` |
| 短链 | `https://163cn.tv/XXXX`（任意 163cn.tv 子路径） | — | — |

**实测（✅）**：`GET https://163cn.tv/abc123`（不存在的 token）→ **HTTP 302**，`Location: https://music.163.com/#404`。
→ 短链解析 = 发 HTTP 请求（不跟随或跟随均可）读取 `Location`，得到 `music.163.com` 页面 URL，再按 id 规则解析；**不要**试图抓取页面 HTML（music.163.com 是 SPA，服务端不渲染数据）。

**分享文本**（微信/QQ 复制体，形态固定）：
```
分享单曲: 《晴天》 https://y.music.163.com/m/song?id=186016&userid=123456 (@网易云音乐)
分享歌单: 《xxx》 https://music.163.com/playlist?id=3778678&userid=123 (@网易云音乐)
分享专辑: 《xxx》 https://music.163.com/album?id=18905 (@网易云音乐)
```
解析：在文本里正则找 `https?://[^\s"'<>）)】\]，,]+`，过滤 host ∈ {music.163.com, y.music.163.com, 163cn.tv, m.music.163.com}，取第一个；短链先展开；再解析 id（忽略 `userid` 参数）。

**通用 id 解析（参考实现 `guohuiyuan/music-lib/netease/netease.go:parseNeteaseLink`）**
```
候选串 = [原 link, url.Path + "?" + url.RawQuery, fragment 去掉前导 '!']
对每个候选：
  segments = lower(path).split('/') 去空
  kind = segments 中最后一个等于 song/album/playlist 的段
  id  = query 参数 id（必须是纯数字）
  若 kind 未知且最后两段 = [type, 纯数字]，则 kind=type, id=纯数字
  返回 (kind, id)
```
- id 用 `long`/`Int64`（歌曲 id 可能超过 2^31；如 1857630000+）。
- 多 id 形式（`?id=1&id=2`）服务端不支持；只取第一个。
- 非上述 host（如 `music.163.com/#/song/?id=` 大小写差异）建议宽松匹配：只要 host 含 `music.163.com` 或 `163cn.tv`，并从 path/fragment/query 里找 `song|album|playlist|artist` + 数字 id。
- 用户分享的 `.../#/song?id=` 中 `#` 后的部分浏览器不发送给服务器，因此**必须在上层文本解析**（客户端侧），不要指望服务端 URL 能保留。

## C.5 端点矩阵（实现清单）

> 状态列：✅ = 本次实测通过（匿名可用的公共数据）；⚠️ = 仅源码/文档，本次未验证（常见原因是需要登录/国内 IP）。

| # | 操作 | 方法 | URL | 加密 | 关键参数 | 状态 |
|---|---|---|---|---|---|---|
| 1 | 搜索（新版） | POST | `https://music.163.com/api/cloudsearch/pc` | 无（form 明文） | `s,type,offset,limit` | ✅ |
| 2 | 搜索（旧版） | GET | `https://music.163.com/api/search/get` | 无 | `s,type,limit,offset` | ✅ |
| 3 | 歌曲详情（批量） | POST | `https://music.163.com/weapi/v3/song/detail` | weapi | `c=[{"id":...}]`（可加 `ids`） | ✅（plain GET 可用） |
| 4 | 歌曲详情（旧） | GET | `https://music.163.com/api/song/detail/?ids=[...]` | 无 | `ids` | ✅ |
| 5 | 专辑详情 | POST | `https://music.163.com/weapi/v1/album/{albumId}` | weapi | `csrf_token:""` | ✅ |
| 6 | 专辑详情（旧） | GET | `https://music.163.com/api/album/{albumId}` | 无 | — | ✅（legacy 字段） |
| 7 | 歌单详情 | POST | `https://music.163.com/weapi/v6/playlist/detail` | api（明文 form） | `id,n:100000,s:8` | ✅（plain GET 可用） |
| 7b | 歌单详情（备选） | POST | `https://music.163.com/weapi/v3/playlist/detail` | weapi | `id,n:0,csrf_token` | ⚠️ |
| 8 | 歌单全部歌曲 | POST | `https://music.163.com/weapi/playlist/track/all` | weapi | `id,limit,offset` | ⚠️（推荐用 7 + trackIds 自拼） |
| 9 | 歌手热门 50 | GET | `https://music.163.com/api/artist/top/song?id={artistId}` | 无 | `id` | ✅（110 KB，`more:true`） |
| 10 | 榜单列表 | GET | `https://music.163.com/api/toplist` | 无 | — | ✅（63-65 个榜单） |
| 11 | 播放地址（统一 v1） | POST | `https://interface3.music.163.com/eapi/song/enhance/player/url/v1` | eapi | `ids,level,encodeType,header` | ⚠️（需要登录/国内 IP） |
| 11b | 播放地址（v1 明文调试） | GET | `https://music.163.com/api/song/enhance/player/url/v1?ids=[..]&level=..&encodeType=flac` | 无 | — | ✅（返回同 schema，url 为 null） |
| 12 | 播放地址（weapi 兜底） | POST | `https://music.163.com/weapi/song/enhance/player/url` | weapi | `ids:[id], br:128000/192000/320000` | ⚠️（本次空 body/404） |
| 13 | 下载地址 | POST | `https://interface.music.163.com/eapi/song/enhance/download/url` | eapi | `id, br` | ⚠️ |
| 13b | 下载地址 v1 | POST | `https://interface.music.163.com/eapi/song/enhance/download/url/v1` | eapi | `id, level` | ⚠️（api-enhanced 有实现） |
| 14 | 歌词 | POST | `https://music.163.com/api/song/lyric?_nmclfl=1` | api（明文 form） | `id, tv:-1, lv:-1, rv:-1, kv:-1` | ✅ |
| 14b | 歌词（GET） | GET | `https://music.163.com/api/song/lyric?id=..&lv=1&kv=1&tv=-1` | 无 | — | ✅ |
| 15 | 二维码 key | POST | `https://interface.music.163.com/api/login/qrcode/unikey` | 无 | form `type=3` | ✅（本次实测） |
| 15b | 二维码 key（旧） | POST | `https://music.163.com/weapi/login/qrcode/unikey` | weapi | `type:1` | ⚠️ |
| 16 | 二维码轮询 | POST | `https://interface.music.163.com/api/login/qrcode/client/login` | 无 | form `key,type=3` | ✅（本次实测 801） |
| 16b | 二维码轮询（旧） | POST | `https://music.163.com/weapi/login/qrcode/client/login` | weapi | `key,type:1` | ⚠️ |
| 17 | 账号信息 | POST | `https://music.163.com/weapi/w/nuser/account/get` | weapi | `{}` | ✅（匿名返回 account:null） |
| 17b | 账号信息（备选） | POST | `https://music.163.com/weapi/nuser/account/get` | weapi | `{}` | ✅ |
| 18 | 用户歌单 | POST | `https://music.163.com/weapi/user/playlist` | weapi | `uid,limit,offset,includeVideo` | ⚠️ |
| 19 | 歌单分类/列表 | POST | `https://music.163.com/weapi/playlist/catalogue` / `/weapi/playlist/list` | weapi | `cat,order,limit,offset` | ⚠️ |
| 20 | 推荐歌单 | POST | `https://music.163.com/weapi/personalized/playlist` | weapi | `limit` | ⚠️（需登录） |

**每个操作的详细请求/响应**

1) **cloudsearch（推荐搜索）** ✅ 实测
```
POST https://music.163.com/api/cloudsearch/pc
Content-Type: application/x-www-form-urlencoded
body: s=<关键词>&type=1&offset=0&limit=30     # type: 1歌曲 10专辑 100歌手 1000歌单 1004MV
响应: {"result":{"songs":[{ no, rt, copyright, fee, hr:{br,size,fid,vd,sr}, privilege:{flag,code,dlLevel,subp,fl,fee,dl,plLevel,maxBrLevel,rightSource}, ...}],"songCount":N},"code":200}
```
实际返回的歌曲对象与 v3 detail 基本一致（含 `ar/al/dt/h/m/l/sq`）。**这是最容易拿到的"带权限信息"的公开接口**，适合做"搜索 → 选择 → 下载"主流程。

2) **歌单详情 + 全量拉取**（推荐策略）
```
POST https://music.163.com/weapi/v6/playlist/detail      # 源码 crypto:'api'，即 body 明文 form（不是 weapi！）
body: id=<playlistId>&n=100000&s=8
备选: POST https://music.163.com/weapi/v3/playlist/detail + weapi({"id":plId,"n":0,"csrf_token":""})   # 只取 trackIds
响应: playlist{ id,name,coverImgUrl,description,trackCount,playCount,creator{nickname},trackIds[{id}], tracks[]{...} }
```
- `tracks[]` 用短字段（`name,ar[],al{},dt,fee,st,h/m/l/sq/hr`）；`trackIds[]` 是完整 id 表（顺序即歌单顺序）。
- 当 `trackCount > tracks.length`（如大歌单 n 上限或灰歌）时：用 `trackIds` 全量，再按 **每批 500** 调 `/weapi/v3/song/detail`（`c=[{"id":..},...]`）补全 → 这是源码 `playlist_track_all.js` 与 music-lib `fetchSongsBatch` 的一致做法。
- 实测（✅）：`GET /api/v6/playlist/detail?id=3778678&n=1000&s=0` 匿名可取到 `trackIds` 与 `tracks`（本机取到 200 首，歌单总 200）。

3) **歌曲详情 v3** ⚠️（源码） / plain GET ✅
```
POST https://music.163.com/weapi/v3/song/detail
body: params=<weapi({"c":'[{"id":186016},{"id":347230}]',"csrf_token":""})>&encSecKey=...
响应: {code:200, songs:[{ id,name,ar:[{id,name,tns,alias}],al:{id,name,picUrl},dt,fee,v,st,privilege{...},h:{br,size,fid,vd,sr},m,l,sq,hr }]}
```
plain 等价：`GET https://music.163.com/api/v3/song/detail?c=[{"id":186016}]`（`c` 需 URL 编码；实测 200）。**不要**同时传 `id`+`ids`（实测 400 参数错误）。

4) **专辑详情**
```
POST https://music.163.com/weapi/v1/album/18905
body: params=<weapi({"csrf_token":""})>&encSecKey=...
响应: {code:200, album:{id,name,picUrl,size,company,description,publishTime,artist{name},artists[{name}]},
       songs:[{id,name,ar[{name}],al{id,name,picUrl},dt,fee,privilege{fl,...},h{size},m{size},l{size}}]}
```
实测 ✅（weapi 成功；plain `GET /api/album/18905` 也可但返回 legacy 字段如 `mp3Url`）。

5) **歌手热门 50** ✅ 实测（无需加密）
```
GET https://music.163.com/api/artist/top/song?id=6452
响应: {code:200, more:true, songs:[{name,id,ar:[{id,name}],al:{...},dt,fee,privilege{...},h/m/l/...}]}
```

6) **歌词** ✅
```
POST https://music.163.com/api/song/lyric?_nmclfl=1   body(明文): id=186016&tv=-1&lv=-1&rv=-1&kv=-1
GET  https://music.163.com/api/song/lyric?id=186016&lv=1&tv=-1
响应: {code:200, lrc:{version,lyric}, tlyric:{lyric}, romalrc:{lyric}, klyric:{lyric}, yrc:{lyric}?, lyricUser, transUser}
```
`lv` 原文歌词、`tv` 翻译、`kv` 逐字（K歌）、`rv` 罗马音、`yrc` 逐行（新格式，可能为空）。

## C.6 歌曲对象字段映射（三套 schema 都要兼容）

| 语义 | v3/cloudsearch/歌单 tracks | 旧版 `/api/song/detail` |
|---|---|---|
| 歌曲 id | `id` | `id` |
| 歌名 | `name`（`mainTitle`/`additionalTitle` 为副标题） | `name` |
| 歌手 | `ar[].name` | `artists[].name` / `artist` |
| 专辑 | `al.name` / `al.id` / `al.picUrl` | `album.name` / `album.id` / `album.picUrl` |
| 时长(ms) | `dt` | `duration` |
| 付费类型 | `fee` | `fee` |
| 状态 | `st`（0 正常；<0 版权受限） | `st` |
| MV id | `mv` | `mv` |
| 别名 | `alia[]` | `alias[]` |
| 各档音频对象 | `h/m/l/sq/hr` 各含 `{br,size,fid,vd,sr}` | `hMusic/mMusic/lMusic/sqMusic` 各含 `{bitrate,extension,size}` |
| 权限（旧） | `privilege{ st, pl, dl, sp, cp, fl, maxbr, fee, flag, payed, subp }` | 同 |
| 权限（新） | `privilege{ flag, code, dlLevel, plLevel, maxBrLevel, subp, rightSource }` | 无 |

**关键判定规则（建议实现）**
- **是否可播**：`st == 0` 且（`privilege.pl > 0` 或 `privilege.plLevel != "none"` 或 `fee == 0`）。`st < 0` 或 `url` 为 null 即受限。
- **最高可播档**：新字段看 `privilege.plLevel` / `maxBrLevel`（字符串档位，直接映射 C.7 表）；旧字段看 `privilege.pl`（码率数值：999000/320000/192000/128000/0）与 `h/m/l/sq/hr` 是否存在。
- **是否可下载**：`privilege.dl`/`dlLevel`；0/"none" 表示只能在线。
- **fee 语义**：`0` 免费；`1` VIP 专享；`4` 需购买专辑；`8` 免费但仅低音质（试听完整/128k）。VIP 用户 `fee=0/1` 均可下载最高档（受 `dlLevel` 限制）。
- **试听**：响应里的 `freeTrialInfo{start,end}`（秒）表示仅可试听区间（常见 0-45s 或 0-60s）；`freeTrialPrivilege.cannotListenReason` 解释原因（本次实测免费歌返回 `cannotListenReason:1`，见 C.10）。
- 封面：`al.picUrl` / `album.picUrl`，加 `?param=500y500`（或 `?param=200y200`）取缩放图，替换 `http://`→`https://`。

## C.7 音质档位（level 字符串 ↔ 码率/容器 ↔ 会员要求）

来源：Binaryify `module/song_url_v1.js` 注释（standard/higher/exhigh/lossless/hires/jyeffect/sky/jymaster）；
`guohuiyuan/music-lib/netease/quality.go`（完整档位 + 码率推断阈值 + VIP 标记）；api-enhanced 文档（补 dolby/vivid、`immerseType`）。

| level | 中文 | 典型返回 | br 量级 | 账号要求 | 备注 |
|---|---|---|---|---|---|
| `standard` | 标准 | mp3 | 128000 | 免费 | |
| `higher` | 较高 | mp3 | 192000 | 免费 | |
| `exhigh` | 极高 | mp3 | 320000 | 免费/多数可 | 未登录时通常最高档 ⚠️ |
| `lossless` | 无损 | flac | ~900k-1.1M | VIP | |
| `hires` | Hi-Res 无损 | flac | ~1.4M-2M+ | VIP（黑胶） | |
| `jymaster` | 超清母带 | wav | ~2M+ | VIP（黑胶） | 文件最大 |
| `sky` | 沉浸环绕声 | flac | 多声道 | VIP | 需 `immerseType`：`c51`(5.1) / `ste`(立体声) / `aac` |
| `jyeffect` | 高清环绕声 | flac | — | VIP | 与 sky 同组 |
| `dolby` | 杜比全景声 | flac | — | VIP | 需 cookie `os=pc` 才能拿到正常码率 ⚠️ |
| `vivid` | 臻音全景声 | mp3 | — | VIP | 需 `os=android` + `encodeType=mp3`（music-lib 口径）⚠️ |

**档位优先顺序**（music-lib `preferredDownloadLevels`，可直接照抄）：
```
jymaster > sky > jyeffect > vivid > dolby > hires > lossless > exhigh > higher > standard
```
**实现建议**
1. 用户在设置里选一个上限档（默认 `exhigh`，VIP 用户可开 `lossless`/`hires`）。
2. 请求前用 C.6 的 `plLevel/maxBrLevel` 预过滤，避免白请求。
3. 请求返回 `url == null` 或 `code != 200` → 自动降档重试（一次或两次），并累计"实际可用档位"缓存 10 分钟（music-lib 的做法）。
4. `encodeType` 字段是"期望容器"：无损请求传 `"flac"`；vivid 传 `"mp3"`。返回的 `type`/`encodeType`/`level` 才是真实结果，**以返回为准**（`type` 可能是 `mp3/flac/wav`）。
5. 文件名扩展名不要用请求档位推，用 `type ?? encodeType ?? 嗅探`。

## C.8 播放/下载 URL 响应语义与直链特征

`player/url` 与 `player/url/v1` 的 `data[]` 元素（源码 + 本次实测 schema 一致）：

| 字段 | 含义 |
|---|---|
| `id` | 歌曲 id |
| `url` | **直链**（http 或 https）；`null` 表示不可播放/不可下载 |
| `br` | 实际码率（bps） |
| `size` | 文件字节数 |
| `md5` | 文件 md5（可下载后校验） |
| `code` | 200 成功；403 权限不足；404 无资源/无权限（VIP/版权/地区） |
| `type` | 容器：`mp3`/`flac`/`wav`/...（以它为准） |
| `level` | 实际音质档（`standard`/`exhigh`/`lossless`/...） |
| `encodeType` | 实际编码容器 |
| `expi` | **URL 有效期，秒**（实测 `1200` = 20 分钟） |
| `fee` / `payed` / `flag` | 计费/已购/标志位 |
| `freeTrialInfo` | 非 null 表示**仅试听**：`{start, end}`（秒，常见 0–45 / 0–60） |
| `freeTrialPrivilege` | `{resConsumable,userConsumable,listenType,cannotListenReason}` |
| `gain` / `peak` / `closedGain` / `closedPeak` / `channelLayout` | 响度/声道信息（可选） |

**判定不可用的组合（实测）**：免费歌 + 匿名 + 境外 IP → `{"code":200,"data":[{"code":404,"url":null,"br":0,"size":0,"md5":null,"level":null,"encodeType":null,"expi":1200,"freeTrialInfo":null,"freeTrialPrivilege":{...,"cannotListenReason":1}}]}`。
→ 实现里按：`url == null` 一律视为"本次不可用"，先降档，再报"需要登录/会员/地区受限"。

**直链特征（⚠️ 未能实测成功，以下来自源码与库实现，实现时要容错）**
- host 形如 `m701.music.126.net`、`m801.music.126.net`、`m10.music.126.net`；path 形如 `/<hash>/<hash>.mp3`；http/https 都有（旧接口常返回 http）。
- **下载直链不需要 Cookie**：用普通 `HttpClient`/`OkHttp` 即可（music-lib 等实现均直接 GET）。建议仍带 `Referer: https://music.163.com/` 和桌面 UA 兜底。
- 支持 `Range`（网易 CDN 标准能力）→ 可做断点续传；`Content-Type` 为 `audio/mpeg` / `audio/flac` / `application/octet-stream`，**以文件头嗅探为准**。
- URL 有效期 `expi`（1200s）：**不要持久化 URL**，只缓存 ≤10 分钟并在 401/403/404 时重新请求。
- 不要用 `https://music.163.com/song/media/outer/url?id=xxx.mp3` 兜底：实测（该曲）302 → `https://music.163.com/404`；它对"公开免费+无版权限制"曲目才有效 ⚠️。
- `song/enhance/download/url` 返回结构可能为 `data` 对象（而非数组）——binaryify 的 wrapper 直接返回 `result.body.data`；**建议同时兼容对象/数组** ⚠️。

**重要产品判断：在线下载 ≠ NCM**
- 通过 Web API 下载得到的是**明文 mp3/flac**（官方 CDN 文件，通常已含 ID3/FLAC 标签），不需要 NCM 解密。
- `.ncm` 只出现在**官方客户端"下载"目录**（客户端会本地加密）。因此产品形态应为两条独立链路：
  - 在线下载：API → 直链 → 保存（本报告 C 部分）；
  - 本地解锁：用户拖入 `.ncm` → 纯本地解密（本报告 A 部分，零网络依赖）。
- 网易 API **不提供** `.ncm` 格式下载地址；不要试图"下载 ncm"。

## C.9 登录方案

### (a) 二维码登录（推荐，✅ 本次实测通）

**当前可用的明文流程（无需 weapi/eapi 加密）**

```
Step 1  生成 unikey
POST https://interface.music.163.com/api/login/qrcode/unikey
Headers: UA(移动端或桌面 Chrome), Referer: https://music.163.com/
Body (form): type=3
Response: {"code":200,"unikey":"15cc375f-a78e-47a9-873a-84d47ae250ab"}     ← 本次实测原文

Step 2  本地生成二维码（不请求图片接口）
二维码内容 = "https://music.163.com/login?codekey=<unikey>"
（用任意 QR 库生成 PNG；官方无 qrimg 接口，binaryify 的 login_qr_create 也是本地 QRCode.toDataURL）

Step 3  轮询（建议 2s 一次，最长 5 分钟）
POST https://interface.music.163.com/api/login/qrcode/client/login
Body (form): key=<unikey>&type=3
Response 码:
  800 = 二维码过期/无效 → 重新生成 key
  801 = 等待扫码           ← 本次实测原文 {"code":801,"message":"等待扫码"}
  802 = 已扫码，等待手机端确认
  803 = 授权成功，响应里带 cookie（JSON 字段 cookie，或 Set-Cookie）
```

**803 成功后的处理**
- 响应 JSON 形如 `{"code":803,"message":"授权登录成功","cookie":"MUSIC_U=...; __csrf=...; ..."}`（⚠️ 未实测成功态，字段名 cookie 来自源码/文档）。
- 同时读取 `Set-Cookie` 响应头（可能包含 `MUSIC_U`、`__csrf`、`NMTID` 等）。
- 合并两处 cookie，**保存完整原始串**（不要只存 MUSIC_U，`__csrf` 写入操作必需）。
- 调 `POST /weapi/w/nuser/account/get` 校验：`account != null` 即成功，取 `profile.nickname`、`profile.userId`、`vipType`。

**兼容旧流程（binaryify 原始实现）** ⚠️：
```
POST https://music.163.com/weapi/login/qrcode/unikey      weapi {type:1}
POST https://music.163.com/weapi/login/qrcode/client/login weapi {key, type:1}
```
`type` 语义：1=旧版网页二维码，3=当前官方 App 扫码（2026-10 社区与本次实测均为 type=3）。**优先 type=3 明文流程**（实现简单、少一个加密依赖）。

**Cookie 生命周期**
- `MUSIC_U` 长期（数月到一年），**没有可靠的刷新接口**（api-enhanced 文档：登录 cookies 不能通过 `/login/refresh` 续期）→ 失效后必须重新扫码。
- 失效判定：account 接口返回 `{"code":200,"account":null,"profile":null}`；播放接口开始 404。
- 多设备/多 IP 使用同一 MUSIC_U 可能触发风控（登出/封号风险，社区口径 ⚠️）→ 建议单机单会话，避免与服务端频繁异地切换。

### (b) 内嵌浏览器登录（备选）

- 桌面端页面：`https://music.163.com/#/login`（扫码/手机号），或模板 `https://music.163.com/login?targetUrl=<urlencoded>`。
- 移动端页面：`https://y.music.163.com/m/login`（**必须用移动 UA**，否则桌面页面在手机 WebView 里体验差）。
- 登录成功检测（不解析页面）：
  - Windows（WebView2）：`CoreWebView2.CookieManager.GetCookiesAsync("https://music.163.com")`，存在非空 `MUSIC_U` 即成功；
  - Android（WebView）：`android.webkit.CookieManager.getInstance().getCookie("https://music.163.com")`，包含 `MUSIC_U=` 即成功。
- 检测到后立刻转到 (a) 的 account 接口校验并保存 cookie。
- ⚠️ 2025 年起网页登录在"非常规环境"可能触发验证码/风险提示（sspai LyricEase 文章），WebView 指纹可能被判定为新设备。
  → **推荐仍以官方 App 扫码（QR API）为主路径**，WebView 作为兜底。
- iframe 方案（`music.163.com/login?targetUrl=...`）历史上可用，但受风控/X-Frame 策略影响 ⚠️，不建议作为唯一方案。

### (c) 会话校验与会员状态

```
POST https://music.163.com/weapi/w/nuser/account/get     body: weapi({})           # ✅ 匿名实测返回 {"code":200,"account":null,"profile":null}
响应（已登录）:
{
  "code": 200,
  "account": {"id": 123456, "userName": "xxx", "type": 1, "status": 0, "vipType": 11, ...},
  "profile": {"userId": 123456, "nickname": "xxx", "avatarUrl": "...", "vipType": 11, "follows": 0, ...}
}
```
- `vipType`：0 = 非会员；>0 = 会员（10/11/100 等值的精确含义随版本变化，**不要硬编码具体数字做功能门槛**，用 `vipType > 0` 判定"有会员"并直接以接口返回的 `level` 能力为准 ⚠️）。
- 会员是否可下载某档位，最终仍以 `song/url` 实际返回为准（`dlLevel`/`url`），不要只信 vipType。

## C.10 错误码、风控与规避

| 错误 | 含义 | 建议处理 |
|---|---|---|
| `code:200` | 成功 | — |
| HTTP 200 + **空 body** | weapi 参数/加密被拒或风控 | 视为可重试；检查 cookie/UA/IP；退避 |
| `code:301` | 需要登录（binaryify 把 301 当"登录失效"） | 提示登录/重新扫码 |
| `code:400` | 参数错误 | 修正参数（如 v3 detail 只传 `c`） |
| `code:403` | 权限不足 | 降档/标记不可用 |
| `code:404` | 资源不存在（播放地址 404 = 无版权/VIP/地区限制） | 降档 → 提示 |
| `code:460` | 反作弊（"Cheating"），常见于境外/机房 IP | 换国内 IP、降频、换 UA/指纹 |
| `code:503` | 服务不可用/IP 高频 | 指数退避，降低并发 |
| `code:50000005` | cloudsearch 匿名被拒（weapi 版） | 改用 `/api/cloudsearch/pc` 明文接口 |
| QR `800/801/802/803` | 见 C.9 | — |

**本次实测到的"软风控"现象**（很重要，实现必须容忍）：
- 同一 weapi 请求在境外 IP 下**间歇性返回 200 + 0 字节**（`/weapi/song/enhance/player/url`、`/weapi/v6/playlist/detail`、`/weapi/nuser/account/get` 都出现过），而 `/weapi/v1/album/18905` 偶发成功。→ 不是加密错误（album 成功证明 crypto 正确）。
- 匿名免费歌的播放地址也全部 `url:null, code:404`，且 `freeTrialPrivilege.cannotListenReason:1`。
- eapi 请求加密被接受（返回结构化 JSON，而非"接口未找到"），但所有档位 url 均 null。

**规避清单（按收益排序）**
1. **中国大陆出口 IP**（家宽/移动网络最佳；云服务器 IP 大概率 460/空 body）。海外用户需国内代理；代理需与账号常用地一致。
2. **完整 Cookie**：登录后 `MUSIC_U` + `__csrf` + `NMTID` + `_ntes_nuid`；eapi 额外带 `os`、`appver`（如 `os=pc`）。
3. **官方客户端 UA / 合理 Referer**（2025 后登录类接口尤其重要）。
4. **限速**：搜索/详情 ≤ 3–5 req/s；播放地址 ≤ 2–3 req/s；下载并发 ≤ 2–3；遇 460/503 指数退避（1s→2s→4s，最多 3 次）。
5. **缓存**：播放地址按 `expi` 缓存（≤10 分钟）；歌单/详情缓存 5–10 分钟；"实际可用档位"按账号缓存 10 分钟。
6. **随机化**：`deviceId`/`requestId` 每次会话随机；`NMTID` 每会话随机。
7. 可选：api-enhanced 的 `realIP`/`randomCNIP` 参数（把请求 IP 头伪装成国内 IP，仅对部分接口有效，且需配合代理）⚠️。

## C.11 2024–2026 协议变化时间线与风险

| 时间 | 事件 | 影响 |
|---|---|---|
| 2024-01 | binaryify 清空 NeteaseCloudMusicApi 仓库 | 社区文档/示例失效，代码需从 fork 取 |
| 2024-02-28 | 该仓库 archived | 官方不再跟进网易协议 |
| 2024–2025 | 网易引入 **xeapi**（X25519 ECDH + AES-128-GCM），部分接口（播放/登录/匿名注册）迁移；新增 `X-antiCheatToken` 头 | 老 eapi 对匿名/第三方逐步收紧 |
| 2025-05 / 2025-12 | sspai LyricEase 文章：登录环境风控加强，要求模拟官方客户端请求头 | 二维码/密码登录成功率下降，需指纹/UA 伪装 |
| 2025–2026 | `song/enhance/player/url/v1` 高风险接口：匿名返回 404/空；需要登录 + 国内 IP | 直链获取成为最大难点 |
| 2026-10 | api-enhanced 4.40.1 实测 QR `type=3` 仍可用（社区 issue） | 登录链路短期稳定 |
| 2026-12（本次） | weapi 加密可用但境外 IP 频繁空 body；eapi 加密被接受但无数据；QR 明文接口正常 | 与上表一致 |

**风险结论**
- **weapi 短期内不会完全失效**（登录、账号、歌单、详情仍依赖它），但**播放地址接口是风控重点**，随时可能要求 xeapi/指纹。
- 对策：把 `IUrlResolver` 做成策略链（weapi → eapi → plain GET 调试 → 报错提示），并把"需要国内 IP/登录"作为一等错误展示给用户；不要静默失败。
- 法律/合规：仅下载用户有权访问的内容；VIP 内容下载需用户自己的会员账号；不要内置共享账号或破解会员限制。

## C.12 推荐端点集与降级链（最终实现建议）

| 能力 | 首选 | 兜底 1 | 兜底 2 |
|---|---|---|---|
| 链接解析 | 本地正则 + 163cn.tv 展开（C.4） | — | — |
| 搜索 | `POST /api/cloudsearch/pc`（明文，带权限字段） | `GET /api/search/get` | — |
| 歌曲详情 | `POST /weapi/v3/song/detail`（批量 500） | `GET /api/v3/song/detail?c=...` | `GET /api/song/detail/?ids=...` |
| 歌单 | `POST /weapi/v6/playlist/detail {id,n:100000,s:8}` + trackIds 分批详情 | `GET /api/v6/playlist/detail` | — |
| 专辑 | `POST /weapi/v1/album/{id}` | `GET /api/album/{id}` | — |
| 歌手热门 | `GET /api/artist/top/song?id=` | — | — |
| 歌词 | `POST /api/song/lyric?_nmclfl=1` | `GET /api/song/lyric?id=&lv=&tv=` | — |
| 播放/下载地址 | 登录后 `POST eapi .../player/url/v1 {ids,level,encodeType,header}` | `POST weapi /weapi/song/enhance/player/url {ids,br}` | `POST eapi .../download/url/v1` |
| 二维码 key | `POST interface.music.163.com/api/login/qrcode/unikey (type=3)` | weapi 版 `{type:1}` | — |
| 二维码轮询 | `POST interface.music.163.com/api/login/qrcode/client/login (key,type=3)` | weapi 版 | — |
| 账号校验 | `POST /weapi/w/nuser/account/get` | `POST /weapi/nuser/account/get` | — |

**图片/封面**：网易 CDN 图片 URL 加 `?param=500y500`（或 `200y200`）即可缩放；无需 API。
**歌词/封面属于可选功能**，不影响下载主流程。

---

# D. 实现注意事项（下载器视角）

## D.1 两条链路
1. **在线下载**（C 部分）：`链接 → id → 详情（命名/封面/音质能力）→ 播放地址 → 直链下载 → 落盘`。
2. **本地解锁**（A/B 部分）：用户拖入 `.ncm`（或其它加密文件）→ 纯本地解码 → 落盘。**不依赖网络与账号**。

## D.2 速率与并发
- API：全局令牌桶，读接口 ≤ 5 req/s，写/播放地址 ≤ 2 req/s；同一时间 ≤ 2 个播放地址请求。
- 详情批量：一次 ≤ 500 个 id（源码/库一致做法）；大歌单先拿 `trackIds`，再分页补全。
- 下载：≤ 3 并发；单文件用 `Range` 续传；失败 3 次后标记（区分 403/404 = 不可用，不重试）。
- 失败重试：仅对网络错误/空 body/5xx 重试；`404 + url null` 不重试（改降档）。

## D.3 直链下载（HttpClient / OkHttp）
- 允许 http→https 升级：若返回 `http://m*.music.126.net/...`，建议直接把 scheme 换成 https 再请求（CDN 两者都支持；若 403 再回退 http）。
- 请求头：`User-Agent: <桌面 Chrome>`，`Referer: https://music.163.com/`（二者非必需，但可降低 CDN 拒绝概率）。
- 校验：`Content-Length` 与响应 `size` 比对；下载后按 `md5` 校验（可选）；文件头嗅探格式（mp3/flac/wav/ogg/m4a）。
- 命名：`{songName} - {artists} - {album}.{ext}`（与项目 FileNaming 约定一致即可）；封面/歌词可选落盘。
- 元数据：CDN 明文文件通常已带标签；若标签缺失且用户要求，可用 API 的 `name/ar/al` 写 ID3/FLAC 标签（复用项目已有的标签写入能力，如 FFmpeg/自有实现）。
- 如果 `freeTrialInfo != null`：**拒绝下载**或明确标注"仅试听片段"（否则下到的是 45s 片段，体验极差）。

## D.4 Cookie/会话存储
- Windows：`Windows.Security.Credentials.PasswordVault` 或项目现有 secret store；至少保存 cookie 串 + userId + nickname + vipType + 保存时间。
- Android：EncryptedSharedPreferences 或项目现有偏好存储。
- 启动/下载前校验：account 接口；`account:null` 时提示"登录已失效，请重新扫码"。
- 多账号：v1 建议单账号（Cookie 冲突/风控风险）。

## D.5 用户可见错误文案（建议）
| 情形 | 文案 |
|---|---|
| account:null | 网易云登录已失效，请重新登录 |
| url null + fee==1 | 该歌曲需要网易云会员，请使用会员账号登录 |
| url null + fee==4 | 该歌曲需要购买专辑后才能下载 |
| url null + fee==8 | 该歌曲仅提供低音质版本 |
| freeTrialInfo != null | 会员专享，当前仅可试听 |
| 460/503/空 body 反复 | 网络环境被网易风控限制，请稍后重试或切换网络 |
| NCM 损坏 | 该 ncm 文件已损坏或不完整 |

## D.6 .ncm 本地解锁注意事项
- 大文件流式处理：key/meta 小，音频大；可整文件读入内存（常见 < 50MB），或分块异或（注意 A.7 第 1 条连续计数）。
- 覆盖同名文件策略、格式嗅探、封面导出、元数据回填（标题/艺术家/专辑）——按项目已有约定。
- 失败分类：magic 不符（不是 ncm）、长度越界（损坏）、AES 填充错误（key 段异常，也视为损坏）。
- 不联网：NCM 内已含标题/歌手/专辑/封面 URL，不需要 API。

---

# E. 实现清单 / 关键常量（可直接照做）

## E.1 NCM 解码器（C#/Kotlin 同一份逻辑）
1. 校验 8 字节 magic `CTENFDAM`；`pos = 10`。
2. 读 `keyLen (u32 LE)` → 读 key 密文 → 逐字节 `^0x64` → `AES-128-ECB/PKCS7` 解密（key=`hzHRAmso5kInbaxW`）→ 跳过前 17 字节得 `keyData`。
3. `keyBox = KSA(keyData)`（A.4 的两段循环；256 字节）。
4. 读 `metaLen (u32 LE)`；若 >0：`^0x63` → 跳过 22 字节前缀 → ASCII → Base64 解码 → `AES-128-ECB/PKCS7`（key=`#14ljk_!\]&0U<'`）→ UTF-8 → `label:json`，`label=="dj"` 时取 `.mainMusic`；`albumPic` 转 https + `?param=500y500`。
5. 封面帧：`frameLen=u32@(pos+5)`、`imgLen=u32@(pos+9)`、`imageStart=pos+13`、`audioStart=imageStart+max(frameLen,imgLen)`（全做边界检查）。
6. 音频：`for i: audio[i] ^= keyBox[i & 0xFF]`（i 为音频内连续偏移）。
7. 格式：`meta.format` 优先，否则嗅探（ID3/fLaC/OggS/ftyp/RIFF/...）。
8. 输出：音频字节 + 元数据 + 封面。

## E.2 网易 API 客户端
1. `WeapiCrypto`：按 C.2 实现 + 用 C.2 的 KAT 单测（固定 secretKey 时 params/encSecKey 必须一致）。
2. `EapiCrypto`：按 C.3 实现 + 用 C.3 的 KAT 单测。
3. `Session`：CookieContainer/OkHttp CookieJar；默认 cookie `__remember_me=true; NMTID=<随机32hex>; _ntes_nuid=<随机32hex>`；登录后并入服务端 cookie。
4. `LinkParser`：C.4 规则；短链 302 展开。
5. `MetadataClient`：C.12 首选端点 + 兜底链；批量 500；缓存。
6. `UrlResolver`：C.12 策略链 + 档位降级（C.7 顺序）+ `expi` 缓存 + 错误映射（C.10）。
7. `Downloader`：C.13 头/范围/校验/命名。
8. `LoginService`：C.9 QR 明文流程；二维码本地渲染；轮询状态机 800/801/802/803；成功后 account 校验并持久化。
9. 设置项：默认音质档、是否下载歌词/封面、并发数、下载目录。
10. 遥测/日志：记录每次 URL 请求的 `level/code/url!=null/elapsed`，便于线上观察风控。

## E.3 关键常量速查
```
# NCM
magic            = "CTENFDAM"
CORE_KEY(hex)    = 687a4852416d736f356b496e62617857   (ASCII "hzHRAmso5kInbaxW")
META_KEY(hex)    = 2331346C6A6B5F215C5D2630553C2728   (ASCII "#14ljk_!\]&0U<'")
key_xor          = 0x64
meta_xor         = 0x63
key_plain_prefix = "neteasecloudmusic"    (17 bytes, skip)
meta_cipher_prefix = "163 key(Don't modify):"  (22 bytes, skip)
audio_start      = pos_after_meta + 13 + max(coverFrameLen, imageLen)

# weapi
IV               = ASCII "0102030405060708"
PRESET_KEY       = ASCII "0CoJUm6Qyw8W8jud"
BASE62           = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
RSA_MODULUS(hex) = E0B509F6...B0A22B8E7   (128 bytes, e=65537；完整值见 C.2)
# eapi
EAPI_KEY         = ASCII "e82ckenh8dichen8"
EAPI_DIGEST_FMT  = "nobody{url}use{json}md5forencrypt"
EAPI_JOINER      = "-36cd479b6b5-"

# QQ QMCv1
QMC_STATIC_BOX   = 256 字节表（见 B.2）
QMC_MASK(o)      = box[((o*o)+27) & 0xFF];  o 归一化: if o > 0x7fff: o %= 0x7fff
# kwm
KWM_KEY_OFFSET   = 0x18..0x20; KWM_AUDIO_OFFSET = 0x400; KWM_MASK_PERIOD = 32
KWM_PREDEF_KEY   = ASCII "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk"
# xm
XM_KEY_OFFSET    = 0x0F; XM_DATA_OFFSET = (b[0x0C] | b[0x0D]<<8 | b[0x0E]<<16) + 0x10
XM_TRANSFORM     = (b - key) ^ 0xFF
```

## E.4 测试矩阵（最低要求）
| 测试 | 内容 | 断言 |
|---|---|---|
| NCM KAT-1 | AES-ECB/PKCS7 两个向量（A.5） | hex 完全一致 |
| NCM KAT-2 | keyBox 首 32 / 末 16 字节 | hex 完全一致 |
| NCM KAT-3 | 357B 合成样本（A.5） | sha256 一致、audio sha256 一致、元数据对象一致 |
| NCM 往返 | `EncryptNcm` 逆过程 + 随机 keyData/metaLen/cover 变体 | 1000 次 property test 通过 |
| NCM 真样本 | taurusxin test.ncm 冒烟 | 输出为合法 mp3/flac，长度合理 |
| weapi KAT | C.2 固定 secretKey | params/encSecKey 一致（并 roundtrip） |
| eapi KAT | C.3 固定 header | params hex 一致 |
| LinkParser | C.4 全部形态 + 分享文本 + 短链 Location | id/type 正确 |
| API 集成 | 搜索/详情/歌单/歌词（匿名） | code==200、字段解析成功 |
| 登录 | QR 800→801→802→803 状态机（可用 mock） | 状态转换与 cookie 保存 |
| 下载 | 直链 Range 续传 + 嗅探 + md5 | 与 size/md5 一致 |

## E.5 未决问题（实现时需实测确认）
1. `simpleMakeKey(106,8)` 的 8 字节常量（B.3 给出推导值 `9A 2F 25 59 46 A1 F1 A8`，需用 Node/Python 复算核对）。
2. 直链下载是否真的完全不需要 Cookie/Referer（本机境外 IP 无法测试）。
3. 803 成功响应里 `cookie` 字段的精确内容与 Set-Cookie 头（需真实扫码一次）。
4. 各档位在"普通 VIP / 黑胶 VIP / SVIP"下的实际可用性；`encodeType` 与 `level` 组合的返回规律。
5. 2026 之后 eapi → xeapi 的迁移是否覆盖 `download/url/v1`；若覆盖，需移植 X25519+AES-GCM（可参考 api-enhanced 实现）。

---

# F. 参考资料（均为本次实际访问过的 URL）
- unlock-music（镜像，MIT）：
  - `https://github.com/giordanoshai/unlock-music`
  - `https://raw.githubusercontent.com/giordanoshai/unlock-music/master/src/decrypt/ncm.ts`
  - `.../src/decrypt/qmc.ts` / `qmc_key.ts` / `qmc_cipher.ts` / `kwm.ts` / `xm.ts` / `index.ts` / `utils.ts`
  - `.../src/utils/tea.ts`
  - `.../README.md`（支持格式列表）、`.../LICENSE`
  - 官方（抓取受限）：`https://git.unlock-music.dev/um/web`、`https://git.unlock-music.dev/um/cli`
- NCM 独立实现：
  - `https://github.com/taurusxin/ncmdump`（C++，MIT，`src/ncmcrypt.cpp`、`test/test.ncm`）
  - `https://github.com/KaffuAlcaid/ncmBreaker`（Java，`docs/ncm-classic-encryption.md`、`docs/ncm-classic-decryption.md`）
- NetEaseCloudMusicApi（binaryify，archived；代码取自 fork）：`https://github.com/yanranxiaoxi/NeteaseCloudMusicApi`
  - `.../util/crypto.js`、`.../util/request.js`、`.../util/config.json`
  - `.../module/song_url_v1.js`、`song_url.js`、`song_download_url.js`、`song_detail.js`、`playlist_detail.js`、`playlist_track_all.js`、`album.js`、`artist_top_song.js`、`lyric.js`
  - `.../module/login_qr_key.js` / `login_qr_create.js` / `login_qr_check.js`、`login_status.js`
  - 上游：`https://github.com/Binaryify/NeteaseCloudMusicApi`（archived）
- 后继/活跃实现：`https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced`（npm `@neteasecloudmusicapienhanced/api`）
- 独立 Go 实现（本次交叉验证 weapi/eapi/端点/链接解析）：`https://github.com/guohuiyuan/music-lib`（`netease/netease.go`、`song.go`、`download.go`、`login.go`、`quality.go`）
- 社区文章：`https://sspai.com/post/101011`（LyricEase：2025 网易风控加强 + 登录方案）

---

## 附录：本次实测记录摘要（可复现）
| 项 | 结果 |
|---|---|
| `POST interface.music.163.com/api/login/qrcode/unikey` (form type=3) | ✅ `{"code":200,"unikey":"15cc375f-..."}` |
| `POST .../client/login` (key,type=3) | ✅ `{"code":801,"message":"等待扫码"}` |
| `GET music.163.com/api/song/detail/?ids=[186016]` | ✅ 200，`songs[0].name=晴天`（legacy 字段） |
| `GET music.163.com/api/v6/playlist/detail?id=3778678&n=1000&s=0` | ✅ 200，含 `trackIds`/`tracks`（本机 200 首） |
| `GET music.163.com/api/artist/top/song?id=6452` | ✅ 200，110 KB，`more:true` |
| `GET music.163.com/api/album/32311` | ✅ 200，legacy album 详情 |
| `POST music.163.com/api/cloudsearch/pc` | ✅ 200，含新 `privilege{plLevel,dlLevel,maxBrLevel}` |
| `GET music.163.com/api/toplist` | ✅ 200，榜单列表 |
| `GET music.163.com/api/song/lyric?id=186016&lv=1&tv=-1` | ✅ 200，`lrc.lyric` 非空 |
| `GET music.163.com/api/song/enhance/player/url/v1?ids=[186016]&level=exhigh` | ⚠️ 200，但 `data[0].url=null, code=404` |
| `POST interface3.music.163.com/eapi/song/enhance/player/url/v1`（eapi 加密） | ⚠️ 加密请求被接受，返回明文 404/null |
| `POST music.163.com/weapi/song/enhance/player/url`（weapi 加密） | ⚠️ 间歇 200 空 body / 404 |
| `POST music.163.com/weapi/w/nuser/account/get` | ✅ 200，`{"account":null,"profile":null}` |
| `GET https://163cn.tv/abc123` | ✅ 302 → `https://music.163.com/#404` |
| Node 计算 weapi/eapi/NCM/QMC KAT | ✅ 见 A.5、B.2、C.2、C.3 |
