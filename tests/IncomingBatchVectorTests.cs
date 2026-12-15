using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Web.Script.Serialization;

namespace FeiqLight.Tests
{
    /// <summary>消费双端共用的 tests/incoming-batch-vectors.json，核对 C# 与 Java 纯函数语义一致。</summary>
    internal static class IncomingBatchVectorTests
    {
        private static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = 4 * 1024 * 1024 };

        private static Dictionary<string, object> Map(object value) { return (Dictionary<string, object>)value; }

        private static string Text(Dictionary<string, object> value, string key)
        {
            return value.ContainsKey(key) ? (string)value[key] : null;
        }

        private static int IntValue(Dictionary<string, object> value, string key)
        {
            return Convert.ToInt32(value[key]);
        }

        private static bool BoolValue(Dictionary<string, object> value, string key)
        {
            return Convert.ToBoolean(value[key]);
        }

        private static void ExpectEqual(object expected, object actual, string context)
        {
            if (!Object.Equals(expected, actual))
            {
                throw new Exception(context + " 不一致：预期=" + Json.Serialize(expected) + "，实际=" + Json.Serialize(actual));
            }
        }

        private static string LocateVectors()
        {
            DirectoryInfo dir = new DirectoryInfo(AppDomain.CurrentDomain.BaseDirectory);
            while (dir != null && !File.Exists(Path.Combine(dir.FullName, "tests/incoming-batch-vectors.json")))
            {
                dir = dir.Parent;
            }
            if (dir == null) throw new FileNotFoundException("未找到共用状态向量 tests/incoming-batch-vectors.json");
            return Path.Combine(dir.FullName, "tests/incoming-batch-vectors.json");
        }

