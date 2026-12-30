using System;
using System.Globalization;
using System.IO;
using System.Text;

namespace FeiqLight
{
    // 只接收固定事件码和结构化刷新指标，不接收异常正文或用户内容。
    public enum DiagnosticEvent { Started, NetworkError, FileStatus, DeliveryChanged, Stopped, ConnectionInterrupted }
    public sealed class Diagnostics
    {
        private static readonly object Gate = new object();
        private readonly string root;
        private readonly Func<bool> enabled;
        private RefreshTiming active;
        private int generation;
        public const int Limit = 65536;
        public Diagnostics(string root, Func<bool> enabled) { this.root=Path.Combine(root,"diagnostics");this.enabled=enabled; }
        private string Current { get { return Path.Combine(root,"events.log"); } }
        private string Previous { get { return Path.Combine(root,"previous.log"); } }
        public void Record(DiagnosticEvent code)
        {
            if(!enabled()||!Enum.IsDefined(typeof(DiagnosticEvent),code))return;
            lock (Gate) Append(RefreshTiming.LocalTimestamp(DateTime.Now) + " " + code);
        }

        internal RefreshTiming BeginRefresh(RefreshSource source)
        {
            if (!enabled()) return null;
            lock (Gate)
            {
                int startedIn = generation;
                var timing = new RefreshTiming(source, finished => CompleteRefresh(finished, startedIn));
                if (source == RefreshSource.Manual || source == RefreshSource.Profile) active = timing;
                return timing;
            }
        }

        private void CompleteRefresh(RefreshTiming timing, int startedIn)
        {
            lock (Gate)
            {
                // 清除时后台刷新也可能尚未结束，旧记录不能写回新日志。
                if (generation != startedIn) return;
                if (active == timing) active = null;
                if (enabled()) Append(timing.Snapshot());
            }
        }

        private void Append(string entry)
        {
            try
            {
                Directory.CreateDirectory(root);
                string line = entry + Environment.NewLine;
                if (File.Exists(Current) && new FileInfo(Current).Length + Encoding.UTF8.GetByteCount(line) > Limit)
                {
                    if (File.Exists(Previous)) File.Delete(Previous);
                    File.Move(Current, Previous);
                }
                File.AppendAllText(Current, line, new UTF8Encoding(false));
            }
            catch (IOException e) { System.Diagnostics.Trace.TraceWarning("Diagnostic IO: {0}", e.HResult); }
            catch (UnauthorizedAccessException e) { System.Diagnostics.Trace.TraceWarning("Diagnostic IO: {0}", e.HResult); }
        }

        public string Read()
        {
            return Header + Entries();
        }

        private static readonly string Header = "飞Q " + typeof(Diagnostics).Assembly.GetName().Version + " / Windows / 本机时间\r\n";

        private string Entries()
        {
            lock (Gate)
            {
                var text = new StringBuilder();
                foreach (string file in new[] { Previous, Current })
                {
                    if (!File.Exists(file)) continue;
                    if (new FileInfo(file).Length > Limit) throw new IOException("诊断文件超过读取限额");
                    foreach (string line in File.ReadLines(file, Encoding.UTF8))
                    {
                        // 同版覆盖后旧日志仍用 UTC，查看和导出时统一为当地时间。
                        DateTime utc;
                        if (line.Length > 28 && line[27] == 'Z' && line[28] == ' ' &&
                            DateTime.TryParseExact(line.Substring(0, 28), "O", CultureInfo.InvariantCulture,
                                DateTimeStyles.RoundtripKind, out utc))
                            text.Append(RefreshTiming.LocalTimestamp(utc)).AppendLine(line.Substring(28));
                        else text.AppendLine(line);
                    }
                }
                if (active != null && enabled()) text.AppendLine(active.Snapshot());
                return text.ToString();
            }
        }

        internal bool Export(string path)
        {
            string entries = Entries();
            if (entries.Length == 0) return false;
            string temporary = Path.Combine(Path.GetDirectoryName(path), Path.GetRandomFileName());
            var stream = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None);
            try
            {
                using (stream)
                using (var writer = new StreamWriter(stream, new UTF8Encoding(false)))
                    writer.Write(Header + entries);
                File.Move(temporary, path);
                return true;
            }
            finally
            {
                if (File.Exists(temporary)) File.Delete(temporary);
            }
        }

        public void Clear()
        {
            lock (Gate)
            {
                if (File.Exists(Current)) File.Delete(Current);
                if (File.Exists(Previous)) File.Delete(Previous);
                active = null;
                generation++;
            }
        }
    }
}
