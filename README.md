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

- **聊天与记录**：文字、图片、表情、引用、转发和逐附件删除；支持历史搜索、分类浏览、压缩加密备份，以及重新配对后手动关联旧会话。
- **文件传输**：文件夹、并发接收、断点续传、哈希校验和同名避让；支持暂停、取消、拒收及可选自动重试。
- **剪贴板同步**：按联系人同步文字、图片；Android 可自动同步新增截图，或用 Shizuku 后台读取剪贴板。
- **临时浏览器传输**：扫码互传文件夹和文本，支持 ZIP 下载。分享列表可复制链接、查看有效期或单独结束分享。默认有效 1 小时，重启后在原网络和地址恢复。HTTP 明文仅用于可信局域网。
- **共享与远控**：6 位码只读共享文件夹，支持列表、中图和图片／视频封面；经本机确认控制电脑或手机，控电脑支持多屏、缩放、快捷操作和交互式终端。
- **配对与网络**：扫码或核对配对码，聊天与文件使用 TLS 1.2；支持 Wi-Fi、以太网、热点和 USB 共享。
- **系统与外观**：Windows 拖拽、右键发送和快捷键，Android 系统分享；双端支持主题、背景、字号和头像。

## 使用

1. 从 [Releases](https://github.com/noway1467/fq/releases) 下载：Windows 需 .NET Framework 4.8，Android 需 8.0 及以上。
2. 接入同一局域网，Windows 运行 EXE、Android 点「连接」。扫码配对并确认，或在两端核对配对码；未发现设备时可手动添加 IPv4。
3. 打开联系人聊天。Windows 用 `Enter` 发送、`Shift+Enter` 换行；拖入文件默认加入待发列表。聊天顶栏「传输任务」右侧可打开聊天记录，会话菜单可开启剪贴板同步。

**剪贴板**：双方开启联系人菜单中的「剪贴板同步」。Android 可在确认框勾选「自动同步新增截图」，授权完整照片访问后同步新截图；其他应用后台复制需启用 Shizuku 13+，入口为「后台剪贴板与截图」。普通模式下返回飞Q发送。系统剪贴板提示仍可能出现。

**后台与更新**：Android「后台常驻」可开启「飞Q后台辅助」，常驻时默认隐藏最近任务卡片，可从通知或桌面返回；已授权 Shizuku 时可自动恢复辅助。通知栏快捷面板可添加「飞Q」按钮控制启停，系统强停或厂商管控仍可能中断连接。双端主菜单「关于」下方可检查更新。Windows 更新先退出旧版，再运行新 EXE；Android 直接覆盖安装，保留配置和记录。默认端口 `2425`，通常无需修改。

安装包固定为 `FeiQ.exe` 和 `FeiQ-android.apk`。Windows 保留同一运行目录、覆盖同名文件，减少更新后右下角通知图标显示选择被重置；版本可在「关于」查看。

**主题模式**　打开 Windows 主菜单或点击 Android 左上角头像。半明半暗的圆表示自动跟随系统，太阳和月亮分别切换到日间和夜间。选择后立即生效并保存。Android 侧栏的「设置」和顶部大头像都能打开设置。

**聊天记录**　用关键词或分类筛选后，点「末页」查看最早的匹配记录。Windows 可单独最小化聊天记录窗口，从任务栏恢复，点击记录可返回原会话定位消息。

**文件保存**：Android 未设置目录时默认保存到 `Download/FeiQ`，已有自选目录继续使用。在「设置 → 文件」可选择目录、迁移旧版内部接收文件或清理已接收文件；Android 8–9 需先授予存储权限。

**记录备份**　在「设置 → 文件 → 聊天记录保存、导入与导出」选择联系人，导出普通或口令加密的 `.fqh` 备份。普通备份的持有者可用飞Q导入。加密备份需要原口令。附件文件需另行保存。Windows 可迁移历史目录，Android 可自选文件夹保存加密副本。

**清除数据后接回旧聊天**：清除 App 数据会生成新设备身份。重新配对后，在新联系人的菜单选择「关联旧会话」；原会话和文件保留，旧信任与传输授权不迁移。

## 开发

使用 PowerShell 7；Windows 需 .NET Framework 4.8，Android 需 JDK 17 和 Android SDK 36。

```powershell
pwsh -NoProfile -File build.ps1
pwsh -NoProfile -File build-android.ps1
```

默认输出到 `build/out`；加 `-Test` 运行回归，加 `-Publish` 更新 `dist`。更多见 [项目文档](docs/README.md)。

许可：源码 [MIT](LICENSE)；[Twemoji 素材](https://github.com/jdecked/twemoji) [CC BY 4.0](docs/Twemoji-LICENSE-GRAPHICS.txt)；[Nayuki QR](https://www.nayuki.io/page/qr-code-generator-library) MIT；[ZXing / ZXing.Net](src/third_party/qr/README.md) Apache-2.0；[Shizuku API](android/app/src/main/assets/licenses/Shizuku-MIT.txt) MIT。
