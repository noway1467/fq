using System;
using System.Diagnostics;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class UpdatePrompt
    {
        internal static async Task Check(Form owner, Button trigger, Func<UpdateChecker> fetch = null)
        {
            if (!trigger.Enabled) return;
            string caption = trigger.Text;
            trigger.Enabled = false;
            trigger.Text = "正在检查…";
            try
            {
                UpdateChecker result = await Task.Run(fetch ?? UpdateChecker.Check);
                if (owner.IsDisposed || owner.Disposing) return;
                var current = new Version(typeof(UpdatePrompt).Assembly.GetName().Version.ToString(3));
                if (result.Version > current)
                {
                    using (var confirm = new ConfirmDialog(
                        "发现新版 " + result.Version, "当前版本 " + current, "打开下载页", false))
                    {
                        if (confirm.ShowDialog(owner) == DialogResult.OK)
                            Process.Start(new ProcessStartInfo(result.Page) { UseShellExecute = true });
                    }
                }
                else using (var notice = new NoticeDialog("检查更新", "当前已是最新版本 " + current))
                    notice.ShowDialog(owner);
            }
            catch (Exception error)
            {
                if (owner.IsDisposed || owner.Disposing) return;
                string message = error is IOException ? error.Message : "无法读取更新信息，请稍后重试。";
                using (var notice = new NoticeDialog("检查更新失败", message)) notice.ShowDialog(owner);
            }
            finally
            {
                if (!trigger.IsDisposed)
                {
                    trigger.Enabled = true;
                    trigger.Text = caption;
                }
            }
        }
    }
}
