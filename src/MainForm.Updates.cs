using System;
using System.Diagnostics;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        internal UpdateChecks Updates;
        private readonly Timer updateTimer = new Timer { Interval = 5000 };
        private int updateEpoch;

        private void InitializeUpdates()
        {
            Updates = new UpdateChecks(store.Root);
            updateTimer.Tick += async delegate
            {
                updateTimer.Stop();
                if (!CanPromptUpdate) return;
                int epoch = updateEpoch;
                int manual = Updates.ManualRevision;
                try
                {
                    if (Updates.Due) await Updates.Check(false);
                    if (epoch != updateEpoch || manual != Updates.ManualRevision || !CanPromptUpdate) return;
                    UpdateChecker result = Updates.Unseen(UpdatePrompt.CurrentVersion);
                    if (result == null) return;
                    Updates.Notified(result);
                    UpdatePrompt.ShowNewVersion(this, result);
                }
                catch (Exception error)
                {
                    Trace.TraceWarning("自动检查更新未完成：" + error.Message);
                }
            };
            Activated += delegate { ScheduleUpdateCheck(); };
            Deactivate += delegate { StopUpdateCheck(); };
            VisibleChanged += delegate
            {
                if (Visible) ScheduleUpdateCheck();
                else StopUpdateCheck();
            };
        }

        private bool CanPromptUpdate
        {
            get
            {
                return !exiting && !IsDisposed && !Disposing && Visible && Enabled
                    && WindowState != FormWindowState.Minimized && ActiveForm == this
                    && network.Settings.AutoCheckUpdates;
            }
        }

        private void ScheduleUpdateCheck()
        {
            StopUpdateCheck();
            // 首次 Activated 可能先于 Visible/ActiveForm 更新；到计时结束时再核对前台状态。
            if (!exiting && !IsDisposed && !Disposing && network.Settings.AutoCheckUpdates) updateTimer.Start();
        }

        private void StopUpdateCheck()
        {
            updateEpoch++;
            updateTimer.Stop();
        }
    }
}
