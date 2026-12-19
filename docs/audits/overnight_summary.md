# BiliDownload 通宵加固晨间报告

2026-12-20 · 本地分支 `overnight/deep-hardening` · 验收代码 `3d88d14`

**回归通过。** 1,009 项单元测试全部通过，失败和跳过均为 0。Windows x64 Release 编译没有警告或错误，20 个 WinUI 冒烟场景全部通过。Android Lint 没有错误，保留 4 条依赖版本提示。两端主题重新生成后无差异。

Windows 与 Android 仍为 `0.5.4`，Android `versionCode` 仍为 `20`。本轮只做本地提交和本地编译，未推送、未发布 Release，未改动用户的本地会话、密钥或备份。

## 提交记录

| 提交 | 范围 | 主要内容 |
| --- | --- | --- |
| `28d2ea0` | 加固前的检查点 | 保存已有的 Android 音频导出修改，作为分支起点。 |
| `7f2e89c` | 第一阶段 | 修复下载完整性、网络输入、音频写入与便携备份问题，补充故障注入测试。 |
| `6a8c4ec` | 第二阶段 | 优化 Compose 与 WinUI 刷新路径，保护界面状态、异步回调和窗口生命周期。 |
| `3d88d14` | 第三阶段 | 建立五组共享 JSON 合约，修复短链、分享参数、命名与任务状态差异。 |
| `docs: record overnight hardening and final regression results` | 本报告 | 只增加晨间报告。可用 `git log -1 --format=%h -- docs/audits/overnight_summary.md` 查到报告提交号。 |

从检查点到验收代码共涉及 109 个文件。详细证据见[第一阶段代码审计](overnight_deep_audit.md)和[第二阶段界面审计](overnight_ui_audit.md)。

## 第一阶段修复清单

第一阶段未复现 P0，确认并修复 9 项 P1 和 6 项 P2。编号与第一阶段审计一致。

| 编号 | 修复内容 |
| --- | --- |
| P1-01 | Android 任务缓存只接受规范 UUID，清理时拒绝越界路径，不跟随符号链接。 |
| P1-02 | 校验 200、206、416 及 Content-Range 的起点、终点、总长和实际读取量。异常响应不得提前截断有效断点。 |
| P1-03 | 网易云续传检查来源、版本依据及长度。缺少可靠依据时从头下载，先确认新数据可读。 |
| P1-04 | Python 核对 YouTube 视频身份和已知精确大小的直连媒体，拒绝截断或过长成品。 |
| P1-05 | SoundCloud、抖音和小红书逐跳检查短链，限制次数并检测循环。收紧 B 站与网易云的入口和跳转校验。 |
| P1-06 | 收紧媒体、字幕与封面的 URL 校验，过滤本机和私网字面地址，限制网易云媒体域名及协议。 |
| P1-07 | 区分可替换的 DASH 轨道和需要连续播放的分段列表，拒绝缺失中间片段的下载计划。 |
| P1-08 | 在同目录副本上写入标签和封面，失败或取消时保留原音频。 |
| P1-09 | v1 和 v2 备份拒绝含凭据、认证头或本机路径的模板。导出使用安全回退值，保留本机设置。 |
| P2-01 | 动态降速时重置可用额度，Windows 在同一响应内按当前限速调整读取大小。 |
| P2-02 | 区分本地写入失败和网络中断，处理磁盘写满、配额与只读错误，保留已有成品。 |
| P2-03 | 处理接口空项、异常类型、不可用轨道和大小溢出，保留正确的画质回退与附件序号。 |
| P2-04 | 跳过畸形字幕，限制弹幕 XML 嵌套、体积、条目数和单条长度，覆盖 ASS 转换和取消。 |
| P2-05 | NCM 封面最多保留 8 MiB，分块跳过填充，拒绝超过 64 MiB 的异常帧，处理短读。 |
| P2-06 | Android 音频分块处理与发布前检查取消，区分 I/O 失败和文件损坏，清理未发布暂存文件。 |

## 第二阶段性能与交互

