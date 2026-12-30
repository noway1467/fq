using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class TransferWindow
    {
        private bool batchOperationPending;
        private int batchGeneration;
        private Panel summaryRow;
        private FlowLayoutPanel quickBatchPanel;
        private RoundedButton quickRetryFailed;
        private RoundedButton quickPauseAll;
        private RoundedButton quickResumeAll;
        private FailedRetryDialog failedRetryDialog;

        internal bool IsBatchBusy { get { return batchOperationPending; } }

        private Control CreateSummaryRow()
        {
            summaryRow = new BufferedPanel
            {
                Dock = DockStyle.Fill,
                Margin = Padding.Empty,
                BackColor = Theme.Surface
            };
            quickBatchPanel = new FlowLayoutPanel
            {
                Dock = DockStyle.Right,
                AutoSize = true,
                AutoSizeMode = AutoSizeMode.GrowAndShrink,
                WrapContents = false,
                FlowDirection = FlowDirection.LeftToRight,
                Margin = Padding.Empty,
                Padding = Padding.Empty,
                BackColor = Theme.Surface
            };
            quickRetryFailed = CreateQuickBatchButton(I18n.T("重试失败"), delegate { OpenFailedRetryDialog(); });
            tips.SetToolTip(quickRetryFailed, I18n.T("查看并管理待重试的失败项"));
            quickPauseAll = CreateQuickBatchButton(I18n.T("全部暂停"), delegate { PauseCurrentScope(); });
            quickResumeAll = CreateQuickBatchButton(I18n.T("全部继续"), delegate { ResumeCurrentScope(); });
            quickBatchPanel.Controls.Add(quickRetryFailed);
            quickBatchPanel.Controls.Add(quickPauseAll);
            quickBatchPanel.Controls.Add(quickResumeAll);

            summary.Dock = DockStyle.Fill;
            summary.AutoEllipsis = true;
            summary.TextAlign = ContentAlignment.MiddleLeft;
            summaryRow.Controls.Add(summary);
            summaryRow.Controls.Add(quickBatchPanel);
            summary.BringToFront();
            summaryRow.SizeChanged += delegate { ResizeQuickBatchButtons(); };
            return summaryRow;
        }

        private RoundedButton CreateQuickBatchButton(string label, EventHandler click)
        {
            var button = (RoundedButton)Theme.Button(label, click, false);
            button.Font = Theme.Small;
            button.Radius = 8;
            button.Visible = false;
            button.Margin = new Padding(6, 2, 0, 2);
            button.MinimumSize = Size.Empty;
            button.AccessibleName = label;
            return button;
        }

        private void ApplyQuickBatchColors()
        {
            if (summaryRow == null) return;
            summaryRow.BackColor = Theme.Surface;
            summary.BackColor = Theme.Surface;
            quickBatchPanel.BackColor = Theme.Surface;
            quickRetryFailed.BackColor = Theme.DangerSurface;
            quickRetryFailed.ForeColor = Theme.DangerInk;
            quickRetryFailed.Border = Theme.Blend(Theme.Danger, Theme.Line, 0.35F);
            foreach (RoundedButton button in new[] { quickPauseAll, quickResumeAll })
            {
                button.BackColor = Theme.Ice;
                button.ForeColor = Theme.Ink;
                button.Border = Theme.Line;
            }
        }

        private void ResizeQuickBatchButtons()
        {
            if (summaryRow == null || quickBatchPanel == null || !summaryRow.IsHandleCreated) return;
            int availH = summaryRow.ClientSize.Height;
            if (availH <= 0) return;
            using (Graphics g = summaryRow.CreateGraphics())
            {
                float scale = g.DpiX / 96F;
                int inset = (int)Math.Round(2 * scale);
                int maxH = availH > inset * 2 ? availH - inset * 2 : availH;
                int targetH = Math.Min((int)Math.Round(24 * scale), Math.Max(1, maxH));
                int padY = Math.Max(0, (availH - targetH) / 2);
                int gapX = (int)Math.Round(6 * scale);
                foreach (RoundedButton button in new[] { quickRetryFailed, quickPauseAll, quickResumeAll })
                {
                    if (!button.Visible) continue;
                    int textW = TextRenderer.MeasureText(
                        g, button.Text, button.Font, Size.Empty,
                        TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.NoPadding).Width;
                    var desiredSize = new Size(textW + (int)Math.Round(18 * scale), targetH);
                    var desiredMargin = new Padding(gapX, padY, 0, padY);
                    if (button.Size != desiredSize) button.Size = desiredSize;
                    if (button.Margin != desiredMargin) button.Margin = desiredMargin;
                }
            }
        }

        private void UpdateQuickBatchButtons(Item[] rows)
        {
            if (quickBatchPanel == null) return;
            FailedRetryEntry[] failedEntries = CollectFailedRetryEntries(rows);
            int failedCount = failedEntries.Length;
            bool canPause = false;
            bool canResume = false;
            for (int i = 0; i < rows.Length; i++)
            {
                Item item = rows[i];
                if (!canPause && CanChangeReceive(item, true)) canPause = true;
                if (!canResume && CanChangeReceive(item, false)) canResume = true;
            }
            bool busy = batchOperationPending || taskOperationPending || marked.Count > 0;
            bool changed = false;

            string retryText = I18n.Tf("重试失败 ({0})", failedCount);
            bool retryVisible = failedCount > 0;
            if (quickRetryFailed.Visible != retryVisible) { quickRetryFailed.Visible = retryVisible; changed = true; }
            if (retryVisible && quickRetryFailed.Text != retryText)
            {
                quickRetryFailed.Text = retryText;
                changed = true;
            }
            if (quickRetryFailed.Enabled == busy) quickRetryFailed.Enabled = !busy;

            string pauseText = I18n.T("全部暂停");
            if (quickPauseAll.Visible != canPause) { quickPauseAll.Visible = canPause; changed = true; }
            if (canPause && quickPauseAll.Text != pauseText) { quickPauseAll.Text = pauseText; changed = true; }
            if (quickPauseAll.Enabled == busy) quickPauseAll.Enabled = !busy;

            string resumeText = I18n.T("全部继续");
            if (quickResumeAll.Visible != canResume) { quickResumeAll.Visible = canResume; changed = true; }
            if (canResume && quickResumeAll.Text != resumeText) { quickResumeAll.Text = resumeText; changed = true; }
            if (quickResumeAll.Enabled == busy) quickResumeAll.Enabled = !busy;

            if (changed) ResizeQuickBatchButtons();
            if (failedRetryDialog != null && !failedRetryDialog.IsDisposed)
                failedRetryDialog.UpdateEntries(failedEntries, busy);
        }

        private void SyncQuickBatchEnabled()
        {
            if (quickBatchPanel == null) return;
            bool enabled = !batchOperationPending && !taskOperationPending && marked.Count == 0;
            if (quickRetryFailed.Enabled != enabled) quickRetryFailed.Enabled = enabled;
            if (quickPauseAll.Enabled != enabled) quickPauseAll.Enabled = enabled;
            if (quickResumeAll.Enabled != enabled) quickResumeAll.Enabled = enabled;
            if (failedRetryDialog != null && !failedRetryDialog.IsDisposed)
                failedRetryDialog.SetBusy(!enabled);
        }

        internal void ApplyLanguage()
        {
            Text = I18n.T("传输任务");
            search.Placeholder = I18n.T("搜索文件或设备");
            search.Invalidate();
            query.AccessibleName = I18n.T("搜索传输任务");
            more.AccessibleName = I18n.T("任务操作");
            list.AccessibleName = I18n.T("传输任务列表");
            pauseSelected.AccessibleName = I18n.T("暂停接收");
            resumeSelected.AccessibleName = I18n.T("继续接收");
            exitSelection.AccessibleName = I18n.T("退出多选");
            foreach (Button button in new[] { pauseSelected, resumeSelected, exitSelection })
            {
                button.Text = button.AccessibleName;
                tips.SetToolTip(button, button.AccessibleName);
            }
            if (quickRetryFailed != null)
            {
                quickRetryFailed.AccessibleName = I18n.T("重试失败");
                tips.SetToolTip(quickRetryFailed, I18n.T("查看并管理待重试的失败项"));
                quickPauseAll.AccessibleName = I18n.T("全部暂停");
                quickResumeAll.AccessibleName = I18n.T("全部继续");
            }
            if (failedRetryDialog != null && !failedRetryDialog.IsDisposed)
                failedRetryDialog.ApplyLanguage();
            sources.ApplyLanguage();
            foreach (RoundedButton tab in filters)
            {
                string key = tab.Tag as string;
                if (key != null) tab.Text = I18n.T(key);
                tab.Invalidate();
            }
            UpdateTabs();
            signature = null;
            localFileSignature = null;
            RefreshRows();
            UpdateActions();
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            WindowPlacement saved = main.TransferWindowPlacement;
            placement = saved;
            if (saved != null && saved.Width > 0 && saved.Height > 0)
            {
                WindowGeometry.Restore(this, saved);
            }
            ApplyColors();
            windowLoaded = true;
            TrackWindowPlacement(this, EventArgs.Empty);
        }

        private void TrackWindowPlacement(object sender, EventArgs e)
        {
            if (!windowLoaded || !WindowGeometry.Track(this, ref placement)) return;
            placementPending = true;
            windowSaveTimer.Stop();
            windowSaveTimer.Start();
        }

        private void SaveWindowPlacement()
        {
            if (!windowLoaded || placement == null || !placementPending || main.IsDisposed || main.Disposing) return;
            main.SaveTransferWindowPlacement(placement);
            placementPending = false;
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            TrackWindowPlacement(this, EventArgs.Empty);
            windowSaveTimer.Stop();
            if (placementPending && !main.IsDisposed && !main.Disposing) SaveWindowPlacement();
            base.OnFormClosing(e);
        }

        private Item[] CurrentScopeItems()
        {
            return list.Items.Cast<Item>().ToArray();
        }

        private bool IsFailedRetryableIncoming(Item item)
        {
            if (item == null || item.Record.Outgoing || item.Record.PeerId == "browser-guests") return false;
            if (item.Ended || item.Active || main.ReceivingTask(item.Record, item.File.Id)) return false;
            // 手动取消仍可单独重试，批量操作只恢复中断的接收。
            return item.File.RetryPolicy == ReceiveRetry.Interrupted;
        }

        private bool IsFailedRetryableOutgoing(Item item)
        {
            if (item == null || !item.Record.Outgoing || item.Record.PeerId == "browser-guests") return false;
            // 附件流和邀请的投递状态相互独立，只有原邀请能重试时才计入按钮。
            return !item.Ended && !item.Active && item.State != FileTransferState.PeerPaused && item.Record.CanRetryManually;
        }

        private bool IsCancelableIncoming(Item item)
        {
            if (item == null || item.Record.Outgoing || item.Record.PeerId == "browser-guests") return false;
            if (item.Ended || item.Complete) return false;
            string state = item.State ?? "";
            return state != "已保存" && state != "已拒绝" && state != "对方已取消发送" && state != "本机文件已删除";
        }

        private bool HasRetryableFailedInScope()
        {
            foreach (Item item in CurrentScopeItems())
            {
                if (IsFailedRetryableIncoming(item) || IsFailedRetryableOutgoing(item)) return true;
            }
            return false;
        }

        private bool HasCancelableInScope()
        {
            foreach (Item item in CurrentScopeItems())
            {
                if (IsCancelableIncoming(item)) return true;
                if (item.Record.Outgoing && !item.Complete && !item.Ended &&
                    main.CanCancelTransfer(item.Record, item.File.Id))
                {
                    return true;
                }
            }
            return false;
        }

        internal int ResumeCurrentScope()
        {
            return ChangeReceives(CurrentScopeItems(), false);
        }

        internal int PauseCurrentScope()
        {
            return ChangeReceives(CurrentScopeItems(), true);
        }

        private bool CanChangeReceive(Item item, bool pause)
        {
            if (item.Record.Outgoing || item.Ended || item.Record.PeerId == "browser-guests"
                || !String.IsNullOrEmpty(item.File.LocalPath)) return false;
            return (item.Queued || main.ReceivingTask(item.Record, item.File.Id)) == pause;
        }

        private int ChangeReceives(Item[] targets, bool pause)
        {
            if (batchOperationPending || taskOperationPending || IsDisposed) return 0;
            batchOperationPending = true;
            int generation = batchGeneration;
            int count = 0;
            try
            {
                foreach (Item item in targets)
                {
                    if (IsDisposed || generation != batchGeneration) break;
                    if (!CanChangeReceive(item, pause)) continue;
                    if (!RunTransferAction(item, pause)) break;
                    count++;
                }
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed) RefreshRows();
            }
            return count;
        }

        internal int RetryFailedCurrentScope()
        {
            if (batchOperationPending || taskOperationPending || IsDisposed) return 0;
            batchOperationPending = true;
            int count = 0;
            try
            {
                var retriedOutgoingPackets = new HashSet<string>(StringComparer.Ordinal);
                foreach (Item item in CurrentScopeItems())
                {
                    if (IsFailedRetryableIncoming(item))
                    {
                        if (!RunTransferAction(item, false)) break;
                        count++;
                    }
                    else if (IsFailedRetryableOutgoing(item))
                    {
                        string packetKey = item.Record.PeerId + "/" + item.Record.Packet;
                        if (retriedOutgoingPackets.Add(packetKey) &&
                            main.RetryOutgoingRecordFromTasks(item.Record))
                        {
                            count++;
                        }
                    }
                }
                if (count > 0) main.FileReceiveStatus(I18n.Tf("已重新发起当前范围 {0} 项失败任务。", count));
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed) RefreshRows();
            }
            return count;
        }

        internal async Task<int> CancelCurrentScopeAsync(bool requireConfirm = true)
        {
            if (batchOperationPending || taskOperationPending || IsDisposed) return 0;
            if (!InvokeRequired && SynchronizationContext.Current == null)
            {
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            }
            int generation = batchGeneration;
            Item[] snapshot = CurrentScopeItems();
            Item[] incomingTargets = snapshot.Where(IsCancelableIncoming).ToArray();
            Item[] outgoingTargets = snapshot
                .Where(i => i.Record.Outgoing && !i.Complete && !i.Ended &&
                    main.CanCancelTransfer(i.Record, i.File.Id))
                .ToArray();
            int total = incomingTargets.Length + outgoingTargets.Length;
            if (total == 0) return 0;
            if (requireConfirm)
            {
                string detail = I18n.Tf("将取消当前筛选范围内 {0} 项未完成任务（接收 {1} 项、已发邀请 {2} 项）。\n"
                    + "已保存、已拒绝及其他会话的任务不受影响，本机原文件保留。",
                    total, incomingTargets.Length, outgoingTargets.Length);
                using (var confirm = new ConfirmDialog("取消当前范围未完成任务？", detail, "取消任务", true))
                {
                    if (confirm.ShowDialog(this) != DialogResult.OK) return 0;
                }
            }
            if (IsDisposed || generation != batchGeneration) return 0;
            batchOperationPending = true;
            int canceled = 0;
            try
            {
                foreach (Item item in incomingTargets)
                {
                    if (IsDisposed || generation != batchGeneration) break;
                    await main.CancelReceiveTask(item.Record, item.File.Id);
                    canceled++;
                }
                foreach (Item item in outgoingTargets)
                {
                    if (IsDisposed || generation != batchGeneration) break;
                    if (await main.CancelOutgoingTransferSilentAsync(item.Record, item.File.Id)) canceled++;
                }
                if (canceled > 0) main.FileReceiveStatus(I18n.Tf("已取消当前范围 {0} 项未完成任务。", canceled));
            }
            catch (Exception error)
            {
                string feedback = main.RecordAndFormatFailure(error);
                if (IsDisposed || Disposing) main.FileReceiveStatus("批量取消未完成：" + feedback.Replace("\n", " · "));
                else using (var notice = new NoticeDialog("批量取消未完成", feedback)) notice.ShowDialog(this);
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed)
                {
                    localFileSignature = null;
                    RefreshRows();
                }
            }
            return canceled;
        }
    }
}
