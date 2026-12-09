using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Web.Script.Serialization;
using FeiqLight;

internal static class Review128Tests
{
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }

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
                Check(HistoryBackup.Decode(HistoryBackup.Encode(backup)).contacts[0].messages[0].time == 0,
                    "默认时间仍导致整份备份失败");
            }
            DateTime normal = new DateTime(2026, 12, 8, 1, 2, 3, DateTimeKind.Utc).AddMilliseconds(456);
            Check(HistoryBackup.FromRecord(new ChatRecord {Packet = 1, Text = "正常时间", Time = normal}).time
                == new DateTimeOffset(normal).ToUnixTimeMilliseconds(), "正常历史时间发生变化");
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
