using System;
using System.Collections.Generic;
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

        internal bool IsBatchBusy { get { return batchOperationPending; } }

        internal void ApplyLanguage()
        {
            Text = I18n.T("传输任务");
            search.Placeholder = I18n.T("搜索文件或设备");
            search.Invalidate();
            query.AccessibleName = I18n.T("搜索传输任务");
            more.AccessibleName = I18n.T("任务操作");
            list.AccessibleName = I18n.T("传输任务列表");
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
            if (item.Ended || item.Complete || item.Queued || main.ReceivingTask(item.Record, item.File.Id)) return false;
            string state = item.State ?? "";
            if (state == "已暂停" || state == "已拒绝" || state == "对方已取消发送" || state == "本机文件已删除") return false;
            if (state.StartsWith("待接收", StringComparison.Ordinal)) return false;
            return item.File.RetryPolicy == ReceiveRetry.Interrupted ||
                !String.IsNullOrEmpty(item.File.Error) ||
                state.Contains("失败") ||
                state.Contains("断开") ||
                state.Contains("中断") ||
                state.Contains("重试") ||
                state.Contains("续传");
        }

        private bool IsFailedRetryableOutgoing(Item item)
        {
            if (item == null || !item.Record.Outgoing || item.Record.PeerId == "browser-guests") return false;
            if (item.Ended || item.Complete || item.Active) return false;
            string state = item.State ?? "";
            if (state == "对方已校验保存" || state == "对方已拒绝" || state == "已取消发送") return false;
            return item.Record.CanRetryManually ||
                state.Contains("失败") ||
                state.Contains("未确认") ||
                state.Contains("中断");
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
            if (batchOperationPending || IsDisposed) return 0;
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
                if (count > 0) main.FileReceiveStatus("已重新发起当前范围 " + count + " 项失败任务。");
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
                string detail = "将取消当前筛选范围内 " + total + " 项未完成任务"
                    + "（接收 " + incomingTargets.Length + " 项、已发邀请 " + outgoingTargets.Length
                    + " 项）。\n"
                    + "已保存、已拒绝及其他会话的任务不受影响，本机原文件保留。";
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
                if (canceled > 0) main.FileReceiveStatus("已取消当前范围 " + canceled + " 项未完成任务。");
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
