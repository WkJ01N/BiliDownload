# 通宵加固第一阶段审计

审计基线为 `28d2ea0`，工作分支为 `overnight/deep-hardening`。按输入解析、网络请求、临时文件、发布、导出五个步骤追踪 Windows、Android 和 Python 之间的数据。复现使用合成文件、本地测试服务器、模拟响应和故障注入。没有读取或修改用户会话、密钥或备份，没有推送或发布。

## 结论

本轮确认并修复 9 项 P1、6 项 P2。跨端同一原因计一项。表中列出触发条件、修复位置与可重复验证的测试。P0 指已证实可直接造成大范围数据丢失或凭据外泄的常规操作，P1 包括可能损坏成品、越界清理、访问非预期目标或泄露敏感字段的问题，P2 包括有界的兼容性、资源、限速与诊断问题。

### P0

本轮没有复现 P0。未使用生产账号或真实用户文件，无法据此为所有运行环境作出保证。

### P1

| 编号 | 触发条件与影响 | 已完成的修复 | 回归证据 |
| --- | --- | --- | --- |
| 01 | Android 从持久化任务取出 ID 后直接拼接目录并递归清理。损坏的 ID 可指向任务目录外，嵌套链接也可能扩大清理范围。 | `DownloadLifecycle.kt` 只接受规范 UUID，拒绝根目录或任务目录为符号链接，遍历时不跟随链接。下载、取消、发布恢复和本地媒体任务共用该入口，移除重复清理。 | `DownloadLifecycleTest.cacheCleanupStaysInTheSelectedTask` 检查空串、父目录、带路径 ID、相邻文件和重复清理。 |
| 02 | B 站和网易云源返回带 `Content-Range` 的 200 时，局部内容可能被视作完整文件。 | `MediaDownloader.cs`、`BiliMediaTransfer.kt` 和两端 `NeteaseClient` 在截断旧文件前拒绝矛盾响应。206 按起点、终点、总长和实际读取量判定，416 走受限重置。 | `BiliMediaDownloadTests`、`BiliMediaTransferTest`、`AuditRegressionTest` 覆盖原断点、备用源、416 与重复截断。 |
| 03 | 网易云只凭歌曲字段和本地偏移续传，可能拼接不同版本。缺少 Content-Length 时，较短的响应也可能通过。 | 两端只在来源一致并有强 ETag、有效修改时间或相符的来源 MD5 字段时续传。核对已知源长度和服务端总长，先读到有效首块再改写旧文件。MD5 字段用于识别来源，不代表重算了文件摘要。 | `NeteaseTests.UnvalidatedPartialRestartsAndRejectsSmallerFullResponse`、`NeteaseTransferTest` 检查无验证器、错误长度、空替换流、验证器变化和本地写失败。 |
| 04 | Python 桥接只检查下载器成功标记和非空文件，截断的直连媒体仍可能进入合并。提取器返回其他视频时也可能复用原任务。 | `youtube/bridge.py` 核对 YouTube 视频 ID，直连 HTTPS 轨道有精确大小时核对落盘字节数，清除错误成品和超长分片。估值、HLS 和分段 DASH 不参与精确大小判定。 | `test_bridge.py` 检查错误 ID、返回成功的短文件和断点身份。 |
| 05 | SoundCloud、抖音、小红书短链由底层客户端自动跟随，最终来源检查发生在请求已发出后。网易云短链入口也能接收非短链地址。 | `bridge.py` 禁用自动跳转，每跳检查平台域名和路由，检测环路，每种方法最多五次请求。沿用代理配置，不向分享跳转发送登录会话。两端收紧 B 站和网易云链接的协议、端口、用户信息和跳转目标检查。 | `test_platforms.py` 检查越站目标发出前被拒、HEAD 被拒后回退 GET。另见 `ShortLinkTests`、`NetworkSettingsTests`、`NeteaseTest`。 |
| 06 | 媒体、字幕或封面 URL 可直接指向本机、私网等非预期目标。网易云媒体跳转可离开预期域名。 | `BiliMediaCdn.cs/.kt` 与 Python `media_url` 拒绝常见本地字面地址及带认证信息的 URL。网易云音频仅允许 HTTPS 的 `music.163.com` 及其子域、`*.music.126.net`。Windows 导出封面逐跳检查，Android 封面关闭自动跳转。 | `BiliMediaDownloadTests`、`BiliMediaCdnTest`、`NeteaseSessionIsolationTests`、`NeteaseTransferTest`、`test_bridge.py` 覆盖入口、跳转及错误会话隔离。 |
| 07 | B 站逐段视频列表中出现空项或缺失地址时，跳过该项会让后续段提前，导致音视频缺段。 | 两端 `BiliClient` / `BiliApi` 与 `AudioMedia` 区分可替换的 DASH 轨道和必须连续的 durl。后者缺段时拒绝整组，下载计划校验每段来源。 | `MediaSizeTests`、`MediaSizeTest` 包含中间空段、无效地址和溢出长度。 |
| 08 | TagLib 修改部分字节之后失败，原来忽略错误仍可能发布已损坏的解码文件。 | `LocalAudioUnlock.TryTagCopy` 和 `AudioToolbox.tagDecodedCopy` 在同目录副本写入标签及封面，写入成功、结果非空且任务仍有效才替换。失败保留未改动音频，取消继续向上传递。Android 网易云原格式下载也使用该路径。 | `LocalAudioUnlockTests`、`AudioTagRecoveryTest` 通过写后抛错、空输出和取消模拟异常，也验证成功路径及文档写入回滚。 |
| 09 | 文件名模板允许自由文本。粘贴本地路径、Cookie 赋值或认证头后，内容可能进入 v1 和 v2 便携备份。 | 两端 `PortableBackup` 拦截路径分隔符、字面值赋值及常见认证头。导出仅在备份中改用默认模板，导入拒绝不安全模板。更新 `docs/portable-backup.schema.json`。 | `PortableBackupTests`、`PortableBackupTest` 在两版 JSON 搜索合成标记，覆盖 Windows 和 Unix 路径、SESSDATA、MUSIC_A、SAPISID、ct0、Bearer 和小红书 xsec_token。 |

