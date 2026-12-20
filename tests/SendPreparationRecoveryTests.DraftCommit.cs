using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using FeiqLight;

internal static partial class SendPreparationRecoveryTests
{
    private static void PreparationCommitWriteFailure(string root)
    {
        foreach (bool blockHistory in new[] { false, true })
        {
            using (var f = new Fixture(Path.Combine(root, "draft-write-" + blockHistory)))
            {
                f.Main.Hide();
                f.Send();
                string draft = Directory.GetFiles(f.Store.HistoryRoot, "*.prepare-*.json").Single();
                string history = (string)typeof(LocalStore).GetMethod("HistoryPath",
                    BindingFlags.Instance | BindingFlags.NonPublic).Invoke(f.Store, new object[] { f.Target.Id });
                using (File.Open(blockHistory ? history : draft, FileMode.OpenOrCreate, FileAccess.Read, FileShare.Read))
                {
                    f.Online();
                    Pump(() => !f.Chat.HasPreparingSends, "草稿或历史写失败后未结束本次准备");
                    Check(f.Inbox.IsEmpty && f.Local.PendingMessageCount == 0, "提交失败却发布了附件邀请");
                    Check(f.Store.History(f.Target.Id, 10).Count == 0, "提交失败污染了正式历史");
                    var saved = new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Single().Value;
                    Check(saved.Text == "配文" && saved.GetLocalFiles().Single() == f.Source, "提交失败丢失草稿来源");
                    Check(blockHistory ? saved.Packet > 0 : saved.Packet == 0, "提交前草稿消息号写盘顺序不正确");
                }
                Check(Preparations(f.Chat).Length == 1 && File.Exists(draft), "提交失败丢失重发入口");
                if (blockHistory)
                {
                    long packet = f.Store.LoadPreparationDrafts(f.Target.Id).Single().Value.Packet;
                    f.Store.AppendIncoming(new ChatRecord
                    {
                        PeerId = f.Target.Id, Packet = packet, Text = "对方同号消息", Time = DateTime.Now
                    });
                    Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 1,
                        "入站同号消息误认成草稿已提交");
                }
                ConfirmCardAction(Preparations(f.Chat).Single().Submit, true);
                Pump(() => f.Inbox.Count == 1 && !f.Chat.HasPreparingSends, "解除占用后未能重发原草稿");
                Check(f.Store.History(f.Target.Id, 10).Count(row => row.Outgoing) == 1 &&
                    f.Store.LoadPreparationDrafts(f.Target.Id).Count == 0 && !File.Exists(draft),
                    "恢复后重复提交或留下已发草稿");
            }
        }
    }

    private static void PreparationCommitLockedCleanup(string root)
    {
        using (var f = new Fixture(Path.Combine(root, "draft-locked-cleanup")))
        {
            string folder = Directory.CreateDirectory(Path.Combine(f.Store.Root, "连续两批")).FullName;
            for (int i = 0; i < 21; i++) File.WriteAllText(Path.Combine(folder, i + ".txt"), i.ToString());
            Check(f.Chat.ForwardContent("首批提交后仍锁定草稿", new[] { folder }), "未进入发送准备");
            string draft = Directory.GetFiles(f.Store.HistoryRoot, "*.prepare-*.json").Single();
            FileStream held = null;
            f.Local.CommitOutgoing = row =>
            {
                if (held == null) held = File.Open(draft, FileMode.Open, FileAccess.Read, FileShare.Read);
                f.Store.Append(row);
            };
            try
            {
                f.Online();
                Pump(() => f.Inbox.Count == 2 && !f.Chat.HasPreparingSends, "草稿删除被占用时后续批次未完成");
                Check(File.Exists(draft), "未建立草稿删除失败场景");
                Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 0,
                    "已提交草稿因删除失败再次恢复为未发送");
                var sent = f.Store.History(f.Target.Id, 10).Single(row => row.Transfers.Length == 20);
                f.Store.DeleteRecords(f.Target.Id, new[] { sent });
                Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 0,
                    "删除正式历史后已发草稿复活");
                f.Store.ClearHistory(f.Target.Id);
                Check(new LocalStore(f.Store.Root).LoadPreparationDrafts(f.Target.Id).Count == 0,
                    "清空历史后已发草稿复活");
                Check(File.Exists(draft) && File.Exists(f.Source), "锁定的副本或原文件被误删");
            }
            finally
            {
                if (held != null) held.Dispose();
            }
            string broken = draft.Substring(0, draft.LastIndexOf('-') + 1) + Guid.NewGuid().ToString("N") + ".json";
            File.WriteAllText(broken, "{", new System.Text.UTF8Encoding(false));
            string valid = Guid.NewGuid().ToString("N");
            f.Store.SavePreparationDraft(f.Target.Id, valid, new ChatRecord
            {
                PeerId = f.Target.Id, Text = "保留的配文", LocalFiles = new[] { f.Source }
            });
            var reopened = new LocalStore(f.Store.Root);
            var restored = reopened.LoadPreparationDrafts(f.Target.Id);
            Check(restored.Single().Key == valid && !File.Exists(draft), "损坏副本阻断正常恢复或已提交草稿清理");
            Check(File.ReadAllText(broken) == "{" && reopened.Warning != null, "损坏副本未保留或缺少提示");
        }
    }

    private static int RunPreparationCommitCrashChild(string root, string mode)
    {
        Application.EnableVisualStyles();
        SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
        using (var f = new Fixture(root))
        {
            f.Online();
            f.Local.CommitOutgoing = row =>
            {
                f.Store.Append(row);
                Environment.Exit(0);
            };
            string folder = Directory.CreateDirectory(Path.Combine(root, "整批")).FullName;
            for (int i = 0; i < 21; i++) File.WriteAllText(Path.Combine(folder, i + ".txt"), i.ToString());
            Check(f.Chat.ForwardContent(mode == "text" ? new string('文', MessageText.FileThreshold + 1) : "首批配文",
                mode == "text" ? new string[0] : new[] { folder }), "未进入发送准备");
            Pump(() => false, "未在正式提交后退出");
        }
        return 1;
    }

    private static void PreparationCommitCrash(string root)
    {
        foreach (string mode in new[] { "batch", "text" })
        {
            string directory = Path.Combine(root, "draft-crash-" + mode);
            var start = new System.Diagnostics.ProcessStartInfo
            {
                FileName = Assembly.GetExecutingAssembly().Location,
                Arguments = "--draft-commit-crash \"" + directory + "\" " + mode,
                UseShellExecute = false, CreateNoWindow = true
            };
            using (var process = System.Diagnostics.Process.Start(start))
                Check(process.WaitForExit(15000) && process.ExitCode == 0, "提交后退出的隔离进程失败");
            var store = new LocalStore(directory);
            Check(Directory.GetFiles(store.HistoryRoot, "*.prepare-*.json").Length == 1,
                "未保留 UI 发布前的草稿副本");
            using (var f = new Fixture(directory))
            {
                Check(Preparations(f.Chat).Length == 0 && !f.Chat.HasPreparingSends,
                    "首批已提交却在重启后恢复整批草稿：" + mode);
                var sent = f.Store.History(f.Target.Id, 10).Single();
                Check(sent.Outgoing && sent.Transfers.Length == (mode == "text" ? 1 : 20),
                    "正式消息或首批附件没有保留");
                Check(sent.GetLocalFiles().All(File.Exists), "提交后退出丢失原件或长文本副本");
                Check(f.Store.LoadPreparationDrafts(f.Target.Id).Count == 0 && f.Inbox.IsEmpty,
                    "恢复已发草稿或静默重新发送");
            }
        }
    }
}
