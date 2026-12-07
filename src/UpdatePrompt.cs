using System;
using System.Diagnostics;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class UpdatePrompt
    {
        internal static readonly Version CurrentVersion =
            new Version(typeof(UpdatePrompt).Assembly.GetName().Version.ToString(3));

        private static UpdateChecks Session(Form owner)
        {
            for (Form form = owner; form != null; form = form.Owner)
            {
                var main = form as MainForm;
                if (main != null) return main.Updates;
            }
            return UpdateChecks.Standalone;
        }

        internal static void ShowNewVersion(Form owner, UpdateChecker result)
        {
            using (var confirm = new ConfirmDialog(
                "发现新版 " + result.Version, "当前版本 " + CurrentVersion, "打开下载页", false))
            {
                if (confirm.ShowDialog(owner) == DialogResult.OK)
                    Process.Start(new ProcessStartInfo(result.Page) { UseShellExecute = true });
            }
        }

        internal static async Task Check(Form owner, Button trigger, Func<UpdateChecker> fetch = null)
        {
            if (!trigger.Enabled) return;
            string caption = trigger.Text;
            trigger.Enabled = false;
            trigger.Text = "正在检查…";
            UpdateChecks checks = Session(owner);
            try
            {
                UpdateChecker result = await (fetch == null ? checks.Check(true) : Task.Run(fetch));
                if (fetch == null) checks.Notified(result);
                if (owner.IsDisposed || owner.Disposing) return;
                if (result.Version > CurrentVersion) ShowNewVersion(owner, result);
                else using (var notice = new NoticeDialog("检查更新", "当前已是最新版本 " + CurrentVersion))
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