| 路径 | 改动和可验证的效果 |
| --- | --- |
| Windows 队列 | 保留 180 毫秒事件合并。队列结构稳定时只读取活动行，复用排序、筛选和失败集合。单测连续上报 100 次后校验结果，暂停及删除使快照版本失效。冒烟测试验证进度未越位时集合零变更，越位时只移动一行。 |
| Windows 窗口 | 保留 250 毫秒任务栏节流，按钮重建时重连 COM。托盘不可用时保留窗口。退出时收起活动弹窗，阻止失效页面继续显示弹窗。目录创建与组件探测放到后台。 |
| Android 首页和队列 | 将链接预处理、结果编解码和大列表搜索移出主线程。按媒体模式稳定分组，选中大小单次遍历。达到 200 条时在后台筛选，默认视图复用列表，文件探测结束后统一重筛。测试覆盖 2,000 条记录。 |
| Android 生命周期 | 离屏后停止收集逐行进度。SQLite、文件探测和筛选就绪后再裁剪选择。旋转时保留当前结果和批处理，进程重建时恢复有界快照、草稿和重下选项，不自动重放音频写入。 |
| SaltUI 与双端交互 | 静止按压不持续驱动弹簧帧，箭头角度在图层读取。保留动效参数及 Radix 配色。校验异步粘贴、去重和结果批次，避免覆盖新输入或错误解锁快捷关闭。 |

这些结果验证了执行路径和集合更新次数。没有记录设备端帧时间、CPU 或内存对比数据，因此不估算百分比提升。

## 第三阶段共享合约

唯一的样例来源为 [tests/golden](../../tests/golden)。.NET 复制到测试输出目录，Android 通过单元测试资源集载入，Python 直接读取仓库中的文件。验收时逐份比对了两个客户端测试输出和源 JSON 的文件哈希，5 份均一致。样例未接入应用主资源集。

| 样例 | 固定的行为 |
| --- | --- |
| [links.json](../../tests/golden/links.json) | 38 例。B 站、YouTube、网易云、X、SoundCloud、抖音和小红书均含长链、短链、拒绝样例。覆盖混合中文、去重顺序、裸 ID、收藏夹、标准端口、分享参数及长度边界。 |
| [naming.json](../../tests/golden/naming.json) | 11 个变量、10 个净化样例、13 个模板渲染样例和 8 个无效模板。覆盖控制字符、设备名、扩展名、中文、补充平面字符、分 P 及平台命名。 |
| [backup.json](../../tests/golden/backup.json) | v1、v2 完整文档，17 组无效输入，原始链接规范化，10 条模拟导出任务和 5 个不安全模板。按 JSON 结构比较完整结果，保留数组顺序，检查公开地址与本地信息隔离。 |
| [queue.json](../../tests/golden/queue.json) | 7 种重启状态、14 种单项暂停或取消组合、35 种批量操作组合。明确区分不适用、迁移和移除记录。Android 额外检查重新排队时执行代次只增加一次。 |
| [audio.json](../../tests/golden/audio.json) | 6 个签名，覆盖 NCM、两种 KWM、XM、KGM、VPR。逐一检查全部 84 个不完整前缀、完整头、尾随数据和首字节变异。另有 12 例文件名与文件头组合，包含 UC、QMCv1、QMCv2。 |

### 这轮对齐的差异

- Windows 对合法的小红书请求参数保留尾部等号，与 Android 和 Python 一致。Android 先解码参数名再判断重复，避免保留歧义参数。公开 URL 和备份均不携带访问参数。
- Python 对三个桥接站点的短链码限制为 64 个字符，媒体 ID 单独保留 128 个字符的上限。64、65、128、129 的边界分别有测试。
- Windows 新生成的 X 默认附件名采用 Android 已有的 `账号-帖子ID-序号` 格式，正文省略序号。网易云歌手与标题相同时避免重复拼接。已有文件不重命名，自定义名称仍优先。
- Windows 单项暂停只接受等待、下载、合并三种状态。延迟到达的暂停不会把失败任务改成暂停。两端重启与批处理合约直接调用生产代码，Android 重试和继续共用实际重新排队逻辑。

### 测试责任与维护

