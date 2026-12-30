using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    public sealed class AppSettings
    {
        private int port = 2425;
        public int Port
        {
            get { return port; }
            set
            {
                port = value >= 1024 && value <= 65535 ? value : 2425;
                HasConfiguredPort = true;
            }
        }
        internal bool HasConfiguredPort { get; private set; }
        public const int MinFileLimit = 100;
        public const int MaxFileLimit = 50000;
        private int batchFileLimit = 5000;
        private int pendingFileLimit = 10000;
        public int BatchFileLimit
        {
            get { return batchFileLimit; }
            set { batchFileLimit = value >= MinFileLimit && value <= MaxFileLimit ? value : 5000; }
        }
        public int PendingFileLimit
        {
            get { return pendingFileLimit; }
            set { pendingFileLimit = value >= MinFileLimit && value <= MaxFileLimit ? value : 10000; }
        }
        private int concurrentReceiveLimit = 3;
        internal const int MaxDownloadKiB = 1048576;
        private int downloadLimitKiB;
        public int DownloadLimitKiB
        {
            get { return downloadLimitKiB; }
            set { downloadLimitKiB = value >= 0 && value <= MaxDownloadKiB ? value : 0; }
        }
        public int ConcurrentReceiveLimit
        {
            get { return concurrentReceiveLimit; }
            set { concurrentReceiveLimit = value >= 1 && value <= 6 ? value : 3; }
        }
        public const int DefaultGuestLifetimeMinutes = 60, MaxGuestLifetimeDays = 36500;
        public const int MaxGuestLifetimeHours = MaxGuestLifetimeDays * 24;
        public const int MaxGuestLifetimeMinutes = MaxGuestLifetimeDays * 1440;
        public const string GuestUnitMinutes = "minutes", GuestUnitHours = "hours";
        public const string GuestUnitDays = "days", GuestUnitNever = "never";
        private int guestLifetimeMinutes = DefaultGuestLifetimeMinutes;
        private string guestLifetimeUnit = GuestUnitMinutes;
        public int GuestLifetimeMinutes
        {
            get
            {
                return guestLifetimeUnit == GuestUnitNever ? 0
                    : guestLifetimeMinutes >= 1 && guestLifetimeMinutes <= MaxGuestLifetimeMinutes
                        ? guestLifetimeMinutes : DefaultGuestLifetimeMinutes;
            }
            set
            {
                if (value == 0) { guestLifetimeMinutes = 0; return; }
                guestLifetimeMinutes = value >= 1 && value <= MaxGuestLifetimeMinutes
                    ? value : DefaultGuestLifetimeMinutes;
                if (guestLifetimeUnit == GuestUnitNever) guestLifetimeUnit = GuestUnitMinutes;
            }
        }
        public string GuestLifetimeUnit
        {
            get
            {
                if (guestLifetimeUnit == GuestUnitNever) return GuestUnitNever;
                int m = GuestLifetimeMinutes;
                if (guestLifetimeUnit == GuestUnitDays && m % 1440 == 0) return GuestUnitDays;
                if (guestLifetimeUnit == GuestUnitHours && m % 60 == 0) return GuestUnitHours;
                return GuestUnitMinutes;
            }
            set
            {
                string unit = NormalizeGuestLifetimeUnit(value);
                guestLifetimeUnit = unit.Length == 0 ? GuestUnitMinutes : unit;
                if (guestLifetimeUnit == GuestUnitNever) guestLifetimeMinutes = 0;
            }
        }
        public bool GuestAllowUpload { get; set; }
        public bool GuestAllowText { get; set; }
        public string GuestPreferredAddress { get; set; }
        public static string NormalizeGuestLifetimeUnit(string value)
        {
            return value == GuestUnitMinutes || value == GuestUnitHours ||
                value == GuestUnitDays || value == GuestUnitNever ? value : "";
        }
        public string DeviceId { get; set; }
        public string Avatar { get; set; }
        public string Nickname { get; set; }
        public string Group { get; set; }
        public string Signature { get; set; }
        public bool CloseToTray { get; set; }
        public bool StartWithWindows { get; set; }
        public int MainWindowHotkey { get; set; }
        public bool Notifications { get; set; }
        public bool AutoCheckUpdates { get; set; }
        public bool DiagnosticsEnabled { get; set; }
        public bool AllowLanClipboardPush { get; set; }
        public string[] ClipboardSyncPeers { get; set; }
        public bool DarkMode { get; set; }
        public bool FollowSystemTheme { get; set; }
        public string Accent { get; set; }
        private string language = "zh";
        public string Language
        {
            get { return language; }
            set { language = NormalizeLanguage(value); }
        }
        public static string NormalizeLanguage(string value)
        {
            return !String.IsNullOrEmpty(value) &&
                String.Equals(value.Trim(), "en", StringComparison.OrdinalIgnoreCase) ? "en" : "zh";
        }
        public int ChatFontSize { get; set; }
        public string ChatBackground { get; set; }
        public string BackgroundImage { get; set; }
        public bool AutoReceiveFiles { get; set; }
        public bool AutoRetryTransfers { get; set; }
        public bool AutoSendDroppedFiles { get; set; }
        public string ReceiveFolder { get; set; }
        public WindowPlacement Window { get; set; }
        public WindowPlacement TransferWindow { get; set; }
        public WindowPlacement GuestWindow { get; set; }
        public WindowPlacement HistoryWindow { get; set; }
        internal AppSettings WithHistoryWindow(WindowPlacement placement)
        {
            var copy = (AppSettings)MemberwiseClone();
            copy.HistoryWindow = placement;
            return copy;
        }
        public const int DefaultSidebarWidth = 240;
        public int SidebarWidth { get; set; }
        public string[] KnownPeers { get; set; }
        public SavedConversation[] Conversations { get; set; }
        public static string DefaultReceiveFolder
        {
            get
            {
                string docs = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
                return Path.Combine(docs, "飞Q接收文件");
            }
        }

        public AppSettings()
        {
            DeviceId = Guid.NewGuid().ToString("N");
            Avatar = "default";
            Nickname = Environment.UserName;
            Group = "我的局域网";
            Signature = "在同一个局域网，简单聊一聊。";
            CloseToTray = true;
            Notifications = true;
            AutoCheckUpdates = true;
            AutoReceiveFiles = true;
            ReceiveFolder = DefaultReceiveFolder;
            StartWithWindows = false;
            MainWindowHotkey = 0;
            DiagnosticsEnabled = false;
            AutoRetryTransfers = false;
            AutoSendDroppedFiles = false;
            language = "zh";
            ChatFontSize = 10;
            ChatBackground = "orbits";
            BackgroundImage = "";
            GuestPreferredAddress = "";
            KnownPeers = new string[0];
            ClipboardSyncPeers = new string[0];
            Conversations = new SavedConversation[0];
            SidebarWidth = DefaultSidebarWidth;
        }

        public static IPEndPoint ParseKnownPeer(string value)
        {
            string[] parts = (value ?? "").Split(':');
            IPAddress address;
            int port;
            if (parts.Length != 2 ||
                parts[0].Split('.').Length != 4 ||
                !IPAddress.TryParse(parts[0], out address) ||
                address.AddressFamily != AddressFamily.InterNetwork ||
                !Int32.TryParse(parts[1], out port) ||
                port < 1024 || port > 65535)
            {
                return null;
            }
            return new IPEndPoint(address, port);
        }

        internal static bool AutoRetryReceiveState(string state, bool autoReceive)
        {
            return ReceiveRetryPolicy.Eligible(ReceiveRetryPolicy.Legacy(state), autoReceive);
        }

        internal static bool AutoRetrySendState(string state, bool recoverLegacyIdentityFailure = false)
        {
            SendRetry policy = LegacySendRetry(state);
            return policy == SendRetry.Retryable || recoverLegacyIdentityFailure && policy == SendRetry.LegacyIdentity;
        }
        internal static bool LegacyManualRetry(string state)
        {
            return state == ChatRecord.StoppedText || state == "设备身份核对未通过，未确认送达" ||
                state == "设备信任已撤销，未确认送达" || state == "未确认送达";
        }

        internal static SendRetry LegacySendRetry(string state)
        {
            // 0.9.8 将 TLS 断流也记为这个旧状态；恢复入口须先核对已信任设备，投递时再次认证。
            if (state == "等待确认") return SendRetry.AwaitingAck;
            if (LegacyManualRetry(state)) return SendRetry.Manual;
            if (state == "身份核对未通过，未确认送达") return SendRetry.LegacyIdentity;
            string[] retryable =
            {
                ChatRecord.WaitingText,
                "网络已切换，未确认送达",
                "上次退出，未确认送达",
                "已退出，未确认送达",
                "已断开，未确认送达",
                "未确认送达，请检查网络后重发",
                "发送失败"
            };
            return retryable.Contains(state) ? SendRetry.Retryable : SendRetry.Stopped;
        }

        public static string[] NormalizeKnownPeers(IEnumerable<string> values)
        {
            return (values ?? new string[0])
                .Select(ParseKnownPeer)
                .Where(p => p != null)
                .Select(p => p.ToString())
                .Distinct()
                .Take(2000)
                .ToArray();
        }
    }

    public sealed class SavedConversation
    {
        public string DeviceId { get; set; }
        public string Avatar { get; set; }
        public string Fingerprint { get; set; }
        public string ConversationId { get; set; }
        public string Endpoint { get; set; }
        public string Login { get; set; }
        public string Host { get; set; }
        public string Nickname { get; set; }
        public string Group { get; set; }
        public string Preview { get; set; }
        public long MessageUtcTicks { get; set; }
        public int Unread { get; set; }
        public string Note { get; set; }
        public bool Pinned { get; set; }
        public bool Hidden { get; set; }
        public int ConversationNumber { get; set; }

        [ScriptIgnore]
        public string Id
        {
            get { return ConversationId ?? (DeviceId == null ? Endpoint + "/" + Login : "device:" + DeviceId); }
        }

        public Peer OfflinePeer()
        {
            // 历史资料不是当前在线或编码能力的证据；真正收到报文后再更新同一个 Peer。
            return new Peer
            {
                ConversationId = Id,
                DeviceId = DeviceId,
                Avatar = Avatar,
                Fingerprint = Fingerprint,
                Endpoint = AppSettings.ParseKnownPeer(Endpoint),
                Login = Login,
                Host = Host,
                Nickname = Nickname,
                Group = Group,
                Online = false,
                Utf8 = false,
                Note = Note,
                Pinned = Pinned,
                Hidden = Hidden,
                ConversationNumber = ConversationNumber
            };
        }

        public bool SameAs(SavedConversation other)
        {
            return Fingerprint == other.Fingerprint &&
                DeviceId == other.DeviceId &&
                Avatar == other.Avatar &&
                Id == other.Id &&
                Endpoint == other.Endpoint &&
                Login == other.Login &&
                Host == other.Host &&
                Nickname == other.Nickname &&
                Group == other.Group &&
                Preview == other.Preview &&
                MessageUtcTicks == other.MessageUtcTicks &&
                Unread == other.Unread &&
                Note == other.Note &&
                Pinned == other.Pinned &&
                Hidden == other.Hidden &&
                ConversationNumber == other.ConversationNumber;
        }

        public static SavedConversation[] Normalize(IEnumerable<SavedConversation> values)
        {
            var result = new Dictionary<string, SavedConversation>();
            foreach (SavedConversation item in values ?? new SavedConversation[0])
            {
                if (item == null || item.Login == null ||
                    item.Login.Length > 128 || Protocol.Field(item.Login) != item.Login)
                {
                    continue;
                }
                IPEndPoint endpoint = AppSettings.ParseKnownPeer(item.Endpoint);
                if (endpoint == null) continue;
                string preview = MessageText.NormalizeLineBreaks(item.Preview)
                    .Replace('\0', ' ')
                    .Replace('\n', ' ');
                var clean = new SavedConversation
                {
                    Endpoint = endpoint.ToString(),
                    Login = item.Login,
                    DeviceId = Protocol.NormalizeStoredDeviceId(item.DeviceId),
                    Avatar = Protocol.NormalizeAvatar(item.Avatar),
                    Fingerprint = SecureIdentity.ValidFingerprint(item.Fingerprint) ? item.Fingerprint : null,
                    ConversationId = String.IsNullOrEmpty(item.ConversationId)
                        ? null
                        : Protocol.Prefix(item.ConversationId, 256),
                    Note = Protocol.Prefix((item.Note ?? "").Trim(), 64),
                    Pinned = item.Pinned,
                    Hidden = item.Hidden,
                    ConversationNumber = item.ConversationNumber > 0 && item.ConversationNumber <= 1000000
                        ? item.ConversationNumber
                        : 0,
                    Host = Protocol.Prefix(item.Host ?? "", 128),
                    Nickname = Protocol.Prefix(
                        String.IsNullOrWhiteSpace(item.Nickname) ? item.Login : item.Nickname,
                        128),
                    Group = Protocol.Prefix(item.Group ?? "我的局域网", 128),
                    Preview = Protocol.Prefix(preview, 160),
                    MessageUtcTicks = item.MessageUtcTicks > 0 && item.MessageUtcTicks <= DateTime.MaxValue.Ticks
                        ? item.MessageUtcTicks
                        : 0,
                    Unread = Math.Max(0, Math.Min(1000000, item.Unread))
                };
                result[clean.Id] = clean;
                if (result.Count >= 2000) break;
            }
            return result.Values.OrderBy(c => c.Id, StringComparer.Ordinal).ToArray();
        }
    }

    public sealed class WindowPlacement
    {
        // 旧版聊天记录只写宽高，序列化的 (0, 0) 与用户主动贴到屏幕左上角要能区分。
        public bool HasPosition { get; set; }
        public int X { get; set; }
        public int Y { get; set; }
        public int Width { get; set; }
        public int Height { get; set; }
        public bool Maximized { get; set; }
    }

    public static class ReceiveStorage
    {
        internal static readonly HashSet<string> ActivePartials =
            new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        public static string Folder(string value)
        {
            if (String.IsNullOrWhiteSpace(value)) throw new ArgumentException("请选择文件保存文件夹。");
            string path = Environment.ExpandEnvironmentVariables(value.Trim());
            // 拒绝驱动器相对路径和设备路径，避免保存位置依赖进程当前目录。
            string root = Path.GetPathRoot(path);
            bool badDriveRelative = path.Length > 1 && path[1] == ':' &&
                (path.Length < 3 || (path[2] != '\\' && path[2] != '/'));
            if (!Path.IsPathRooted(path) || root == @"\" || root == "/" ||
                path.StartsWith(@"\\?\") || path.StartsWith(@"\\.\") || badDriveRelative)
            {
                throw new ArgumentException("请输入完整的文件夹路径。");
            }
            return Path.GetFullPath(path);
        }

        public static string Destination(string folder, string name)
        {
            if (!Protocol.SafeFileName(name)) throw new IOException("不安全的文件名。");
            string root = Folder(folder);
            Directory.CreateDirectory(root);
            return Path.Combine(root, name);
        }

        public static void ValidateWritable(string folder)
        {
            string path = Folder(folder);
            Directory.CreateDirectory(path);
            // 只创建并清理本次探测文件，不修改文件夹内已有内容。
            string probe = Path.Combine(path, ".feiq-write-" + Guid.NewGuid().ToString("N") + ".tmp");
            using (var stream = new FileStream(
                probe,
                FileMode.CreateNew,
                FileAccess.Write,
                FileShare.None,
                1,
                FileOptions.DeleteOnClose))
            {
            }
        }

        internal static bool LinkedDirectory(string directory)
        {
            for (string current = directory; current != null; current = Path.GetDirectoryName(current))
            {
                if (Directory.Exists(current) &&
                    (File.GetAttributes(current) & FileAttributes.ReparsePoint) != 0)
                {
                    return true;
                }
            }
            return false;
        }

        public static void DeletePartialAndEmptyParents(string receiveRoot, string partPath, string relativePath)
        {
            string root = Folder(receiveRoot);
            if (root.Length > Path.GetPathRoot(root).Length)
            {
                root = root.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            }
            string prefix = root.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) +
                Path.DirectorySeparatorChar;
            string part = Path.GetFullPath(partPath);
            if (!part.StartsWith(prefix, StringComparison.OrdinalIgnoreCase) ||
                relativePath != null && !Protocol.SafeRelativePath(relativePath) ||
                LinkedDirectory(Path.GetDirectoryName(part)))
            {
                throw new IOException("断点路径不在接收目录内或包含链接，未清理。");
            }
            if (File.Exists(part))
            {
                if ((File.GetAttributes(part) & FileAttributes.ReparsePoint) != 0)
                {
                    throw new IOException("断点文件不能是链接，未清理。");
                }
                File.Delete(part);
            }
            if (relativePath == null) return;
            string directory = Path.GetDirectoryName(part);
            while (!String.Equals(directory, root, StringComparison.OrdinalIgnoreCase))
            {
                if (directory == null || !directory.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                {
                    return;
                }
                try
                {
                    if (!Directory.Exists(directory))
                    {
                        directory = Path.GetDirectoryName(directory);
                        continue;
                    }
                    if ((File.GetAttributes(directory) & FileAttributes.ReparsePoint) != 0 ||
                        Directory.EnumerateFileSystemEntries(directory).Any())
                    {
                        return;
                    }
                    Directory.Delete(directory);
                    directory = Path.GetDirectoryName(directory);
                }
                catch (IOException) { return; }
                catch (UnauthorizedAccessException) { return; }
            }
        }

        public static int CleanExpiredPartials(string receiveRoot, DateTime utcNow)
        {
            string root = Folder(receiveRoot);
            if (!Directory.Exists(root) || LinkedDirectory(root)) return 0;
            int removed = 0;
            var folders = new Stack<string>();
            folders.Push(root);
            while (folders.Count > 0)
            {
                string[] entries;
                try { entries = Directory.GetFileSystemEntries(folders.Pop()); }
                catch (IOException) { continue; }
                catch (UnauthorizedAccessException) { continue; }
                foreach (string path in entries)
                {
                    try
                    {
                        FileAttributes attributes = File.GetAttributes(path);
                        if ((attributes & FileAttributes.ReparsePoint) != 0) continue;
                        if ((attributes & FileAttributes.Directory) != 0)
                        {
                            folders.Push(path);
                            continue;
                        }
                        string name = Path.GetFileName(path);
                        if (name.Length != 75 ||
                            !name.StartsWith(".feiq-", StringComparison.Ordinal) ||
                            !name.EndsWith(".part", StringComparison.Ordinal) ||
                            name.Substring(6, 64).Any(c => !Uri.IsHexDigit(c)) ||
                            File.GetLastWriteTimeUtc(path) >= utcNow.AddHours(-24))
                        {
                            continue;
                        }
                        // 活跃接收持有独占句柄；占用、权限不足或并发变更均留给下一次清理。
                        lock (ActivePartials)
                        {
                            if (ActivePartials.Contains(path)) continue;
                            using (var probe = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.None))
                            {
                            }
                            if (File.GetLastWriteTimeUtc(path) >= utcNow.AddHours(-24)) continue;
                            File.Delete(path);
                            removed++;
                        }
                    }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            }
            return removed;
        }
    }

    public sealed class Peer
    {
        public string DeviceId;
        public string ConversationId;
        internal string AvatarDigest;
        public string Fingerprint;
        public string Avatar;
        public string Id
        {
            get { return ConversationId ?? (DeviceId == null ? Endpoint + "/" + Login : "device:" + DeviceId); }
        }
        public IPEndPoint Endpoint;
        public string Login;
        public string Host;
        public string Nickname;
        public string Group;
        public string Note;
        public bool Pinned;
        public bool Hidden;
        public int ConversationNumber;
        public bool DuplicateName;
        public string BaseDisplayName
        {
            get { return (String.IsNullOrWhiteSpace(Note) ? Nickname : Note) ?? ""; }
        }
        public string NameSuffix
        {
            get { return DuplicateName ? " · #" + ConversationNumber : ""; }
        }
        public string DisplayName
        {
            get { return BaseDisplayName + NameSuffix; }
        }

        public static void UpdateConversationNames(IEnumerable<Peer> peers)
        {
            // 使用完整联系人集合（含隐藏项），编号不随筛选、上线或列表排序变化。
            List<Peer> all = peers.ToList();
            var seen = new HashSet<int>();
            var used = new HashSet<int>(
                all
                    .Where(p => p.ConversationNumber > 0 && p.ConversationNumber <= 1000000)
                    .Select(p => p.ConversationNumber));
            int next = used.DefaultIfEmpty(0).Max();
            foreach (Peer peer in all.OrderBy(p => p.Id, StringComparer.Ordinal))
            {
                if (peer.ConversationNumber <= 0 ||
                    peer.ConversationNumber > 1000000 ||
                    !seen.Add(peer.ConversationNumber))
                {
                    // 损坏配置带来极大编号时回填空号，不能生成下次读取又被判无效的值。
                    do
                    {
                        next = next >= 1000000 ? 1 : next + 1;
                    }
                    while (used.Contains(next));
                    peer.ConversationNumber = next;
                    used.Add(next);
                    seen.Add(next);
                }
                peer.DuplicateName = false;
            }
            foreach (var group in all.GroupBy(p => p.BaseDisplayName.Trim(), StringComparer.OrdinalIgnoreCase))
            {
                if (group.Skip(1).Any())
                {
                    foreach (Peer peer in group) peer.DuplicateName = true;
                }
            }
        }

        public bool Utf8;
        public bool Online;
        public DateTime LastSeen;
        // 在线复核只用单调时钟和连续未回应的单播探测数；改系统时间或休眠恢复不会造成长期假在线或集体掉线。
        internal TimeSpan Seen;
        internal TimeSpan Probed;
        internal int Misses;
        internal TimeSpan? NextSync;
        public override string ToString() { return Nickname; }
    }

    public sealed class FileTransferState
    {
        internal const string AwaitingSave = "已发送，等待校验保存";
        internal const string PeerPaused = "对方已暂停";
        internal const string ReplaySending = "重新发送中";
        internal const string ReplayAwaitingSave = "重新发送完毕，等待校验保存";
        internal const string ReplayInterrupted = "重新发送中断，保留上次结果";
        private string replayStatus;
        private int replayPercent;
        private static readonly string currentSession = Guid.NewGuid().ToString("N");

        public FileTransferState()
        {
            Session = currentSession;
        }

        public string Session { get; set; }
        public int Id { get; set; }
        public string Name { get; set; }
        public long Size { get; set; }
        public long Modified { get; set; }
        public string Sha256 { get; set; }
        public string RelativePath { get; set; }
        public int Percent { get; set; }
        private string status;
        public string Status {
            get { return status; }
            set { if (status != null && status != value) ReceiveRetryCode = null; status = value; }
        }
        public int? ReceiveRetryCode { get; set; }
        internal ReceiveRetry RetryPolicy
        {
            get { return ReceiveRetryCode.HasValue ? (ReceiveRetry)ReceiveRetryCode.Value : ReceiveRetryPolicy.Legacy(Status); }
        }
        internal void SetReceiveStatus(string label, ReceiveRetry policy)
        {
            Status = label;
            ReceiveRetryCode = (int)policy;
        }
        public string LocalPath { get; set; }
        private double bytesPerSecond;
        internal long RateSample { get; private set; }
        private bool waitingForData;
        [ScriptIgnore] public double BytesPerSecond
        {
            get { return bytesPerSecond; }
            set
            {
                bytesPerSecond = value;
                waitingForData = false;
                RateSample++;
            }
        }

        internal bool ExpireRate(long sample)
        {
            if (sample != RateSample || bytesPerSecond <= 0 || !MovingBytes(DisplayStatus())) return false;
            bytesPerSecond = 0;
            waitingForData = true;
            return true;
        }

        internal string ProgressStage(string stage)
        {
            // 已保存回执仍按原状态持久化，聊天和任务列表只缩短展示文字。
            if (stage == "对方已校验保存") return "对方已保存";
            if (stage == "传输中断或保存确认未送达") return DisplayPercent >= 100 ? "待对方确认" : "传输中断";
            if (stage == AwaitingSave) return "等待对方保存";
            if (stage == ReplayAwaitingSave) return "重发待确认";
            if (stage == ReplayInterrupted) return "重发中断";
            return waitingForData && MovingBytes(stage) ? stage + " · 等待数据" : stage;
        }
        public string Error { get; set; }
        // 曾经保存过又删除本机文件；重新接收遇到邀请失效时据此恢复「本机文件已删除」，不改写成对方取消。
        public bool SavedBefore { get; set; }

        internal FileTransferState Copy()
        {
            return (FileTransferState)MemberwiseClone();
        }

        internal void MarkCurrent()
        {
            Session = currentSession;
        }

        internal static bool MovingBytes(string state)
        {
            return state == "发送中" ||
                state == ReplaySending ||
                (state ?? "").StartsWith("接收中", StringComparison.Ordinal);
        }

        internal static bool OutgoingEnded(string state)
        {
            return state == "对方已校验保存" ||
                state == "已发送（非保存确认）" ||
                state == "已取消发送" ||
                state == "对方已拒绝" ||
                state == "原附件已改变" ||
                state == "设备信任已撤销，已停止发送";
        }

        internal static bool Finishing(string state)
        {
            if (state == null) return false;
            return state == AwaitingSave ||
                state == ReplayAwaitingSave ||
                state.StartsWith("正在校验", StringComparison.Ordinal) ||
                state.StartsWith("正在核验", StringComparison.Ordinal) ||
                state.StartsWith("保存中", StringComparison.Ordinal);
        }

        internal static bool Connecting(string state)
        {
            // “连接中断”也是合法的历史状态，不能按“连接中”前缀识别。
            return state == "连接中" || (state != null && state.StartsWith("连接中 · ", StringComparison.Ordinal));
        }

        internal static bool ActiveStage(string state)
        {
            return MovingBytes(state) || Finishing(state) || state == "排队中" || Connecting(state);
        }

        internal static bool TaskEnded(string state)
        {
            return state != null && (IncomingBatchState.WasStored(state) || state == "对方已校验保存"
                || state.Contains("已拒绝") || state.Contains("已取消发送") || state == "原附件已改变"
                || state == "文件已删除或不可用" || state == IncomingBatchState.Imported);
        }

        internal static bool ShowsPercent(string state, int percent)
        {
            return percent > 0 ||
                ActiveStage(state) ||
                state == "等待对方接收" ||
                (state ?? "").StartsWith("待接收", StringComparison.Ordinal) ||
                state == "已暂停";
        }

        internal int DisplayPercent
        {
            get
            {
                if (replayStatus != null) return replayPercent;
                if (Status == "已保存" || Status == "对方已校验保存") return 100;
                return Status == "本机文件已删除" ? 0 : Math.Max(0, Math.Min(100, Percent));
            }
        }

        internal bool SetOutgoingProgress(int percent, string state, double speed)
        {
            BytesPerSecond = speed;
            if (state == ReplayInterrupted)
            {
                replayStatus = null;
                return false;
            }
            if (state == ReplaySending || state == ReplayAwaitingSave)
            {
                replayStatus = state;
                replayPercent = Math.Max(0, Math.Min(100, percent));
                return false;
            }
            replayStatus = null;
            Percent = percent;
            Status = state;
            MarkCurrent();
            return true;
        }

        internal bool ClearReplay()
        {
            bool changed = replayStatus != null;
            replayStatus = null;
            replayPercent = 0;
            if (changed) BytesPerSecond = 0;
            return changed;
        }

        public string DisplayStatus()
        {
            if (replayStatus != null) return replayStatus;
            if (Session != currentSession && Status == AwaitingSave)
            {
                return "上次发送完毕，保存未确认";
            }
            if (Session != currentSession &&
                (Status == "等待对方接收" || ActiveStage(Status) || (Status ?? "").StartsWith("待接收")))
            {
                return "历史邀请 · 无活动传输";
            }
            return Status;
        }
    }

    internal sealed class ReceivedFilesDeletionResult
    {
        internal int DeletedCount;
        internal int SkippedDeletedCount;
        internal int UnreceivedCount;
        internal int FailedCount;
        internal int SkippedBusyCount;
        internal string FirstError;

        internal string Text
        {
            get
            {
                string text = "已删除 " + DeletedCount + " 个本机文件，" + SkippedDeletedCount + " 个已删除跳过。";
                if (SkippedBusyCount > 0) text += SkippedBusyCount + " 个正在接收或处理的文件已跳过。";
                if (FailedCount > 0) text += FailedCount + " 个删除失败，文件与记录已保留：" + FirstError;
                return UnreceivedCount == 0
                    ? text
                    : text + "（另有 " + UnreceivedCount + " 个未接收附件未处理）";
            }
        }
    }

    internal sealed class ReceivedFileRegistration
    {
        public string Path { get; set; }
        public string PeerId { get; set; }
        public long Packet { get; set; }
        public long Length { get; set; }
        public long WriteUtcTicks { get; set; }
    }

    public sealed class Attachment
    {
        public int Id;
        public string Name;
        public long Size;
        public long Modified;
        public string Sha256;
        public string RelativePath;
    }

    public sealed class IncomingMessage
    {
        public Peer Peer;
        public ChatRecord Record;
        public List<Attachment> Files = new List<Attachment>();
    }
}
