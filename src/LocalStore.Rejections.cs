using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        public enum RejectionPhase { Reviewing = 0, Ready = 1 }

        public sealed class RejectionItem
        {
            public int FileId;
            public RejectionPhase Phase;
            internal RejectionItem Snapshot() { return (RejectionItem)MemberwiseClone(); }
        }

        public sealed class PendingRejection
        {
            public string Id, PeerId, DeviceId, Fingerprint;
            public long Packet, ExpiresTicks;
            public RejectionItem[] Items;
            internal int[] FileIds { get { return Items.Select(item => item.FileId).ToArray(); } }

            internal PendingRejection Snapshot()
            {
                var copy = (PendingRejection)MemberwiseClone();
                copy.Items = Items.Select(item => item.Snapshot()).ToArray();
                return copy;
            }
        }

        private const int RejectionJsonLimit = 16 * 1024 * 1024;
        private PendingRejection[] pendingRejections;

        internal PendingRejection[] PendingRejections()
        {
            lock (gate)
            {
                if (pendingRejections == null)
                {
                    string path = Path.Combine(Root, "pending-rejections.json");
                    var saved = new PendingRejection[0];
                    if (File.Exists(path))
                    {
                        if (new FileInfo(path).Length > RejectionJsonLimit)
                            throw new IOException("待发拒收通知超过大小限制。");
                        try { saved = json.Deserialize<PendingRejection[]>(File.ReadAllText(path, Encoding.UTF8)); }
                        catch (ArgumentException error) { throw new IOException("待发拒收通知格式无效。", error); }
                        catch (InvalidOperationException error) { throw new IOException("待发拒收通知格式无效。", error); }
                    }
                    if (saved == null || saved.Any(item => !ValidPendingRejection(item))
                        || saved.Select(item => item.Id).Distinct().Count() != saved.Length)
                        throw new IOException("待发拒收通知格式无效。");
                    pendingRejections = saved;
                }
                return pendingRejections.Select(item => item.Snapshot()).ToArray();
            }
        }

        private static bool ValidPendingRejection(PendingRejection item)
        {
            Guid id;
            return item != null && Guid.TryParseExact(item.Id, "N", out id)
                && !String.IsNullOrEmpty(item.PeerId) && item.PeerId.Length <= 512
                && Protocol.NormalizeDeviceId(item.DeviceId) != null
                && SecureIdentity.ValidFingerprint(item.Fingerprint) && item.Packet >= 0
                && item.ExpiresTicks > 0 && item.ExpiresTicks <= DateTime.MaxValue.Ticks
                && item.Items != null && item.Items.Length > 0 && item.Items.Length <= AppSettings.MaxFileLimit
                && item.Items.All(file => file != null && file.FileId >= 0
                    && (file.Phase == RejectionPhase.Reviewing || file.Phase == RejectionPhase.Ready))
                && item.FileIds.Distinct().Count() == item.Items.Length;
        }

        private void SavePendingRejections(PendingRejection[] next)
        {
            byte[] bytes = Encoding.UTF8.GetBytes(json.Serialize(next));
            if (bytes.Length > RejectionJsonLimit) throw new IOException("待发拒收通知过多，请先恢复连接完成同步。");
            SecureIdentity.AtomicBytes(Path.Combine(Root, "pending-rejections.json"), bytes);
            pendingRejections = next;
        }

        private void PreparePendingRejection(ChatRecord next, Peer peer, int? fileId)
        {
            if (Protocol.NormalizeDeviceId(peer.DeviceId) == null || !SecureIdentity.ValidFingerprint(peer.Fingerprint)) return;
            int[] selected = next.Transfers.Where(file => (!fileId.HasValue || file.Id == fileId.Value)
                && file.Status == IncomingBatchState.Refused).Select(file => file.Id).Distinct().ToArray();
            if (selected.Length == 0) return;
            var retained = PendingRejections().Where(item => item.ExpiresTicks > DateTime.UtcNow.Ticks).ToList();
            var previous = retained.FirstOrDefault(item => item.PeerId == peer.Id && item.Packet == next.Packet
                && item.DeviceId == peer.DeviceId && item.Fingerprint == peer.Fingerprint);
            if (previous != null) retained.Remove(previous);
            var items = previous == null ? new List<RejectionItem>() : previous.Items.Select(item => item.Snapshot()).ToList();
            foreach (int id in selected)
                if (!items.Any(item => item.FileId == id)) items.Add(new RejectionItem { FileId = id });
            retained.Add(new PendingRejection
            {
                Id = Guid.NewGuid().ToString("N"), PeerId = peer.Id, DeviceId = peer.DeviceId, Fingerprint = peer.Fingerprint,
                Packet = next.Packet, ExpiresTicks = DateTime.UtcNow.AddDays(7).Ticks,
                Items = items.OrderBy(item => item.FileId).ToArray()
            });
            // 意图先落盘，历史提交失败时恢复入口只核对已有终态，不替用户再次执行拒收。
            SavePendingRejections(retained.ToArray());
        }

        internal PendingRejection ResolvePendingRejection(PendingRejection snapshot)
        {
            lock (gate)
            {
                var current = PendingRejections().FirstOrDefault(item => item.Id == snapshot.Id);
                if (current == null) return null;
                var record = IncomingAttachments(current.PeerId, current.Packet).FirstOrDefault();
                var remaining = new List<RejectionItem>();
                if (current.ExpiresTicks > DateTime.UtcNow.Ticks)
                {
                    foreach (var item in current.Items)
                    {
                        var file = record == null ? null : record.Transfers.FirstOrDefault(value => value.Id == item.FileId);
                        if (file != null && file.Status == IncomingBatchState.Refused)
                            remaining.Add(new RejectionItem { FileId = item.FileId, Phase = RejectionPhase.Ready });
                        else if (file == null && item.Phase == RejectionPhase.Ready) remaining.Add(item);
                    }
                }
                bool changed = remaining.Count != current.Items.Length || remaining.Where((item, index) =>
                    item.FileId != current.Items[index].FileId || item.Phase != current.Items[index].Phase).Any();
                if (changed)
                {
                    current.Items = remaining.ToArray();
                    var next = pendingRejections.Where(item => item.Id != current.Id).ToList();
                    if (remaining.Count > 0) next.Add(current);
                    SavePendingRejections(next.ToArray());
                }
                return remaining.Count == 0 ? null : current;
            }
        }

        internal void ConfirmPendingRejection(string id, int fileId)
        {
            lock (gate)
            {
                var current = PendingRejections().FirstOrDefault(item => item.Id == id);
                if (current == null || !current.FileIds.Contains(fileId)) return;
                current.Items = current.Items.Where(item => item.FileId != fileId).ToArray();
                var next = pendingRejections.Where(item => item.Id != id).ToList();
                if (current.Items.Length > 0) next.Add(current);
                SavePendingRejections(next.ToArray());
            }
        }

        internal void ForgetPendingRejections(string fingerprint)
        {
            lock (gate)
            {
                var saved = PendingRejections();
                var next = saved.Where(item => item.Fingerprint != fingerprint).ToArray();
                if (next.Length != saved.Length) SavePendingRejections(next);
            }
        }

        private void CheckpointPendingRejections(string peer, HashSet<string> selected)
        {
            foreach (var notice in PendingRejections().Where(item => item.PeerId == peer
                && (selected == null || selected.Contains("False:" + item.Packet))))
                ResolvePendingRejection(notice);
        }

        internal void CommitReceivedFile(string peer, long packet, int fileId, string path)
        {
            lock (gate)
            {
                var record = IncomingAttachments(peer, packet).FirstOrDefault();
                if (record == null) throw new IOException("接收邀请记录已移除，文件已保留在保存目录。");
                var file = record.Transfers.FirstOrDefault(item => item.Id == fileId);
                if (file == null) throw new IOException("接收附件记录已移除，文件已保留在保存目录。");
                file.LocalPath = path;
                file.Percent = 100;
                file.BytesPerSecond = 0;
                file.SetReceiveStatus(IncomingBatchState.Saved, ReceiveRetry.Stopped);
                file.MarkCurrent();
                record.LocalFiles = record.GetLocalFiles().Concat(new[] { path }).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                record.State = ChatRecord.ReceivedBatchStatus(record.Transfers);
                Append(record);
            }
        }
    }
}
