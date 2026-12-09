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
        private bool cancellationWritePending;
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
                SecureIdentity.AtomicBytes(Path.Combine(Root, "incoming-cancellations.json"), Encoding.UTF8.GetBytes(json.Serialize(keys)));
                cancellationOrder = (string[])keys.Clone();
                cancellationKeys = new HashSet<string>(keys, StringComparer.Ordinal);
                cancellationWritePending = false;
            }
        }

        internal bool IncomingOfferCanceled(string peer, long packet, int? fileId = null)
        {
            if (cancellationKeys == null) IncomingCancellations();
            var keys = cancellationKeys;
            string prefix = peer + ":" + packet;
            return keys.Contains(prefix) || fileId.HasValue && keys.Contains(prefix + ":" + fileId.Value);
        }

        internal void ApplyIncomingCancellations(ChatRecord record)
        {
            if (record.Outgoing || record.Transfers == null || record.Transfers.Length == 0) return;
            if (cancellationKeys == null) IncomingCancellations();
            var keys = cancellationKeys;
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
                if (!cancellationKeys.Contains(key))
                {
                    int skip = Math.Max(0, cancellationOrder.Length + 1 - IncomingCancellationLimit);
                    cancellationOrder = cancellationOrder.Skip(skip).Concat(new[] { key }).ToArray();
                    cancellationKeys = new HashSet<string>(cancellationOrder, StringComparer.Ordinal);
                    cancellationWritePending = true;
                }
                // 在同一把历史锁内提交。邀请先到则更新现有记录，后到则由 Append 读取早到标记。
                foreach (ChatRecord record in IncomingAttachments(peer, packet))
                    if (record.CancelIncomingFiles(fileId)) Append(record);
                if (cancellationWritePending) SaveIncomingCancellations(cancellationOrder);
            }
        }
    }
}