[C#](../../tests/BiliDownload.Tests/GoldenContractTests.cs) 和 [Kotlin](../../android/app/src/test/java/io/github/bilidownload/GoldenContractTest.kt) 调用两个客户端的真实入口。[Python](../../tests/youtube/test_golden_contract.py) 直接测试桥接 URL 校验、YouTube 请求目标和 X 帖子身份，模拟外部网络边界。它还依据[已发布的备份 Schema](../portable-backup.schema.json)校验文档，检查其余样例的完整性、安全约束和状态关系。客户端特有的命名、队列和音频处理由两套原生测试执行。

新增样例时使用唯一 ID，先明确预期行为，再运行三套测试。链接的 `expected` 是识别结果，`imported` 仅在文本导入的语义不同于剪贴板时出现。`public` 表示剥离访问参数后的公开地址。备份无效样例通过 `base`、`path` 和可选的 `value` 修改指定文档，省略值表示删除字段。`nativeOnly` 标出客户端额外执行的语义校验。队列的 `from` 是允许来源，`to` 为 null 表示移除记录。音频签名使用中性文件名检查，和扩展名路由分开，识别成功不代表整文件有效。

## 回归统计

各列是当阶段的全量结果，重复执行未重复计数。JUnit 与 unittest 中循环遍历的样例按测试框架报告的用例数统计。

| 测试 | 第一阶段 | 第二阶段 | 最终 |
| --- | ---: | ---: | ---: |
| .NET | 587 | 590 | 651 |
| Android JVM | 259 | 267 | 274 |
| Python unittest | 75 | 75 | 84 |
| 合计 | 921 | 932 | **1,009** |

- 第三阶段新增 77 项测试，包含 .NET 61 项、Android 7 项和 Python 9 项。Android 最终为 45 个测试套件。
- Windows x64 Release 编译通过，0 警告、0 错误。20 项窗口冒烟独立统计，覆盖 360 至 1180 宽度、亮暗主题、首页、结果、设置、队列、任务栏和导航。此次截图及布局报告位于本地 `.build/ui-validation/14eeb93248bf463e960ea732086232da`。
- Android `lintDebug` 通过，0 错误。4 条 `NewerVersionAvailable` 涉及 kotlinx-coroutines-android、TagLib、Gson 和测试用 org.json。未升级依赖或屏蔽检查。VSTest 未配置专用产物目录，使用用户私有临时目录，未影响测试结果。
- 主题生成使用固定的 Radix 修订 `dbdb85470547c7d34b9001f48fddb08ded335979`。两份生成文件相对于加固前检查点及当前代码均无 Git 内容差异。

### 复现命令

在仓库根目录运行。以下路径对应本机已经就绪的依赖和 targeting pack。

```powershell
python ./scripts/build-theme.py
git diff --exit-code -- src/BiliDownload.Windows/RadixTheme.xaml android/app/src/main/java/io/github/bilidownload/RadixTheme.kt
python -B -m unittest discover -s tests/youtube
$packs = "$PWD\.build\validation-sdk-10.0.16\PFiles64\dotnet\packs"
dotnet test tests/BiliDownload.Tests/BiliDownload.Tests.csproj --no-restore -p:NetCoreTargetingPackRoot="$packs"
dotnet build src/BiliDownload.Windows/BiliDownload.Windows.csproj -c Release -p:Platform=x64 --no-restore -p:NetCoreTargetingPackRoot="$packs"
./scripts/test-windows-ui.ps1 -PackageDirectory (Resolve-Path 'src/BiliDownload.Windows/bin/x64/Release/net10.0-windows10.0.26100.0/win-x64').Path
$env:JAVA_HOME = "$HOME\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2"
Push-Location android
try {
    .\gradlew.bat --offline --console plain :app:testDebugUnitTest :app:lintDebug
} finally {
    Pop-Location
}
```

## 卫生检查和验收边界

- 对照加固前版本字段和主题文件，检查 Git 差异、未跟踪文件及源码目录下的临时文件。清理 4 个已忽略的旧 Python 字节码文件及空缓存目录。源码区未发现残留的临时分片、补丁、日志或字节码。保留编译输出、离线依赖缓存和冒烟报告。
- 回归使用合成数据和隔离的测试目录。未使用生产账号或真实用户备份，未执行真实站点下载、实际耗尽磁盘、Android 真机旋转或杀进程测试、强制重启资源管理器及长时间并发压测。
- 合约保护已列出的输入和状态组合。上游 API、DNS 变化和 yt-dlp 内部网络请求仍需单独验证。未实现的 Python 客户端功能不计为桥接实测覆盖。