        internal static void RunAll()
        {
            var manual = new ChatRecord { Outgoing = true };
            manual.SetDelivery("请重新选择设备", SendRetry.Manual);
            var manualCopy = Json.Deserialize<ChatRecord>(Json.Serialize(manual));
            ExpectEqual(true, manualCopy.CanRetryManually, "手动重试资格应跨文案和重启保留");
            ExpectEqual(false, manualCopy.CanAutoRetrySend(true), "手动重试不得自动发送");
            manual.SetDelivery("发送失败", SendRetry.Stopped);
            ExpectEqual(false, manual.CanRetryManually, "停止状态不受显示文字影响");
            string raw = File.ReadAllText(LocateVectors(), new UTF8Encoding(false, true));
            var root = Map(Json.DeserializeObject(raw));
            ExpectEqual(1, IntValue(root, "version"), "向量版本");
            var history = Map(root["history"]);
            ExpectEqual(history["export"], HistoryBackup.ExportLabel, "导出");
            ExpectEqual(history["protectedExport"], HistoryBackup.ProtectedLabel, "口令保护");
            ExpectEqual(history["import"], HistoryBackup.ImportLabel, "恢复");
            ExpectEqual(history["merge"], HistoryBackup.MergeHint, "合并范围");
            ExpectEqual(history["password"], HistoryBackup.PasswordHint, "口令规则");
            ExpectEqual(history["invalid"], HistoryBackup.InvalidBackup, "损坏提示");
            var recovery = Map(root["recovery"]);
            ExpectEqual(recovery["maxAttempts"], ReceiveRetryPolicy.MaxAttempts, "恢复上限");
            int attempt = 0;
            foreach (object delay in (object[])recovery["delaysMs"])
                ExpectEqual(delay, ReceiveRetryPolicy.DelayMilliseconds(++attempt), "恢复间隔");
            foreach (object[] limit in (object[])recovery["limits"])
            {
                var settings = new AppSettings { DownloadLimitKiB = (int)limit[0], ConcurrentReceiveLimit = (int)limit[0] };
                var restored = Json.Deserialize<AppSettings>(Json.Serialize(settings));
                ExpectEqual(limit[1], restored.DownloadLimitKiB, "下载限速");
                ExpectEqual(limit[2], restored.ConcurrentReceiveLimit, "接收并发");
            }
            foreach (object entry in (object[])root["retryPolicies"])
            {
                var test = Map(entry);
                int code = IntValue(test, "code");
                string label = Text(test, "label");
                bool enabled = BoolValue(test, "enabled");
                bool actual;
                if (Text(test, "kind") == "receive")
                {
                    var file = new FileTransferState { Status = label, ReceiveRetryCode = code == -1 ? (int?)null : code };
                    actual = ReceiveRetryPolicy.Eligible(Json.Deserialize<FileTransferState>(Json.Serialize(file)).RetryPolicy, enabled);
                }
                else
                {
                    var row = new ChatRecord { State = label, SendRetryCode = code == -1 ? (int?)null : code };
                    actual = Json.Deserialize<ChatRecord>(Json.Serialize(row)).CanAutoRetrySend(enabled);
                }
                ExpectEqual(BoolValue(test, "expected"), actual, "自动重试 " + label);
            }

            var transitions = (object[])root["transitions"];
            if (transitions.Length < 10) throw new Exception("迁移向量数量不足");
            foreach (object entry in transitions)
            {
                var test = Map(entry);
                bool actual = IncomingBatchState.CanTransitionTransfer(
                    BoolValue(test, "outgoing"), Text(test, "prior"), Text(test, "next"));
                ExpectEqual(BoolValue(test, "expected"), actual, Text(test, "name"));
            }

            var resolved = (object[])root["resolveIncoming"];
            if (resolved.Length < 6) throw new Exception("入站合并向量数量不足");
            foreach (object entry in resolved)
            {
                var test = Map(entry);
                string actual = IncomingBatchState.ResolveIncomingState(
                    Text(test, "savedState"), BoolValue(test, "canceled"), Text(test, "messageState"));
                ExpectEqual(Text(test, "expected"), actual, Text(test, "name"));
            }

            var summaries = (object[])root["summaries"];
            foreach (object entry in summaries)
            {
                var test = Map(entry);
                string actual = IncomingBatchState.FormatBatchSummary(
                    IntValue(test, "total"), IntValue(test, "saved"), IntValue(test, "deleted"),
                    IntValue(test, "refused"), IntValue(test, "canceled"));
                ExpectEqual(Text(test, "expected"), actual, Text(test, "name"));
            }

            var batches = (object[])root["batches"];
            if (batches.Length < 8) throw new Exception("批次向量数量不足");
            foreach (object entry in batches)
            {
                var test = Map(entry);
                string name = Text(test, "name");
                var inputs = ((object[])test["items"]).Select(rawItem =>
                {
                    var item = Map(rawItem);
                    return new IncomingBatchState.ItemInput(
                        IntValue(item, "id"),
                        Text(item, "priorState"),
                        BoolValue(item, "savedOnDisk"),
                        BoolValue(item, "savedBefore"),
                        BoolValue(item, "receiving"),
                        BoolValue(item, "derived"));
                }).ToArray();
                int? selected = test["selectedFileId"] == null ? (int?)null : IntValue(test, "selectedFileId");
                IncomingBatchState.BatchOutcome actual = IncomingBatchState.Apply(
                    Text(test, "messageState"), Text(test, "actionState"), selected, inputs);
                var expected = Map(test["expected"]);
                ExpectEqual(Text(expected, "summaryState"), actual.SummaryState, name + ".summaryState");
                ExpectEqual(BoolValue(expected, "clearFiles"), actual.ClearFiles, name + ".clearFiles");
                ExpectEqual(Text(expected, "clearMarker"), actual.ClearMarker, name + ".clearMarker");
                ExpectEqual(BoolValue(expected, "expiredNotice"), actual.ExpiredNotice, name + ".expiredNotice");
                var expectedItems = (object[])expected["items"];
                ExpectEqual(expectedItems.Length, actual.Items.Length, name + ".items.Length");
                for (int i = 0; i < expectedItems.Length; i++)
                {
                    var exp = Map(expectedItems[i]);
                    IncomingBatchState.ItemOutcome act = actual.Items[i];
                    ExpectEqual(IntValue(exp, "id"), act.Id, name + "[" + i + "].id");
                    ExpectEqual(Text(exp, "nextState"), act.NextState, name + "[" + i + "].nextState");
                    ExpectEqual(BoolValue(exp, "changed"), act.Changed, name + "[" + i + "].changed");
                    ExpectEqual(BoolValue(exp, "shouldDiscardPartial"),
                        act.ShouldDiscardPartial, name + "[" + i + "].shouldDiscardPartial");
                    ExpectEqual(BoolValue(exp, "shouldWrite"), act.ShouldWrite, name + "[" + i + "].shouldWrite");
                }
            }
            // 同时校验 ChatRecord 拒收/取消入口对混合批次保持一致，不覆盖既有取消项。
            var record = new ChatRecord
            {
                PeerId = "peer", Packet = 8801, State = "已收到",
                Transfers = new[]
                {
                    new FileTransferState { Id = 0, Name = "a.bin", Status = "对方已取消发送" },
                    new FileTransferState { Id = 1, Name = "b.bin", Status = "待接收 · 点击接收" }
                }
            };
            ExpectEqual(true, record.RejectIncomingFiles(null), "混合拒收应有状态变化");
            ExpectEqual("对方已取消发送", record.Transfers[0].Status, "整批拒收不应覆写已取消项");
            ExpectEqual("已拒绝", record.Transfers[1].Status, "未决项应转为已拒绝");
            ExpectEqual("已接收 0 / 2 · 已拒绝 1 · 对方已取消发送 1", record.State, "混合批次拒收摘要");
        }
    }
}
