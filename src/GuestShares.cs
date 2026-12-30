using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Sockets;
using System.Threading.Tasks;

namespace FeiqLight
{
    internal sealed class SuspendedGuestShare
    {
        internal readonly string StoragePath;
        internal readonly GuestShareTitle Title;
        internal readonly int Port;
        internal readonly string Address;
        internal readonly long UntilTicks;
        internal readonly string Reason;
        internal readonly bool Expired;
        internal readonly bool Corrupted;

        internal SuspendedGuestShare(string storagePath, GuestShareTitle title, int port, string address,
            long untilTicks, string reason, bool expired, bool corrupted)
        {
            StoragePath = storagePath;
            Title = title;
            Port = port;
            Address = address;
            UntilTicks = untilTicks;
            Reason = reason;
            Expired = expired;
            Corrupted = corrupted;
        }

        internal bool IsExpiredAt(long utcTicks)
        {
            return Expired || (UntilTicks != 0 && UntilTicks <= utcTicks);
        }

        internal bool CanRetryAt(long utcTicks)
        {
            return !Corrupted && !IsExpiredAt(utcTicks);
        }

        internal string DisplayName
        {
            get
            {
                if (Corrupted) return I18n.Tf("损坏的分享记录 ({0})", Path.GetFileName(StoragePath));
                return Title.DisplayName + "  ·  " + I18n.Tf("端口 {0}", Port);
            }
        }
    }

    // 主窗口持有监听器，传输窗口仅编辑新分享或查看其中一条。
    internal sealed class GuestShares : IDisposable
    {
        private sealed class StaleRestoreException : Exception { }

        private readonly MainForm main;
        private readonly LanService network;
        private readonly string folder;
        private readonly string normalizedFolder;
        private readonly object gate = new object();
        private readonly List<GuestLink> opened = new List<GuestLink>();
        private readonly List<SuspendedGuestShare> suspended = new List<SuspendedGuestShare>();
        private readonly Dictionary<string, int> pathRevisions =
            new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<string> retryingPaths =
            new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private int revision;
        private bool batchRestoring;
        private bool restorePending;
        private bool disposed;
        private string directoryError;
        private string cleanupError;
        internal Func<DateTime> UtcNow = () => DateTime.UtcNow;
        internal Action<string> BeforePublishHook;
        internal event Action Changed;

        internal string DirectoryError { get { lock (gate) return directoryError; } }
        internal string CleanupError { get { lock (gate) return cleanupError; } }
        internal bool IsRestoring
        {
            get { lock (gate) return batchRestoring || restorePending || retryingPaths.Count > 0; }
        }
        internal bool IsBatchRestoring { get { lock (gate) return batchRestoring; } }
        internal string Notice
        {
            get
            {
                lock (gate)
                {
                    if (directoryError != null) return directoryError;
                    if (suspended.Count > 0) return suspended[0].Reason;
                    return cleanupError;
                }
            }
        }

        internal GuestShares(MainForm main, LanService network, string root)
        {
            this.main = main;
            this.network = network;
            folder = Path.Combine(root, "guest-links");
            normalizedFolder = Path.GetFullPath(folder);
            network.NetworkReset += Suspend;
        }

        internal GuestLink[] Active()
        {
            lock (gate) return opened.Where(item => item.Server.Active).ToArray();
        }

        internal SuspendedGuestShare[] Suspended()
        {
            long now = UtcNow().Ticks;
            lock (gate)
            {
                var snapshot = new SuspendedGuestShare[suspended.Count];
                for (int i = 0; i < suspended.Count; i++)
                {
                    SuspendedGuestShare item = suspended[i];
                    if (!item.Expired && item.UntilTicks != 0 && item.UntilTicks <= now)
                    {
                        snapshot[i] = new SuspendedGuestShare(item.StoragePath, item.Title, item.Port,
                            item.Address, item.UntilTicks, "分享已到期，请清理记录", true, item.Corrupted);
                    }
                    else
                    {
                        snapshot[i] = item;
                    }
                }
                return snapshot;
            }
        }

        internal bool IsRetrying(string storagePath)
        {
            if (string.IsNullOrWhiteSpace(storagePath)) return false;
            string norm = NormalizePath(storagePath);
            lock (gate) return batchRestoring || retryingPaths.Contains(norm);
        }

        internal GuestLink Create(IEnumerable<SendBatch.Item> files, string address)
        {
            int expected;
            lock (gate) expected = revision;
            string identity;
            if (!GuestNetwork.Current(network).TryGetValue(address, out identity))
                throw new IOException("无法确认当前局域网身份，请刷新地址或切换网络后重试");
            AppSettings settings = network.Settings;
            var link = new GuestLink
            {
                Address = address, Network = identity, Token = ToolsService.RandomToken(32),
                Destination = settings.ReceiveFolder, Upload = settings.GuestAllowUpload,
                Text = settings.GuestAllowText,
                Minutes = settings.GuestLifetimeMinutes, Unit = settings.GuestLifetimeUnit
            };
            Open(link, files, expected, null, 0);
            Notify();
            return link;
        }

