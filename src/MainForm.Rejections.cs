using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        private readonly System.Windows.Forms.Timer rejectionTimer = new System.Windows.Forms.Timer { Interval = 1000 };
        private bool replayingRejections;
        private string rejectionCursor;
        private int rejectionFileCursor = -1;

        private sealed class RejectionDelivery
        {
            internal LocalStore.PendingRejection Notice;
            internal int FileId;
        }

        private void InitializeRejections()
        {
            rejectionTimer.Tick += delegate { ReplayPendingRejections(); };
            rejectionTimer.Start();
            if (network.Security != null) network.Security.TrustRevoked += ForgetPendingRejections;
            Disposed += delegate
            {
                rejectionTimer.Stop();
                rejectionTimer.Dispose();
                if (network.Security != null) network.Security.TrustRevoked -= ForgetPendingRejections;
            };
        }

        private void ForgetPendingRejections(string fingerprint)
        {
            try { store.ForgetPendingRejections(fingerprint); }
            catch (IOException error) { OnError("信任已撤销，拒收通知清理未完成 · " + error.Message); }
            catch (UnauthorizedAccessException error) { OnError("信任已撤销，拒收通知清理未完成 · " + error.Message); }
        }

        internal async void ReplayPendingRejections()
        {
            if (replayingRejections || exiting || IsDisposed || network.Security == null) return;
            replayingRejections = true;
            try
            {
                var notices = await Task.Run(() => store.PendingRejections());
                if (exiting || IsDisposed) return;
                var page = new List<RejectionDelivery>();
                foreach (var notice in notices.OrderBy(item => item.Id, StringComparer.Ordinal))
                {
                    int order = String.CompareOrdinal(notice.Id, rejectionCursor);
                    if (rejectionCursor != null && order < 0) continue;
                    foreach (int file in notice.FileIds.OrderBy(id => id))
                    {
                        if (order == 0 && file <= rejectionFileCursor) continue;
                        page.Add(new RejectionDelivery { Notice = notice, FileId = file });
                        if (page.Count == 64) break;
                    }
                    if (page.Count == 64) break;
                }
                if (page.Count == 0)
                {
                    rejectionCursor = null;
                    rejectionFileCursor = -1;
                    return;
                }
                rejectionCursor = page[page.Count - 1].Notice.Id;
                rejectionFileCursor = page[page.Count - 1].FileId;
                var selected = page.Select(item => item.Notice).GroupBy(item => item.Id).Select(group => group.First())
                    .Where(notice => !notice.FileIds.Any(file => Receives.IsActive(
                        ReceiveCoordinator.Key(notice.PeerId, notice.Packet, file)))).ToArray();
                var ready = await Task.Run(() =>
                {
                    var result = new Dictionary<string, LocalStore.PendingRejection>();
                    foreach (var notice in selected)
                    {
                        if (!network.Security.IsTrusted(notice.DeviceId, notice.Fingerprint))
                        {
                            store.ForgetPendingRejections(notice.Fingerprint);
                            continue;
                        }
                        var resolved = store.ResolvePendingRejection(notice);
                        if (resolved != null) result.Add(resolved.Id, resolved);
                    }
                    return result;
                });
                if (exiting || IsDisposed || !network.NetworkAvailable) return;
                var peers = network.Peers;
                foreach (var delivery in page)
                {
                    LocalStore.PendingRejection notice;
                    if (!ready.TryGetValue(delivery.Notice.Id, out notice) || !notice.FileIds.Contains(delivery.FileId)) continue;
                    if (Receives.IsActive(ReceiveCoordinator.Key(notice.PeerId, notice.Packet, delivery.FileId))) continue;
                    var peer = peers.FirstOrDefault(item => item.Online && item.DeviceId == notice.DeviceId
                        && item.Fingerprint == notice.Fingerprint);
                    if (peer == null || !network.Security.IsTrusted(notice.DeviceId, notice.Fingerprint)) continue;
                    int fileId = delivery.FileId;
                    network.RejectFiles(peer, notice.Packet, fileId,
                        () => store.ConfirmPendingRejection(notice.Id, fileId), notice.Id);
                }
            }
            catch (IOException error) { OnError("拒收通知恢复未完成，保留待发记录 · " + error.Message); }
            catch (UnauthorizedAccessException error) { OnError("拒收通知恢复未完成，保留待发记录 · " + error.Message); }
            finally { replayingRejections = false; }
        }
    }
}
