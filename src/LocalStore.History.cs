using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        internal void DeleteReceivedFile(ChatRecord record, string path, bool removeFromDisk = true, int? retryFileId = null)
        {
            lock (gate)
            {
                if (record.Outgoing || String.IsNullOrEmpty(path) || !Path.IsPathRooted(path))
                {
                    throw new IOException("只能删除这条消息中已接收的本机文件。");
                }
                // 登记路径是真实文件名，不能像接收目录设置那样展开 %OS% 之类的环境变量。
                string fullPath = Path.GetFullPath(path);
                string[] registered = ReceivedPaths(record);
                if (!registered.Any(p => SameReceivedPath(p, fullPath)))
                    throw new IOException("只能删除这条消息中已接收的本机文件。");
                if (Directory.Exists(fullPath)) throw new IOException("不能通过附件入口删除文件夹。");
                RecoverReceivedDeletion(selectedPath: fullPath);
                if (pendingDeletions.Values.Any(item => SameReceivedPath(item.Path, fullPath)))
                    throw new IOException("此附件的保存记录仍待恢复，请检查目录连接和写入权限后重试。");
                LoadReceivedFiles();
                var remaining = registered.Where(p => !SameReceivedPath(p, fullPath)).ToArray();
                ChatRecord next = record.Snapshot();
                MarkReceivedFileDeleted(next, fullPath, remaining, retryFileId);
                CommitReceivedDeletion(record, next, fullPath, removeFromDisk);
                MarkReceivedFileDeleted(record, fullPath, remaining, retryFileId);
            }
        }

        private static string[] ReceivedPaths(ChatRecord record)
        {
            return record.GetLocalFiles().Concat((record.Transfers ?? new FileTransferState[0])
                .Select(f => f.LocalPath).Where(p => !String.IsNullOrEmpty(p)))
                .Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        }

        private static bool SameReceivedPath(string path, string fullPath)
        {
            return !String.IsNullOrEmpty(path) && Path.IsPathRooted(path) &&
                String.Equals(Path.GetFullPath(path), fullPath, StringComparison.OrdinalIgnoreCase);
        }

        private static void MarkReceivedFileDeleted(ChatRecord record, string path, string[] remaining, int? retryFileId)
        {
            record.LocalFiles = remaining;
            foreach (var file in record.Transfers ?? new FileTransferState[0])
            {
                if (!SameReceivedPath(file.LocalPath, path)) continue;
                if (file.Id == retryFileId) file.SavedBefore = true;
                MarkFileDeleted(file);
            }
            if ((record.Transfers == null || record.Transfers.Length == 0) && remaining.Length == 0)
            {
                record.HasAttachments = true;
                record.State = "本机文件已删除";
            }
        }

        private static void MarkFileDeleted(FileTransferState file)
        {
            file.LocalPath = null;
            file.Status = IncomingBatchState.Deleted;
            file.Percent = 0;
            file.BytesPerSecond = 0;
            file.Error = null;
            file.MarkCurrent();
        }

        internal ReceivedFilesDeletionResult DeleteReceivedFiles(
            IEnumerable<ChatRecord> selected,
            bool apply = true,
            Func<ChatRecord, FileTransferState, bool> inUse = null,
            bool registeredOnly = false,
            Dictionary<string, bool> reviewedPaths = null)
        {
            var result = new ReceivedFilesDeletionResult();
            var handledPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var handledRecords = new HashSet<string>(StringComparer.Ordinal);
            ChatRecord[] records = selected.Where(r => r.HasReceivedAttachments).ToArray();
            var busyFiles = new HashSet<FileTransferState>(
                records.SelectMany(record =>
                    (record.Transfers ?? new FileTransferState[0])
                        .Where(file => inUse != null && inUse(record, file))));
            // 同一路径可能出现在多条历史里；必须先保护所有活跃文件，再逐条删除。
            var busyPaths = new HashSet<string>(
                busyFiles
                    .Where(file => !String.IsNullOrEmpty(file.LocalPath))
                    .Select(file => Path.GetFullPath(file.LocalPath)),
                StringComparer.OrdinalIgnoreCase);

            lock (gate)
            {
                foreach (ChatRecord record in records)
                {
                    if (!handledRecords.Add(record.PeerId + "/" + record.Packet)) continue;
                    result.SkippedBusyCount += (record.Transfers ?? new FileTransferState[0])
                        .Where(busyFiles.Contains)
                        .Select(file => file.Id)
                        .Distinct()
                        .Count();
                    // 保留删除前的附件快照；单文件删除会同步改写同路径附件，不能据改写后的状态重复计数。
                    var files = (record.Transfers ?? new FileTransferState[0])
                        .Select(f => Tuple.Create(f, f.LocalPath, f.Status))
                        .ToArray();
                    string[] paths = record.GetLocalFiles()
                        .Concat(files.Select(f => f.Item2).Where(p => !String.IsNullOrEmpty(p)))
                        .Distinct(StringComparer.OrdinalIgnoreCase)
                        .ToArray();
                    var recordPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                    foreach (string path in paths)
                    {
                        // 单个文件被占用或路径失效只记失败，同批其余文件继续处理。
                        string fullPath = null;
                        bool exists = false;
                        try
                        {
                            if (!Path.IsPathRooted(path))
                            {
                                throw new IOException("已登记的接收文件路径无效，未删除该文件。");
                            }
                            fullPath = Path.GetFullPath(path);
                            if (!recordPaths.Add(fullPath)) continue;
                            if (busyPaths.Contains(fullPath)) continue;
                            bool existedAtPreview = false;
                            if (apply && reviewedPaths != null &&
                                !reviewedPaths.TryGetValue(fullPath, out existedAtPreview))
                            {
                                continue;
                            }
                            try
                            {
                                if ((File.GetAttributes(fullPath) & FileAttributes.Directory) != 0)
                                {
                                    throw new IOException("不能通过附件入口删除文件夹。");
                                }
                                exists = true;
                            }
                            catch (FileNotFoundException) { }
                            catch (DirectoryNotFoundException) { }
                            catch (DriveNotFoundException) { }
                            if (apply && reviewedPaths != null && !existedAtPreview && exists)
                            {
                                throw new IOException("确认前此路径没有文件，现有文件已保留。");
                            }
                            if (registeredOnly && exists) ValidateReceivedFile(fullPath);
                            if (apply) DeleteReceivedFile(record, fullPath, exists);
                            else if (reviewedPaths != null) reviewedPaths[fullPath] = exists;
                        }
                        catch (Exception error)
                        {
                            if (!(error is IOException || error is UnauthorizedAccessException ||
                                error is ArgumentException || error is NotSupportedException ||
                                error is System.Security.SecurityException))
                            {
                                throw;
                            }
                            if (handledPaths.Add(fullPath ?? path))
                            {
                                result.FailedCount++;
                                if (result.FirstError == null)
                                {
                                    string trimmed = path.TrimEnd(
                                        Path.DirectorySeparatorChar,
                                        Path.AltDirectorySeparatorChar);
                                    int sep = trimmed.LastIndexOfAny(new[]
                                    {
                                        Path.DirectorySeparatorChar,
                                        Path.AltDirectorySeparatorChar
                                    });
                                    string label = sep >= 0 ? trimmed.Substring(sep + 1) : trimmed;
                                    result.FirstError = label + " — " + error.Message;
                                }
                            }
                            continue;
                        }
                        if (handledPaths.Add(fullPath))
                        {
                            if (exists) result.DeletedCount++;
                            else result.SkippedDeletedCount++;
                        }
                    }
                    var corrections = new List<FileTransferState>();
                    bool correctLegacy = false;
                    var unlinked = files
                        .Where(f => String.IsNullOrEmpty(f.Item2) && !busyFiles.Contains(f.Item1))
                        .GroupBy(f => f.Item1.Id)
                        .Select(g => g.First());
                    foreach (var entry in unlinked)
                    {
                        FileTransferState file = entry.Item1;
                        if (entry.Item3 == "已保存" || entry.Item3 == "本机文件已删除")
                        {
                            result.SkippedDeletedCount++;
                            if (apply && (file.Status != "本机文件已删除" || file.Percent != 0 ||
                                file.BytesPerSecond != 0 || file.Error != null))
                            {
                                corrections.Add(file);
                            }
                        }
                        else
                        {
                            result.UnreceivedCount++;
                        }
                    }
                    if (files.Length == 0 && paths.Length == 0)
                    {
                        int count = Math.Max(1, (record.AttachmentNames ?? new string[0]).Length);
                        if (record.State == "已保存" || record.State == "本机文件已删除")
                        {
                            result.SkippedDeletedCount += count;
                            correctLegacy = apply && record.State != IncomingBatchState.Deleted;
                        }
                        else
                        {
                            result.UnreceivedCount += count;
                        }
                    }
                    if (correctLegacy || corrections.Count != 0)
                    {
                        var next = record.Snapshot();
                        foreach (var file in corrections) MarkFileDeleted(next.Transfers[Array.IndexOf(record.Transfers, file)]);
                        if (correctLegacy)
                        {
                            next.LocalFiles = new string[0];
                            next.State = IncomingBatchState.Deleted;
                        }
                        if (!next.Deleted) Append(next);
                        foreach (var file in corrections) MarkFileDeleted(file);
                        record.LocalFiles = next.LocalFiles;
                        record.State = next.State;
                    }
                }
            }
            return result;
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
                if (next == null) next = new Dictionary<string, ReceivedFileRegistration>(receivedFiles, receivedFiles.Comparer);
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

        private HashSet<string> CancellationSnapshot()
        {
            if (cancellationKeys == null) IncomingCancellations();
            return cancellationKeys;
        }

        // 锁内读取实时待确认表；归档的两遍扫描均使用打开文件时的快照。
        // 返回 true 表示聊天页需要把上次退出遗留的等待态写回。
        private bool HydrateRecord(ChatRecord record, HashSet<string> canceled = null, HashSet<string> pending = null)
        {
            if (record.Time.Kind == DateTimeKind.Utc) record.Time = record.Time.ToLocalTime();
            ApplyIncomingCancellations(record, canceled);
            if (!record.Outgoing || record.State != "等待确认") return false;
            string key = record.PeerId + "/" + record.Packet;
            if (pending != null ? pending.Contains(key) : activePending.ContainsKey(key)) return false;
            record.State = "上次退出，未确认送达";
            return true;
        }

        private static bool IsLegacySavedNotice(ChatRecord record)
        {
            return !record.Outgoing &&
                record.Sender == "文件" &&
                record.State == "已保存" &&
                (record.Text ?? "").StartsWith("已保存：", StringComparison.Ordinal);
        }

        private List<ChatRecord> ReadReceivedHistory(string path, bool hydrate)
        {
            var latest = new Dictionary<string, ChatRecord>();
            foreach (string line in File.ReadLines(path, Encoding.UTF8))
            {
                ChatRecord record;
                try { record = json.Deserialize<ChatRecord>(line); }
                catch (ArgumentException) { continue; }
                catch (InvalidOperationException) { continue; }
                if (record == null || record.Outgoing || String.IsNullOrEmpty(record.PeerId) ||
                    !String.Equals(HistoryPath(record.PeerId), path, StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }
                latest[record.PeerId + "/" + record.Packet] = record;
            }
            var records = latest.Values.Where(r => !r.Deleted && r.HasReceivedAttachments).ToList();
            if (hydrate)
            {
                foreach (ChatRecord record in records) HydrateRecord(record);
            }
            return records;
        }

        internal ChatRecord[] ReceivedFileRecords()
        {
            lock (gate)
            {
                RecoverReceivedDeletion();
                LoadReceivedFiles();
                // 只读取本程序的历史登记；绝不扫描默认或自定义接收目录。
                var records = Directory.EnumerateFiles(HistoryRoot, "history-*.jsonl")
                    .SelectMany(path => ReadReceivedHistory(path, true))
                    .ToList();
                foreach (ChatRecord record in records) RegisterReceivedFiles(record);
                var known = new HashSet<string>(records.Select(r => r.PeerId + "/" + r.Packet));
                var orphanGroups = receivedFiles.Values
                    .GroupBy(f => f.PeerId + "/" + f.Packet)
                    .Where(g => !known.Contains(g.Key));
                foreach (var group in orphanGroups)
                {
                    records.Add(new ChatRecord
                    {
                        PeerId = group.First().PeerId,
                        Packet = group.First().Packet,
                        Deleted = true,
                        HasAttachments = true,
                        State = "已保存",
                        LocalFiles = group.Select(f => f.Path).ToArray()
                    });
                }
                return records.ToArray();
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

        private static string RecordKey(ChatRecord record)
        {
            return record.Outgoing + ":" + record.Packet;
        }

        private HashSet<string> DeletedKeys(string peerId)
        {
            HashSet<string> keys;
            if (deletedRecords.TryGetValue(peerId, out keys)) return keys;
            keys = new HashSet<string>();
            string path = HistoryPath(peerId);
            if (File.Exists(path))
            {
                foreach (string line in File.ReadLines(path, Encoding.UTF8))
                {
                    if (!line.Contains("\"Deleted\":true")) continue;
                    try
                    {
                        ChatRecord item = json.Deserialize<ChatRecord>(line);
                        if (item != null && item.PeerId == peerId && item.Deleted)
                        {
                            keys.Add(RecordKey(item));
                        }
                    }
                    catch (ArgumentException) { }
                    catch (InvalidOperationException) { }
                }
            }
            if (deletedRecords.Count >= 32) deletedRecords.Clear();
            deletedRecords[peerId] = keys;
            return keys;
        }

        internal List<ChatRecord> IncomingAttachments(string peerId, long? packet = null)
        {
            return AttachmentHistory(peerId, packet, true);
        }

        internal List<ChatRecord> AttachmentHistory(
            string peerId,
            long? packet = null,
            bool incomingOnly = false,
            bool includeUnconfirmed = false)
        {
            lock (gate)
            {
                string path = HistoryPath(peerId);
                var records = new Dictionary<string, ChatRecord>();
                if (!File.Exists(path)) return records.Values.ToList();
                HashSet<string> deleted = DeletedKeys(peerId);
                // 清空与后台取消必须覆盖全部历史，不能沿用聊天页的尾部读取上限。
                foreach (string line in File.ReadLines(path, Encoding.UTF8))
                {
                    try
                    {
                        ChatRecord record = json.Deserialize<ChatRecord>(line);
                        if (record == null || record.PeerId != peerId ||
                            incomingOnly && record.Outgoing ||
                            packet.HasValue && record.Packet != packet.Value)
                        {
                            continue;
                        }
                        if (record.Deleted || deleted.Contains(RecordKey(record)))
                        {
                            records.Remove(RecordKey(record));
                            continue;
                        }
                        if (record.Transfers != null && record.Transfers.Length > 0 ||
                            includeUnconfirmed && record.Outgoing)
                        {
                            records[RecordKey(record)] = record;
                        }
                        else
                        {
                            records.Remove(RecordKey(record));
                        }
                    }
                    catch (ArgumentException) { }
                    catch (InvalidOperationException) { }
                }
                foreach (ChatRecord record in records.Values) HydrateRecord(record);
                return records.Values
                    .Where(record => record.Transfers != null && record.Transfers.Length > 0 ||
                        includeUnconfirmed && record.Outgoing)
                    .ToList();
            }
        }

        private sealed class RecentHistory
        {
            internal long Offset;
            internal readonly int Capacity;
            internal readonly LinkedList<ChatRecord> Rows = new LinkedList<ChatRecord>();
            private readonly Dictionary<string, LinkedListNode<ChatRecord>> latest =
                new Dictionary<string, LinkedListNode<ChatRecord>>();
            private readonly HashSet<long> olderIncoming = new HashSet<long>();
            private readonly HashSet<long> olderOutgoing = new HashSet<long>();

            internal RecentHistory(int capacity)
            {
                Capacity = capacity;
            }

            internal void Apply(ChatRecord item)
            {
                string key = RecordKey(item);
                LinkedListNode<ChatRecord> existing;
                if (latest.TryGetValue(key, out existing))
                {
                    existing.Value = item;
                    return;
                }
                // 首次出现决定显示位置。旧回执只能更新原气泡，已滑出最近页的编号不能重新入列。
                if ((item.Outgoing ? olderOutgoing : olderIncoming).Contains(item.Packet)) return;
                latest.Add(key, Rows.AddLast(item));
                if (Rows.Count <= Capacity) return;
                ChatRecord oldest = Rows.First.Value;
                (oldest.Outgoing ? olderOutgoing : olderIncoming).Add(oldest.Packet);
                latest.Remove(RecordKey(oldest));
                Rows.RemoveFirst();
            }
        }

        public List<ChatRecord> History(string peerId, int limit)
        {
            lock (gate)
            {
                RecoverReceivedDeletion(peerId);
                if (limit < 1 || limit > 10000) throw new ArgumentOutOfRangeException("limit");
                string path = HistoryPath(peerId);
                if (!File.Exists(path)) return new List<ChatRecord>();
                HashSet<string> deleted = DeletedKeys(peerId);
                RecentHistory history;
                using (var stream = new FileStream(
                    path,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite))
                using (var reader = new StreamReader(stream, Encoding.UTF8))
                {
                    bool large = stream.Length > 4 * 1024 * 1024;
                    if (!large || !largeHistories.TryGetValue(peerId, out history) ||
                        history.Offset > stream.Length || history.Capacity < limit)
                    {
                        history = new RecentHistory(large ? Math.Max(500, limit) : limit);
                    }
                    // 大历史首次建索引，以后只读新追加的快照。正文仅保留最近页，较早消息只保留编号。
                    stream.Position = history.Offset;
                    string line;
                    int lines = 0;
                    while ((line = reader.ReadLine()) != null)
                    {
                        lines++;
                        try
                        {
                            ChatRecord item = json.Deserialize<ChatRecord>(line);
                            if (item == null || item.PeerId != peerId || item.Text == null ||
                                item.Deleted || deleted.Contains(RecordKey(item)))
                            {
                                continue;
                            }
                            history.Apply(item);
                        }
                        catch (ArgumentException) { }
                        catch (InvalidOperationException) { }
                    }
                    history.Offset = stream.Position;
                    ScheduleHistoryCompaction(peerId, stream.Length, lines);
                    if (large)
                    {
                        if (largeHistories.Count >= 4 && !largeHistories.ContainsKey(peerId))
                        {
                            largeHistories.Remove(largeHistories.Keys.First());
                        }
                        largeHistories[peerId] = history;
                    }
                }
                var result = history.Rows
                    .Skip(Math.Max(0, history.Rows.Count - limit))
                    .Select(item => item.Snapshot())
                    .ToList();
                // 只恢复不属于当前进程的等待记录；仍在重试的消息不能被误判为失败。
                foreach (ChatRecord record in result)
                {
                    if (HydrateRecord(record)) Append(record);
                }
                // 旧版本同时存了邀请和独立完成行。仅在原邀请已持有同一路径时隐藏冗余行；不删原始历史。
                var attached = new HashSet<string>(
                    result
                        .Where(r => !r.Outgoing && r.Sender != "文件")
                        .SelectMany(r => r.GetLocalFiles()),
                    StringComparer.OrdinalIgnoreCase);
                return result
                    .Where(r => !IsLegacySavedNotice(r) ||
                        r.GetLocalFiles().Length == 0 ||
                        !r.GetLocalFiles().All(attached.Contains))
                    .ToList();
            }
        }

        private sealed class ArchiveEntry
        {
            internal long Line;
            internal bool Matches;
            internal bool SavedNotice;
            internal string[] Paths;
        }

        private sealed class ArchiveStream : FileStream
        {
            private readonly long end;

            internal ArchiveStream(string path)
                : base(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete)
            {
                end = Length;
            }

            public override int Read(byte[] buffer, int offset, int count)
            {
                return base.Read(buffer, offset, (int)Math.Min(count, Math.Max(0, end - Position)));
            }
        }

        internal bool LargeHistory(string peerId)
        {
            var file = new FileInfo(HistoryPath(peerId));
            return file.Exists && file.Length > 256 * 1024;
        }

        internal sealed class ArchivePage
        {
            internal const int Size = 100;
            internal readonly List<ChatRecord> Records = new List<ChatRecord>();
            internal int Total;
            internal int Page;
            internal bool HasNewer;
        }

        internal ArchivePage ReadArchive(
            string peerId,
            string query,
            int page,
            ChatRecord target,
            CancellationToken cancel,
            Func<ChatRecord, bool> filter = null)
        {
            var result = new ArchivePage();
            FileStream stream;
            HashSet<string> canceled;
            HashSet<string> pending;
            lock (gate)
            {
                RecoverReceivedDeletion(peerId);
                string path = HistoryPath(peerId);
                if (!File.Exists(path)) return result;
                canceled = CancellationSnapshot();
                pending = new HashSet<string>(activePending.Keys, StringComparer.Ordinal);
                stream = new ArchiveStream(path);
            }
            using (stream)
            using (var reader = new StreamReader(stream, Encoding.UTF8))
            {
                var parser = new JavaScriptSerializer { MaxJsonLength = 16 * 1024 * 1024 };
                var order = new List<ArchiveEntry>();
                var index = new Dictionary<string, ArchiveEntry>(StringComparer.Ordinal);
                string line;
                long number = 0;
                while ((line = reader.ReadLine()) != null)
                {
                    cancel.ThrowIfCancellationRequested();
                    number++;
                    ChatRecord record;
                    try { record = parser.Deserialize<ChatRecord>(line); }
                    catch (ArgumentException) { continue; }
                    catch (InvalidOperationException) { continue; }
                    if (record == null || record.PeerId != peerId || record.Text == null) continue;
                    string key = RecordKey(record);
                    ArchiveEntry entry;
                    if (!index.TryGetValue(key, out entry))
                    {
                        entry = new ArchiveEntry();
                        index.Add(key, entry);
                        order.Add(entry);
                    }
                    if (record.Deleted)
                    {
                        entry.Line = -1;
                        continue;
                    }
                    if (entry.Line < 0) continue;
                    entry.Line = number;
                    bool textMatched = query.Length == 0 ||
                        record.Text.IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0 ||
                        (record.Transfers ?? new FileTransferState[0]).Any(file =>
                            (file.Name ?? "").IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0);
                    if (textMatched && filter != null) HydrateRecord(record, canceled, pending);
                    entry.Matches = textMatched && (filter == null || filter(record));
                    entry.Paths = record.Outgoing ? null : record.GetLocalFiles();
                    entry.SavedNotice = IsLegacySavedNotice(record);
                }
                var attached = new HashSet<string>(
                    order
                        .Where(entry => entry.Line > 0 && !entry.SavedNotice && entry.Paths != null)
                        .SelectMany(entry => entry.Paths),
                    StringComparer.OrdinalIgnoreCase);
                order.RemoveAll(entry => entry.Line < 0 || !entry.Matches ||
                    entry.SavedNotice && entry.Paths != null && entry.Paths.Length > 0 &&
                    entry.Paths.All(attached.Contains));
                result.Total = order.Count;
                if (order.Count == 0) return result;
                const int pageSize = ArchivePage.Size;
                result.Page = Math.Min(page, (order.Count - 1) / pageSize);
                int end = order.Count - result.Page * pageSize;
                int start = Math.Max(0, end - pageSize);
                if (target != null)
                {
                    ArchiveEntry anchor;
                    if (!index.TryGetValue(RecordKey(target), out anchor)) return result;
                    int position = order.IndexOf(anchor);
                    if (position < 0) return result;
                    if (position >= order.Count - 500)
                    {
                        start = Math.Max(0, order.Count - 500);
                        end = order.Count;
                    }
                    else
                    {
                        start = Math.Max(0, position - 75);
                        end = Math.Min(order.Count, start + 150);
                    }
                }
                result.HasNewer = end < order.Count;
                var slots = new Dictionary<long, int>();
                for (int position = start; position < end; position++)
                {
                    slots.Add(order[position].Line, position - start);
                    result.Records.Add(null);
                }
                reader.DiscardBufferedData();
                stream.Position = 0;
                number = 0;
                while (slots.Count > 0 && (line = reader.ReadLine()) != null)
                {
                    cancel.ThrowIfCancellationRequested();
                    int slot;
                    if (!slots.TryGetValue(++number, out slot)) continue;
                    ChatRecord record = parser.Deserialize<ChatRecord>(line);
                    HydrateRecord(record, canceled, pending);
                    result.Records[slot] = record;
                    slots.Remove(number);
                }
                if (slots.Count != 0) throw new IOException("聊天记录已更改，请重新搜索。");
            }
            return result;
        }
    }
}