### P2

| 编号 | 触发条件与影响 | 已完成的修复 | 回归证据 |
| --- | --- | --- | --- |
| 01 | Android 降速后保留上一速率积累的额度，Windows 在同一响应期间固定首次读取大小。限速变更时可出现突发流量或长时间停顿。 | `DownloadThrottle` 在速率变化时重置额度和计时点。`MediaDownloader` 每次读取前根据当前速率计算块大小。 | `DownloadPerformanceTest` 用虚拟时钟核对降速、取消限制和恢复。Windows `ChangingTheLimitResizesTheNextReadWithoutReconnecting` 检查同一连接的读取长度。 |
| 02 | Android 网易云会把本地写失败当网络中断重试，替换失败可能提前删除已有成品。Python 将明确的磁盘写满错误归为网络错误，断点临时文件可能残留。 | Android 统一文件错误处理，只有在不支持原子移动时才降级替换。桥接区分磁盘写满、配额和只读错误，返回固定的 `Storage` 代码并清理未提交的标记。两端显示本地存储提示。 | `NeteaseTransferTest` 使用目录冲突模拟写失败。`test_bridge_security.py` 注入 ENOSPC，检查输出、异常上下文与临时文件。 |
| 03 | 接口返回空条目、异常类型或无效高画质地址时，可能隐藏可用轨道、错选视频或造成估算溢出。 | B 站下载计划按画质上限从可用 AVC/AAC 和备用地址选择。两端对大小求和防溢出，限制接口读取和断点元数据大小。Python 过滤错误轨道、非有限数及异常附件，保留 X 的原附件序号。 | `ApiTests.PlanFallsBackToValidBackupAndSkipsInvalidHigherQuality`、`MediaSizeTest`、`test_bridge.py`、`test_xpost.py`。 |
| 04 | 畸形 JSON3 字幕时间或片段类型可能中断字幕回退。深层嵌套 XML 可在弹幕体积限制内继续消耗解析资源。 | 跳过不合法的字幕候选与时间值。两端为 XML 和 ASS 转换设置嵌套深度限制，保留 16 MiB 输入、10 万条弹幕和单条 256 字符限制。Windows 流式检查子树及取消。 | `BiliDanmakuTests`、`BiliDanmakuTest`、`VideoSubtitlesTests`、`test_bridge.py` 检查超深节点、异常时间、转义和回退。 |
| 05 | NCM 封面帧填充可能触发数十 MiB 大分配，首次读取只有一字节时格式嗅探可能误判。 | 两端仅保留最多 8 MiB 的内嵌封面，分块跳过填充和超限图片，超过 64 MiB 的帧按损坏处理。多次短读累计最多 16 字节用于识别。 | `NeteaseTests.NcmStreamsPaddedArtworkAndHandlesRepeatedShortReads` 与 `NeteaseTest.ncmSniffingSurvivesShortReadsAndPreservesIoErrors`。 |
| 06 | Android 本地解码长时间读取时未及时响应取消，I/O 异常可能被误报为损坏文件。 | `EncryptedAudio.decodeToFile` 在分块读取及发布前检查取消和输出边界。删除整文件读取的冗余入口，区分截断、I/O 故障和取消。 | `EncryptedAudioTest` 检查流式取消保留已有文件、损坏输入无暂存残留和不支持原子移动时的替换。 |

