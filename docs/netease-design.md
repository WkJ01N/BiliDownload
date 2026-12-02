# 网易云音乐下载 + 加密音频解锁 — 工程设计

Status: implementation blueprint (root agent). Protocol details live in `docs/netease-research.md` (produced by the research subagent). When this document and the research document disagree on protocol constants, follow the research document, and report the discrepancy to the root agent.

## 1. Goal / scope

Add 网易云音乐 (NetEase Cloud Music, "网易云") as a fourth platform next to Bilibili / YouTube / X:

1. Parse NetEase links (song, album, playlist, artist, short links, share text) and list downloadable songs with metadata (artists, album, cover, duration, available quality).
2. Download songs with selectable quality levels (standard / higher / exhigh / lossless / Hi-Res), including VIP content when the user has logged in an account with the needed membership. Logged-out / non-VIP attempts must produce actionable errors that surface an in-app login action.
3. In-app account login (QR-code login preferred; cookie login must also be stored securely). Windows: DPAPI file; Android: existing encrypted `Session` storage.
4. **Two independent flows** (research §C.8/§D.1): (a) *online download* — NetEase Web API returns plain mp3/flac/wav CDN links (never `.ncm`); (b) *local unlock* — users pick local encrypted audio files (`.ncm`, `.qmc*`, `.tkm`, `.kwm`, `.xm`, …) and the app decrypts them offline, matching the unlock-music approach. Both are REQUIRED: `NCM` was the user's explicit example and must work on local files; detection for unsupported formats (`.kgm/.kgma/.vpr`, `.mflach`) must fail with a clear "暂不支持" message. Download path still runs cheap format sniffing as a safety net.
5. Tag exported audio (title/artist/album/cover) and name files readably.
6. Update README + THIRD_PARTY_NOTICES; keep existing platforms/tests green.

Non-goals: search UI, lyrics export, song comments, playlists creation, DRM bypass beyond the formats listed, Windows Store packaging changes, version bumps.

## 2. Shared concepts and constants

### 2.1 Quality levels (level string ↔ app quality code)

`quality` in the existing app is an `int` carried by `MediaVariant.Quality` / task data. For NetEase use `code = bitrate_kbps` and keep the ascending order so `atMost`-style helpers work.

| level string | Label (UI) | code | bitrate | container |
|---|---|---|---|---|
| standard | 标准 | 128 | 128 kbps | mp3 |
| higher | 高品 | 192 | 192 kbps | mp3 |
| exhigh | 极高 | 320 | 320 kbps | mp3 |
| lossless | 无损 | 999 | ~999 kbps | flac |
| hires | Hi-Res | 1900 | ~1900 kbps | flac |
| jymaster | 母带 | 2000 | ~2000+ kbps | flac |

Implement as a small static table in Core (`NeteaseQuality`) and Kotlin equivalent (`NeteaseQuality` object). Provide:

- `IReadOnlyList<MediaVariant> Variants(MediaItem item)` — uses `item.Netease.MaxBitrate` (`priv.pl`): if `MaxBitrate > 0` only levels with `bitrate <= MaxBitrate` (always include at least 标准); if `MaxBitrate <= 0` (guest/unknown) return all levels so the user can still attempt (and get a login/VIP error).
- `EstimatedBytes` = `bitrate * 1000 / 8 * durationSec` (null if duration unknown).
- `string LevelFor(int code)` and `AudioTrack TrackFor(MediaItem item, int code)` (provisional track: container/codec/bitrate, duration, `MusicTags Title/Artist/Album/Cover`).
- default selected code: `min(exhigh, MaxBitrate)` when `MaxBitrate > 0`, else `exhigh` (320).

### 2.2 Models changes

C# `src/BiliDownload.Core/Models.cs`:

