using System;
using System.Collections.Generic;
using System.Globalization;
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
        private readonly object gate = new object();
        public readonly string Root;
        private readonly JavaScriptSerializer json = new JavaScriptSerializer
        {
            MaxJsonLength = 16 * 1024 * 1024
        };
        private readonly Dictionary<string, ChatRecord> activePending =
            new Dictionary<string, ChatRecord>();
        private readonly Dictionary<string, HashSet<long>> incomingPackets =
            new Dictionary<string, HashSet<long>>();
        private readonly Dictionary<string, HashSet<string>> deletedRecords =
            new Dictionary<string, HashSet<string>>();
        private readonly Dictionary<string, Dictionary<string, HashSet<int>>> deletedAttachments =
            new Dictionary<string, Dictionary<string, HashSet<int>>>();
        private readonly Dictionary<string, RecentHistory> largeHistories =
            new Dictionary<string, RecentHistory>();
        private readonly Dictionary<string, Dictionary<string, ChatRecord>> replyTargets =
            new Dictionary<string, Dictionary<string, ChatRecord>>();
        private int replyRevision;
        private Dictionary<string, ReceivedFileRegistration> receivedFiles;
        private volatile bool preserveUnreadableSettings;
        public string Warning { get; private set; }

        public LocalStore(string root)
        {
            Root = Path.GetFullPath(root);
            Directory.CreateDirectory(Root);
            LoadHistoryDirectory();
            LoadReceivedDeletionJournals();
        }

        private sealed class ReceivedDeletion
        {
            public string Path { get; set; }
            public ChatRecord Original { get; set; }
            public ReceivedFileRegistration Registration { get; set; }
            public long Length { get; set; }
            public long WriteUtcTicks { get; set; }
        }

        private void SetReceivedRegistration(string path, ReceivedFileRegistration registration)
        {
            if (registration == null && !receivedFiles.ContainsKey(path)) return;
            var entries = new Dictionary<string, ReceivedFileRegistration>(receivedFiles, receivedFiles.Comparer);
            if (registration != null) entries[path] = registration;
            else entries.Remove(path);
            SaveReceivedFiles(entries);
        }

        private void CommitReceivedDeletion(ChatRecord original, ChatRecord next, string path, bool removeFromDisk)
        {
            bool missing = StorageProbe.FileMissing(path);
            if (!removeFromDisk && !missing)
                throw new IOException("此路径重新出现了文件，已保留，请刷新后重试。");
            removeFromDisk = removeFromDisk && !missing;
            string journal = Path.Combine(Root, "received-delete-" + Guid.NewGuid().ToString("N") + ".pending.json");
            ReceivedFileRegistration registration;
            receivedFiles.TryGetValue(path, out registration);
            ReceivedDeletion undo = null;
            // 文件仍在原处。中途退出时，用这份记录恢复文件的历史位置和原始登记信息。
            if (removeFromDisk)
            {
                var info = new FileInfo(path);
                undo = new ReceivedDeletion { Path = path, Original = original, Registration = registration };
                try { undo.Length = info.Length; }
                catch (IOException error)
                {
                    if (!(error is FileNotFoundException || error is DirectoryNotFoundException)
                        || !StorageProbe.FileMissing(path)) throw;
                    removeFromDisk = false;
                }
                if (removeFromDisk)
                {
                    undo.WriteUtcTicks = info.LastWriteTimeUtc.Ticks;
                    SecureIdentity.AtomicBytes(journal, Encoding.UTF8.GetBytes(json.Serialize(undo)));
                    pendingDeletions.Add(journal, undo);
                }
            }
            bool removedRegistration = false, wroteHistory = false;
            try
            {
                if (registration != null)
                {
                    SetReceivedRegistration(path, null);
                    removedRegistration = true;
                }
                if (!next.Deleted)
                {
                    Append(next);
                    wroteHistory = true;
                }
                if (removeFromDisk)
                {
                    try
                    {
                        var current = new FileInfo(path);
                        if (current.Length != undo.Length || current.LastWriteTimeUtc.Ticks != undo.WriteUtcTicks)
                            throw new IOException("文件在更新记录期间发生变化，已保留。");
                        File.Delete(path);
                    }
                    catch (IOException error)
                    {
                        if (!(error is FileNotFoundException || error is DirectoryNotFoundException)
                            || !StorageProbe.FileMissing(path)) throw;
                    }
                }
            }
            catch
            {
                if (removedRegistration) SetReceivedRegistration(path, registration);
                if (wroteHistory) Append(original.Snapshot());
                if (removeFromDisk) RetireDeletion(journal);
                throw;
            }
            if (!removeFromDisk) return;
            try { RetireDeletion(journal); }
            catch (IOException error) { Warning = "接收文件已删除，恢复记录待清理：" + error.Message; }
            catch (UnauthorizedAccessException error) { Warning = "接收文件已删除，恢复记录待清理：" + error.Message; }
        }

        private void CacheReply(ChatRecord record)
        {
            Dictionary<string, ChatRecord> cache;
            if (!replyTargets.TryGetValue(record.PeerId, out cache))
            {
                if (replyTargets.Count >= 32) replyTargets.Clear();
                cache = new Dictionary<string, ChatRecord>();
                replyTargets[record.PeerId] = cache;
            }
            string key = RecordKey(record);
            if (cache.Count >= 512 && !cache.ContainsKey(key))
            {
                cache.Remove(cache.Keys.First());
            }
            cache[key] = record.Deleted
                ? null
                : new ChatRecord
                {
                    PeerId = record.PeerId,
                    Packet = record.Packet,
                    Outgoing = record.Outgoing,
                    State = record.State,
                    SendRetryCode = record.SendRetryCode,
                    TextRecipient = record.TextRecipient,
                    Sender = record.Sender,
                    Text = record.ReplySummary()
                };
        }

        internal ChatRecord FindReplyTarget(string peerId, long packet, bool outgoing)
        {
            string key = outgoing + ":" + packet;
            string packetText = packet.ToString(CultureInfo.InvariantCulture);
            byte[] marker = Encoding.ASCII.GetBytes("\"Packet\":" + packetText);
            int anchor = Array.IndexOf(marker, (byte)'k');

            for (int attempt = 0; attempt < 3; attempt++)
            {
                string path;
                int revision;
                Dictionary<string, ChatRecord> cache;
                ChatRecord found = null;
                lock (gate)
                {
                    if (replyTargets.TryGetValue(peerId, out cache) &&
                        cache.TryGetValue(key, out found))
                    {
                        return found;
                    }
                    path = HistoryPath(peerId);
                    revision = replyRevision;
                }
                if (!File.Exists(path)) return null;
                var decoder = new JavaScriptSerializer { MaxJsonLength = 8 * 1024 * 1024 };
                using (var input = new FileStream(
                    path,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete,
                    65536,
                    FileOptions.RandomAccess))
                {
                    byte[] block = new byte[131072];
                    int suffix = 0;
                    long position = input.Length;
                    while (position > 0)
                    {
                        int length = (int)Math.Min(65536, position);
                        position -= length;
                        int available = length + suffix;
                        if (available > block.Length) Array.Resize(ref block, available);
                        Buffer.BlockCopy(block, 0, block, length, suffix);
                        input.Position = position;
                        int read = 0;
                        while (read < length)
                        {
                            int count = input.Read(block, read, length - read);
                            if (count == 0) throw new IOException("历史文件在读取时发生变化。");
                            read += count;
                        }
                        int first = position == 0 ? -1 : Array.IndexOf(block, (byte)10, 0, length);
                        int end = first < 0 && position > 0 ? available : first + 1;
                        if (end < available)
                        {
                            // 块按新到旧读取。块内用字节查找定位 Packet 字段，再逐字核对编号。
                            int cursor = end + anchor;
                            int last = available - marker.Length + anchor;
                            ChatRecord newestInBlock = null;
                            while (cursor <= last)
                            {
                                int hit = Array.IndexOf(block, (byte)'k', cursor, last - cursor + 1);
                                if (hit < 0) break;
                                cursor = hit + 1;
                                int offset = hit - anchor;
                                int matched = 0;
                                while (matched < marker.Length && block[offset + matched] == marker[matched])
                                {
                                    matched++;
                                }
                                if (matched < marker.Length) continue;
                                int next = offset + marker.Length;
                                if (next < available && block[next] >= '0' && block[next] <= '9')
                                    continue;
                                int start = offset;
                                int finish = next;
                                while (start > end && block[start - 1] != 10) start--;
                                while (finish < available && block[finish] != 10) finish++;
                                string line = Encoding.UTF8.GetString(block, start, finish - start);
                                cursor = finish + 1 + anchor;
                                if (found != null &&
                                    line.IndexOf("\"Deleted\":true", StringComparison.Ordinal) < 0)
                                {
                                    continue;
                                }
                                try
                                {
                                    ChatRecord match = decoder.Deserialize<ChatRecord>(line);
                                    if (match != null &&
                                        match.PeerId == peerId &&
                                        match.Packet == packet &&
                                        match.Outgoing == outgoing)
                                    {
                                        if (match.Deleted)
                                        {
                                            found = match;
                                            break;
                                        }
                                        if (found == null) newestInBlock = match;
                                    }
                                }
                                catch (ArgumentException) { }
                                catch (InvalidOperationException) { }
                            }
                            if (found == null) found = newestInBlock;
                        }
                        if (found != null && found.Deleted) break;
                        if (end > 8 * 1024 * 1024) throw new IOException("历史单条记录超过安全读取范围。");
                        suffix = end;
                    }
                }
                lock (gate)
                {
                    if (revision != replyRevision) continue;
                    ChatRecord current;
                    if (replyTargets.TryGetValue(peerId, out cache) &&
                        cache.TryGetValue(key, out current))
                    {
                        return current;
                    }
                    if (found == null || found.Deleted) return null;
                    HydrateRecord(found);
                    CacheReply(found);
                    return replyTargets[peerId][key];
                }
            }
            throw new IOException("历史记录正在变更，请稍后重试。");
        }

        public AppSettings LoadSettings()
        {
            string path = Path.Combine(Root, "settings.json");
            if (!File.Exists(path)) return new AppSettings();
            try
            {
                if (new FileInfo(path).Length > 16 * 1024 * 1024)
                {
                    throw new IOException("配置文件超过大小限制。");
                }
                AppSettings s = json.Deserialize<AppSettings>(File.ReadAllText(path, Encoding.UTF8));
                if (s == null || String.IsNullOrWhiteSpace(s.Nickname)) throw new FormatException();
                s.DeviceId = Protocol.NormalizeStoredDeviceId(s.DeviceId) ?? Guid.NewGuid().ToString("N");
                s.Avatar = Protocol.NormalizeAvatar(s.Avatar) ?? "default";
                if (String.IsNullOrWhiteSpace(s.ReceiveFolder))
                {
                    s.ReceiveFolder = AppSettings.DefaultReceiveFolder;
                }
                s.KnownPeers = AppSettings.NormalizeKnownPeers(s.KnownPeers);
                s.Conversations = SavedConversation.Normalize(s.Conversations);
                s.ChatFontSize = Math.Max(9, Math.Min(18, s.ChatFontSize));
                if (s.ChatBackground != "none" &&
                    s.ChatBackground != "lines" &&
                    s.ChatBackground != "grid" &&
                    s.ChatBackground != "aurora" &&
                    s.ChatBackground != "image")
                {
                    s.ChatBackground = "orbits";
                }
                return s;
            }
            catch (Exception e)
            {
                if (!(e is IOException || e is ArgumentException ||
                    e is InvalidOperationException || e is FormatException))
                {
                    throw;
                }
                preserveUnreadableSettings = true;
                Warning = "个人配置无法读取，已使用默认值；原文件未删除。";
                return new AppSettings();
            }
        }

        public void SaveSettings(AppSettings settings)
        {
            lock (gate)
            {
                string path = Path.Combine(Root, "settings.json");
                string tmp = path + ".tmp";
                File.WriteAllText(tmp, json.Serialize(settings), new UTF8Encoding(false));
                string backup = preserveUnreadableSettings && File.Exists(path)
                    ? Path.Combine(
                        Root,
                        "settings-recovery-" + Guid.NewGuid().ToString("N").Substring(0, 12) + ".json")
                    : null;
                // 自动保存窗口/会话也会写配置；读取失败后的第一次写回必须保留原字节，不能只在提示里说“未删除”。
                if (File.Exists(path)) File.Replace(tmp, path, backup);
                else File.Move(tmp, path);
                preserveUnreadableSettings = false;
                if (backup != null) Warning = "原配置已保留恢复备份：" + Path.GetFileName(backup);
            }
        }

        private string HistoryPath(string peerId)
        {
            using (SHA256 sha = SHA256.Create())
            {
                string key = BitConverter.ToString(sha.ComputeHash(Encoding.UTF8.GetBytes(peerId)))
                    .Replace("-", "");
                if (!Directory.Exists(HistoryRoot))
                {
                    throw new IOException("聊天记录目录不可用，请恢复磁盘连接后重试：" + HistoryRoot);
                }
                return Path.Combine(HistoryRoot, "history-" + key + ".jsonl");
            }
        }

        public string LoadDraft(string peerId)
        {
            lock (gate)
            {
                string path = Path.ChangeExtension(HistoryPath(peerId), ".draft.txt");
                if (!File.Exists(path)) return "";
                if (new FileInfo(path).Length > 4L * MessageText.InputLimit)
                {
                    throw new IOException("草稿文件超过大小限制。");
                }
                string text = File.ReadAllText(path, Encoding.UTF8);
                return Protocol.Prefix(text, MessageText.InputLimit);
            }
        }

        internal void SavePreparationDraft(string peerId, string id, ChatRecord record)
        {
            lock (gate)
            {
                string path = Path.ChangeExtension(HistoryPath(peerId), "prepare-" + id + ".json");
                if (record == null)
                {
                    if (File.Exists(path)) File.Delete(path);
                }
                else
                {
                    SecureIdentity.AtomicBytes(path, Encoding.UTF8.GetBytes(json.Serialize(record)));
                }
            }
        }

        internal Dictionary<string, ChatRecord> LoadPreparationDrafts(string peerId)
        {
            lock (gate)
            {
                string prefix = Path.GetFileNameWithoutExtension(HistoryPath(peerId)) + ".prepare-";
                var drafts = new Dictionary<string, ChatRecord>();
                foreach (string path in Directory.GetFiles(HistoryRoot, prefix + "*.json"))
                {
                    string name = Path.GetFileNameWithoutExtension(path);
                    string id = name.Substring(prefix.Length);
                    Guid key;
                    if (!Guid.TryParseExact(id, "N", out key)) continue;
                    if (drafts.Count >= 100)
                    {
                        Warning = "未发送附件草稿超过 100 批，超出部分保留在原目录。";
                        break;
                    }
                    try
                    {
                        if (new FileInfo(path).Length > 32L * 1024 * 1024)
                        {
                            Warning = "未发送附件草稿超过大小限制，原文件保留。";
                            continue;
                        }
                        ChatRecord record = json.Deserialize<ChatRecord>(File.ReadAllText(path, Encoding.UTF8));
                        if (record == null || record.PeerId != peerId || record.Text == null ||
                            record.Text.Length > MessageText.InputLimit ||
                            record.GetLocalFiles().Any(file => file.IndexOfAny(Path.GetInvalidPathChars()) >= 0))
                        {
                            Warning = "未发送附件草稿无效，原文件保留。";
                            continue;
                        }
                        drafts.Add(id, record);
                    }
                    catch (Exception error)
                    {
                        if (!(error is IOException || error is UnauthorizedAccessException || error is ArgumentException ||
                            error is InvalidOperationException || error is FormatException || error is OverflowException)) throw;
                        Warning = "部分未发送附件草稿无法读取，原文件保留。";
                    }
                }
                RemoveCommittedPreparationDrafts(peerId, drafts);
                return drafts;
            }
        }

        private void RemoveCommittedPreparationDrafts(string peerId, Dictionary<string, ChatRecord> drafts)
        {
            var packets = new HashSet<long>(drafts.Values.Where(row => row.Packet > 0).Select(row => row.Packet));
            string history = HistoryPath(peerId);
            if (packets.Count == 0 || !File.Exists(history)) return;
            var committed = new HashSet<long>();
            // 首批记录可能已离开历史尾部，或只剩删除标记；两者都证明草稿已经交给正式历史。
            foreach (string line in File.ReadLines(history, Encoding.UTF8))
            {
                try
                {
                    ChatRecord row = json.Deserialize<ChatRecord>(line);
                    if (row != null && row.PeerId == peerId && row.Outgoing && packets.Contains(row.Packet))
                        committed.Add(row.Packet);
                }
                catch (ArgumentException) { }
                catch (InvalidOperationException) { }
                if (committed.Count == packets.Count) break;
            }
            foreach (string id in drafts.Where(item => committed.Contains(item.Value.Packet)).Select(item => item.Key).ToArray())
            {
                drafts.Remove(id);
                try { SavePreparationDraft(peerId, id, null); }
                catch (IOException error) { Warning = "已提交的附件草稿副本待清理：" + error.Message; }
                catch (UnauthorizedAccessException error) { Warning = "已提交的附件草稿副本待清理：" + error.Message; }
            }
        }

        public void SaveDraft(string peerId, string text)
        {
            if ((text ?? "").Length > MessageText.InputLimit)
            {
                throw new ArgumentException("草稿超过长度限制。");
            }
            lock (gate)
            {
                string path = Path.ChangeExtension(HistoryPath(peerId), ".draft.txt");
                if (String.IsNullOrEmpty(text))
                {
                    if (File.Exists(path)) File.Delete(path);
                    return;
                }
                string temporary = path + ".tmp";
                try
                {
                    File.WriteAllText(temporary, text, new UTF8Encoding(false));
                    if (File.Exists(path)) File.Replace(temporary, path, null);
                    else File.Move(temporary, path);
                }
                finally
                {
                    if (File.Exists(temporary)) File.Delete(temporary);
                }
            }
        }

        public bool AppendIncoming(ChatRecord record)
        {
            if (record == null || record.Outgoing)
            {
                throw new ArgumentException("这里只接受入站消息。", "record");
            }
            lock (gate)
            {
                if (DeletedKeys(record.PeerId).Contains(RecordKey(record))) return false;
                HashSet<long> packets;
                if (!incomingPackets.TryGetValue(record.PeerId, out packets))
                {
                    packets = new HashSet<long>();
                    string path = HistoryPath(record.PeerId);
                    // 显示历史只读尾部，但查重不能漏掉尾部窗口外已保存的邀请。每个缓存会话只流式建索引一次。
                    if (File.Exists(path))
                    {
                        foreach (string line in File.ReadLines(path, Encoding.UTF8))
                        {
                            try
                            {
                                ChatRecord item = json.Deserialize<ChatRecord>(line);
                                if (item != null && !item.Outgoing &&
                                    item.PeerId == record.PeerId && item.Text != null)
                                {
                                    packets.Add(item.Packet);
                                }
                            }
                            catch (ArgumentException) { }
                            catch (InvalidOperationException) { }
                        }
                    }
                    // 不为所有离线联系人常驻索引；被逐出的会话下次从原历史重建，不牺牲去重正确性。
                    if (incomingPackets.Count >= 32) incomingPackets.Clear();
                    incomingPackets[record.PeerId] = packets;
                }
                if (packets.Contains(record.Packet)) return false;
                Append(record);
                return true;
            }
        }

        public void Append(ChatRecord record)
        {
            lock (gate)
            {
                if (DeletedKeys(record.PeerId).Contains(RecordKey(record))) return;
                FilterDeletedAttachments(record);
                RegisterReceivedFiles(record);
                long historyBytes = AppendHistorySnapshot(record);
                string key = record.PeerId + "/" + record.Packet;
                HashSet<long> packets;
                if (!record.Outgoing && incomingPackets.TryGetValue(record.PeerId, out packets))
                {
                    packets.Add(record.Packet);
                }
                if (record.Outgoing)
                {
                    if (record.DeliveryPolicy == SendRetry.AwaitingAck) activePending[key] = record;
                    else activePending.Remove(key);
                }
                if (!compactionChecked.Contains(record.PeerId))
                {
                    int appended;
                    compactionAppends.TryGetValue(record.PeerId, out appended);
                    compactionAppends[record.PeerId] = ++appended;
                    ScheduleHistoryCompaction(record.PeerId, historyBytes, appended);
                }
                CacheReply(record);
            }
        }

        public void CompletePending()
        {
            lock (gate)
            {
                foreach (ChatRecord record in activePending.Values.ToList())
                {
                    if (record.DeliveryPolicy == SendRetry.AwaitingAck) record.SetDelivery("已退出，未确认送达", SendRetry.Retryable);
                    Append(record);
                }
            }
        }

        internal ChatRecord ActiveTextRecord(ChatRecord fallback)
        {
            lock (gate)
            {
                ChatRecord active;
                return activePending.TryGetValue(fallback.PeerId + "/" + fallback.Packet, out active) ? active : fallback;
            }
        }

        public void ClearHistory(string peerId)
        {
            lock (gate)
            {
                // 原子改写为仅含消息身份的删除标记；失败时保留原历史与内存索引。
                DeleteHistoryRecords(peerId, null);
                incomingPackets.Remove(peerId);
                deletedRecords.Remove(peerId);
                string[] keys = activePending
                    .Where(p => p.Value.PeerId == peerId)
                    .Select(p => p.Key)
                    .ToArray();
                foreach (string key in keys) activePending.Remove(key);
            }
        }

        public void DeleteRecords(string peerId, IEnumerable<ChatRecord> records)
        {
            if (String.IsNullOrEmpty(peerId))
            {
                throw new ArgumentException("会话不能为空。", "peerId");
            }
            ChatRecord[] selected = records.ToArray();
            if (selected.Any(r => r == null || r.PeerId != peerId))
            {
                throw new ArgumentException("只能删除当前会话的消息。", "records");
            }
            var keys = new HashSet<string>(selected.Select(RecordKey), StringComparer.Ordinal);
            if (keys.Count == 0) return;
            DeleteHistoryRecords(peerId, keys);
        }

        internal void FilterDeletedAttachments(ChatRecord record)
        {
            lock (gate)
            {
                if (DeletedKeys(record.PeerId).Contains(RecordKey(record)))
                {
                    record.Deleted = true;
                    return;
                }
                HashSet<int> removed;
                if (DeletedAttachmentKeys(record.PeerId).TryGetValue(RecordKey(record), out removed))
                {
                    record.RemoveAttachments(removed);
                }
                ApplyIncomingCancellations(record);
            }
        }

        private Dictionary<string, HashSet<int>> DeletedAttachmentKeys(string peerId)
        {
            Dictionary<string, HashSet<int>> keys;
            if (deletedAttachments.TryGetValue(peerId, out keys)) return keys;
            keys = new Dictionary<string, HashSet<int>>();
            string path = HistoryPath(peerId);
            if (File.Exists(path))
            {
                foreach (string line in File.ReadLines(path, Encoding.UTF8))
                {
                    if (!line.Contains("\"DeletedAttachmentIds\":[")) continue;
                    try
                    {
                        ChatRecord item = json.Deserialize<ChatRecord>(line);
                        if (item == null || item.PeerId != peerId || item.DeletedAttachmentIds == null)
                        {
                            continue;
                        }
                        HashSet<int> ids;
                        if (!keys.TryGetValue(RecordKey(item), out ids))
                        {
                            ids = new HashSet<int>();
                            keys[RecordKey(item)] = ids;
                        }
                        ids.UnionWith(item.DeletedAttachmentIds);
                    }
                    catch (ArgumentException) { }
                    catch (InvalidOperationException) { }
                }
            }
            if (deletedAttachments.Count >= 32) deletedAttachments.Clear();
            deletedAttachments[peerId] = keys;
            return keys;
        }

        internal void DeleteAttachmentRecord(ChatRecord record, int fileId)
        {
            DeleteAttachmentRecords(record, new[] { fileId });
        }

        internal int DeleteAttachmentRecords(ChatRecord record, ICollection<int> fileIds)
        {
            lock (gate)
            {
                FilterDeletedAttachments(record);
                if (record.Deleted || record.Transfers == null) return 0;
                var selected = record.Transfers.Where(file => fileIds.Contains(file.Id)).Select(file => file.Id).ToArray();
                if (selected.Length == 0) return 0;
                CheckpointPendingRejections(record.PeerId, new HashSet<string> { RecordKey(record) });
                RegisterReceivedFiles(record);
                var removed = new HashSet<int>(record.DeletedAttachmentIds ?? new int[0]);
                removed.UnionWith(selected);
                ChatRecord next = record.Snapshot();
                next.RemoveAttachments(removed);
                if (!next.HasAttachments && String.IsNullOrWhiteSpace(next.Text))
                {
                    DeleteRecords(record.PeerId, new[] { record });
                    record.Deleted = true;
                }
                else
                {
                    // 完整快照与删除标记一起落盘；失败时不改变当前消息或去重索引。
                    AppendHistorySnapshot(next);
                    DeletedAttachmentKeys(record.PeerId)[RecordKey(record)] = removed;
                }
                record.RemoveAttachments(removed);
                largeHistories.Remove(record.PeerId);
                replyRevision++;
                replyTargets.Remove(record.PeerId);
                CacheReply(record);
                return selected.Length;
            }
        }

        private void DeleteHistoryRecords(string peerId, HashSet<string> keys)
        {
            lock (gate)
            {
                string path = HistoryPath(peerId);
                if (!File.Exists(path)) return;
                CheckpointPendingRejections(peerId, keys);
                // 清空消息仍保留接收文件登记，换目录或重启后也能从设置清理。
                var received = ReadReceivedHistory(path, false)
                    .Where(r => keys == null || keys.Contains(RecordKey(r)));
                foreach (ChatRecord record in received) RegisterReceivedFiles(record);
                // 历史文件名含 64 位摘要；追加临时后缀会让原本可用的资料目录超过 Windows 路径上限。
                string temporary = Path.Combine(
                    HistoryRoot,
                    "history-delete-" + Guid.NewGuid().ToString("N") + ".tmp");
                var written = new HashSet<string>();
                try
                {
                    using (var reader = new StreamReader(path, Encoding.UTF8))
                    using (var writer = new StreamWriter(temporary, false, new UTF8Encoding(false)))
                    {
                        string line;
                        while ((line = reader.ReadLine()) != null)
                        {
                            ChatRecord item = null;
                            try
                            {
                                item = json.Deserialize<ChatRecord>(line);
                            }
                            catch (ArgumentException) { }
                            catch (InvalidOperationException) { }
                            if (item != null &&
                                item.PeerId == peerId &&
                                (keys == null || keys.Contains(RecordKey(item))))
                            {
                                // 留下不含正文或附件路径的消息号，重启后的重复包和旧 ACK 也不能恢复已删除消息。
                                if (written.Add(RecordKey(item)))
                                {
                                    var tombstone = new ChatRecord
                                    {
                                        PeerId = peerId,
                                        Packet = item.Packet,
                                        Outgoing = item.Outgoing,
                                        Text = "",
                                        Deleted = true
                                    };
                                    writer.WriteLine(json.Serialize(tombstone));
                                }
                            }
                            else if (keys != null)
                            {
                                writer.WriteLine(line);
                            }
                        }
                    }
                    File.Replace(temporary, path, null);
                    attachmentIndexes.Remove(peerId);
                    largeHistories.Remove(peerId);
                    replyRevision++;
                    replyTargets.Remove(peerId);
                    HashSet<string> deleted;
                    if (deletedRecords.TryGetValue(peerId, out deleted)) deleted.UnionWith(written);
                    string[] pendingKeys = activePending
                        .Where(p => p.Value.PeerId == peerId && written.Contains(RecordKey(p.Value)))
                        .Select(p => p.Key)
                        .ToArray();
                    foreach (string key in pendingKeys) activePending.Remove(key);
                }
                finally
                {
                    if (File.Exists(temporary)) File.Delete(temporary);
                }
            }
        }

    }
}
