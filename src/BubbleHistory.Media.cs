using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class BubbleHistory
    {
        private bool IsMissing(string path)
        {
            string full = MainForm.NormalizeLocalPath(path);
            return full != null && (missingPaths.Contains(full) || IsPathMissing != null && IsPathMissing(full));
        }
        internal string EffectiveStatus(ChatRecord record, FileTransferState file)
        {
            string status = file.DisplayStatus() ?? "等待接收";
            if (!String.IsNullOrEmpty(file.LocalPath) && IsMissing(file.LocalPath))
            {
                if (!record.Outgoing && !FileTransferState.ActiveStage(status)) return "本机文件已删除";
                if (record.Outgoing && !FileTransferState.OutgoingEnded(file.Status)
                    && !FileTransferState.MovingBytes(status) && !FileTransferState.Finishing(status))
                    return "文件已删除或不可用";
            }
            return status;
        }
        internal int EffectivePercent(ChatRecord record, FileTransferState file)
        {
            string status = EffectiveStatus(record, file);
            return status == "本机文件已删除" || status == "文件已删除或不可用" ? 0 : file.DisplayPercent;
        }
        internal string BatchSummary(ChatRecord record)
        {
            int received = 0, kept = 0, refused = 0, canceled = 0, changed = 0;
            double total = 0, done = 0;
            foreach (var file in record.Transfers)
            {
                string status = EffectiveStatus(record, file);
                bool complete = record.Outgoing ? status == "对方已校验保存" : IncomingBatchState.WasStored(status);
                if (complete)
                {
                    received++;
                    if (status != IncomingBatchState.Deleted) kept++;
                }
                else if (status == IncomingBatchState.Refused || status == "对方已拒绝") refused++;
                else if (status == IncomingBatchState.Canceled || status == "已取消发送") canceled++;
                else if (status == "原附件已改变") changed++;
                double size = Math.Max(1, file.Size);
                total += size;
                done += size * (complete ? 100 : file.DisplayPercent) / 100.0;
            }
            int count = record.Transfers.Length;
            string label = (record.Outgoing ? "对方已保存 " : "已接收 ") + received + " / " + count;
            if (received + refused + canceled + changed < count)
                label = "总进度 " + (int)(done * 100 / total) + "% · " + label;
            if (kept < received) label += " · 本机保留 " + kept;
            if (refused > 0) label += " · 拒绝 " + refused;
            if (canceled > 0) label += " · 取消 " + canceled;
            if (changed > 0) label += " · " + I18n.Tf("原附件已改变 {0}", changed);
            return label;
        }
        private bool HasAvailableLocalFile(ChatRecord record, FileTransferState file)
        {
            return !String.IsNullOrEmpty(file.LocalPath) && !IsMissing(file.LocalPath);
        }
        internal void NotifyLocalFilesChanged(IEnumerable<string> changedPaths = null)
        {
            var local = records.SelectMany(record => record.GetLocalFiles().Concat(
                (record.Transfers ?? new FileTransferState[0]).Select(file => file.LocalPath)))
                .Select(MainForm.NormalizeLocalPath);
            string[] changed = changedPaths == null ? local.Where(path => path != null).ToArray() : changedPaths.ToArray();
            var paths = new HashSet<string>(changed, StringComparer.OrdinalIgnoreCase);
            if (!local.Any(paths.Contains)) return;
            foreach (string path in changed)
                if (IsPathMissing != null && !IsPathMissing(path)) missingPaths.Remove(path);
            foreach (string path in previews.Keys.Where(path => paths.Contains(MainForm.NormalizeLocalPath(path))).ToArray())
            {
                Bitmap bitmap = previews[path];
                previews.Remove(path);
                if (bitmap != null) bitmap.Dispose();
                previewOrder.Remove(path);
            }
            foreach (string path in previewSizes.Keys.Where(path => paths.Contains(MainForm.NormalizeLocalPath(path))).ToArray())
                previewSizes.Remove(path);
            bool bottom = AtBottom(Dp(55));
            var anchor = bottom ? null : TopAnchor();
            Arrange();
            if (bottom) JumpTo(AutoScrollMinSize.Height);
            else Restore(anchor);
            Invalidate();
        }
        private void DetectMissingFile(ChatRecord record, string path)
        {
            string full = MainForm.NormalizeLocalPath(path);
            if (full == null) return;
            missingPaths.Add(full);
            if (MissingFileDetected != null) MissingFileDetected(record, path);
            NotifyLocalFilesChanged(new[] { full });
        }
        private void OpenLocalFile(ChatRecord record, string path, bool choose, bool reveal = false)
        {
            bool missing = reveal ? MediaPreview.RevealFileAndCheckMissing(this, path)
                : MediaPreview.OpenFileAndCheckMissing(this, path, choose);
            if (missing) DetectMissingFile(record, path);
        }
        private readonly HashSet<string> pending = new HashSet<string>();
        private readonly List<Tuple<Rectangle,string>> mediaHits = new List<Tuple<Rectangle,string>>();
        private int previewRequestEdge;
        private void LoadPreview(string path)
        {
            int edge = Math.Min(1536, Dp(320));
            if (previewRequestEdge != edge)
            {
                previewRequestEdge = edge;
                foreach (Bitmap previous in previews.Values) if (previous != null) previous.Dispose();
                previews.Clear();
                previewOrder.Clear();
            }
            if (previews.ContainsKey(path))
            {
                previewOrder.Remove(path);
                previewOrder.Add(path);
                return;
            }
            if (pending.Contains(path) || pending.Count >= 8) return;
            pending.Add(path);
            System.Threading.Tasks.Task.Run(() => MediaPreview.Thumbnail(path, edge, edge, true)).ContinueWith(task =>
            {
                Bitmap bitmap = task.Status == System.Threading.Tasks.TaskStatus.RanToCompletion ? task.Result : null;
                if (IsDisposed || !IsHandleCreated)
                {
                    if (bitmap != null) bitmap.Dispose();
                    return;
                }
                try
                {
                    BeginInvoke((MethodInvoker)delegate
                    {
                        pending.Remove(path);
                        if (IsDisposed || IsMissing(path) || edge != previewRequestEdge)
                        {
                            if (bitmap != null) bitmap.Dispose();
                            if (!IsDisposed) Invalidate();
                            return;
                        }
                        while (previews.Count >= 64)
                        {
                            string oldest = previewOrder[0];
                            previewOrder.Remove(oldest);
                            Bitmap retired = previews[oldest];
                            previews.Remove(oldest);
                            if (retired != null) retired.Dispose();
                        }
                        previews[path] = bitmap;
                        previewOrder.Remove(path);
                        previewOrder.Add(path);
                        Size previousSize;
                        if (bitmap == null || MediaPreview.Video(path)
                            || (previewSizes.TryGetValue(path, out previousSize) && previousSize == bitmap.Size))
                        {
                            Invalidate();
                            return;
                        }
                        // 淘汰位图不改变已测得的比例，避免旧消息在新预览就绪时突然变高。
                        if (previewSizes.Count >= 512 && !previewSizes.ContainsKey(path))
                            previewSizes.Remove(previewSizes.Keys.First(key => !previews.ContainsKey(key)));
                        previewSizes[path] = bitmap.Size;
                        // 同一路径可能出现在多条消息中。仅让这些气泡重新测量，其余沿用当前宽度下的布局。
                        bool changed = false;
                        foreach (ChatRecord record in records)
                        {
                            Measure cached;
                            if (!measures.TryGetValue(record, out cached) || Array.IndexOf(cached.MediaPaths, path) < 0) continue;
                            measures.Remove(record);
                            changed = true;
                        }
                        if (!changed)
                        {
                            Invalidate();
                            return;
                        }
                        bool bottom = AtBottom(Dp(55));
                        Tuple<ChatRecord, int> anchor = bottom ? null : TopAnchor();
                        Arrange(true);
                        if (bottom) OffsetScroll(MaxScroll + AutoScrollPosition.Y);
                        else Restore(anchor);
                        Invalidate();
                    });
                }
                catch (InvalidOperationException) { if (bitmap != null) bitmap.Dispose(); }
            });
        }
    }
}