```csharp
public sealed record NeteaseSong(
    string SongId,
    string Artist,        // joined artists, "、" separator
    string Album,
    string CoverUrl,
    int DurationMs,
    int MaxBitrate,       // privilege.pl, 0 = unknown/guest
    int Fee);             // 0 free, 1 VIP, 4 album paid, 8 low-quality-free

public sealed record MediaItem(/* existing params unchanged */, NeteaseSong? Netease = null);
```

- `Id = "ne:{songId}"`; `PlaylistId = "ne:playlist:{id}"` / `"ne:album:{id}"` / `"ne:artist:{id}"` for multi-song catalogs (enables playlist naming branch); `Music = true`; `PartTitle = Artist` (displayed under title); `Index = 1-based track index`, `PartCount = track count`; `PageUrl = canonical song URL`.
- Extend `BiliErrorKind` with `NeteaseSession` and `NeteaseVip` (append at end to avoid renumbering; enum is persisted? treat as append-only).
- `AuthRecovery.NeedsLogin`: include `NeteaseSession`; `LoginMessage`/`Message` Chinese strings:
  - NeteaseSession: 任务: "网易云音乐登录已过期，请重新登录后重试。"; parse: "该歌曲需要登录网易云音乐账号，请登录后重试。"
  - NeteaseVip: "该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。"

Kotlin `Models.kt` mirror: add `@Immutable data class NeteaseSong(...)` field `netease: NeteaseSong? = null` on `MediaItem`, extend `BiliErrorKind` + `AuthRecovery`.

### 2.3 New C# Core files

| file | responsibility |
|---|---|
| `src/BiliDownload.Core/NeteaseLink.cs` | parse NetEase URL forms / short links |
| `src/BiliDownload.Core/WeapiCrypto.cs` | weapi params/encSecKey generation |
| `src/BiliDownload.Core/NeteaseClient.cs` | HTTP API, session, resolve/variants/fetch, QR login, account validation |
| `src/BiliDownload.Core/NeteaseQuality.cs` | quality table + variant/track helpers |
| `src/BiliDownload.Core/NeteaseSession.cs` | cookie header parsing/filtering/validation helpers (`BrowserCookie` reused) |
| `src/BiliDownload.Core/NcmDecoder.cs` | `.ncm` decode + metadata/cover extraction, format sniffing |
| `src/BiliDownload.Core/QmcDecoder.cs` | `.qmc0/.qmc3/.qmcflac/.qmcogg/.mflac/.mgg` decoders (SHOULD; scope per research) |
| `src/BiliDownload.Core/EncryptedAudio.cs` | detection + dispatch to decoders + friendly unsupported errors; used by download path and local unlock |
| `src/BiliDownload.Core/LocalAudioUnlock.cs` | enumerate input files, decode into output dir with unique names, report progress |

`INeteaseService` lives in `NeteaseClient.cs` (used by `DownloadQueue`):

```csharp
public interface INeteaseService
{
    Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double> progress, CancellationToken ct);
}
public sealed record NeteaseDownload(string Path, AudioTrack Track);
```

### 2.4 NetEase session / cookies

- API cookie header = `MUSIC_U=...; __csrf=...; ...` (exact required cookie set per research doc). Only cookies for `.music.163.com` / `.163.com` domains are stored.
- `NeteaseClient` owns a `CookieContainer`; `RestoreSession(string cookieHeader, string? nickname = null)`, `string ExportCookieHeader()`, `void ClearSession()`, `Task<NeteaseAccount?> FetchAccountAsync(ct)` (`{ Nickname, UserId, VipType }`), `SessionState SessionState`.
- `NeteaseSession` static helpers: `FromNetscape(string)` / `FromCookieHeader(string)` filtering to NetEase domains, `HasAuthCookie(header)` (requires `MUSIC_U`), `Validate(header)` throws `BiliException` with `NeteaseSession` when missing.
- Storage:
  - Windows: DPAPI-encrypted `netease-session.json` in `%LOCALAPPDATA%/BiliDownload` holding `{ "Cookie": "...", "Nickname": "...", "UserId": ... }` (same DPAPI pattern as `session.dat`). Do not reuse YouTube/X Netscape files.
  - Android: existing `Session(context, "netease-session", "BiliDownloadNeteaseSession")` (AES-GCM AndroidKeyStore) storing cookie + username.