## 交叉核查

- **队列生命周期**。检查 Windows 队列版本号、旧执行结束通知、取消回调与同任务快速恢复。Android 按任务加锁并保留等待者引用，旧执行代次不能覆盖新状态。并发下调等待正在运行的任务释放名额，暂停保留有效断点。见 `DownloadQueuePersistenceTests`、`DownloadTelemetryTests`、`DownloadLifecycleTest`、`DownloadPerformanceTest`。Python 通过进度钩子和速率设置接收变化。限速是每任务限制。
- **站点与回退**。B 站检查多 P、付费试看、失效轨道与备用 CDN。网易云检查短链、可用音质、试听拦截及会话代次。YouTube 检查列表项、单视频身份、音画分轨和字幕。X 按附件类型限制图片或视频 CDN，检查短链、重试与分片释放。SoundCloud 排除试听轨道，抖音和小红书只展开支持的分享路径。小红书请求所需参数与公开地址分开处理。
- **字幕和弹幕成品**。核对 XML 非法结构、ASS 转义、轨道冲突、SRT 时间范围以及可选字幕失败处理。Windows 的 `DanmakuMuxerTests` 和 `DownloadDanmakuTests` 覆盖 MKV 映射、烧录编码器选择、回退与取消清理。Android 检查现有 MP4、独立弹幕和 MKV 内封路径。
- **音频与回滚**。检查 `.ncm`、`.uc`、QMCv1、QMCv2、`.kwm`、`.xm` 和 `.kgm` 的输入长度、头尾截断、偏移、分块读取和发布。复用现有格式样本与损坏用例，未修改格式算法或密钥。Windows 手动标签编辑沿用快照比较与替换，Android 文档写回沿用备份、逐段回读和失败恢复。写标签副本需要额外的临时磁盘空间。
- **便携 JSON**。检查白名单字段、公开链接重建、代理格式、导入大小、版本和未知字段。导出不读取会话存储，也不序列化任务目录、最终文件路径、原始请求 URL 或会话对象。保留格式约定的无凭据代理主机和端口、用户配置的网易云 IP、公开链接与下载偏好。自由文本中无标记的任意秘密无法可靠识别。字面量赋值模板如 `prefix=2026` 也会回退，原本机模板不变。

## 验证

在仓库根目录运行以下命令，使用已有 .NET 10 引用包和离线 Gradle 缓存。

```powershell
python ./scripts/build-theme.py
python -B -m unittest discover -s tests/youtube
dotnet test tests/BiliDownload.Tests/BiliDownload.Tests.csproj --no-restore -p:NetCoreTargetingPackRoot="$PWD\.build\validation-sdk-10.0.16\PFiles64\dotnet\packs"
$env:JAVA_HOME = "$HOME\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2"
Push-Location android
.\gradlew.bat --offline --console plain :app:testDebugUnitTest :app:lintDebug
Pop-Location
```

| 检查 | 结果 |
| --- | --- |
| 主题生成 | 通过，Windows 与 Android 均已生成，没有主题内容变化 |
| Python | 75 通过 |
| .NET | 587 通过，0 失败，0 跳过 |
| Android JVM | 43 个测试套件合计 259 通过，0 失败，0 跳过 |
| Android Lint | 构建成功，0 错误，5 警告 |

测试合计 921 项。VSTest 缺少 `VSTEST_ARTIFACTS_DIRECTORY`，自动使用用户私有临时目录。Lint 有 4 条依赖版本提示和 1 条 `SaltComponents.kt` 的 Compose 参数顺序提示，本轮未更新依赖或改变 UI。

## 验证边界

- 请求校验覆盖应用控制的入口与跳转。没有固定 DNS 解析结果，也没有逐跳接管 yt-dlp 内部所有清单、分片和代理请求，仍需在受控网络环境验证这些路径。网易云新 CDN 域名可能需要补充到允许列表。
- 未进行真机、生产账号、真实站点下载、实际耗尽磁盘、硬件编码或长时间并发压力测试。测试验证的是受控输入和故障下的行为。未构建或发布 Release。
