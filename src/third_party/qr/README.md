# 原生 QR 编解码源码

仅保留 QR Code Model 2 的生成、定位、纠错、解码及其必要公共类，不含其他码制的实现、相机 UI、联网、MLKit、Google Play Services 或第三方二进制依赖。

- Java：[ZXing](https://github.com/zxing/zxing)，固定提交 `7777b180d8e878133b5018bd62fa05277a22a5a9`（2026-11-27）。上游明确处于维护模式，只接受修复和小幅增强。来自 `core/src/main/java/com/google/zxing/`，放在 Android 同名包内；除统一 LF 外保持原文。
- C#：[ZXing.Net](https://github.com/micjahn/ZXing.Net)，固定提交 `e701eec9ab19807a0f5b671ce632db659f8a3a13`（2026-11-01）。该提交合入文档修正 PR。来自 `Source/lib/`，合并为 `src/ZXingQr.cs` 以适配现有构建只读取 src 第一层文件的约定。
- 两者均为 Apache-2.0，允许按许可证条件使用、修改和商业分发。保留各文件版权、[完整许可](LICENSE)、[NOTICE](NOTICE) 与 [来源和 SHA-256 清单](sources.json)。Windows 在程序集元数据 `ThirdParty-ZXing` 中保留许可；Android 随 assets 的 `qr-LICENSE.txt` 分发许可。

维护核对（2026-12-02）：Java 上游最近合入 [PR #2190](https://github.com/zxing/zxing/pull/2190)（11 月 28 日关闭）和 [PR #2189](https://github.com/zxing/zxing/pull/2189)；C# 上游 [issue #639](https://github.com/micjahn/ZXing.Net/issues/639) 与 [PR #640](https://github.com/micjahn/ZXing.Net/pull/640) 于 11 月 1 日处理。此日期只是取入时的维护证据，不代表持续更新承诺。

C# 的适配仅有：每个文件外包 `FeiqLight.ThirdParty` 命名空间，避免与应用类型冲突；`nameof` 改为相同字符串，二进制整数字面量改为相同十进制值，`encoding?.WebName` 改为等价条件表达式，以支持系统自带 C# 编译器。未改变编解码算法，未屏蔽编译警告。

升级时从上述路径按 `sources.json` 的清单重新取源码，保留这些机械变换，复核上游许可证及差异，并运行 `tests/qr-codec.ps1` 与 Android `QrCodecTest`、`QrScanActivityTest`。二维码识别结果只是未验证文本；网络地址、设备身份和证书信任须由配对入口另行验证。