- Logout clears cookies + saved file; account status in Settings must refresh.

### 2.5 Login UX

Primary: QR-code login (no WebView dependency).

- `NeteaseClient.CreateQrLoginAsync(ct)` → `NeteaseQr { string Key; string Content; }` where `Key` = `unikey` from `POST https://interface.music.163.com/api/login/qrcode/unikey` (form `type=3`) and `Content` = `https://music.163.com/login?codekey=<unikey>`. There is NO qrimg endpoint: each platform renders the QR locally (Windows QRCoder; Android uses WebView login as primary, see below).
- `NeteaseClient.PollQrLoginAsync(key, ct)` → state (`Waiting` 801 / `Scanned` 802 / `Confirmed` 803 / `Expired` 800) and, on confirmation, the cookie header collected from `Set-Cookie` + account info.
- Windows: `Pages`-service `NeteaseLoginFlow.ShowAsync(XamlRoot)` modeled after `LoginFlow.cs` (Bilibili QR): ContentDialog with QR image, status text, 2 s poll loop, 2-min timeout, returns `LoginResult`; on success `App.Services.SaveNeteaseSession(...)`.
- Android: primary = WebView login reusing `LoginActivity` (add `LoginPlatform.Netease`): start `https://y.music.163.com/m/login` with a mobile UA, allowlist `music.163.com` / `y.music.163.com` (+ `interface.music.163.com`), detect success when `CookieManager.getCookie("https://music.163.com")` / `("https://y.music.163.com")` contains `MUSIC_U=`, then validate via the account API and persist via `Session`. Do NOT add a QR-encoder dependency on Android (gradle network is unavailable): if WebView is deemed unusable, a QR dialog can be added later; do not block the feature on it. On success show "网易云音乐登录成功，可返回重试。" and retry the last parse.
- Fallback/alternative: cookie import from a `.txt` file (raw `MUSIC_U=...` header line OR Netscape cookies) in Settings → import button, mirroring YouTube/X import (`WebLoginWindow`/`ImportSession` patterns). If research says QR endpoints are unreliable, implement WebView login instead: add `WebLoginPlatform.Netease` with `https://music.163.com` and read cookies for `music.163.com`, `y.music.163.com`.
- Login is available from: HomePage/Settings (Windows), HomeScreen error banner + Settings account card (Android). After successful login the last parse should be retried (Windows: `ReparseAsync`; Android: existing reparse flow).

## 3. C# Core design

### 3.1 URL parsing & LinkParser integration

`NeteaseLink`:

```csharp
public sealed record NeteaseLink(string? SongId = null, string? AlbumId = null,
    string? PlaylistId = null, string? ArtistId = null, bool Short = false);
public static bool IsShort(Uri uri);              // 163cn.tv
public static NeteaseLink? Parse(Uri uri);        // hosts: music.163.com, y.music.163.com, *.music.163.com
```

Support at least: `/song?id=`, `/song/{id}`, `/#/song?id=` (fragment query), `/m/song?id=`, `/album?id=`, `/album/{id}`, `/playlist?id=`, `/artist?id=`, `/artist/{id}`, mobile `y.music.163.com/m/...`; ignore `userid` extras. Reject non-NetEase hosts.

`LinkParser.cs` changes: extend `Links()` generated regex host alternation with `music\.163\.com|y\.music\.163\.com|163cn\.tv` (keep existing hosts), extend `IsAllowed`, keep bare-BV logic untouched. `Extract` must keep working for share texts ("分享单曲: 《x》 https://y.music.163.com/m/song?id=123&userid=1 (@网易云音乐)").

