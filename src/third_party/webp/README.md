# Windows WebP 首帧解码

使用 Google [libwebp 1.6.0](https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.6.0.tar.gz) 的解码器和 demux 源码，按 [BSD 3-Clause](COPYING) 分发，另见 [PATENTS](PATENTS)。源码包 SHA-256 为 `e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564`。

日常构建直接嵌入两个架构的 DLL。更新时将源码包放在项目 `build/tmp` 内，使用 PowerShell 7 和已安装的 MSVC x86、x64 工具及 Windows SDK。将以下变量分别指向源码包、含 `bin/Hostx64` 的 VC 工具目录和含 `Include`、`Lib` 的 Windows SDK 根目录。当前资源使用 MSVC 14.16.27023、Windows SDK 10.0.17763.0。

```powershell
pwsh -NoProfile -File src/third_party/webp/rebuild.ps1 -Archive $archive -VcTools $vcTools -WindowsKits $kits -SdkVersion 10.0.17763.0
pwsh -NoProfile -File tests/media-preview.ps1
```

脚本校验归档后读取上游 `Makefile.vc` 的解码文件清单，静态链接运行库，仅导出 [preview.c](preview.c) 的尺寸和首帧接口。升级时同步核对源码包摘要、许可、两种架构的实际解码结果与 EXE 内嵌资源。
