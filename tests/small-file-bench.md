# 小文件基准与定向回归

基准编译 Windows `LanService` 与 Android `LanNode` 的生产核心，使用真实回环 TCP、双向证书认证和 TLS 1.2。Android 侧运行在 JDK 17，测量内部写入、刷盘、SHA-256 和不覆盖提交，不包含手机硬件或 SAF 提供方导出性能。

## 运行基准

在项目根目录使用 PowerShell 7。标签不能重复；省略版本参数时测量当前工作区。

```powershell
pwsh -NoProfile -File tests/small-file-bench.ps1 -Count 300 -Size 4096 -Label current
```

| 参数 | 含义 |
| --- | --- |
| `-Count` | 1–5000 个文件，默认 300 |
| `-Size` | 每件 0–1048576 字节，默认 4096 |
| `-Label` | 字母、数字、下划线或连字符组成的独立结果标签 |
| `-OutputDirectory` | 必须在本项目 `build/tmp/` 下，默认 `build/tmp/wp5/bench/` |
| `-JavaHome` | 既有 JDK 目录 |
| `-WindowsRevision` / `-AndroidRevision` | 只读编译指定 Git 版本，便于新旧端混连对比 |
| `-BaselineReport` | 已有 `result.json`；数量、大小与方向须可比 |

例如，先保留同参数的 `before/result.json`，再执行：

```powershell
pwsh -NoProfile -File tests/small-file-bench.ps1 -Count 300 -Size 4096 -Label after -BaselineReport build/tmp/wp5/bench/before/result.json
```

每个标签生成 `result.json`、`result.md` 和双端日志；指定基线时另有 `comparison.md`。需长期留证时，将报告和日志保留到 `build/<任务名>/`，再清理临时编译资料。

## 解读结果

指标包含首件、总耗时、件/秒、P50/P95、文件握手与全部握手、完整快照次数、确认日志次数、分段耗时及进程资源。首次配对、邀请发布和文件准备不计入传输耗时；每件延迟测量实际 `receiveFile` 调用。

分段计时只注入临时源码副本，EXE/APK 不带基准计时代码。资源约每 25ms 采样，峰值包含准备阶段，CPU 百分比按逻辑核心总数归一。双端分段可能重叠，占比不能相加；回环结果不能直接换算真实 Wi-Fi 或手机性能。优化结论必须引用本次源码版本、参数和结果，不沿用旧报告数字。

## 定向回归

```powershell
pwsh -NoProfile -File tests/small-file-transfer.ps1 -Case batch
```

`-Case` 支持 `all`（默认）、`batch`、`boundary`、`recovery`、`eviction`、`phase2`、`progress`、`sync`、`m1`、`cancel-retry`、`quota`。可用 `-WindowsOnly` 或 `-AndroidOnly` 选择一端；`quota` 必须配合 `-WindowsOnly`，Android 对应 `CoreTest.dataSaturationKeepsMessagesAndLocalCapacityDoesNotSpendAttempts`。`-TemporaryDirectory` 必须在项目 `build/tmp/` 下，默认日志位于 `build/tmp/wp5/regress/logs/`。

用例覆盖批量能力、连接边界、逐件授权、撤信、崩溃与确认日志恢复、完成项淘汰、进度及同步。`m1` 在双端覆盖单附件取消与零偏移哈希，Windows 另覆盖动态接收额度与并发空间预留；`cancel-retry` 覆盖取消/拒收跨重启后原号重试。按改动选择用例；SAF、平台 UI 和新旧端兼容仍须运行对应互通及平台测试，不能用吞吐基准代替。

协议与持久化说明见 [协议](../docs/协议.md)、[配置与数据](../docs/配置与数据.md)，完整验证入口见 [开发与验证](../docs/开发与验证.md)。关键实现为 `src/LanService.Offers.cs`、`src/LanService.Receive.cs`、`src/LanService.Releases.cs` 和 Android `core/LanNode.java`、`core/StoredOffers.java`。