### 3.2 WeapiCrypto

- `Encrypt(IReadOnlyDictionary<string,string> data)` → `(params, encSecKey)`; also `Encrypt(data, string secret)` (public overload for tests).
- Implementation exactly per research doc: AES-128-CBC + PKCS7 two passes with preset key/IV and random 16-char secret, RSA public-key encryption of the reversed secret hex, lowercase hex, base64 params. Constants in one place with comments + source citation.
- `CsrfToken(cookieHeader)` reads `__csrf`.
- Tests: base64 decode okay; first AES layer decrypt with known secret yields JSON; encSecKey is 256 lowercase hex chars; deterministic with injected secret; invalid inputs throw.

### 3.3 NeteaseClient

```csharp
public sealed class NeteaseClient : IDisposable
{
    public const string UserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    public CookieContainer Cookies { get; }
    public SessionState SessionState { get; }
    public NeteaseClient(HttpMessageHandler? handler = null);       // testability
    public void RestoreSession(string cookieHeader, string? nickname = null);
    public string ExportCookieHeader();
    public void ClearSession();
    public async Task<NeteaseAccount?> FetchAccountAsync(CancellationToken ct);
    public async Task<string> ExpandShortLinkAsync(string url, CancellationToken ct);

    public Task<MediaCatalog> ResolveAsync(string input, CancellationToken ct);
    public Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct);
    public Task<NeteaseDownload> FetchAsync(MediaItem item, int quality, string workDirectory,
        Action<double> progress, CancellationToken ct);

    public Task<NeteaseQr> CreateQrLoginAsync(CancellationToken ct);
    public Task<NeteaseQrStatus> PollQrLoginAsync(string key, CancellationToken ct);
    public Task<NeteaseAccount?> ValidateCookieHeaderAsync(string cookieHeader, CancellationToken ct);
}
```

Behavior:
- Resolve: parse link → expand short → fetch entity metadata (plain `api` endpoints where possible; weapi where required per research) → build `MediaItem`s. Catalog `Title` = song name / playlist name / album name / artist name; `TargetItemId` = song id for single-song links (selection default). Skip unavailable songs (`priv.st < 0` / status unavailable), but if nothing remains throw `BiliException("没有找到可下载的歌曲。")`.
- Cache resolved song info (`Dictionary<string, NeteaseSongInfo>` holding privilege/duration/cover/lyric?) keyed by song id for variants and fetch; bounded (e.g. 500) or simplest `ConcurrentDictionary` cleared on session change.
- `GetVariantsAsync` → `NeteaseQuality.Variants(item)`.
- `FetchAsync`:
  1. request song URL via strategy chain: (logged-in) `POST https://interface3.music.163.com/eapi/song/enhance/player/url/v1` (eapi: `ids,level,encodeType,header`) → fallback `POST https://music.163.com/weapi/song/enhance/player/url` (`ids:[id], br`) → fallback plain `GET /api/song/enhance/player/url/v1?...`; on `url == null` downgrade level once or twice along `jymaster>sky>jyeffect>vivid>dolby>hires>lossless>exhigh>higher>standard` (only levels ≤ requested cap), cache actual usable level 10 min; include cookie + `csrf_token` in weapi/eapi body; treat `200 + 0-byte body` as retryable soft block,
  2. map failures: `url == null` + not logged in → `NeteaseSession`; `url == null` + logged in/(fee==1 or 4 or 8) → `NeteaseVip` (message per fee: 会员/购买专辑/仅低音质); freeTrialInfo != null → trial message; HTTP 403/429/460/503 or repeated empty body → `RequestRestricted` with 风控 message,
  3. download media bytes to `workDirectory/song.{ext}` (progress), send `Referer: https://music.163.com/`, cookie header, UA; extension from response `type`/`encodeType` (mp3/flac/wav/ogg/m4a), NOT from requested level; if `freeTrialInfo != null` → delete + throw `BiliException("网易云会员专享，当前仅可试听，请登录有会员的账号或选择更低音质。")`; support `Range` resume against CDN `size`; if response is `200 + 0-byte body` treat as soft-block retryable error,
  4. sniff head: defensive — if bytes start with `CTENFDAM` or a QMC/KWM/XM magic, decrypt via `EncryptedAudio` (online API normally returns plain audio, so this is just a safety net); otherwise keep,
  5. build real `AudioTrack` (container from `type`/sniff, bitrate from `br` or size, duration from `dt`, `MusicTags` from song metadata incl. cover URL) and return `NeteaseDownload(path, track)`.
