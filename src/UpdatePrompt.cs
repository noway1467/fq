using System;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal static class UpdatePrompt
    {
        internal static readonly Version CurrentVersion =
            new Version(typeof(UpdatePrompt).Assembly.GetName().Version.ToString(3));

        internal static UpdateChecks Session(Form owner)
        {
            for (Form form = owner; form != null; form = form.Owner)
            {
                var main = form as MainForm;
                if (main != null) return main.Updates;
            }
            return UpdateChecks.Standalone;
        }

        internal static string FormatDetails(string summary, UpdateChecker result, bool includeNotes)
        {
            string notes = includeNotes && result != null ? UpdateChecker.NormalizeNotes(result.Notes) : "";
            return notes.Length == 0 ? summary : summary + "\n\n更新日志\n" + notes;
        }

        internal static UpdateDialog CreateNewVersionDialog(UpdateChecker result)
        {
            string notes = result == null ? "" : UpdateChecker.NormalizeNotes(result.Notes);
            return new UpdateDialog(
                I18n.Tf("发现新版 {0}", result.Version),
                I18n.Tf("当前版本 {0}", CurrentVersion),
                notes,
                I18n.T("打开下载页"),
                true);
        }

        internal static UpdateDialog CreateLatestDialog(UpdateChecker result)
        {
            bool sameVersion = result != null && result.Version == CurrentVersion;
            string notes = sameVersion ? UpdateChecker.NormalizeNotes(result.Notes) : "";
            return new UpdateDialog(
                I18n.T("检查更新"),
                I18n.Tf("当前已是最新版本 {0}", CurrentVersion),
                notes,
                I18n.T("确定"),
                false);
        }

        internal static void ShowNewVersion(Form owner, UpdateChecker result)
        {
            using (UpdateDialog dialog = CreateNewVersionDialog(result))
            {
                if (dialog.ShowDialog(owner) == DialogResult.OK)
                    MessageLinks.Open(owner, result.Page);
            }
        }

        internal static async Task Check(Form owner, Button trigger, Func<UpdateChecker> fetch = null)
        {
            if (!trigger.Enabled) return;
            string caption = trigger.Text;
            trigger.Enabled = false;
            trigger.Text = I18n.T("正在检查…");
            UpdateChecks checks = Session(owner);
            try
            {
                UpdateChecker result = await (fetch == null ? checks.Check(true) : Task.Run(fetch));
                if (owner.IsDisposed || owner.Disposing || !owner.Visible) return;
                if (fetch == null) checks.Notified(result);
                if (result.Version > CurrentVersion) ShowNewVersion(owner, result);
                else
                {
                    using (UpdateDialog notice = CreateLatestDialog(result))
                        notice.ShowDialog(owner);
                }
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