        private void Open(GuestLink link, IEnumerable<SendBatch.Item> files, int expected,
            string restoredPath, int expectedPathRev)
        {
            var server = new GuestTransfer(files, link.Destination, link.Upload, network.LoopbackOnly,
                link.Minutes, link.Text, link);
            try
            {
                if (restoredPath != null)
                {
                    Action<string> hook = BeforePublishHook;
                    if (hook != null) hook(restoredPath);
                }
                server.Received = (path, name) => main.Ui(() =>
                {
                    main.GuestReceived(path, name);
                    Notify();
                });
                lock (gate)
                {
                    if (disposed || revision != expected)
                    {
                        if (restoredPath != null) throw new StaleRestoreException();
                        throw new IOException("网络已切换，请稍后重试");
                    }
                    if (restoredPath != null)
                    {
                        if (GetPathRevisionLocked(restoredPath) != expectedPathRev
                            || !File.Exists(restoredPath)
                            || opened.Any(item => SamePath(item.StoragePath, restoredPath))
                            || (link.UntilTicks != 0 && link.UntilTicks <= UtcNow().Ticks))
                        {
                            throw new StaleRestoreException();
                        }
                        RemoveSuspendedLocked(restoredPath);
                    }
                    if (link.StoragePath == null) link.Save(folder);
                    link.StoragePath = NormalizePath(link.StoragePath);
                    link.Server = server;
                    opened.Insert(0, link);
                    server.Expired = () => main.Ui(() => ForgetExpired(link));
                    server.Publish();
                }
            }
            catch
            {
                server.Dispose();
                throw;
            }
        }

        private void ForgetExpired(GuestLink link)
        {
            lock (gate)
            {
                if (!opened.Remove(link)) return;
                string norm = NormalizePath(link.StoragePath);
                try
                {
                    File.Delete(norm);
                    BumpPathRevisionLocked(norm);
                    RemoveSuspendedLocked(norm);
                }
                catch (Exception error)
                {
                    PutSuspendedLocked(new SuspendedGuestShare(norm, link.Title, link.Port,
                        link.Address, link.UntilTicks, "分享已到期，清理失败：" + error.Message, true, false));
                }
            }
            Notify();
        }

        internal void End(GuestTransfer server, GuestTransfer.StopReason reason)
        {
            Revoke(server, null, reason);
        }

        internal void EndSuspended(string storagePath)
        {
            Revoke(null, RequireTrustedPath(storagePath), GuestTransfer.StopReason.Manual);
        }

        private void Revoke(GuestTransfer server, string storagePath, GuestTransfer.StopReason reason)
        {
            lock (gate)
            {
                // 待恢复列表的点击可能晚于原链接重新开放，须在同一把锁下核对当前实例。
                var link = server == null
                    ? opened.Find(item => SamePath(item.StoragePath, storagePath))
                    : opened.Find(item => item.Server == server);
                if (server != null && link == null) return;
                if (link != null) storagePath = link.StoragePath;
                // File.Delete 对不存在的文件是幂等的。先查 Exists 会把访问失败也当作已撤销。
                File.Delete(storagePath);
                BumpPathRevisionLocked(storagePath);
                RemoveSuspendedLocked(storagePath);
                cleanupError = null;
                if (link != null)
                {
                    opened.Remove(link);
                    server = link.Server;
                    server.RequestEnd(reason);
                }
            }
            if (server != null) Task.Run(() =>
            {
                server.End(reason);
                main.Ui(() =>
                {
                    lock (gate)
                    {
                        if (server.CleanupError != null) cleanupError = server.CleanupError;
                    }
                    Notify();
                });
            });
            Notify();
        }

        internal void Retry(string storagePath)
        {
            string norm = RequireTrustedPath(storagePath);
            int expected;
            int pathRev;
            lock (gate)
            {
                if (disposed || batchRestoring || retryingPaths.Contains(norm)) return;
                if (opened.Any(item => SamePath(item.StoragePath, norm)))
                {
                    RemoveSuspendedLocked(norm);
                    return;
                }
                expected = revision;
                pathRev = GetPathRevisionLocked(norm);
                retryingPaths.Add(norm);
            }
            Notify();
            Task.Run(() =>
            {
                try
                {
                    var addresses = network.NetworkAvailable
                        ? GuestNetwork.Current(network)
                        : new Dictionary<string, string>();
                    RestoreOne(norm, expected, addresses, pathRev);
                }
                finally
                {
                    bool resume;
                    lock (gate)
                    {
                        if (revision == expected) retryingPaths.Remove(norm);
                        resume = !disposed && revision == expected && retryingPaths.Count == 0 && restorePending;
                    }
                    if (resume) RestoreIfCurrent(expected);
                    else main.Ui(Notify);
                }
            });
        }

