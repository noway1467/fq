using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Web.Script.Serialization;
using FeiqLight;

internal static class Review128Tests
{
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }

    private static void LegacyAttachmentBackup(string root)
    {
        var source = new LocalStore(Path.Combine(root, "legacy-source"));
        var target = new LocalStore(Path.Combine(root, "legacy-target"));
        var peer = new Peer { DeviceId = new string('4', 32), Nickname = "旧附件", Login = "legacy",
            Endpoint = new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, 32119) };
        string[] names = { "旧照片.jpg", "尚未接收.pdf" };
        source.Append(new ChatRecord { PeerId = peer.Id, Packet = 201, Time = DateTime.Now,
            Text = "配文\n[文件] " + String.Join("、", names), Sender = "对方", State = "已接收 1 / 2",
            HasAttachments = true, AttachmentNames = names,
            LocalFiles = new[] { Path.Combine(source.Root, names[0]) } });
        source.Append(new ChatRecord { PeerId = peer.Id, Packet = 202, Time = DateTime.Now,
            Text = "仅保存路径的旧记录", Sender = "文件", State = "已保存", HasAttachments = true,
            LocalFiles = new[] { Path.Combine(source.Root, "旧路径.png") } });
        source.Append(new ChatRecord { PeerId = peer.Id, Packet = 203, Time = DateTime.Now,
            Text = "当前附件", Sender = "对方", State = "已保存", HasAttachments = true,
            Transfers = new[] { new FileTransferState { Id = 7, Name = "当前文件.pdf", Size = 42, Status = "已保存" } } });
        var removed = new ChatRecord { PeerId = peer.Id, Packet = 204, Time = DateTime.Now,
            Text = "保留配文\n[文件] 已删记录.jpg", Sender = "对方", State = "已保存", HasAttachments = true,
            Transfers = new[] { new FileTransferState { Id = 0, Name = "已删记录.jpg", Size = 9 } } };
        removed.RemoveAttachments(new HashSet<int> { 0 });
        source.Append(removed);

        HistoryBackup.Bundle bundle = HistoryBackup.Decode(HistoryBackup.Encode(source.ExportHistory(new[] { peer })));
        var entries = bundle.contacts.Single().messages.ToDictionary(entry => entry.packet);
        Check(entries[201].files.Select(file => file.name).SequenceEqual(names) && entries[201].text == "配文",
            "旧附件名称或配文丢失，或把自动附件摘要重复写入正文");
        Check(entries[201].files.Select(file => file.id).SequenceEqual(new[] { 0, 1 }) &&
            entries[201].files.All(file => file.size == 0), "旧附件编号不稳定或推测了没有保存的历史大小");
        Check(entries[202].files.Single().name == "旧路径.png", "仅有本机路径的旧附件未导出");
        Check(entries[203].files.Single().id == 7 && entries[203].files.Single().size == 42,
            "当前附件编号或大小被兼容转换覆盖");
        Check(entries[204].files.Length == 0 && entries[204].text == "保留配文", "备份复活已删除的附件记录");
        Check(target.ImportHistory(bundle, new HashSet<string> { peer.Id }) == 4, "备份导入丢失消息");
        var restored = target.ReadPeerHistory(peer.Id).ToDictionary(record => record.Packet);
        Check(GlobalHistorySearch.MatchesCategory(restored[201], 1) &&
            GlobalHistorySearch.MatchesCategory(restored[201], 2) &&
            GlobalHistorySearch.MatchesCategory(restored[202], 1), "旧附件恢复后丢失媒体或文件分类");
        Check(restored.Values.All(record => record.State == "已导入记录" && record.GetLocalFiles().Length == 0 &&
            !record.CanRetryManually && !record.HasWaitingInvitation()), "导入恢复了本机路径或收发授权");
        Check(target.ImportHistory(bundle, new HashSet<string> { peer.Id }) == 0, "重复导入产生副本");
        Check(source.ReadPeerHistory(peer.Id).Single(record => record.Packet == 201).Transfers == null,
            "导出改写了原有旧格式历史");
    }

    private static void LegacyFileSearch(string root)
    {
        var store = new LocalStore(Path.Combine(root, "legacy-search"));
        var peer = new Peer { DeviceId = new string('5', 32), Nickname = "旧媒体", Login = "legacy-search",
            Endpoint = new System.Net.IPEndPoint(System.Net.IPAddress.Loopback, 32120) };
        store.Append(new ChatRecord { PeerId = peer.Id, Packet = 301, Time = DateTime.Now,
            Text = "旧媒体", Sender = "对方", State = "已保存", HasAttachments = true,
            AttachmentNames = new[] { "合照 English.png" }, LocalFiles = new[] { Path.Combine(root, "合照 English.png") } });
        store.Append(new ChatRecord { PeerId = peer.Id, Packet = 302, Time = DateTime.Now,
            Text = "仅有本机路径", Sender = "对方", State = "已保存", HasAttachments = true,
            LocalFiles = new[] { Path.Combine(root, "旧目录", "历史图片.jpg") } });
        var cancel = System.Threading.CancellationToken.None;
        var reopened = new LocalStore(store.Root);
        int global = GlobalHistorySearch.Find(reopened, new[] { peer }, "合照 english", cancel).Count;
        var images = reopened.ReadArchive(peer.Id, "历史图片", 0, null, cancel,
            record => GlobalHistorySearch.MatchesCategory(record, 1));
        Check(global == 1 && images.Total == 1 && images.Records.Single().Packet == 302,
            "旧附件按名称全局搜索命中 " + global + "，按本机文件名分类搜索命中 " + images.Total);
        Check(reopened.ReadArchive(peer.Id, "旧目录", 0, null, cancel).Total == 0, "目录名被当成附件名");
    }

    public static int Main(string[] args)
    {
        string root = Path.GetFullPath(args[0]);
        Directory.CreateDirectory(root);
        int passed = 0, failed = 0;
        Action<string, Action> run = (name, test) => {
            if (args.Length > 1 && !args[1].Split('|').Any(name.Contains)) return;
            try { test(); passed++; Console.WriteLine("PASS " + name); }
            catch (Exception error) { failed++; Console.WriteLine("FAIL " + name + ": " + error); }
        };
        run("UTF-8 代码页写入首条命令无 BOM，传统代码页保持", () => {
            using (var bytes = new MemoryStream())
            {
                using (var writer = new StreamWriter(bytes, RemoteTerminal.OemEncoding(65001), 1024, true))
                    writer.Write("echo 中文\r\n");
                Check(bytes.ToArray().SequenceEqual(new UTF8Encoding(false).GetBytes("echo 中文\r\n")),
                    "标准输入被加上 BOM");
            }
            Check(RemoteTerminal.OemEncoding(936).CodePage == 936, "普通 OEM 代码页发生变化");
        });
        run("真实 cmd 接受 4000 字正文加换行，拒绝正文越界与空字符", () => {
            using (var terminal = new RemoteTerminal(() => true))
            {
                terminal.Open("review128");
                terminal.WriteInput("review128", "rem " + new string('a', 3996) + "\n");
                terminal.WriteInput("review128", "rem " + new string('a', 3996) + "\r\n");
                foreach (string text in new[] {new string('a', 4001) + "\n", "a\0b", "\ud800"})
                {
                    bool rejected = false;
                    try { terminal.WriteInput("review128", text); }
                    catch (ToolsHttp.HttpError error) { rejected = error.Code == 400; }
                    Check(rejected, "无效终端输入没有被拒绝");
                }
            }
        });
        run("历史缺失时间与早期日期可导出，正常 UTC 毫秒不改变", () => {
            foreach (DateTime time in new[] {DateTime.MinValue, DateTime.SpecifyKind(DateTime.MinValue, DateTimeKind.Utc),
                    new DateTime(1960, 1, 1, 0, 0, 0, DateTimeKind.Local)})
            {
                var entry = HistoryBackup.FromRecord(new ChatRecord {Packet = 1, Text = "合成历史", Time = time});
                Check(entry.time == 0, "缺失时间没有安全归零");
                var backup = new HistoryBackup.Bundle {contacts = new[] {
                    new HistoryBackup.Contact {id = "review128", name = "测试联系人", messages = new[] {entry}}
                }};
                var contact = HistoryBackup.Decode(HistoryBackup.Encode(backup)).contacts.Single();
                Check(contact.messages.Single().time == 0, "默认时间仍导致整份备份失败");
                var imported = HistoryBackup.ToRecord(contact, contact.messages.Single());
                imported.RestoreLocalTime();
                Check(imported.Time == DateTime.MinValue && HistoryBackup.FromRecord(imported).time == 0,
                    "导入零时间后出现虚假日期或再次导出改变了零值");
            }
            DateTime normal = new DateTime(2026, 12, 8, 1, 2, 3, DateTimeKind.Utc).AddMilliseconds(456);
            Check(HistoryBackup.FromRecord(new ChatRecord {Packet = 1, Text = "正常时间", Time = normal}).time
                == new DateTimeOffset(normal).ToUnixTimeMilliseconds(), "正常历史时间发生变化");
        });
        run("旧附件备份保留名称配文与分类，导入不恢复路径授权", () => LegacyAttachmentBackup(root));
        run("旧附件检索覆盖全局和媒体分类，排除上级目录", () => LegacyFileSearch(root));
        run("旧附件备份剔除独立保存提示中的本机目录", () => {
            string path = Path.Combine(root, "旧目录", "照片.png");
            var entry = HistoryBackup.FromRecord(new ChatRecord { Packet = 303, Time = DateTime.Now,
                Sender = "文件", State = "已保存", Text = "已保存：" + path });
            Check(entry.files.Single().name == "照片.png" && entry.text == "", "独立保存提示把本机路径带入备份正文");
        });
        run("持久化更新记录缺失或非法下载页不可展示", () => {
            var json = new JavaScriptSerializer();
            foreach (string page in new[] {null, "", "https://example.com/download",
                    "https://github.com/noway1467/fq.evil/releases/tag/v99.0.0"})
            {
                File.WriteAllText(Path.Combine(root, "update-state.json"),
                    json.Serialize(new UpdateChecks.State {Version = "99.0.0", Page = page}), new UTF8Encoding(false));
                Check(new UpdateChecks(root).Unseen(new Version(1, 0, 0)) == null, "缓存内的无效地址仍被展示");
            }
            File.WriteAllText(Path.Combine(root, "update-state.json"), json.Serialize(new UpdateChecks.State {
                Version = "99.0.0", Page = AboutDialog.RepositoryUrl + "/releases/tag/v99.0.0"
            }), new UTF8Encoding(false));
            Check(new UpdateChecks(root).Unseen(new Version(1, 0, 0)) != null, "有效新版缓存被误拦截");
        });
        Console.WriteLine("RESULT passed=" + passed + " failed=" + failed);
        return failed == 0 && passed > 0 ? 0 : 1;
    }
}
