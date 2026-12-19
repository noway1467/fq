using System;
using System.Diagnostics;
using System.IO;
using System.Text;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    // 检查记录独立于设置快照，避免保存设置时覆盖刚完成的检查结果。
    internal sealed class UpdateChecks
    {
        internal sealed class State
        {
            public long AttemptTicks { get; set; }
            public long SuccessTicks { get; set; }
            public string Version { get; set; }
            public string Page { get; set; }
            public string Notes { get; set; }
            public string Notified { get; set; }
            public bool LastAttemptFailed { get; set; }
            public string LastFailureMessage { get; set; }
        }

        internal static readonly UpdateChecks Standalone = new UpdateChecks(null);
        private readonly object gate = new object();
        private readonly string path;
        private readonly Func<UpdateChecker> fetch;
        private readonly Func<DateTime> now;
        private readonly JavaScriptSerializer json = new JavaScriptSerializer();
        private State state = new State();
        private Task<UpdateChecker> pending;
        internal int ManualRevision { get; private set; }
        internal event Action Changed;

        internal UpdateChecks(string root, Func<UpdateChecker> fetch = null, Func<DateTime> now = null)
        {
            this.fetch = fetch ?? UpdateChecker.Check;
            this.now = now ?? (() => DateTime.UtcNow);
            if (root == null) return;
            path = Path.Combine(root, "update-state.json");
            try
            {
                if (File.Exists(path)) state = json.Deserialize<State>(File.ReadAllText(path)) ?? new State();
            }
            catch (Exception error)
            {
                if (!(error is IOException || error is UnauthorizedAccessException || error is ArgumentException
                    || error is InvalidOperationException || error is FormatException)) throw;
                Trace.TraceWarning("更新检查记录读取失败：" + error.Message);
            }
        }

        internal bool Due
        {
            get
            {
                lock (gate)
                {
                    long ticks = now().Ticks;
                    return Elapsed(ticks, state.SuccessTicks, TimeSpan.FromDays(1))
                        && Elapsed(ticks, state.AttemptTicks, TimeSpan.FromMinutes(15));
                }
            }
        }

        private static bool Elapsed(long current, long previous, TimeSpan interval)
        {
            return previous <= 0 || current < previous || current - previous >= interval.Ticks;
        }

        internal Task<UpdateChecker> Check(bool manual)
        {
            lock (gate)
            {
                if (manual) ManualRevision++;
                if (pending != null && !pending.IsCompleted) return pending;
                pending = Task.Run(() =>
                {
                    Exception failure = null;
                    try
                    {
                        UpdateChecker result = fetch();
                        lock (gate)
                        {
                            long currentTicks = now().Ticks;
                            state.SuccessTicks = currentTicks;
                            state.Version = result.Version.ToString();
                            state.Page = result.Page;
                            state.Notes = UpdateChecker.NormalizeNotes(result.Notes);
                            state.LastAttemptFailed = false;
                            state.LastFailureMessage = null;
                        }
                        return result;
                    }
                    catch (Exception error)
                    {
                        failure = error.GetBaseException();
                        throw;
                    }
                    finally
                    {
                        Action notify;
                        lock (gate)
                        {
                            state.AttemptTicks = now().Ticks;
                            if (failure != null)
                            {
                                state.LastAttemptFailed = true;
                                state.LastFailureMessage = failure is IOException && !String.IsNullOrWhiteSpace(failure.Message)
                                    ? failure.Message
                                    : "网络不可用或无法读取更新信息";
                            }
                            Save();
                            notify = Changed;
                        }
                        if (notify != null) notify();
                    }
                });
                return pending;
            }
        }

        internal string StatusSummary(Version current)
        {
            lock (gate)
            {
                if (state.AttemptTicks <= 0 && state.SuccessTicks <= 0) return "最近检查：尚未检查";
                Version savedVersion;
                bool hasVersion = Version.TryParse(state.Version, out savedVersion);
                if (state.LastAttemptFailed)
                {
                    string attemptTime = FormatLocalTime(state.AttemptTicks);
                    string reason = String.IsNullOrWhiteSpace(state.LastFailureMessage)
                        ? "检查失败" : state.LastFailureMessage;
                    string line = "最近检查：" + attemptTime + " · 检查失败（" + reason + "）";
                    if (state.SuccessTicks > 0 && hasVersion)
                    {
                        string prev = savedVersion > current
                            ? "发现新版 " + savedVersion : "已是最新版 " + savedVersion;
                        line += "\n上次成功：" + FormatLocalTime(state.SuccessTicks) + " · " + prev;
                    }
                    return line;
                }
                long ticks = state.SuccessTicks > 0 ? state.SuccessTicks : state.AttemptTicks;
                string timeText = FormatLocalTime(ticks);
                if (!hasVersion) return "最近检查：" + timeText + " · 检查完成";
                return "最近检查：" + timeText + " · "
                    + (savedVersion > current ? "发现新版 " + savedVersion : "当前已是最新版本 " + current);
            }
        }

        private static string FormatLocalTime(long utcTicks)
        {
            if (utcTicks <= 0) return "";
            return new DateTime(utcTicks, DateTimeKind.Utc).ToLocalTime().ToString("yyyy-MM-dd HH:mm");
        }

        internal UpdateChecker Unseen(Version current)
        {
            lock (gate)
            {
                Version version;
                if (!Version.TryParse(state.Version, out version) || version <= current
                    || state.Notified == state.Version || String.IsNullOrEmpty(state.Page)
                    || !state.Page.StartsWith(AboutDialog.RepositoryUrl + "/releases/tag/", StringComparison.Ordinal))
                    return null;
                return new UpdateChecker
                {
                    Version = version,
                    Page = state.Page,
                    Notes = UpdateChecker.NormalizeNotes(state.Notes)
                };
            }
        }

        internal void Notified(UpdateChecker result)
        {
            lock (gate)
            {
                state.Notified = result.Version.ToString();
                Save();
            }
        }

        private void Save()
        {
            if (path == null) return;
            try
            {
                string temporary = path + ".tmp";
                File.WriteAllText(temporary, json.Serialize(state), new UTF8Encoding(false));
                if (File.Exists(path)) File.Replace(temporary, path, null);
                else File.Move(temporary, path);
            }
            catch (Exception error)
            {
                if (!(error is IOException || error is UnauthorizedAccessException)) throw;
                Trace.TraceWarning("更新检查记录保存失败：" + error.Message);
            }
        }
    }
}