- Error strings in Chinese, actionable.

### 3.4 MediaRouter / DownloadQueue / FileNaming

`YoutubeMedia.cs`:
- `MediaRouter(BiliClient bili, YoutubeEngine youtube, Func<bool> expand, NeteaseClient netease)`.
- `IMediaService.ResolveAsync`: if `NeteaseLink.Parse` or `IsShort` → `netease.ResolveAsync`.
- `IMediaService.GetVariantsAsync`: `item.Netease != null` → netease variants.
- `IMediaService.GetPlanAsync`: NetEase → throw `NotSupportedException` (never called).
- `IMediaService.AudioAsync`: NetEase → return empty list (single-track audio; export choice comes from quality).
- Implement `INeteaseService.FetchSongAsync` → `netease.FetchAsync`.
- Implements `IMediaService` in BiliClient? No change.

`DownloadQueue.cs`:
- ctor gains `INeteaseService? netease = null`.
- Worker branch order: X → YouTube → **NetEase** → Bilibili. NetEase branch:
  - `var output = task.AudioOutput ?? new AudioOutput(NeteaseQuality.TrackFor(item, quality), 0);`
  - `var song = await netease.FetchSongAsync(item, quality, work, p => progress(p * 0.85), ct);`
  - `var finalOutput = new AudioOutput(song.Track, output.Mp3Kbps);`
  - `await AudioExporter.ExportAsync(ffmpeg(), [song.Path], finalOutput, item, outputPath, ct);`
  - filename from `task.OutputFileName ?? FileNaming.Render(item, template, null, finalOutput.Extension)`.
  - errors mapped like other branches; ensure `FailureKind` populated (`NeteaseSession`/`NeteaseVip` pass through).
- Do not require the YouTube component; FFmpeg requirement stays (AudioExporter).

`FileNaming.cs`:
- `Render`: if `item.Netease != null` → display name `$"{Artist} - {Title}"`; if `PlaylistId != null` prefix `"{Index:D2} "`; still honor custom `template` (`{title}`/`{name}` etc.) and custom `name`; sanitize via existing `Normalize`.

### 3.5 Encrypted-audio decoders

- `NcmDecoder` MUST implement per research doc, byte-exact: header/key/meta AES + XOR, metadata JSON parse (`musicName`, `artist[][0]`, `album`, `albumPic`, `format`, `bitrate`), cover bytes, keybox keystream XOR, format sniff (`fLaC` / ID3 or 0xFFFx / `OggS` / `ftyp`), bounds checks and Chinese error messages. API:
  ```csharp
  public static bool IsNcm(ReadOnlySpan<byte> head);
  public static DecodedAudio Decode(Stream input, Stream output); // DecodedAudio: Extension, Codec, Bitrate, AudioBytes, MusicTags Tags, byte[]? Cover, string CoverMime
  ```
