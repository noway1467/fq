using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    // 待恢复分享只保留标题所需的元数据。切换语言时文件名始终作为原文插入。
    internal sealed class GuestShareTitle
    {
        private readonly string label;
        private readonly int count;

        internal GuestShareTitle(GuestLink link)
        {
            count = link.Files.Length;
            if (count > 0) label = Path.GetFileName(link.Files[0].Path);
            else if (link.Upload) label = link.Text ? "接收文件与文本互传" : "接收文件";
            else label = "文本互传";
        }

        internal string DisplayName
        {
            get
            {
                if (count == 0) return I18n.T(label);
                return count == 1 ? label : I18n.Tf("{0} 等 {1} 个文件", label, count);
            }
        }
    }

    internal sealed class GuestLink
    {
        internal sealed class Source
        {
            public string Path { get; set; }
            public string Relative { get; set; }
            public long Size { get; set; }
            public long Modified { get; set; }
            public uint Volume { get; set; }
            public uint IndexHigh { get; set; }
            public uint IndexLow { get; set; }
        }

        public string Token { get; set; }
        public int Port { get; set; }
        public string Address { get; set; }
        public string Network { get; set; }
        public long UntilTicks { get; set; }
        public int Minutes { get; set; }
        public string Unit { get; set; }
        public bool Upload { get; set; }
        public bool Text { get; set; }
        public string Destination { get; set; }
        public Source[] Files { get; set; }
        internal GuestTransfer Server;
        internal string StoragePath;

        internal GuestShareTitle Title { get { return new GuestShareTitle(this); } }

        internal void ValidateSources(Source[] current)
        {
            if (current.Length != Files.Length) throw new IOException("分享文件数量已改变");
            for (int i = 0; i < current.Length; i++)
            {
                Source before = Files[i], now = current[i];
                if (before.Path != now.Path || before.Size != now.Size || before.Modified != now.Modified ||
                    before.Volume != now.Volume || before.IndexHigh != now.IndexHigh || before.IndexLow != now.IndexLow)
                    throw new IOException("分享文件已更改或被替换，请重新选择");
            }
        }

        private static JavaScriptSerializer Serializer()
        {
            return new JavaScriptSerializer { MaxJsonLength = StoreZipStream.MaxEntries * 32768 };
        }

        internal void Save(string folder)
        {
            Directory.CreateDirectory(folder);
            StoragePath = Path.Combine(folder, Guid.NewGuid().ToString("N") + ".link");
            byte[] bytes = Encoding.UTF8.GetBytes(Serializer().Serialize(this));
            SecureIdentity.AtomicBytes(StoragePath, ProtectedData.Protect(bytes, null, DataProtectionScope.CurrentUser));
        }

        internal static GuestLink Read(string path)
        {
            byte[] bytes = ProtectedData.Unprotect(File.ReadAllBytes(path), null, DataProtectionScope.CurrentUser);
            GuestLink link = Serializer().Deserialize<GuestLink>(Encoding.UTF8.GetString(bytes));
            if (link == null || !SecureIdentity.ValidFingerprint(link.Token) || link.Port < 1 || link.Port > 65535 ||
                string.IsNullOrEmpty(link.Address) || string.IsNullOrEmpty(link.Network) ||
                link.Files == null || link.Files.Length > StoreZipStream.MaxEntries ||
                link.Files.Any(source => source == null || string.IsNullOrEmpty(source.Path)) ||
                (link.Minutes == 0) != (link.UntilTicks == 0))
                throw new IOException("无法识别分享记录");
            link.StoragePath = path;
            return link;
        }
    }

    // 按系统网络配置文件和网卡识别原局域网。同一无线网卡可能在不同地点拿到相同的私网地址。
    internal static class GuestNetwork
    {
        [ComImport, Guid("DCB00000-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
        private interface NetworkManager
        {
            void GetNetworks();
            void GetNetwork();
            Connections GetNetworkConnections();
        }
        [ComImport, Guid("DCB00006-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
        private interface Connections
        {
            void GetEnumeratorObject();
            [PreserveSig] int Next(uint count, out Connection connection, out uint fetched);
        }
        [ComImport, Guid("DCB00005-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
        private interface Connection
        {
            Profile GetNetwork();
            void GetInternetStatus();
            void GetStatus();
            void GetConnectivity();
            void GetConnectionId();
            Guid GetAdapterId();
        }
        [ComImport, Guid("DCB00002-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
        private interface Profile
        {
            void GetName();
            void SetName();
            void GetDescription();
            void SetDescription();
            Guid GetNetworkId();
        }

        internal static Func<LanService, Dictionary<string, string>> OverrideLookup;

        internal static Dictionary<string, string> Current(LanService network)
        {
            Func<LanService, Dictionary<string, string>> custom = OverrideLookup;
            if (custom != null) return custom(network);
            if (network.LoopbackOnly) return new Dictionary<string, string> { { "127.0.0.1", "loopback" } };
            List<LanNetwork.Link> links = network.NetworkLinks();
            if (links.Count == 0) return new Dictionary<string, string>();
            return Resolve(links, ReadProfiles());
        }

        internal static Dictionary<string, string> Resolve(
            IEnumerable<LanNetwork.Link> links,
            IEnumerable<KeyValuePair<Guid, Guid>> profiles)
        {
            var result = new Dictionary<string, string>();
            if (links == null || profiles == null) return result;
            var byAdapter = new Dictionary<Guid, List<LanNetwork.Link>>();
            foreach (var link in links)
            {
                Guid adapterId;
                if (link == null || link.Address == null || link.Mask == null) continue;
                if (!Guid.TryParse(link.AdapterId, out adapterId) || adapterId == Guid.Empty) continue;
                List<LanNetwork.Link> bucket;
                if (!byAdapter.TryGetValue(adapterId, out bucket))
                {
                    bucket = new List<LanNetwork.Link>();
                    byAdapter[adapterId] = bucket;
                }
                bucket.Add(link);
            }
            if (byAdapter.Count == 0) return result;
            foreach (var entry in profiles)
            {
                if (entry.Key == Guid.Empty || entry.Value == Guid.Empty) continue;
                List<LanNetwork.Link> matched;
                if (!byAdapter.TryGetValue(entry.Key, out matched)) continue;
                foreach (var link in matched)
                {
                    result[link.Address.ToString()] = entry.Key + "/" + entry.Value + "/" + link.Mask;
                }
            }
            return result;
        }

        private static List<KeyValuePair<Guid, Guid>> ReadProfiles()
        {
            var profiles = new List<KeyValuePair<Guid, Guid>>();
            try
            {
                Type type = Type.GetTypeFromCLSID(new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"));
                if (type == null) return profiles;
                var manager = Activator.CreateInstance(type) as NetworkManager;
                if (manager == null) return profiles;
                Connections connections = manager.GetNetworkConnections();
                if (connections == null) return profiles;
                Connection connection;
                uint fetched;
                while (connections.Next(1, out connection, out fetched) == 0 && fetched == 1)
                {
                    if (connection == null) continue;
                    try
                    {
                        Guid adapter = connection.GetAdapterId();
                        Profile profile = connection.GetNetwork();
                        if (adapter == Guid.Empty || profile == null) continue;
                        Guid profileId = profile.GetNetworkId();
                        if (profileId == Guid.Empty) continue;
                        profiles.Add(new KeyValuePair<Guid, Guid>(adapter, profileId));
                    }
                    catch
                    {
                        // 单张网卡或无 Profile 连接识别失败时隔离跳过，保留其他有效网卡。
                    }
                }
            }
            catch
            {
                // NLM 不可用时返回空映射，不把未知身份当作可信原局域网。
            }
            return profiles;
        }
    }
}
