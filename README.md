# BiliDownload

跨平台媒体下载工具，支持 **B 站**、**YouTube / YouTube Music**、**网易云音乐**、**X（Twitter）**、**SoundCloud**、**抖音**和**小红书**。Windows 端基于 C# / .NET 10 / WinUI 3，Android 端基于 Kotlin / Jetpack Compose，无遥测、无开机自启。

## 核心功能

- **多平台解析**：支持 B 站投稿、多 P、番剧、课程与 `b23.tv` 短链；YouTube 视频、Shorts、直播回放（`youtube.com/live/...`）、播放列表与 YouTube Music；网易云音乐歌曲、专辑、歌单、歌手页与 `163cn.tv` 短链（含需 VIP 的音质档位）；X 帖子图文、视频及动图（可选 MP4 / 循环 GIF，正文保存为 Markdown）。
- **SoundCloud、抖音和小红书**复用下载组件，支持分享短链。SoundCloud 曲目默认下载音频并写入可用的标题、歌手和封面。抖音视频和含视频的小红书笔记可下载视频或导出音频。
- **视频与音频下载**：优先提供兼容的 H.264 + AAC（MP4）组合，支持最高画质上限选择；仅音频模式下支持原音导出（M4A / Ogg Opus / FLAC）及 MP3 转码，并自动写入音乐标签与封面。网易云音乐支持标准 / 高品 / 极高 / 无损 / Hi-Res / 母带档位，会按账号权限与曲目版权自动降级。
- **本地加密音频解锁**：支持 `.ncm`、网易云 `.uc` 缓存、QMCv1 和带内嵌密钥的 QMCv2（如 `.mflac`、`.mgg`）、`.tkm`、`.bkc*`、`.kwm`、`.xm`，以及酷狗 v3（密钥槽 1）的 `.kgm`、`.kgma`、`.vpr`。在解析页选择文件，解锁后的音频保存到下载目录。NCM 可还原封面和标题、歌手、专辑标签。
- **内置账号登录**：B 站、YouTube、网易云音乐、X 均支持应用内登录（本地加密存储），同时保留 `cookies.txt` 导入作为备选。
- **队列与文件管理**：下载队列与已完成列表分离；已完成支持多选批量分享/复制/删除，移除任务时可勾选同步删除本地文件；支持自定义文件名模板、变量插入与三档列表显示密度。

## v0.4.4 主要变化

- **链接缓存与记录重下其他格式（双端）**：解析页清空或修改链接后仍可直接切换格式并下载已识别视频，并支持一键填回上次链接；下载队列与已完成记录均缓存源链接，新增原地「其他格式」选择面板，可直接为同一视频另存其他画质、原音、MP3 或动图，或一键在解析页打开。
- **Android 120Hz 流畅度与按压动效修复**：修复 `LazyColumn` 内下载项按钮快速点击时无弹性按压动画的问题；根治视频卡展开、队列多选切换与折叠面板末端跳变，将顶部提示升级为无页面位移的浮层动画，优化分段器滑块重组并主动请求高刷显示。
- **内置网页登录、毛玻璃模糊与瘦身**：持续保留 B 站 / YouTube / X 应用内直连登录、YouTube 常驻预热缓存、Android 底栏两阶段离屏毛玻璃模糊、分级设置子页与 R8 + ABI 分包。

## 运行说明

- **Windows 10 22H2 / Windows 11 x64** 支持安装器与便携包，数据保存在 `%LOCALAPPDATA%/BiliDownload`。首次使用基于 yt-dlp 的平台或完整音频转码时，可在设置中下载对应组件。
- **Android 10+** 优先安装 `arm64-v8a` Release APK。视频默认保存至 `Movies/BiliDownload`，音频默认保存至 `Music/BiliDownload`。首次解析基于 yt-dlp 的平台时，按应用内提示下载解析组件。

## 构建与测试

```powershell
# 核心与 Python 引擎测试
dotnet test tests/BiliDownload.Tests/BiliDownload.Tests.csproj
python -B -m unittest discover -s tests/youtube

# 构建 Windows 安装器与便携包（需 .NET 10 SDK、PowerShell 7 与 MSVC）
./scripts/build-windows.ps1
```

```bash
# Android 测试、Lint 与 Release 分包（需 JDK 21、SDK 36 与已编译的 audio jniLibs）
cd android
./gradlew testDebugUnitTest lintDebug assembleRelease
```

## 协议与参考

- 项目源码采用 **MIT** 许可协议。
- 第三方组件说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，详细测试范围见 [VALIDATION.md](VALIDATION.md)。
