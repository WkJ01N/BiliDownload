# BiliDownload

跨平台媒体下载工具，支持 **B 站**、**YouTube / YouTube Music**、**网易云音乐**、**X（Twitter）**、**SoundCloud**、**抖音**、**小红书**、**TikTok**、**Instagram**、**Twitch**、**NicoNico**、**Reddit**、**Vimeo**、**Facebook**、**Bandcamp**、**Pixiv** 和 **osu!**。Windows 端基于 C# / .NET 10 / WinUI 3，Android 端基于 Kotlin / Jetpack Compose。

## 核心功能

- **多平台解析**覆盖 B 站投稿、多 P、番剧、课程、收藏夹、合集和 UP 主投稿，以及 YouTube 视频、Shorts、直播回放、播放列表和 YouTube Music。网易云支持歌曲、专辑、歌单、歌手链接，以及站内搜索单曲、专辑和歌单。X 支持帖子图文、视频和动图，正文可保存为 Markdown。
- **扩展站点与图文支持**覆盖 SoundCloud、Bandcamp（音频/专辑）、抖音、小红书、Instagram（视频、图文及多图/轮播帖）、Pixiv（插画、多图与动图 ugoira）、osu!（谱面 `.osz` 及封面、背景图、音频、视频等资源），以及 TikTok、Twitch、NicoNico、Reddit、Vimeo、Facebook。大部分视频站点复用 yt-dlp 组件并支持分享短链，抖音和小红书视频优先选择可用的兼容无水印流。
- **下载与附加文件**支持按画质选择、原音或 MP3 导出、音乐标签和封面。网易云歌曲可导出或内嵌双语歌词，提供标准至母带音质档位（受歌曲与账号权限限制）；B 站和 YouTube 可保存外挂字幕。B 站弹幕支持普通弹幕、高级弹幕（Mode 7 / BAS）与可选的 BV 号片头标注，支持外挂 XML/ASS、双端内嵌 MKV 及双端烧录 MP4，并可在下载前预测弹幕烧录后的文件体积。
- **队列与文件管理**支持实时速度和剩余时间、并发数和单任务限速、搜索和平台筛选，以及暂停、恢复和重试等批量操作。已完成记录可检查本地文件状态、重新下载或另存其他格式，删除记录可经由回收站还原或清理。命名模板可使用歌手、专辑、平台及音质或画质，并可按合集、歌单或专辑自动建目录。
- **音频工具箱**可批量解锁 `.ncm`、`.uc`、QMCv1、带内嵌密钥的 QMCv2（如 `.mflac`、`.mgg`）、`.tkm`、`.bkc*`、`.kwm`、`.xm` 和酷狗 v3 密钥槽 1 的 `.kgm`、`.kgma`、`.vpr`。另支持本地 MP3、FLAC、M4A、WAV、OGG 转码、标签和封面编辑，以及可选的 ReplayGain 写入。Windows 窗口支持直接拖入链接、加密音频或含加密音频的目录。
- **账号、网络与迁移**支持 B 站、YouTube、网易云、X、抖音、小红书、Instagram、Pixiv、osu!、NicoNico、Facebook、TikTok、Twitch 的账号会话管理（B 站与网易云另支持扫码登录；遇 Google 限制内置登录时可跳转系统浏览器并导入 `cookies.txt`）。网络设置支持系统代理、自定义 HTTP/SOCKS5 代理（含账密鉴权）、仅海外走代理分流、单平台独立代理或 `direct` 直连覆盖、代理预设档位、优先 IPv4、超时与重试调节、网易云 `X-Real-IP` 以及一键分平台连通性检测。支持 TXT 批量导入与跨端 JSON 备份，备份仅收录可迁移偏好与规范化链接，自动剔除会话、代理账密和本机路径。[配置清单 JSON Schema](docs/portable-backup.schema.json)
- **溜溜梅真好吃**

## 运行说明

- **Windows 10 22H2 / Windows 11 x64** 支持安装器与便携包，数据保存在 `%LOCALAPPDATA%/BiliDownload`。首次使用基于 yt-dlp 的平台或完整音频转码时，可在设置中下载对应组件。大文件下载支持 Range 续传。
- **Android 10+** 优先安装 `arm64-v8a` Release APK。视频默认保存至 `Movies/BiliDownload`，音频默认保存至 `Music/BiliDownload`。首次解析基于 yt-dlp 的平台时，按应用内提示下载解析组件。

## 构建与测试

下列离线命令从仓库根目录运行。需预先准备 NuGet 和 Gradle 缓存、Android SDK 36、JDK 及项目所需的本机媒体构建输入。本分支以 JDK 25 验证。

```powershell
dotnet test tests/BiliDownload.Tests/BiliDownload.Tests.csproj --no-restore
python -B -m unittest discover -s tests/youtube
dotnet build src/BiliDownload.Windows/BiliDownload.Windows.csproj -c Release -r win-x64 -p:Platform=x64 --no-restore
android\gradlew.bat -p android :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease --offline --no-daemon --console=plain
```

Windows 安装器和便携包通过 `./scripts/build-windows.ps1` 另行打包。Android APK 位于 `android/app/build/outputs/apk/`。

## 协议与参考

- 项目源码采用 **MIT** 许可协议。
- 第三方组件说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，详细测试范围见 [VALIDATION.md](VALIDATION.md)。
