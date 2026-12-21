using System;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    public static class MediaPreview
    {
        public static bool Video(string path) { return ("|.mp4|.mkv|.avi|.mov|.webm|.wmv|.m4v|").Contains("|"+Path.GetExtension(path).ToLowerInvariant()+"|") && Path.GetExtension(path).Length > 1; }
        public static bool Supported(string path) { string ext=Path.GetExtension(path).ToLowerInvariant(); return Video(path) || (ext.Length>1 && "|.jpg|.jpeg|.png|.gif|.bmp|.webp|.tif|.tiff|".Contains("|"+ext+"|")); }
        [StructLayout(LayoutKind.Sequential)] private struct NativeSize { public int Width, Height; }
        [ComImport, Guid("bcc18b79-ba16-442f-80c4-8a59c30c463b"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface ImageFactory { [PreserveSig] int GetImage(NativeSize size, int flags, out IntPtr bitmap); }
        [DllImport("shell32.dll", CharSet=CharSet.Unicode, PreserveSig=true)] private static extern int SHCreateItemFromParsingName(string path,IntPtr context,ref Guid iid,[MarshalAs(UnmanagedType.Interface)] out ImageFactory factory);
        [DllImport("gdi32.dll")] private static extern bool DeleteObject(IntPtr handle);
        // WebP 首帧由内嵌解码器生成，其他格式交给系统缩略图提供方。
        public static Bitmap Thumbnail(string path)
        {
            return Thumbnail(path, 480, 320);
        }

        public static Bitmap Thumbnail(string path, int width, int height)
        {
            return Thumbnail(path, width, height, false);
        }

        internal static Bitmap Thumbnail(string path, int width, int height, bool compact)
        {
            if (!File.Exists(path) || !Supported(path)) return null;
            width = Math.Max(1, Math.Min(1536, width));
            height = Math.Max(1, Math.Min(1536, height));
            ImageFactory factory = null;
            IntPtr handle = IntPtr.Zero;
            try
            {
                if (String.Equals(Path.GetExtension(path), ".webp", StringComparison.OrdinalIgnoreCase))
                {
                    Bitmap webp = WebpPreview.Read(path, width, height);
                    if (webp != null) return webp;
                }
                Guid iid = typeof(ImageFactory).GUID;
                if (SHCreateItemFromParsingName(Path.GetFullPath(path), IntPtr.Zero, ref iid, out factory) != 0)
                    return null;
                // 任务行只保留显示尺寸。聊天和历史沿用 BIGGERSIZEOK 的较大缓存。
                int flags = compact ? 8 : 9;
                if (factory.GetImage(new NativeSize { Width = width, Height = height }, flags, out handle) != 0
                    || handle == IntPtr.Zero) return null;
                using (Bitmap source = Image.FromHbitmap(handle))
                {
                    double scale = Math.Min(1, 1536.0 / Math.Max(source.Width, source.Height));
                    if (compact) scale = Math.Min(scale, Math.Min((double)width / source.Width, (double)height / source.Height));
                    scale = Math.Min(scale, Math.Sqrt(1048576.0 / source.Width / source.Height));
                    if (scale >= 1) return new Bitmap(source);
                    Bitmap result = new Bitmap(
                        Math.Max(1, (int)(source.Width * scale)), Math.Max(1, (int)(source.Height * scale)));
                    using (Graphics graphics = Graphics.FromImage(result))
                    {
                        graphics.InterpolationMode = System.Drawing.Drawing2D.InterpolationMode.HighQualityBicubic;
                        graphics.DrawImage(source, new Rectangle(Point.Empty, result.Size));
                    }
                    return result;
                }
            }
            catch (Exception) { return null; }
            finally
            {
                if (handle != IntPtr.Zero) DeleteObject(handle);
                if (factory != null) Marshal.ReleaseComObject(factory);
            }
        }
        public static void Open(Control owner,string path) { OpenFile(owner,path,false); }
        public static void OpenFile(Control owner,string path,bool choose) { OpenFileAndCheckMissing(owner,path,choose); }
        internal static bool OpenFileAndCheckMissing(Control owner,string path,bool choose)
        {
            bool missing = false;
            try {
                missing = !Path.IsPathRooted(path)||!File.Exists(path);
                if(missing)throw new IOException("文件已移动、删除或尚未接收完成。");
                string full=Path.GetFullPath(path);
                if(choose){OpenAsInfo info=new OpenAsInfo {File=full,Flags=4};int result=SHOpenWithDialog(owner.Handle,ref info);if(result<0&&result!=unchecked((int)0x800704C7))Marshal.ThrowExceptionForHR(result);}
                else System.Diagnostics.Process.Start(DefaultOpenInfo(full));
            }catch(System.ComponentModel.Win32Exception e){if(e.NativeErrorCode==1155&&!choose)return OpenFileAndCheckMissing(owner,path,true);missing = !File.Exists(path);using(NoticeDialog dialog=new NoticeDialog("无法打开文件",e.Message+"\n可在文件菜单选择打开方式，或打开文件所在目录。"))dialog.ShowDialog(owner.FindForm());}
            catch(Exception e){missing = missing || !File.Exists(path);using(NoticeDialog dialog=new NoticeDialog("无法打开文件",e.Message))dialog.ShowDialog(owner.FindForm());}
            return missing;
        }
        public static void RevealFile(Control owner,string path) { RevealFileAndCheckMissing(owner,path); }
        internal static bool RevealFileAndCheckMissing(Control owner,string path)
        {
            bool missing = false;
            try
            {
                missing = !Path.IsPathRooted(path)||!File.Exists(path);
                if(missing)throw new IOException("文件已移动、删除或尚未接收完成。\n"+path);
                string explorerPath=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows),"explorer.exe");
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(explorerPath,"/select,\""+Path.GetFullPath(path)+"\""){UseShellExecute=true});
            }
            catch(Exception e){missing = missing || !File.Exists(path);using(NoticeDialog dialog=new NoticeDialog("无法定位文件",e.Message))dialog.ShowDialog(owner.FindForm());}
            return missing;
        }
        public static System.Diagnostics.ProcessStartInfo DefaultOpenInfo(string path)
        {
            if(!Path.IsPathRooted(path)||!File.Exists(path))throw new IOException("文件不存在或路径不是绝对路径。");
            return new System.Diagnostics.ProcessStartInfo(Path.GetFullPath(path)){UseShellExecute=true,Verb="open"};
        }
        [StructLayout(LayoutKind.Sequential,CharSet=CharSet.Unicode)] private struct OpenAsInfo { [MarshalAs(UnmanagedType.LPWStr)] public string File; [MarshalAs(UnmanagedType.LPWStr)] public string Class; public int Flags; }
        [DllImport("shell32.dll",CharSet=CharSet.Unicode)] private static extern int SHOpenWithDialog(IntPtr parent,ref OpenAsInfo info);
        public static void Preview(Control owner,string path)
        {
            try {
                if(!File.Exists(path)||!Supported(path)) throw new IOException("媒体文件已移动、删除或格式不支持。");
                if(Video(path)) { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(Path.GetFullPath(path)) { UseShellExecute=true }); return; }
                using(Form form=new Form { Text=Path.GetFileName(path)+" · 滚轮缩放",Width=960,Height=720,StartPosition=FormStartPosition.CenterParent })
                using (Image original = String.Equals(Path.GetExtension(path), ".webp", StringComparison.OrdinalIgnoreCase)
                    ? (Image)Thumbnail(path, 1536, 1536) : Image.FromFile(path))
                {
                    if (original == null) throw new IOException("无法读取图片，请检查文件或使用系统图片查看器。");
                    if((long)original.Width*original.Height>100000000) throw new IOException("图片过大，请使用系统图片查看器。");
                    Panel area=new Panel { Dock=DockStyle.Fill,AutoScroll=true,BackColor=Color.FromArgb(32,32,32) };
                    PictureBox picture=new PictureBox { Image=original,SizeMode=PictureBoxSizeMode.Zoom }; area.Controls.Add(picture);form.Controls.Add(area);
                    double zoom=Math.Min(1,Math.Min(900.0/original.Width,620.0/original.Height));
                    Action resize=()=>{picture.Size=new Size(Math.Max(1,(int)(original.Width*zoom)),Math.Max(1,(int)(original.Height*zoom)));};resize();
                    picture.MouseWheel+=delegate(object sender,MouseEventArgs e){zoom=Math.Max(.05,Math.Min(5,zoom*(e.Delta>0?1.2:1/1.2)));resize();};picture.MouseEnter+=delegate{picture.Focus();};
                    form.ShowDialog(owner.FindForm());picture.Image=null;
                }
            } catch(Exception e) { using(NoticeDialog dialog=new NoticeDialog("无法预览",e.Message)) dialog.ShowDialog(owner.FindForm()); }
        }
    }
}
