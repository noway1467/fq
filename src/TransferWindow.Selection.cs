using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class TransferWindow
    {
        private readonly HashSet<string> marked = new HashSet<string>(StringComparer.Ordinal);
        private readonly Timer longPress = new Timer { Interval = 500 };
        private Point pressedPoint;
        private int pressedTop;
        private string pressedKey;
        private bool selectionClick;
        private readonly Label selectedCount = Theme.Label("", Theme.Section, Theme.Ink);
        private readonly Button pauseSelected = Theme.IconButton("pause", I18n.T("暂停接收"), null, false);
        private readonly Button resumeSelected = Theme.IconButton("play", I18n.T("继续接收"), null, false);
        private readonly Button deleteSelected = Theme.IconButton("trash", I18n.T("删除文件"), null, false);
        private enum DeleteMode { Files, Records, Choose }
        private DeleteMode deleteMode;
        private readonly Button exitSelection = Theme.IconButton("close", I18n.T("退出多选"), null, false);

        private Control CreateFooter(Control regular)
        {
            var host = new Panel { Dock = DockStyle.Fill, Margin = Padding.Empty };
            var bar = new BufferedLayoutTable
            {
                Dock = DockStyle.Fill, Margin = Padding.Empty, Padding = regular.Padding,
                RowCount = 1, ColumnCount = 5, Visible = false
            };
            bar.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            bar.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 48));
            bar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            selectedCount.Dock = DockStyle.Fill;
            selectedCount.Margin = new Padding(8, 0, 0, 0);
            bar.Controls.Add(selectedCount, 1, 0);
            int column = 2;
            foreach (Button button in new[] { exitSelection, pauseSelected, resumeSelected, deleteSelected })
            {
                if (button != exitSelection) bar.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 50));
                button.Dock = DockStyle.Fill;
                button.Margin = new Padding(4, 2, 4, 2);
                tips.SetToolTip(button, button.AccessibleName);
                bar.Controls.Add(button, button == exitSelection ? 0 : column++, 0);
            }
            pauseSelected.Click += delegate { ChangeSelectedReceives(true); };
            resumeSelected.Click += delegate { ChangeSelectedReceives(false); };
            deleteSelected.Click += delegate
            {
                // 点击后按已显示的操作复核，确认期间状态变化也不能改删另一类对象。
                if (deleteMode == DeleteMode.Choose) ShowDeleteChoices();
                else if (deleteMode == DeleteMode.Records) DeleteTaskRecords(null);
                else DeleteSelectedFiles();
            };
            exitSelection.Click += delegate { EndSelection(); };
            host.Controls.Add(regular);
            host.Controls.Add(bar);
            return host;
        }

        private void AttachSelectionEvents()
        {
            // 双击取消最后一个勾选时，第二次按下不能意外打开文件或开始接收。
            list.DoubleClick += delegate { if (!selectionClick && marked.Count == 0) RunAction(); };
            list.KeyDown += (sender, e) =>
            {
                if (e.KeyCode != Keys.Space && e.KeyCode != Keys.Enter) return;
                e.SuppressKeyPress = true;
                if (e.KeyCode == Keys.Enter && marked.Count == 0) RunAction();
                else if (list.SelectedItem != null) ToggleTask((Item)list.SelectedItem);
            };
            list.MouseDown += (sender, e) =>
            {
                CancelPress();
                int index = e.Button == MouseButtons.Left ? list.PressIndex : list.IndexFromPoint(e.Location);
                if (index < 0 || index >= list.Items.Count || batchOperationPending || taskOperationPending) return;
                Item item = (Item)list.Items[index];
                if (e.Button == MouseButtons.Right)
                {
                    list.SelectedIndex = index;
                    if (marked.Count > 0)
                    {
                        if (!marked.Contains(item.Key)) ToggleTask(item);
                        ShowSelectionActions(e.Location);
                        return;
                    }
                    contextPoint = e.Location;
                    ShowActions();
                    return;
                }
                if (e.Button != MouseButtons.Left || e.Clicks > 1) return;
                selectionClick = marked.Count > 0 || (ModifierKeys & Keys.Control) != 0;
                if (selectionClick)
                {
                    ToggleTask(item);
                    return;
                }
                pressedPoint = e.Location;
                pressedTop = list.TopIndex;
                pressedKey = item.Key;
                longPress.Start();
            };
            list.MouseMove += (sender, e) =>
            {
                if (pressedKey == null) return;
                Size delta = SystemInformation.DragSize;
                if (Math.Abs(e.X - pressedPoint.X) > delta.Width || Math.Abs(e.Y - pressedPoint.Y) > delta.Height)
                    CancelPress();
            };
            list.MouseUp += delegate { CancelPress(); };
            list.MouseCaptureChanged += delegate { if (!list.Capture) CancelPress(); };
            list.LostFocus += delegate { CancelPress(); };
            longPress.Tick += delegate
            {
                string key = pressedKey;
                CancelPress();
                int index = list.PressIndex;
                if (!list.Capture || pressedTop != list.TopIndex || index < 0 || index >= list.Items.Count
                    || key != ((Item)list.Items[index]).Key) return;
                ToggleTask((Item)list.Items[index]);
            };
        }

        private void CancelPress()
        {
            longPress.Stop();
            pressedKey = null;
        }

        private void ReplaceRows(Item[] rows, Item previous)
        {
            CancelPress();
            if (marked.Count > 0) marked.IntersectWith(rows.Select(row => row.Key));
            int position = list.SelectedIndex;
            int top = list.TopIndex;
            list.BeginUpdate();
            try
            {
                list.Items.Clear();
                list.Items.AddRange(rows);
                if (previous != null)
                {
                    // 删除当前行后留在相邻任务，列表换序时仍跟随原任务。
                    int found = Array.FindIndex(rows, i => i.Key == previous.Key);
                    list.SelectedIndex = found >= 0 ? found : Math.Min(position, rows.Length - 1);
                }
                if (rows.Length > 0) list.TopIndex = Math.Max(0, Math.Min(top, rows.Length - 1));
            }
            finally { list.EndUpdate(); }
        }

        private void ChangeScope()
        {
            CancelPress();
            batchGeneration++;
            marked.Clear();
            list.Invalidate();
        }

        private void EndSelection()
        {
            ChangeScope();
            UpdateActions();
        }

        private void ToggleTask(Item item)
        {
            if (taskOperationPending || batchOperationPending || !list.Items.Contains(item)) return;
            if (!marked.Add(item.Key)) marked.Remove(item.Key);
            batchGeneration++;
            UpdateActions();
            list.Invalidate();
        }

        private Item[] SelectedTasks()
        {
            return list.Items.Cast<Item>().Where(item => marked.Contains(item.Key)).ToArray();
        }

        private void SelectAllTasks()
        {
            if (batchOperationPending || taskOperationPending) return;
            CancelPress();
            marked.UnionWith(list.Items.Cast<Item>().Select(item => item.Key));
            batchGeneration++;
            UpdateActions();
            list.Invalidate();
        }

        private void ClearTaskMenu()
        {
            foreach (ToolStripItem entry in menu.Items.Cast<ToolStripItem>().ToArray()) entry.Dispose();
            menu.Items.Clear();
        }

        private void AddDeleteChoices(Item[] items)
        {
            int files = items.Count(CanDeleteTask);
            int records = items.Count(CanDeleteRecord);
            if (files == 0 && records == 0) return;
            if (menu.Items.Count > 0) menu.Items.Add(new ToolStripSeparator());
            if (files > 0)
                menu.Items.Add(I18n.Tf("删除所选文件 ({0})", files), null, delegate { DeleteSelectedFiles(); })
                    .ForeColor = Theme.DangerInk;
            if (records > 0)
                menu.Items.Add(I18n.Tf("删除所选记录 ({0})", records), null, delegate { DeleteTaskRecords(null); })
                    .ForeColor = Theme.DangerInk;
        }

        private void ShowDeleteChoices()
        {
            if (batchOperationPending || taskOperationPending) return;
            ClearTaskMenu();
            AddDeleteChoices(SelectedTasks());
            if (menu.Items.Count == 0) return;
            Theme.StyleMenu(menu);
            menu.PerformLayout();
            menu.Show(deleteSelected, new Point(deleteSelected.Width, 0), ToolStripDropDownDirection.AboveLeft);
        }

        private void ShowSelectionActions(Point location)
        {
            ClearTaskMenu();
            Item[] items = SelectedTasks();
            int pause = items.Count(item => CanChangeReceive(item, true));
            int resume = items.Count(item => CanChangeReceive(item, false));
            if (pause > 0)
                menu.Items.Add(I18n.Tf("暂停所选接收 ({0})", pause), null, delegate { ChangeSelectedReceives(true); });
            if (resume > 0)
                menu.Items.Add(I18n.Tf("继续所选接收 ({0})", resume), null, delegate { ChangeSelectedReceives(false); });
            AddDeleteChoices(items);
            if (menu.Items.Count > 0) menu.Items.Add(new ToolStripSeparator());
            if (marked.Count < list.Items.Count)
                menu.Items.Add(I18n.T("全选当前列表"), null, delegate { SelectAllTasks(); });
            menu.Items.Add(I18n.T("退出多选"), null, delegate { EndSelection(); });
            Theme.StyleMenu(menu);
            menu.PerformLayout();
            menu.Show(list, location);
        }

        private bool CanDeleteTask(Item item)
        {
            return !item.Record.Outgoing && IncomingBatchState.WasStored(item.State)
                && item.State != IncomingBatchState.Deleted && !item.LocalMissing
                && !String.IsNullOrEmpty(item.File.LocalPath) && !main.ReceivingTask(item.Record, item.File.Id);
        }

        private bool CanDeleteRecord(Item item)
        {
            if (item.Record.Outgoing)
                return !FileTransferState.ActiveStage(item.State) && !main.HasActiveOutgoingFile(item.Record, item.File.Id);
            return (item.Ended || item.Record.PeerId == "browser-guests") && !main.ReceivingTask(item.Record, item.File.Id);
        }

        private bool NeedsWithdrawal(Item item)
        {
            return item.Record.Outgoing && main.NeedsTransferWithdrawal(item.Record, item.File.Id);
        }

        private async void DeleteTaskRecords(Item single)
        {
            if (batchOperationPending || taskOperationPending) return;
            int generation = batchGeneration;
            var selection = single == null ? SelectedTasks() : new[] { single };
            var candidates = selection.Where(CanDeleteRecord).ToArray();
            var reviewed = candidates.ToDictionary(item => item.Key, NeedsWithdrawal);
            if (reviewed.Count == 0) return;
            string title = I18n.Tf("删除 {0} 条附件记录？", reviewed.Count);
            string scope = single == null ? "" : single.File.Name + "\n";
            if (selection.Length > reviewed.Count)
                scope = I18n.Tf("已选 {0} 项，跳过 {1} 项。", selection.Length, selection.Length - reviewed.Count) + "\n";
            bool guestOnly = candidates.All(item => item.Record.PeerId == "browser-guests");
            string detail = guestOnly ? "仅删除本机记录，无法撤销。" : reviewed.ContainsValue(true)
                ? "将同时停止未完成的发送邀请，仅删除本机记录并从聊天中移除，本机原文件与已保存文件均保留，无法撤销。"
                : "仅删除本机记录并从本机聊天中移除，本机原文件与已保存文件均保留，无法撤销。";
            detail = scope + I18n.T(detail);
            if (IsDisposed || generation != batchGeneration) return;
            using (var confirm = new ConfirmDialog(title, detail, "删除记录", true))
                if (confirm.ShowOnOwnerScreen(this) != DialogResult.OK) return;
            if (IsDisposed || generation != batchGeneration) return;
            if (!InvokeRequired && System.Threading.SynchronizationContext.Current == null)
                System.Threading.SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());

            batchOperationPending = true;
            try
            {
                RefreshRows();
                var targets = new Dictionary<ChatRecord, List<int>>();
                string withdrawalError = null;
                foreach (Item item in list.Items.Cast<Item>().ToArray())
                {
                    bool withdraw;
                    if (!reviewed.TryGetValue(item.Key, out withdraw) || single == null && !marked.Contains(item.Key)
                        || !CanDeleteRecord(item)) continue;
                    if (NeedsWithdrawal(item))
                    {
                        if (!withdraw) continue;
                        bool withdrawn = false;
                        try { withdrawn = await main.WithdrawTransferForDeletionAsync(item.Record, item.File.Id); }
                        catch (Exception error)
                        {
                            if (!(error is IOException || error is UnauthorizedAccessException)) throw;
                            withdrawalError = withdrawalError ?? error.Message;
                        }
                        if (IsDisposed || generation != batchGeneration) return;
                        if (!withdrawn) continue;
                    }
                    // 成功撤销后会从“待处理”筛选消失，按确认过的附件编号提交，不再依赖当前行是否可见。
                    List<int> ids;
                    if (!targets.TryGetValue(item.Record, out ids)) targets.Add(item.Record, ids = new List<int>());
                    ids.Add(item.File.Id);
                }
                int deleted = main.DeleteTransferRecords(targets);
                if (deleted == reviewed.Count)
                {
                    if (single == null) EndSelection();
                    main.FileReceiveStatus("已删除 " + deleted + " 项附件记录。");
                }
                else
                {
                    string reason = I18n.Tf("已删除 {0} 项，跳过 {1} 项已变更的记录。", deleted, reviewed.Count - deleted);
                    if (withdrawalError != null) reason += "\n" + I18n.T("取消发送未完成") + "\n" + withdrawalError;
                    using (var notice = new NoticeDialog("记录已变更", reason)) notice.ShowDialog(this);
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed) using (var notice = new NoticeDialog("记录删除未完成", error.Message)) notice.ShowDialog(this);
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed) RefreshLocalFiles();
            }
        }

        private bool UpdateSelectionBar()
        {
            SyncQuickBatchEnabled();
            bool selecting = marked.Count > 0;
            action.Parent.Visible = !selecting;
            selectedCount.Parent.Visible = selecting;
            if (!selecting) return false;
            Item[] items = SelectedTasks();
            selectedCount.Text = I18n.Tf("已选 {0} 项", items.Length);
            pauseSelected.Enabled = items.Any(item => CanChangeReceive(item, true));
            resumeSelected.Enabled = items.Any(item => CanChangeReceive(item, false));
            bool hasFiles = items.Any(CanDeleteTask);
            bool hasNonFileRecord = items.Any(item => !CanDeleteTask(item) && CanDeleteRecord(item));
            deleteMode = !hasNonFileRecord ? DeleteMode.Files : hasFiles ? DeleteMode.Choose : DeleteMode.Records;
            deleteSelected.Enabled = hasFiles || hasNonFileRecord;
            string label = I18n.T(deleteMode == DeleteMode.Choose ? "选择删除方式" :
                deleteMode == DeleteMode.Records ? "删除记录" : "删除文件");
            if (deleteSelected.AccessibleName != label)
            {
                deleteSelected.AccessibleName = label;
                deleteSelected.Text = label;
                tips.SetToolTip(deleteSelected, label);
            }
            return true;
        }

        private void ChangeSelectedReceives(bool pause)
        {
            RefreshRows();
            ChangeReceives(SelectedTasks(), pause);
        }

        private void DeleteSelectedFiles()
        {
            if (batchOperationPending || taskOperationPending) return;
            RefreshRows();
            Item[] targets = SelectedTasks().Where(CanDeleteTask).ToArray();
            if (targets.Length == 0) return;
            int generation = batchGeneration;
            var reviewed = targets.ToDictionary(item => item.Key,
                item => new MainForm.SelectedTransfer(item.Record, item.File));
            string message = I18n.Tf("已选 {0} 项，将删除其中 {1} 个已保存的接收文件。", marked.Count, reviewed.Count)
                + "\n" + I18n.T("聊天记录保留，此操作无法撤销。");
            if (targets.Any(item => item.Record.PeerId == "browser-guests"))
                message += "\n" + I18n.T("浏览器访客的文件删除后无法重新接收。");
            using (var confirm = new ConfirmDialog("删除所选文件？", message, "删除文件", true))
                if (confirm.ShowOnOwnerScreen(this) != DialogResult.OK) return;
            if (IsDisposed || generation != batchGeneration) return;
            // 确认期间设备改名或任务状态变化也会让行离开筛选，搜索词本身可能没有变化。
            RefreshRows();
            var files = reviewed.Where(pair => marked.Contains(pair.Key)).Select(pair => pair.Value).ToArray();
            if (files.Length == 0) return;
            batchOperationPending = true;
            try
            {
                var result = main.DeleteSelectedTransferFiles(files);
                if (result.FailedCount == 0 && result.SkippedBusyCount == 0) EndSelection();
                string title = result.DeletedCount == files.Length ? "文件删除完成" : "部分文件未删除";
                using (var notice = new NoticeDialog(title, result.Text)) notice.ShowDialog(this);
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog("文件删除未完成", error.Message)) notice.ShowDialog(this);
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed) RefreshLocalFiles();
            }
        }
    }
}
