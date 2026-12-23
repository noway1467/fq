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
        private readonly Button pauseSelected = Theme.IconButton("pause", "暂停接收", null, false);
        private readonly Button resumeSelected = Theme.IconButton("play", "继续接收", null, false);
        private readonly Button deleteSelected = Theme.IconButton("trash", "删除文件", null, false);
        private bool deleteRecordsOnly;
        private readonly Button exitSelection = Theme.IconButton("close", "退出多选", null, false);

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
                if (deleteRecordsOnly) DeleteTaskRecords(null);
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
                if (e.Button == MouseButtons.Right && marked.Count == 0)
                {
                    list.SelectedIndex = index;
                    contextPoint = e.Location;
                    ShowActions();
                }
                if (e.Button != MouseButtons.Left || e.Clicks > 1) return;
                Item item = (Item)list.Items[index];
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

        private bool CanDeleteTask(Item item)
        {
            return !item.Record.Outgoing && IncomingBatchState.WasStored(item.State)
                && item.State != IncomingBatchState.Deleted && !item.LocalMissing
                && !String.IsNullOrEmpty(item.File.LocalPath) && !main.ReceivingTask(item.Record, item.File.Id);
        }

        private bool CanDeleteRecord(Item item)
        {
            if (item.Record.Outgoing)
                return item.LocalMissing && item.State == "对方已校验保存" && !main.CanCancelTransfer(item.Record, item.File.Id);
            return item.State == IncomingBatchState.Deleted && !main.ReceivingTask(item.Record, item.File.Id);
        }

        private static bool StillMissing(string path)
        {
            if (String.IsNullOrEmpty(path)) return true;
            // File.Exists 也会把失去访问权限和目录断开报告为 false。
            try { File.GetAttributes(path); }
            catch (IOException error)
            {
                if (!(error is FileNotFoundException || error is DirectoryNotFoundException)) return false;
                // 子目录可随文件一起删除；卷或共享根不可访问时仍保留记录，等待存储恢复。
                return Directory.Exists(Path.GetPathRoot(path));
            }
            catch (UnauthorizedAccessException) { return false; }
            catch (System.Security.SecurityException) { return false; }
            return false;
        }

        private void DeleteTaskRecords(Item single)
        {
            if (batchOperationPending || taskOperationPending) return;
            int generation = batchGeneration;
            var selection = single == null ? SelectedTasks() : new[] { single };
            var missing = selection.Where(CanDeleteRecord).ToArray();
            var reviewed = missing.ToDictionary(item => item.Key, item => item.File.LocalPath);
            if (reviewed.Count == 0) return;
            string title = "删除 " + reviewed.Count + " 条附件记录？";
            string scope = single == null ? "" : single.File.Name + "\n";
            if (selection.Length > reviewed.Count)
                scope = "已选 " + selection.Length + " 项，跳过 " + (selection.Length - reviewed.Count) + " 项。\n";
            bool guestOnly = missing.All(item => item.Record.PeerId == "browser-guests");
            string detail = scope + (guestOnly ? "仅删除本机记录，无法撤销。" : "同时从本机聊天中移除，无法撤销。");
            using (var confirm = new ConfirmDialog(title, detail, "删除记录", true))
                if (confirm.ShowOnOwnerScreen(this) != DialogResult.OK) return;
            if (IsDisposed || generation != batchGeneration) return;

            batchOperationPending = true;
            try
            {
                RefreshRows();
                var targets = new Dictionary<ChatRecord, List<int>>();
                foreach (Item item in list.Items)
                {
                    string path;
                    if (!reviewed.TryGetValue(item.Key, out path) || single == null && !marked.Contains(item.Key)
                        || !CanDeleteRecord(item) || item.File.LocalPath != path || !StillMissing(path)) continue;
                    List<int> ids;
                    if (!targets.TryGetValue(item.Record, out ids)) targets.Add(item.Record, ids = new List<int>());
                    ids.Add(item.File.Id);
                }
                int deleted = main.DeleteMissingTransferRecords(targets);
                if (deleted == reviewed.Count)
                {
                    if (single == null) EndSelection();
                    main.FileReceiveStatus("已删除 " + deleted + " 项附件记录。");
                }
                else
                {
                    string reason = "已删除 " + deleted + " 项，跳过 " + (reviewed.Count - deleted) + " 项已变更的记录。";
                    using (var notice = new NoticeDialog("记录已变更", reason)) notice.ShowDialog(this);
                }
            }
            catch (Exception error)
            {
                using (var notice = new NoticeDialog("记录删除未完成", error.Message)) notice.ShowDialog(this);
            }
            finally
            {
                batchOperationPending = false;
                if (!IsDisposed) RefreshLocalFiles();
            }
        }

        private bool UpdateSelectionBar()
        {
            bool selecting = marked.Count > 0;
            action.Parent.Visible = !selecting;
            selectedCount.Parent.Visible = selecting;
            if (!selecting) return false;
            Item[] items = SelectedTasks();
            selectedCount.Text = "已选 " + items.Length + " 项";
            pauseSelected.Enabled = items.Any(item => CanChangeReceive(item, true));
            resumeSelected.Enabled = items.Any(item => CanChangeReceive(item, false));
            bool hasFiles = items.Any(CanDeleteTask);
            deleteRecordsOnly = !hasFiles && items.Any(CanDeleteRecord);
            deleteSelected.Enabled = hasFiles || deleteRecordsOnly;
            string label = deleteRecordsOnly ? "删除记录" : "删除文件";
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
            string message = "已选 " + marked.Count + " 项，将删除其中 " + reviewed.Count + " 个已保存的接收文件。"
                + "\n聊天记录保留，此操作无法撤销。";
            if (targets.Any(item => item.Record.PeerId == "browser-guests"))
                message += "\n浏览器访客的文件删除后无法重新接收。";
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