- `QmcDecoder` MUST: QMCv1 static cipher + legacy tail-key variants for `.qmc0/.qmc3/.qmc2/.qmc4/.qmc6/.qmc8/.qmcflac/.qmcogg/.tkm/.bkc*` and the QQ 微云 hex-named variants (`.666c6163/.6d7033/.6f6767/.6d3461/.776176`); implement tail-key extraction exactly per `docs/netease-research.md` §B.2 (STag/QTag/LE-tail cases), static cipher box + KAT vectors in tests. QMCv2 (`.mflac/.mgg/.mggl`): MAY/skip — if research §B.3 is complete enough, implement `QmcDeriveKey` + TEA + Map/RC4; otherwise detect and fail with "暂不支持这种加密音频格式（QMCv2）". `.kwm`/`.xm`: SHOULD (algorithms are short, see research §B.5/§B.6); `.kgm/.kgma/.vpr`, `.mflach`, `.uc`, `.mg3d`, `.x2m`, `.ofl_en`, `.mmp4`: skip, detection + clear unsupported message. Architecture: `IEncryptedAudioDecoder` + `{extensions/magic → decoder}` registry so formats are additive.
- `EncryptedAudio`: `IsEncrypted(string fileName, ReadOnlySpan<byte> head)`, `DecodedAudio Unlock(Stream input, Stream output, string? fileName)`.
- `LocalAudioUnlock` (SHOULD): decode list of user-picked files into a destination dir using `EncryptedAudio`, unique names, `MusicTags`/cover tagging via `AudioExporter`-like path (TagLib) or reuse `AudioExporter` with the decoded track. Return per-file result.
- Tests: synthetic NCM roundtrip encoder in the test file (build a valid .ncm with known audio + meta + cover, decode, byte-compare), garbage rejection, QMCv1 roundtrip if implemented.

### 3.6 Windows app changes

- `src/BiliDownload.Windows/Services/AppServices.cs`
  - field `public NeteaseClient Netease { get; }`; create BEFORE `Media`/`Queue`; load `netease-session.json` in ctor (DPAPI, best effort); pass to `MediaRouter` and `DownloadQueue`.
  - methods: `bool HasNeteaseSession()`, `string? ReadNeteaseCookieHeader()`, `void SaveNeteaseSession(string cookieHeader, string? nickname, long userId)`, `void ImportNeteaseSession(string path)`, `void ClearNeteaseSession()`, `Task<NeteaseAccount?> ValidateNeteaseAsync(ct)`; atomic DPAPI writes; log failures must not crash startup.
  - `DisposeAsync` no-op for Netease (HttpClient disposed inside client).
- `src/BiliDownload.Windows/Services/WebLoginWindow.cs`: only if used as fallback — add `WebLoginPlatform.Netease`, title "登录网易云音乐", start URL per research, cookie origins `https://music.163.com`, `https://y.music.163.com`, validation via `App.Services.Netease.ValidateCookieHeaderAsync`, save via `SaveNeteaseSession`.
- New `src/BiliDownload.Windows/Services/NeteaseLoginFlow.cs` (QR): modeled on `LoginFlow.cs`; QR bytes → `BitmapImage`; poll; save session; return `LoginResult`.
- `Pages/HomePage.xaml`: add 网易云 chip (red/pink dot + "网易云音乐"), update `LinkInput` placeholder to mention 网易云; keep layout.
- `Pages/HomePage.xaml.cs`:
  - result rows: `PlatformLabel = "网易云"`; `KindLabel = item.PlaylistId != null ? "歌单" : "歌曲"`; CoverImage from `Netease.CoverUrl`; size from variants estimate; hide video-only rows.
  - `AudioMode`: automatically true for NetEase items (Music=true).
  - `ExportBox`/`RateBox` visible for NetEase (audio); `QualityBox` header switches to "音质上限" when all selected items are NetEase and holds `NeteaseQuality` variants.
  - `NameFor`/`Extension`: NetEase extension = selected-level container or `.mp3` when MP3 export chosen; NameFor = `Artist - Title` (+ playlist index prefix).
  - `DownloadSelectedAsync`: NetEase items pass `quality` = selected variant code, `audio = new AudioOutput(NeteaseQuality.TrackFor(item, quality), mp3Kbps)`, `formatId = null`; no component checks beyond ffmpeg.
  - `Recovery(ex)`: `NeteaseSession` → show `LoginButton` (content "登录网易云音乐"); `NeteaseVip` → notice with message only; `Login_Click` routes to NeteaseLoginFlow for NetEase tickets; after success retry parse.
