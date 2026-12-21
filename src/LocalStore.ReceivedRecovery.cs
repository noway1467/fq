using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.CompilerServices;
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
            // 同批其余附件的取消可能还只在取消表中，恢复路径重算汇总前先合并。
            HydrateRecord(latest);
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

        private void LoadReceivedFiles()
        {
            if (receivedFiles != null) return;
            string path = Path.Combine(Root, "received-files.json");
            var loaded = new Dictionary<string, ReceivedFileRegistration>(StringComparer.OrdinalIgnoreCase);
            if (File.Exists(path))
            {
                ReceivedFileRegistration[] entries;
                try
                {
                    entries = json.Deserialize<ReceivedFileRegistration[]>(
                        File.ReadAllText(path, Encoding.UTF8));
                }
                catch (Exception error)
                {
                    if (!(error is ArgumentException || error is InvalidOperationException)) throw;
                    throw new IOException("接收文件登记无法读取，原记录已保留，未清理文件。", error);
                }
                if (entries == null) throw new IOException("接收文件登记为空或损坏，未清理文件。");
                foreach (ReceivedFileRegistration entry in entries)
                {
                    if (entry == null || String.IsNullOrEmpty(entry.Path) ||
                        !Path.IsPathRooted(entry.Path) || String.IsNullOrEmpty(entry.PeerId))
                    {
                        throw new IOException("接收文件登记无效，原记录已保留，未清理文件。");
                    }
                    loaded[Path.GetFullPath(entry.Path)] = entry;
                }
            }
            receivedFiles = loaded;
        }

        private void SaveReceivedFiles(Dictionary<string, ReceivedFileRegistration> next)
        {
            string serialized = json.Serialize(next.Values.ToArray());
            SecureIdentity.AtomicBytes(
                Path.Combine(Root, "received-files.json"),
                Encoding.UTF8.GetBytes(serialized));
            receivedFiles = next;
        }

        private void RegisterReceivedFiles(ChatRecord record)
        {
            if (record.Outgoing || record.Deleted || !record.HasReceivedAttachments) return;
            string[] paths = record.GetLocalFiles()
                .Concat((record.Transfers ?? new FileTransferState[0])
                    .Where(f => f.Status == "已保存" && !String.IsNullOrEmpty(f.LocalPath))
                    .Select(f => f.LocalPath))
                .Distinct(StringComparer.OrdinalIgnoreCase)
                .ToArray();
            if (paths.Length == 0) return;
            LoadReceivedFiles();
            Dictionary<string, ReceivedFileRegistration> next = null;
            foreach (string path in paths)
            {
                if (!Path.IsPathRooted(path)) continue;
                string fullPath = Path.GetFullPath(path);
                if ((next ?? receivedFiles).ContainsKey(fullPath) || !File.Exists(fullPath)) continue;
                var info = new FileInfo(fullPath);
                FileTransferState transfer = (record.Transfers ?? new FileTransferState[0])
                    .FirstOrDefault(f =>
                        String.Equals(f.LocalPath, path, StringComparison.OrdinalIgnoreCase));
                // 升级导入旧记录时，长度已不符的同名文件不能认作原接收文件。
                if (transfer != null && transfer.Size != info.Length) continue;
                if (next == null)
                {
                    next = new Dictionary<string, ReceivedFileRegistration>(
                        receivedFiles, receivedFiles.Comparer);
                }
                next.Add(fullPath, new ReceivedFileRegistration
                {
                    Path = fullPath,
                    PeerId = record.PeerId,
                    Packet = record.Packet,
                    Length = info.Length,
                    WriteUtcTicks = info.LastWriteTimeUtc.Ticks
                });
            }
            if (next != null) SaveReceivedFiles(next);
        }

        internal sealed class TransferFileVersion
        {
            internal FileStamp Stamp;
            internal long ChangeTime;

            internal bool Matches(TransferFileVersion other)
            {
                return other != null && Stamp.Same(other.Stamp) && ChangeTime == other.ChangeTime;
            }
        }

        // 重试不能把刚发现的替换件当成原件。登记被新接收取代后，旧核验结果随之失效。
        private readonly ConditionalWeakTable<ReceivedFileRegistration, TransferFileVersion> reviewedTransfers =
            new ConditionalWeakTable<ReceivedFileRegistration, TransferFileVersion>();

        internal static TransferFileVersion ReviewTransferFile(string path)
        {
            if (path == null) return null;
            try
            {
                if (ReceiveStorage.LinkedDirectory(Path.GetDirectoryName(path)) ||
                    (File.GetAttributes(path) & (FileAttributes.Directory | FileAttributes.ReparsePoint)) != 0) return null;
                using (var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                {
                    var version = new TransferFileVersion();
                    if (FileStamp.Read(file, out version.Stamp, out version.ChangeTime)) return version;
                }
            }
            // 确认前无法核对的条目只允许订正已缺失记录，不能删除后来出现的文件。
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
            return null;
        }

        internal bool DeleteRegisteredTransfer(ChatRecord record, string path, TransferFileVersion reviewed)
        {
            lock (gate)
            {
                LoadReceivedFiles();
                ReceivedFileRegistration registration;
                if (!receivedFiles.TryGetValue(path, out registration))
                    throw new IOException("未找到可靠的接收文件登记，已保留。");
                if (registration.PeerId != record.PeerId || registration.Packet != record.Packet)
                    throw new IOException("文件登记已变更，已保留。");
                try { ValidateReceivedFile(path); }
                catch (FileNotFoundException)
                {
                    string parent = Path.GetDirectoryName(path);
                    if (!Directory.Exists(parent) || ReceiveStorage.LinkedDirectory(parent)) throw;
                    DeleteReceivedFile(record, path, false);
                    return false;
                }
                if (reviewed == null) throw new IOException("选择时无法核对文件，请检查文件占用和读取权限后重试。");
                TransferFileVersion original = reviewedTransfers.GetValue(registration, entry => reviewed);
                if (!original.Matches(reviewed) || !reviewed.Matches(ReviewTransferFile(path)))
                    throw new IOException("文件已变更或无法核对，已保留。");
                DeleteReceivedFile(record, path);
                return true;
            }
        }

        private void ValidateReceivedFile(string path)
        {
            LoadReceivedFiles();
            ReceivedFileRegistration entry;
            if (!receivedFiles.TryGetValue(path, out entry))
            {
                throw new IOException("未找到可靠的接收文件登记，已保留。");
            }
            if (ReceiveStorage.LinkedDirectory(Path.GetDirectoryName(path)) ||
                (File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
            {
                throw new IOException("保存路径已变为链接，已保留。");
            }
            var info = new FileInfo(path);
            if (info.Length != entry.Length || info.LastWriteTimeUtc.Ticks != entry.WriteUtcTicks)
            {
                throw new IOException("文件在接收后已被修改或替换，已保留。");
            }
        }
    }
}
