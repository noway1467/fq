using System;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class GuestWindow
    {
        internal void Stop()
        {
            GuestTransfer current = session;
            if (current != null) EndSession(current, GuestTransfer.StopReason.Manual);
            else
            {
                ReloadAddresses();
                UpdateActions();
            }
        }
        private GuestTransfer ending;
        private void EndSession(GuestTransfer current, GuestTransfer.StopReason reason)
        {
            if (ending == current)
            {
                FinishSession(current);
                return;
            }
            ending = current;
            current.RequestEnd(reason);
            UpdateActions();
            System.Threading.Tasks.Task.Run(() =>
            {
                current.End(reason);
                main.Ui(() => FinishSession(current));
            });
        }
        private void FinishSession(GuestTransfer ended)
        {
            if (IsDisposed || Disposing || session != ended || !ended.CleanupComplete) return;
            session = null;
            if (textWindow != null)
            {
                textWindow.ClearAndClose();
                textWindow = null;
            }
            copyReset.Stop();
            copy.Text = "复制链接";
            if (ended.SavedFiles.Length > 0) hasReceivedFiles = true;
            string message = ended.EndReason == GuestTransfer.StopReason.Network
                ? "网络已切换，本次临时传输已结束" : ended.EndReason == GuestTransfer.StopReason.Expired
                ? "本次临时传输已到期结束" : "临时传输已结束，完整文件已保留";
            SetState(ended.CleanupError ?? message, ended.CleanupError != null);
            ReloadAddresses();
            UpdateActions();
        }

        private void PersistOptions()
        {
            if (loadingConfig || session != null) return;
            try
            {
                main.SaveGuestConfig(
                    network.Settings.GuestLifetimeMinutes,
                    network.Settings.GuestLifetimeUnit,
                    upload.Checked,
                    allowText.Checked,
                    addressPicker.SelectedItem ?? network.Settings.GuestPreferredAddress);
            }
            catch (Exception error)
            {
                loadingConfig = true;
                try
                {
                    upload.Checked = network.Settings.GuestAllowUpload;
                    allowText.Checked = network.Settings.GuestAllowText;
                    addressPicker.RestoreItem(network.Settings.GuestPreferredAddress);
                }
                finally { loadingConfig = false; }
                SetState("临时传输配置保存失败：" + error.Message, true);
            }
        }
        private void OpenText()
        {
            GuestTransfer current = session;
            if (current == null || !current.Active || !current.AllowText) return;
            if (textWindow == null || textWindow.IsDisposed)
                textWindow = new GuestTextWindow(current, () => session == current && current.Active);
            ShowOrActivate(textWindow, this);
        }
        private void CloseNetworkSession()
        {
            GuestTransfer current = session;
            if (current == null)
            {
                main.Ui(() => { if (!IsDisposed && !Disposing && session == null) ReloadAddresses(); });
                return;
            }
            current.RequestEnd(GuestTransfer.StopReason.Network);
            main.Ui(() => EndSession(current, GuestTransfer.StopReason.Network));
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Rectangle work = Screen.FromControl(this).WorkingArea;
            MinimumSize = new Size(Math.Min(680, work.Width), Math.Min(580, work.Height));
            WindowPlacement saved = main.GuestWindowPlacement;
            placement = saved;
            if (saved != null && saved.Width > 0 && saved.Height > 0)
            {
                Rectangle requested = new Rectangle(
                    Math.Max(-100000, Math.Min(100000, saved.X)), Math.Max(-100000, Math.Min(100000, saved.Y)),
                    Math.Min(100000, saved.Width), Math.Min(100000, saved.Height));
                Rectangle area = Screen.FromRectangle(requested).WorkingArea;
                MinimumSize = new Size(Math.Min(MinimumSize.Width, area.Width), Math.Min(MinimumSize.Height, area.Height));
                int width = Math.Min(area.Width, Math.Max(MinimumSize.Width, requested.Width));
                int height = Math.Min(area.Height, Math.Max(MinimumSize.Height, requested.Height));
                StartPosition = FormStartPosition.Manual;
                Bounds = new Rectangle(Math.Max(area.Left, Math.Min(requested.X, area.Right - width)),
                    Math.Max(area.Top, Math.Min(requested.Y, area.Bottom - height)), width, height);
                if (saved.Maximized) WindowState = FormWindowState.Maximized;
            }
            else if (Width > work.Width - 16 || Height > work.Height - 16)
            {
                int width = Math.Min(work.Width - 16, Math.Max(MinimumSize.Width, Width));
                int height = Math.Min(work.Height - 16, Math.Max(MinimumSize.Height, Height));
                Size = new Size(width, height);
            }
            windowLoaded = true;
            Relayout();
            TrackWindowPlacement(this, EventArgs.Empty);
        }

        private void TrackWindowPlacement(object sender, EventArgs e)
        {
            if (!windowLoaded || !Visible || WindowState == FormWindowState.Minimized) return;
            Rectangle normal = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
            if (normal.Width <= 0 || normal.Height <= 0) return;
            bool maximized = WindowState == FormWindowState.Maximized;
            if (placement != null && placement.X == normal.X && placement.Y == normal.Y
                && placement.Width == normal.Width && placement.Height == normal.Height
                && placement.Maximized == maximized) return;
            placement = new WindowPlacement
            {
                X = normal.X, Y = normal.Y, Width = normal.Width, Height = normal.Height, Maximized = maximized
            };
            placementPending = true;
            windowSaveTimer.Stop();
            windowSaveTimer.Start();
        }

        private void SaveWindowPlacement()
        {
            if (!windowLoaded || placement == null || !placementPending || main.IsDisposed || main.Disposing) return;
            main.SaveGuestWindowPlacement(placement);
            placementPending = false;
        }

        private void SaveLifetime()
        {
            int minutes = GuestTransfer.ParseLifetime(lifetime.Text, lifetimeUnit);
            main.SaveGuestConfig(
                minutes,
                lifetimeUnit,
                upload.Checked,
                allowText.Checked,
                addressPicker.SelectedItem ?? network.Settings.GuestPreferredAddress);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            TrackWindowPlacement(this, EventArgs.Empty);
            windowSaveTimer.Stop();
            if (placementPending && !main.IsDisposed && !main.Disposing) SaveWindowPlacement();
            base.OnFormClosing(e);
        }

    }
}