- `Pages/SettingsPage.xaml` + `.xaml.cs`: new account card in accounts panel ("网易云音乐账号", status text, 登录/重新登录 button, 导入会话 button, 退出登录/移除菜单) + `SelectNeteaseAccount()` helper; refresh status from `App.Services.HasNeteaseSession()` and cached nickname (async validate optional); wire handlers.
- `MainWindow.xaml.cs`: `public void OpenNeteaseSettings() => OpenSettings(); (ContentFrame.Content as SettingsPage)?.SelectNeteaseAccount();`
- Local unlock entry (REQUIRED, since the API never returns .ncm): Windows HomePage action button "解锁本地音频" opening a multi-file picker (FileOpenPicker, common audio/extensions `*` allowed), runs `LocalAudioUnlock` into the download dir, shows a notice summary (success count / per-file failures). Android: SAF multi-document picker in HomeScreen/Settings, copy to cache, `LocalAudioUnlock`, publish results to Music. Keep the UI small and self-contained.

### 3.7 Android app changes

Read `docs/netease-research.md` for protocol; mirror the C# behavior.

New files under `android/app/src/main/java/io/github/bilidownload/`:
- `NeteaseLink.kt` — parse/short detection.
- `NeteaseQuality.kt` — quality table + `variants(item)`, `trackFor(item, code)`.
- `NeteaseApi.kt` — HTTP + weapi crypto (`javax.crypto` AES-CBC/Pkcs5Padding, `java.security` RSA from modulus/exponent via `KeyFactory`/`RSAPublicKeySpec`), plain/weapi request helpers, cookie jar via `java.net.CookieManager` or manual `Map<String,String>` from `Set-Cookie`; HTTPS `HttpURLConnection` like `BiliApi`.
- `NeteaseClient.kt` — `resolve(url, expand)`, `variants(item)`, `fetch(entry, dir, progress)`/`fetchSong(item, quality, dir, onProgress)`, `account()`, `createQr()`, `pollQr(key)`, `validate(cookieHeader)`; session via `Session`; account as `AccountInfo`; cookie header save/load; error mapping incl. `BiliErrorKind.NeteaseSession/NeteaseVip`.
- `NcmDecoder.kt` (+ `QmcDecoder.kt` if scope) — pure JVM, no Android APIs, so unit-testable.
- `EncryptedAudio.kt` / `LocalAudioUnlock.kt` — detection/dispatch + local unlock loop.
- `NeteaseLoginDialog.kt` (Compose) — QR bitmap + poll + result callback.

Changed files:
- `Models.kt`: `NeteaseSong`, `MediaItem.netease`, `BiliErrorKind.NeteaseSession/NeteaseVip`, `AuthRecovery`, `MediaItem.canonicalUrl`, `Links` regex/allowed (NetEase hosts + 163cn.tv).
- `BiliApplication.kt`: `netease = NeteaseClient(this, Session(this, "netease-session", "BiliDownloadNeteaseSession"))`.
- `DownloadEngine.kt`: NetEase branch before Bilibili: fetch song file → decrypt if needed → `AudioProcessor.convert([file], out, AudioOutput(track, mp3 bitrate))` + tags → publish (Music dir, audio mime); download filename default `Artist - Title.{ext}` (playlist prefix optional); failureKind mapping; cleanup temp.
- `MainActivity.kt`:
  - parse routing: NetEase link/short → `netease.resolve(url, expand)`; merge with existing catalogs; default selection = target; mode default audio for music items; variants cache from catalog target; metadata cache invalidation on login.
  - login handling: pending platform/QR dialog; on success `invalidateParseCache`, refresh account state, retry.
  - quality selection: allow NetEase items to expose the quality menu (`showQualityCap`) fed from `netease.variants`; default cap 320; pass chosen code into task creation.
  - account state for SettingsScreen: `neteaseAccount` collected from session; pass callbacks for login/import/remove.
  - local unlock entry: SAF `OpenMultipleDocuments("audio/*")` or generic picker, copy to cache, `LocalAudioUnlock`, publish to Music.
