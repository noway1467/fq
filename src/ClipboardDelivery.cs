using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class ClipboardDelivery
    {
        internal static string Receive(
            Control owner,
            Peer peer,
            string text,
            Func<bool> authorized,
            Action<string> status,
            Action<string> received = null)
        {
            return Receive(owner, authorized, () =>
            {
                RemoteDesktop.EnsureDesktop();
                Clipboard.SetText(text);
                if (received != null) received(text);
                status("已收到 " + peer.DisplayName + " 推送的剪贴板文本");
            });
        }

        internal static byte[] ImagePng(Image image)
        {
            Protocol.ClipboardImageDimensions(image.Width, image.Height);
            using (var output = new MemoryStream())
            {
                image.Save(output, ImageFormat.Png);
                return Protocol.ClipboardImage(output.ToArray());
            }
        }

        internal static string ReceiveImage(
            Control owner,
            Peer peer,
            byte[] png,
            Func<bool> authorized,
            Action<string> status,
            Action<byte[]> received)
        {
            return Receive(owner, authorized, () =>
            {
                RemoteDesktop.EnsureDesktop();
                Protocol.ClipboardImage(png);
                using (var input = new MemoryStream(png, false))
                using (Image decoded = Image.FromStream(input, false, true))
                using (var bitmap = new Bitmap(decoded))
                using (var encoded = new MemoryStream(png, false))
                {
                    Protocol.ClipboardImageDimensions(bitmap.Width, bitmap.Height);
                    var data = new DataObject();
                    data.SetData(DataFormats.Bitmap, bitmap);
                    data.SetData("PNG", false, encoded);
                    Clipboard.SetDataObject(data, true, 10, 100);
                    received(png);
                    status("已收到 " + peer.DisplayName + " 推送的剪贴板图片");
                }
            });
        }

        private static string Receive(Control owner, Func<bool> authorized, Action write)
        {
            if (owner.IsDisposed || !owner.IsHandleCreated) return "UNAVAILABLE";
            var completion = new TaskCompletionSource<string>();
            int pending = 0;
            try
            {
                owner.BeginInvoke(new Action(() =>
                {
                    // 超时和 UI 执行竞争同一状态，已经撤回的请求不能在稍后覆盖剪贴板。
                    if (Interlocked.CompareExchange(ref pending, 1, 0) != 0) return;
                    string result = "REJECTED";
                    try
                    {
                        if (authorized())
                        {
                            write();
                            result = "OK";
                        }
                    }
                    catch (ExternalException) { result = "UNAVAILABLE"; }
                    catch (ToolsHttp.HttpError) { result = "LOCKED"; }
                    catch (ArgumentException) { result = "INVALID"; }
                    catch (OutOfMemoryException) { result = "INVALID"; }
                    catch (IOException) { result = "INVALID"; }
                    completion.TrySetResult(result);
                }));
            }
            catch (InvalidOperationException)
            {
                return "UNAVAILABLE";
            }
            if (!((IAsyncResult)completion.Task).AsyncWaitHandle.WaitOne(4000))
            {
                Interlocked.CompareExchange(ref pending, 2, 0);
                return "UNAVAILABLE";
            }
            return completion.Task.Result;
        }

        internal static string ResultText(string result)
        {
            if (result == "OK") return "已写入对方剪贴板";
            if (result == "PENDING") return "对方应用在后台，已通知对方点击复制";
            if (result == "DISABLED") return "对方未开启与你的剪贴板同步";
            if (result == "BUSY") return "对方传输繁忙，请稍后重新复制";
            if (result == "LOCKED") return "对方设备已锁屏，解锁后再复制即可同步";
            if (result == "NOTIFY_DISABLED") return "对方未允许飞Q通知，无法在后台接收剪贴板";
            if (result == "INVALID") return "剪贴板内容格式无效或超过限制";
            if (result == "UNAVAILABLE") return "对方剪贴板暂不可用，请稍后重试";
            return "对方未写入剪贴板，请确认未锁屏且剪贴板可用";
        }
    }
}
