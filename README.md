<div align="center">

<img src="docs/icon.png" width="128" height="128" alt="飞Q 应用图标">

<h1>飞Q</h1>

<p><strong>简体中文</strong> · <a href="README.en.md">English</a></p>

<p>Windows 与 Android 局域网聊天、传文件工具，无需账号或服务器。</p>

<p>
  <a href="https://github.com/noway1467/fq/releases/latest"><img src="https://img.shields.io/github/v/release/noway1467/fq?label=Release&color=3390EC" alt="GitHub Release"></a>
  <a href="https://github.com/noway1467/fq/releases"><img src="https://img.shields.io/badge/Platform-Windows%20%7C%20Android-4B647D" alt="Platform"></a>
  <a href="docs/协议.md"><img src="https://img.shields.io/badge/Protocol-TLS%201.2-3390EC" alt="TLS 1.2"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/noway1467/fq?label=License&color=229974" alt="License"></a>
</p>

</div>

| Windows | Android |
| --- | --- |
| [![日间模式下的会话列表和多文件发送](docs/preview.png)](docs/preview.png) | [<img src="docs/preview-android.png" width="230" alt="日间模式下的聊天与附件接收">](docs/preview-android.png) |
| [![夜间模式下的独立聊天记录窗口与末页](docs/preview-dark.png)](docs/preview-dark.png) | [<img src="docs/preview-android-dark.png" width="230" alt="夜间模式下的主菜单与主题选择">](docs/preview-android-dark.png) |

## 主要功能

- **聊天与记录**：文字、图片、表情、引用、转发与逐附件删除；支持关键词/分类检索、普通或口令加密备份，以及重新配对后关联旧会话。
- **文件传输**：文件夹、并发接收、断点续传、SHA-256 校验与同名避让；支持多选操作、暂停、取消、拒收及可选自动重试。
- **剪贴板同步**：按联系人双向同步文字与图片；Android 支持新增截图同步与 Shizuku 后台读取。
- **临时浏览器传输**：扫码用网页互传文件夹、文本与流式 ZIP，支持多条并发分享及断网/重启恢复（HTTP 明文，仅用于可信局域网）。
- **共享与远控**：6 位码只读共享文件夹（支持分页、预览与目录 ZIP）；经本机确认控制电脑或手机，控电脑支持多屏、缩放、快捷键与交互式终端。
- **安全与外观**：扫码或核对配对码建立 TLS 1.2 信任，支持 Wi-Fi、以太网、热点与 USB 共享；双端支持中英文界面、明暗主题、背景、字号与头像。

## 使用

1. 从 [Releases](https://github.com/noway1467/fq/releases) 下载 `FeiQ.exe`（Windows，需 .NET Framework 4.8）与 `FeiQ-android.apk`（Android 8.0+）。
2. 接入同一局域网，Windows 直接运行，Android 点「连接」；扫码或核对配对码完成信任，未自动发现时可手动添加 IPv4（默认端口 `2425`）。
3. 打开联系人即可收发消息与文件。Windows 按 `Enter` 发送、`Shift+Enter` 换行，支持拖拽与粘贴图片；向其他设备临时传文件可使用顶栏「临时传输」扫码打开网页。

- **更新与保留数据**：Windows 退出旧版后在原目录覆盖 `FeiQ.exe`（保持路径避免托盘图标重置），Android 直接覆盖安装 `FeiQ-android.apk`，配置与记录自动保留。
- **剪贴板与后台（Android）**：在联系人菜单开启「剪贴板同步」；后台读取剪贴板或自动恢复后台辅助需启用 Shizuku 13+，通知栏可添加「飞Q」快捷开关。
- **保存目录与备份**：Android 默认保存到 `Download/FeiQ`，可在「设置 → 文件」修改目录、清理接收文件或导入导出 `.fqh` 聊天记录。
- **Windows 刷新排查**：在「设置 → 诊断」开启「记录故障诊断」并保存。正常使用，遇到刷新缓慢时或结束后，回到该页点「导出诊断记录」，将生成的 `.txt` 文件交给开发者。
- **清除数据后恢复历史**：重装或清除数据并重新配对后，在新联系人菜单选择「关联旧会话」即可合并旧聊天记录。

## 开发

使用 PowerShell 7；Windows 需 .NET Framework 4.8，Android 需 JDK 17 和 Android SDK 36。

```powershell
pwsh -NoProfile -File build.ps1
pwsh -NoProfile -File build-android.ps1
```

默认输出到 `build/out`；加 `-Test` 运行回归，加 `-Publish` 更新 `dist`。更多见 [项目文档](docs/README.md)。

许可：源码 [MIT](LICENSE)；[Twemoji 素材](https://github.com/jdecked/twemoji) [CC BY 4.0](docs/Twemoji-LICENSE-GRAPHICS.txt)；[Nayuki QR](https://www.nayuki.io/page/qr-code-generator-library) MIT；[ZXing / ZXing.Net](src/third_party/qr/README.md) Apache-2.0；[libwebp](src/third_party/webp/COPYING) BSD-3-Clause；[Shizuku API](android/app/src/main/assets/licenses/Shizuku-MIT.txt) MIT。
