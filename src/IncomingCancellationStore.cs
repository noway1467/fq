using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        private const int IncomingCancellationLimit = 2048;
        private string[] cancellationOrder;
        // 发布后不再修改集合，界面检查正在接收的文件时无需等待磁盘写入。
        private volatile HashSet<string> cancellationKeys;

        internal string[] IncomingCancellations()
        {
            lock (gate)
            {
                if (cancellationOrder == null)
                {
                    string path = Path.Combine(Root, "incoming-cancellations.json");
                    string[] keys = new string[0];
                    if (File.Exists(path))
                    {
                        if (new FileInfo(path).Length > 2 * 1024 * 1024) throw new IOException("取消记录超过大小限制。");
                        keys = json.Deserialize<string[]>(File.ReadAllText(path, Encoding.UTF8));
                    }
                    if (keys == null || keys.Length > IncomingCancellationLimit ||
                        keys.Any(key => String.IsNullOrEmpty(key) || key.Length > 512))
                        throw new IOException("取消记录格式无效。");
                    cancellationOrder = keys;
                    cancellationKeys = new HashSet<string>(keys, StringComparer.Ordinal);
                }
                return (string[])cancellationOrder.Clone();
            }
        }

        internal void SaveIncomingCancellations(string[] keys)
        {
            lock (gate)
            {
                string path = Path.Combine(Root, "incoming-cancellations.json");
                SecureIdentity.AtomicBytes(path, Encoding.UTF8.GetBytes(json.Serialize(keys)));
                cancellationOrder = (string[])keys.Clone();
                cancellationKeys = new HashSet<string>(keys, StringComparer.Ordinal);
                replyRevision++;
                replyTargets.Clear();
            }
        }

        internal bool IncomingOfferCanceled(string peer, long packet, int? fileId = null)
        {
            if (cancellationKeys == null) IncomingCancellations();
            var keys = cancellationKeys;
            string prefix = peer + ":" + packet;
            return keys.Contains(prefix) || fileId.HasValue && keys.Contains(prefix + ":" + fileId.Value);
        }

        internal void ApplyIncomingCancellations(ChatRecord record, HashSet<string> keys = null)
        {
            if (record.Outgoing || record.Transfers == null || record.Transfers.Length == 0) return;
            if (keys == null)
            {
                if (cancellationKeys == null) IncomingCancellations();
                keys = cancellationKeys;
            }
            if (keys.Count == 0) return;
            string prefix = record.PeerId + ":" + record.Packet;
            if (keys.Contains(prefix)) record.CancelIncomingFiles(null);
            else foreach (FileTransferState file in record.Transfers)
                if (keys.Contains(prefix + ":" + file.Id)) record.CancelIncomingFiles(file.Id);
        }

        internal void CommitIncomingCancellation(string peer, long packet, int? fileId)
        {
            string key = peer + ":" + packet + (fileId.HasValue ? ":" + fileId.Value : "");
            lock (gate)
            {
                if (cancellationKeys == null) IncomingCancellations();
                if (cancellationKeys.Contains(key)) return;
                int skip = cancellationOrder.Length == IncomingCancellationLimit ? 1 : 0;
                // 取消键是单一提交点。淘汰前把旧键已生效的状态写入原邀请，历史写失败仍保留旧键。
                if (skip != 0) CheckpointIncomingCancellation(cancellationOrder[0]);
                SaveIncomingCancellations(cancellationOrder.Skip(skip).Concat(new[] { key }).ToArray());
            }
        }

        internal bool CommitIncomingRejection(ChatRecord record, int? fileId, Peer peer = null)
        {
            lock (gate)
            {
                ChatRecord current = IncomingAttachments(record.PeerId, record.Packet).FirstOrDefault();
                if (current == null) return false;
                ChatRecord next = current.Snapshot();
                FilterDeletedAttachments(next);
                if (next.Deleted || !next.RejectIncomingFiles(fileId)) return false;
                if (peer != null) PreparePendingRejection(next, peer, fileId);
                Append(next);
                // 保留聊天与传输窗口持有的对象，只在历史落盘后发布相同的逐项迁移。
                record.State = next.State;
                record.Transfers = next.Transfers.Select(file => file.Copy()).ToArray();
                record.LocalFiles = next.GetLocalFiles();
                record.AttachmentNames = next.AttachmentNames;
                record.DeletedAttachmentIds = next.DeletedAttachmentIds;
                return true;
            }
        }

        private void CheckpointIncomingCancellation(string key)
        {
            // 旧会话键可能含端口，设备键含 device: 前缀；从完整会话标识之后解析消息号。
            int start = key.StartsWith("device:", StringComparison.Ordinal) ? "device:".Length : key.LastIndexOf('/') + 1;
            int split = key.IndexOf(':', start);
            if (split < 0) return;
            string[] parts = key.Substring(split + 1).Split(':');
            long packet;
            if (!Int64.TryParse(parts[0], out packet)) return;
            foreach (ChatRecord record in IncomingAttachments(key.Substring(0, split), packet)) Append(record);
        }
    }
}
