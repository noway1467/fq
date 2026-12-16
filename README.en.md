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

- **Chat and history** — Send text, pictures and emoji, quote or forward messages, and remove individual attachments. Search chats by keyword or category, back up conversations, and reconnect old chats after pairing again.
- **File transfers** — Send folders, receive multiple files at once, and resume interrupted downloads. FeiQ verifies file hashes and avoids overwriting existing files. You can pause, cancel or decline a transfer and enable automatic retries.
- **Clipboard sync** — Share text and images with selected contacts. Android can also sync new screenshots and use Shizuku for background clipboard access.
- **Temporary browser transfers** — Scan a QR code to exchange files, folders and text or download a ZIP. Sessions expire after one hour by default. Use this plain HTTP feature only on a trusted network.
- **Sharing and remote control** — Share read-only folders with a six-digit code and browse photo and video thumbnails. Remote control requires approval on the target device. Windows supports multiple displays, zoom, shortcuts and an interactive terminal.
- **Pairing and connectivity** — Scan a QR code or compare pairing codes. Chat and file transfers use TLS 1.2. FeiQ supports Wi-Fi, Ethernet, hotspots and USB tethering.
- **Desktop and mobile integration** — Drag and drop files, use the Windows Send to menu and keyboard shortcuts, or share from Android apps. Customize the theme, background, font size and avatar.

## Getting started

1. Download [FeiQ for Windows or Android](https://github.com/noway1467/fq/releases). Windows requires .NET Framework 4.8. Android requires version 8.0 or later.
2. Connect both devices to the same local network. Run `FeiQ.exe` on Windows and tap **连接** (Connect) on Android. Scan a QR code and confirm pairing, or compare the codes on both devices. If discovery fails, add the other device by IPv4 address. The default port is `2425`.
3. Open a contact to chat. On Windows, press `Enter` to send or `Shift+Enter` for a new line. Files dropped into a chat wait for you to send them by default.

**Chat history** — Open the history icon next to Transfers. Use **末页** (Last page) to find the oldest results for your current search or category. On Windows, restore the independent history window from the taskbar. Select a message to jump to it in the original conversation.

**Themes** — Open the Windows main menu or tap your avatar in the top left on Android. The half-shaded circle follows the system theme, the sun selects light mode and the moon selects dark mode. Changes take effect immediately and are saved. On Android, the large avatar and **设置** (Settings) both open settings.

**Clipboard** — Enable **剪贴板同步** (Clipboard sync) for the contact on both devices. On Android, grant full photo access to sync new screenshots. To send clipboard content copied in another app, return to FeiQ or enable Shizuku 13+ under **后台剪贴板与截图**. Android may display a clipboard notification.

**Background operation** — Android's **后台常驻** settings include a background helper. When enabled, FeiQ hides its card from Recents by default. Return through the notification or app icon. Shizuku can restore the helper with permission. You can also add the FeiQ Quick Settings tile to start or stop the connection. Force stops and manufacturer power controls can interrupt it.

**Updates** — Check the version or look for updates under **关于** (About). On Windows, exit FeiQ and replace `FeiQ.exe` in its current folder to retain the notification area icon preference. On Android, install `FeiQ-android.apk` over the existing app to keep settings and history.

**File storage** — Android saves incoming files to `Download/FeiQ` unless you chose a different folder. Under **设置 → 文件** (Settings → Files), choose a folder, move files from older internal storage or clean up received files. Android 8 and 9 require storage permission.

**Backups** — Under **设置 → 文件 → 聊天记录保存、导入与导出**, select contacts and export a standard or passphrase-protected `.fqh` backup. Anyone with a standard backup can import it using FeiQ. Protected backups require the original passphrase. Save attachment files separately. Windows can move the history folder. Android can save encrypted copies in a folder you choose.

**Reconnecting an old chat** — Clearing app data generates a new device identity. Pair again, then select **关联旧会话** (Link old conversation) in the new contact's menu. The old chat and files remain available. Trust and transfer permissions require fresh approval.

## Development

Use PowerShell 7. Windows builds require .NET Framework 4.8. Android builds require JDK 17 and Android SDK 36.

```powershell
pwsh -NoProfile -File build.ps1
pwsh -NoProfile -File build-android.ps1
```

Builds go to `build/out` by default. Add `-Test` to run regression tests or `-Publish` to update `dist`. See the [project documentation in Chinese](docs/README.md).

Source code is licensed under [MIT](LICENSE). [Twemoji](https://github.com/jdecked/twemoji) artwork uses [CC BY 4.0](docs/Twemoji-LICENSE-GRAPHICS.txt). [Nayuki QR](https://www.nayuki.io/page/qr-code-generator-library) and the [Shizuku API](android/app/src/main/assets/licenses/Shizuku-MIT.txt) use MIT. [ZXing and ZXing.Net](src/third_party/qr/README.md) use Apache-2.0.
