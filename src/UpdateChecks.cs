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
            public string Notified { get; set; }
        }

        internal static readonly UpdateChecks Standalone = new UpdateChecks(null);
        private readonly object gate = new object();
        private readonly string path;
        private readonly Func<UpdateChecker> fetch;
        private readonly Func<DateTime> now;
        private readonly JavaScriptSerializer json = new JavaScriptSerializer();
        private State state = new State();
        private Task<UpdateChecker> pending;
        private bool manualRequested;
        internal int ManualRevision { get; private set; }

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
                if (pending != null && !pending.IsCompleted)
                {
                    manualRequested |= manual;
                    return pending;
                }
                manualRequested = manual;
                pending = Task.Run(() =>
                {
                    try
                    {
                        UpdateChecker result = fetch();
                        lock (gate)
                        {
                            state.SuccessTicks = now().Ticks;
                            state.Version = result.Version.ToString();
                            state.Page = result.Page;
                            // 用户已接管本次检查，即使关掉结果窗，也不再迟到弹出自动提醒。
                            if (manualRequested) state.Notified = state.Version;
                        }
                        return result;
                    }
                    finally
                    {
                        lock (gate)
                        {
                            state.AttemptTicks = now().Ticks;
                            Save();
                        }
                    }
                });
                return pending;
            }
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
                return new UpdateChecker { Version = version, Page = state.Page };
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
