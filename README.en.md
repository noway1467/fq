<div align="center">

<img src="docs/icon.png" width="128" height="128" alt="FeiQ app icon">

<h1>FeiQ (飞Q)</h1>

<p><a href="README.md">简体中文</a> · <strong>English</strong></p>

<p>Chat and share files directly between Windows and Android devices on a local network. No account or server required.</p>

<p>
  <a href="https://github.com/noway1467/fq/releases/latest"><img src="https://img.shields.io/github/v/release/noway1467/fq?label=Release&color=3390EC" alt="GitHub Release"></a>
  <a href="https://github.com/noway1467/fq/releases"><img src="https://img.shields.io/badge/Platform-Windows%20%7C%20Android-4B647D" alt="Platform"></a>
  <a href="docs/协议.md"><img src="https://img.shields.io/badge/Protocol-TLS%201.2-3390EC" alt="TLS 1.2"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/noway1467/fq?label=License&color=229974" alt="License"></a>
</p>

</div>

| Windows | Android |
| --- | --- |
| [![Chat and outgoing files in light mode](docs/preview.png)](docs/preview.png) | [<img src="docs/preview-android.png" width="230" alt="Chat and incoming files in light mode">](docs/preview-android.png) |
| [![The separate chat history window on the last page](docs/preview-dark.png)](docs/preview-dark.png) | [<img src="docs/preview-android-dark.png" width="230" alt="Theme controls in the Android menu in dark mode">](docs/preview-android-dark.png) |

## Features

- **Chat and history** — Text, images, emoji, replies, forwarding and per-attachment deletion; keyword/category search, standard or passphrase-encrypted `.fqh` backups, and linking old chats after re-pairing.
- **File transfers** — Folders, concurrent downloads, resume, SHA-256 verification and safe naming; batch selection, pause, cancel, decline and optional auto-retry.
- **Clipboard sync** — Two-way text and image sync per contact; Android also supports new screenshot sync and Shizuku background clipboard reading.
- **Web Drop** — Exchange folders, text and streamed ZIPs in a browser via QR code, with multiple active shares and reconnect recovery (plain HTTP, trusted LAN only).
- **Sharing and remote control** — Read-only folder sharing with a 6-digit code (paging, previews and directory ZIP); approved remote control for desktop or phone, with multi-display, zoom, shortcuts and an interactive terminal on Windows.
- **Security and appearance** — TLS 1.2 device pairing via QR or pairing code over Wi-Fi, Ethernet, hotspot or USB tethering; Chinese/English UI, light/dark/system themes, backgrounds, font sizes and avatars.

## Getting started

1. Download `FeiQ.exe` (Windows, .NET Framework 4.8) and `FeiQ-android.apk` (Android 8.0+) from [Releases](https://github.com/noway1467/fq/releases).
2. Connect to the same LAN, run FeiQ on Windows and tap **Connect** on Android. Scan the QR code or compare pairing codes (add by IPv4 if discovery fails; default port `2425`).
3. Open a contact to chat or transfer files. On Windows, press `Enter` to send, `Shift+Enter` for a new line, or drag/paste files and images; use **Web Drop** in the top bar for browser transfers to other devices.

- **Updating** — Exit FeiQ and replace `FeiQ.exe` in the same folder on Windows (preserves tray icon preferences), or install `FeiQ-android.apk` over the existing app on Android. Settings and history are kept.
- **Clipboard & background (Android)** — Enable **Clipboard Sync** in a contact's menu; background clipboard reading or auto-restoring the background helper requires Shizuku 13+. You can also add the FeiQ Quick Settings tile.
- **Storage & backups** — Android saves to `Download/FeiQ` by default; change the folder, clean received files or import/export `.fqh` backups under **Settings → Files**.
- **Slow contact refresh on Windows** — Enable **Diagnostic logging** under **Settings → Logs** and save. During or after a slow refresh, return to **Logs**, select **Export Logs** and share the `.txt` file with the developer.
- **Reconnecting after clearing data** — Pair again, then choose **Link Old Chat** in the new contact's menu to merge previous history.

## Development

Use PowerShell 7. Windows builds require .NET Framework 4.8; Android builds require JDK 17 and Android SDK 36.

```powershell
pwsh -NoProfile -File build.ps1
pwsh -NoProfile -File build-android.ps1
```

Builds go to `build/out` by default. Add `-Test` to run regression tests or `-Publish` to update `dist`. See the [project documentation in Chinese](docs/README.md).

Source code is licensed under [MIT](LICENSE). [Twemoji](https://github.com/jdecked/twemoji) artwork uses [CC BY 4.0](docs/Twemoji-LICENSE-GRAPHICS.txt). [Nayuki QR](https://www.nayuki.io/page/qr-code-generator-library) and the [Shizuku API](android/app/src/main/assets/licenses/Shizuku-MIT.txt) use MIT. [ZXing and ZXing.Net](src/third_party/qr/README.md) use Apache-2.0. [libwebp](src/third_party/webp/COPYING) uses BSD-3-Clause.