        private void Notify()
        {
            Action changed = Changed;
            if (changed != null) changed();
        }

        internal void Restore()
        {
            RestoreIfCurrent(null);
        }

        private void RestoreIfCurrent(int? requestedRevision)
        {
            int expected;
            lock (gate)
            {
                if (disposed || batchRestoring || requestedRevision.HasValue && requestedRevision != revision) return;
                if (retryingPaths.Count > 0)
                {
                    restorePending = true;
                    return;
                }
                restorePending = false;
                batchRestoring = true;
                expected = ++revision;
            }
            main.Ui(Notify);
            Task.Run(() =>
            {
                try
                {
                    string[] rawPaths;
                    try
                    {
                        rawPaths = Directory.GetFiles(folder, "*.link");
                    }
                    catch (DirectoryNotFoundException)
                    {
                        rawPaths = new string[0];
                    }
                    catch (Exception error)
                    {
                        lock (gate)
                        {
                            if (disposed || expected != revision) return;
                            directoryError = "无法读取分享记录目录：" + error.Message;
                            batchRestoring = false;
                        }
                        main.Ui(Notify);
                        return;
                    }

                    var paths = rawPaths.Select(NormalizePath).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                    var seen = new HashSet<string>(paths, StringComparer.OrdinalIgnoreCase);
                    lock (gate)
                    {
                        if (disposed || expected != revision) return;
                        directoryError = null;
                        suspended.RemoveAll(item => !seen.Contains(item.StoragePath));
                    }
                    var addresses = paths.Length > 0 && network.NetworkAvailable
                        ? GuestNetwork.Current(network)
                        : new Dictionary<string, string>();
                    foreach (string path in paths)
                    {
                        int pathRev;
                        lock (gate)
                        {
                            if (disposed || expected != revision) return;
                            pathRev = GetPathRevisionLocked(path);
                        }
                        RestoreOne(path, expected, addresses, pathRev);
                    }
                    lock (gate)
                    {
                        if (disposed || expected != revision) return;
                        suspended.RemoveAll(item => opened.Any(active => SamePath(active.StoragePath, item.StoragePath)));
                        if (suspended.Count == 0 && directoryError == null) cleanupError = null;
                        batchRestoring = false;
                    }
                    main.Ui(Notify);
                }
                catch (Exception error)
                {
                    lock (gate)
                    {
                        if (disposed || expected != revision) return;
                        directoryError = "无法恢复临时分享：" + error.Message;
                        batchRestoring = false;
                    }
                    main.Ui(Notify);
                }
            });
        }

        private void RestoreOne(string normPath, int expected, Dictionary<string, string> addresses, int pathRev)
        {
            lock (gate)
            {
                if (disposed || expected != revision || GetPathRevisionLocked(normPath) != pathRev) return;
                if (opened.Any(item => SamePath(item.StoragePath, normPath)))
                {
                    RemoveSuspendedLocked(normPath);
                    return;
                }
            }
            GuestLink link;
            try
            {
                link = GuestLink.Read(normPath);
            }
            catch (FileNotFoundException)
            {
                RemoveSuspendedIfCurrent(expected, pathRev, normPath);
                return;
            }
            catch (Exception error)
            {
                PutSuspendedIfCurrent(expected, pathRev, normPath, new SuspendedGuestShare(
                    normPath, null, 0, null, 0, "记录无法读取或已损坏：" + error.Message, false, true));
                return;
            }

            if (link.UntilTicks != 0 && link.UntilTicks <= UtcNow().Ticks)
            {
                TryCleanExpired(expected, pathRev, normPath, link);
                return;
            }

            string identity;
            if (!addresses.TryGetValue(link.Address, out identity) || identity != link.Network)
            {
                PutSuspendedIfCurrent(expected, pathRev, normPath, new SuspendedGuestShare(
                    normPath, link.Title, link.Port, link.Address, link.UntilTicks,
                    "请连回原局域网，确认本机地址为 " + link.Address + " 后重试", false, false));
                return;
            }

            try
            {
                var files = link.Files.Select(file => new SendBatch.Item
                {
                    Path = file.Path, Relative = file.Relative
                });
                Open(link, files, expected, normPath, pathRev);
                main.Ui(Notify);
            }
            catch (StaleRestoreException)
            {
                // 恢复在发布前已被撤销、切网或已有同路径开放实例，丢弃过时结果。
            }
            catch (SocketException)
            {
                PutSuspendedIfCurrent(expected, pathRev, normPath, new SuspendedGuestShare(
                    normPath, link.Title, link.Port, link.Address, link.UntilTicks,
                    "原端口 " + link.Port + " 被占用，请释放后重试", false, false));
            }
            catch (Exception error)
            {
                if (link.UntilTicks != 0 && link.UntilTicks <= UtcNow().Ticks)
                {
                    TryCleanExpired(expected, pathRev, normPath, link);
                    return;
                }
                PutSuspendedIfCurrent(expected, pathRev, normPath, new SuspendedGuestShare(
                    normPath, link.Title, link.Port, link.Address, link.UntilTicks,
                    error.Message, false, false));
            }
        }