- `ui/screens/HomeScreen.kt`: platform chip "网易云", placeholder text, quality menu label "音质上限" + NetEase labels, audio-only rows, error banner login action for `NeteaseSession`, optional "解锁本地音频" button.
- `ui/screens/SettingsScreen.kt`: NetEase account card (status/登录/导入/退出), summary line includes 网易云; imports.
- `ui/screens/QueueScreen.kt`: display NetEase tasks correctly (labels, audio badge, open/play) — verify no platform-specific display breaks.
- `LoginActivity.kt`: only if WebView fallback chosen — else not needed.
- `app/src/test/java/io/github/bilidownload/NeteaseTest.kt`: link parse, weapi crypto (AES/RSA roundtrip or structure), NCM roundtrip, quality mapping, filename helpers.

## 4. Copy/text conventions (exact user-facing Chinese)

- 平台名: `网易云音乐`; chip: `网易云`.
- Login prompts: "登录网易云音乐" / "重新登录"; success: "网易云音乐登录成功，可返回重试。"
- Errors:
  - 未登录解析 VIP 歌曲: "该歌曲需要登录网易云音乐账号，请登录后重试。"
  - 无 VIP 下载: "该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。"
  - 音质不可用: "当前音质不可用，请选择更低音质。"
  - 版权/下架: "该歌曲暂时无法下载（可能因版权限制或下架）。"
  - 直链失败: "音频直链请求失败，请检查登录状态或稍后重试。"
  - 反爬: "网易云音乐请求受限，请稍后重试。"
  - NCM 损坏: "无法解析这个 NCM 文件：文件可能损坏或格式不受支持。"
  - 加密格式不支持: "暂不支持这种加密音频格式。"

## 5. Tests / verification plan

C# `tests/BiliDownload.Tests/NeteaseTests.cs` (+ existing suites stay green):
1. NeteaseLink parse matrix + `LinkParser.Extract` share-text extraction + rejection of non-NetEase hosts.
2. WeapiCrypto structure/roundtrip (deterministic secret overload).
3. NCM synthetic roundtrip (mp3 + flac variants, metadata/cover, corrupt rejects).
4. QMCv1 roundtrip if implemented.
5. Quality table / `AtMost`-style selection / filename rendering.
6. Cookie header validation (`MUSIC_U` required; foreign cookies filtered).

Android `NeteaseTest.kt`: equivalent pure-JVM tests (JUnit4; no Android framework in tested classes).

Build verification (root agent): builds run in a writable copy under `H:\Projects\BiliDownload\.verify\` (in-place `dotnet build` fails due sandbox ACLs). Do NOT start builds; root coordinates them. If you need quick syntax feedback, use the write/edit tools only, plus careful review.

## 6. Work split & write scopes

- Agent `win-impl` (C#): owns `src/BiliDownload.Core/**`, `src/BiliDownload.Windows/**`, `tests/BiliDownload.Tests/**`, `tools/BiliDownload.Probe/**` (only if a verification probe is useful).
- Agent `android-impl` (Kotlin): owns `android/**`.
- Root: `docs/**`, `README.md`, `THIRD_PARTY_NOTICES.md`, `.github/**`, verification copy, integration review.
- Both agents must NOT edit the other's scope; if a shared contract needs change, message the root agent instead of editing outside scope.
- Do not revert pre-existing uncommitted edits in the repo; keep changes additive where practical.
