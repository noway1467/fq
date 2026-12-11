using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        private readonly Dictionary<string, ReceivedDeletion> pendingDeletions = new Dictionary<string, ReceivedDeletion>();
        internal event Action<ChatRecord, string> ReceivedFileRecovered;
        internal bool HasPendingReceivedDeletion { get { lock (gate) return pendingDeletions.Count != 0; } }

        private void LoadReceivedDeletionJournals()
        {
            // 同时识别旧版固定文件名。每次新删除有自己的日志，离线目录不会占用其他附件的提交位置。
            foreach (string journal in Directory.GetFiles(Root, "received-delete*.pending.json"))
            {
                var undo = json.Deserialize<ReceivedDeletion>(File.ReadAllText(journal, Encoding.UTF8));
                if (undo == null || undo.Original == null || undo.Original.Outgoing || !Path.IsPathRooted(undo.Path) ||
                    !ReceivedPaths(undo.Original).Any(p => SameReceivedPath(p, undo.Path)) ||
                    undo.Registration != null && !SameReceivedPath(undo.Registration.Path, undo.Path))
                    throw new IOException("接收文件删除恢复记录损坏，请保留资料目录以便恢复。");
                pendingDeletions.Add(journal, undo);
            }
            RecoverReceivedDeletion();
        }

        private void RetireDeletion(string journal)
        {
            File.Delete(journal);
            pendingDeletions.Remove(journal);
        }

        private enum OriginalFile { Unavailable, MissingOrReplaced, Present }

        private static OriginalFile CheckOriginalFile(ReceivedDeletion undo)
        {
            try
            {
                var info = new FileInfo(undo.Path);
                return info.Length == undo.Length && info.LastWriteTimeUtc.Ticks == undo.WriteUtcTicks
                    ? OriginalFile.Present : OriginalFile.MissingOrReplaced;
            }
            catch (FileNotFoundException)
            {
                return Directory.Exists(Path.GetDirectoryName(undo.Path)) ? OriginalFile.MissingOrReplaced : OriginalFile.Unavailable;
            }
            catch (IOException) { return OriginalFile.Unavailable; }
            catch (UnauthorizedAccessException) { return OriginalFile.Unavailable; }
        }

        // 目录可能在程序运行期间重新挂载。恢复不删除实物，也不以旧整条消息覆盖新进度。
        internal void RecoverReceivedDeletion(string peer = null, string selectedPath = null)
        {
            lock (gate)
            {
                if (pendingDeletions.Count == 0) return;
                foreach (var pair in pendingDeletions.ToArray())
                {
                    ReceivedDeletion undo = pair.Value;
                    if (peer != null && undo.Original.PeerId != peer || selectedPath != null && !SameReceivedPath(undo.Path, selectedPath))
                        continue;
                    OriginalFile state = CheckOriginalFile(undo);
                    if (state == OriginalFile.Unavailable) continue;
                    try
                    {
                        if (state == OriginalFile.Present)
                        {
                            LoadReceivedFiles();
                            ReceivedFileRegistration registered;
                            bool taken = receivedFiles.TryGetValue(undo.Path, out registered) &&
                                (registered.PeerId != undo.Original.PeerId || registered.Packet != undo.Original.Packet);
                            if (!taken)
                            {
                                if (undo.Registration != null && registered == null)
                                    SetReceivedRegistration(undo.Path, undo.Registration);
                                if (!undo.Original.Deleted) RestoreDeletionRecord(undo);
                            }
                        }
                        RetireDeletion(pair.Key);
                    }
                    catch (IOException error) { Warning = "附件记录暂未恢复，稍后将重试：" + error.Message; }
                    catch (UnauthorizedAccessException error) { Warning = "附件记录暂未恢复，请检查目录权限：" + error.Message; }
                }
            }
        }

        private void RestoreDeletionRecord(ReceivedDeletion undo)
        {
            if (DeletedKeys(undo.Original.PeerId).Contains(RecordKey(undo.Original))) return;
            string path = HistoryPath(undo.Original.PeerId);
            var latest = File.Exists(path)
                ? ReadReceivedHistory(path, false).FirstOrDefault(row => row.Packet == undo.Original.Packet) : null;
            if (latest == null) return;
            if (!RestoreReceivedPath(latest, undo.Original, undo.Path)) return;
            Append(latest);
            var notify = ReceivedFileRecovered;
            if (notify != null) notify(latest, undo.Path);
        }

        internal static bool RestoreReceivedPath(ChatRecord target, ChatRecord original, string path)
        {
            if (target.Deleted || target.State == IncomingBatchState.Imported) return false;
            bool changed = false;
            foreach (var source in original.Transfers ?? new FileTransferState[0])
            {
                if (!SameReceivedPath(source.LocalPath, path)) continue;
                var current = (target.Transfers ?? new FileTransferState[0]).FirstOrDefault(file => file.Id == source.Id);
                if (current == null || current.Status != IncomingBatchState.Deleted || !String.IsNullOrEmpty(current.LocalPath)) continue;
                current.LocalPath = path;
                current.SetReceiveStatus(IncomingBatchState.Saved, ReceiveRetry.Stopped);
                current.Percent = 100;
                current.MarkCurrent();
                changed = true;
            }
            if ((original.Transfers == null || original.Transfers.Length == 0)
                && original.GetLocalFiles().Any(p => SameReceivedPath(p, path))
                && !target.GetLocalFiles().Any(p => SameReceivedPath(p, path)))
            {
                if (target.State == IncomingBatchState.Deleted) target.State = original.State;
                changed = true;
            }
            if (changed) {
                target.LocalFiles = target.GetLocalFiles().Concat(new[] {path}).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                if (target.Transfers != null && target.Transfers.Length > 0)
                    target.State = ChatRecord.ReceivedBatchStatus(target.Transfers);
            }
            return changed;
        }
    }
}