        private void TryCleanExpired(int expected, int pathRev, string normPath, GuestLink link)
        {
            lock (gate)
            {
                if (disposed || expected != revision || GetPathRevisionLocked(normPath) != pathRev) return;
                if (opened.Any(item => SamePath(item.StoragePath, normPath))) return;
                try
                {
                    File.Delete(normPath);
                    BumpPathRevisionLocked(normPath);
                    RemoveSuspendedLocked(normPath);
                }
                catch (Exception error)
                {
                    PutSuspendedLocked(new SuspendedGuestShare(normPath, link.Title, link.Port,
                        link.Address, link.UntilTicks, "分享已到期，清理失败：" + error.Message, true, false));
                }
            }
        }

        private void PutSuspendedIfCurrent(int expected, int pathRev, string normPath, SuspendedGuestShare item)
        {
            lock (gate)
            {
                if (disposed || expected != revision || GetPathRevisionLocked(normPath) != pathRev) return;
                if (opened.Any(active => SamePath(active.StoragePath, normPath))) return;
                PutSuspendedLocked(item);
            }
        }

        private void RemoveSuspendedIfCurrent(int expected, int pathRev, string normPath)
        {
            lock (gate)
            {
                if (disposed || expected != revision || GetPathRevisionLocked(normPath) != pathRev) return;
                RemoveSuspendedLocked(normPath);
            }
        }

        private void PutSuspendedLocked(SuspendedGuestShare item)
        {
            int index = suspended.FindIndex(existing => SamePath(existing.StoragePath, item.StoragePath));
            if (index >= 0) suspended[index] = item;
            else suspended.Add(item);
        }

        private void RemoveSuspendedLocked(string normPath)
        {
            suspended.RemoveAll(existing => SamePath(existing.StoragePath, normPath));
        }

        private int GetPathRevisionLocked(string normPath)
        {
            int value;
            return pathRevisions.TryGetValue(normPath, out value) ? value : 0;
        }

        private void BumpPathRevisionLocked(string normPath)
        {
            pathRevisions[normPath] = GetPathRevisionLocked(normPath) + 1;
        }

        private string RequireTrustedPath(string storagePath)
        {
            if (string.IsNullOrWhiteSpace(storagePath)) throw new IOException("分享记录路径无效");
            string full = NormalizePath(storagePath);
            string dir = Path.GetDirectoryName(full);
            if (!string.Equals(dir, normalizedFolder, StringComparison.OrdinalIgnoreCase)
                || !string.Equals(Path.GetExtension(full), ".link", StringComparison.OrdinalIgnoreCase))
            {
                throw new IOException("分享记录路径不受信任");
            }
            return full;
        }

        private static string NormalizePath(string path)
        {
            return Path.GetFullPath(path);
        }

        private static bool SamePath(string left, string right)
        {
            if (left == null || right == null) return false;
            return string.Equals(left, right, StringComparison.OrdinalIgnoreCase);
        }

        private void Suspend()
        {
            GuestLink[] previous;
            int expected;
            lock (gate)
            {
                expected = ++revision;
                batchRestoring = false;
                restorePending = false;
                retryingPaths.Clear();
                previous = opened.ToArray();
                opened.Clear();
                foreach (var link in previous) link.Server.RequestEnd(GuestTransfer.StopReason.Network);
            }
            main.Ui(Notify);
            Task.Run(() =>
            {
                foreach (var link in previous) link.Server.End(GuestTransfer.StopReason.Network);
                main.Ui(() =>
                {
                    lock (gate) if (disposed || expected != revision) return;
                    Notify();
                    RestoreIfCurrent(expected);
                });
            });
        }

        public void Dispose()
        {
            network.NetworkReset -= Suspend;
            GuestLink[] previous;
            lock (gate)
            {
                disposed = true;
                batchRestoring = false;
                restorePending = false;
                retryingPaths.Clear();
                previous = opened.ToArray();
                opened.Clear();
                suspended.Clear();
            }
            foreach (var link in previous) link.Server.Dispose();
        }
    }
}
