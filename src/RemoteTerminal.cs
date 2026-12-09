using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace FeiqLight
{
    /// <summary>绑定当前远控会话的受控命令终端：限制输出缓存、支持中断子进程并在会话结束时整树回收。</summary>
    internal sealed class RemoteTerminal : IDisposable
    {
        private const int MaxBufferChars = 131072;
        private const int MaxInputChars = 4000;
        private const int JobObjectExtendedLimitInformation = 9;
        private const uint JobObjectLimitKillOnJobClose = 0x2000;
        private const uint Th32csSnapProcess = 0x00000002;
        private static readonly Regex AnsiPattern = new Regex(
            @"\x1B(?:\[[0-?]*[ -/]*[@-~]|\][^\x07\x1B]*(?:\x07|\x1B\\))",
            RegexOptions.Compiled);

        [StructLayout(LayoutKind.Sequential)]
        private struct JobBasicLimitInformation
        {
            internal long PerProcessUserTimeLimit;
            internal long PerJobUserTimeLimit;
            internal uint LimitFlags;
            internal UIntPtr MinimumWorkingSetSize;
            internal UIntPtr MaximumWorkingSetSize;
            internal uint ActiveProcessLimit;
            internal UIntPtr Affinity;
            internal uint PriorityClass;
            internal uint SchedulingClass;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct IoCounters
        {
            internal ulong ReadOperationCount;
            internal ulong WriteOperationCount;
            internal ulong OtherOperationCount;
            internal ulong ReadTransferCount;
            internal ulong WriteTransferCount;
            internal ulong OtherTransferCount;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct JobExtendedLimitInformation
        {
            internal JobBasicLimitInformation BasicLimitInformation;
            internal IoCounters IoInfo;
            internal UIntPtr ProcessMemoryLimit;
            internal UIntPtr JobMemoryLimit;
            internal UIntPtr PeakProcessMemoryUsed;
            internal UIntPtr PeakJobMemoryUsed;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct ProcessEntry32
        {
            internal uint Size;
            internal uint Usage;
            internal uint ProcessId;
            internal IntPtr DefaultHeapId;
            internal uint ModuleId;
            internal uint Threads;
            internal uint ParentProcessId;
            internal int PriorityClassBase;
            internal uint Flags;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)]
            internal string ExeFile;
        }

        [DllImport("kernel32.dll")]
        private static extern uint GetOEMCP();

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateJobObject(IntPtr attributes, string name);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetInformationJobObject(
            IntPtr job,
            int infoType,
            ref JobExtendedLimitInformation info,
            uint length);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CloseHandle(IntPtr handle);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr CreateToolhelp32Snapshot(uint flags, uint processId);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool Process32First(IntPtr snapshot, ref ProcessEntry32 entry);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool Process32Next(IntPtr snapshot, ref ProcessEntry32 entry);

        internal enum LifecycleState { Idle, Running, Exited, Disposed }

        private readonly object gate = new object();
        private readonly StringBuilder buffer = new StringBuilder();
        private readonly Func<bool> checkDesktop;
        private Process process;
        private StreamWriter inputWriter;
        private IntPtr jobHandle = IntPtr.Zero;
        private string ownerToken = "";
        private int sessionId;
        private int processId;
        private DateTime processStartUtc;
        private long bufferStart;
        private long totalChars;
        private LifecycleState state = LifecycleState.Idle;
        private int? exitCode;

        private bool IsRunning { get { return state == LifecycleState.Running; } }
        private bool IsDisposed { get { return state == LifecycleState.Disposed; } }

        internal RemoteTerminal(Func<bool> checkDesktop = null)
        {
            this.checkDesktop = checkDesktop;
        }

        internal object Open(string sessionToken, Func<bool> authorized = null)
        {
            EnsureDesktopAvailable();
            CleanupHandle cleanup = null;
            try
            {
                lock (gate)
                {
                    if (IsDisposed) throw new ObjectDisposedException("RemoteTerminal");
                    if (authorized != null && !authorized()) throw new ToolsHttp.HttpError(401, "控制已停止");
                    if (ownerToken != sessionToken || !IsRunning) cleanup = DetachLocked();
                    if (process == null) StartLocked(sessionToken);
                    return SnapshotLocked(0, 0);
                }
            }
            finally { if (cleanup != null) cleanup.Dispose(); }
        }

        internal object Restart(string sessionToken, Func<bool> authorized = null)
        {
            EnsureDesktopAvailable();
            CleanupHandle cleanup = null;
            try
            {
                lock (gate)
                {
                    if (IsDisposed) throw new ObjectDisposedException("RemoteTerminal");
                    if (authorized != null && !authorized()) throw new ToolsHttp.HttpError(401, "控制已停止");
                    cleanup = DetachLocked();
                    StartLocked(sessionToken);
                    return SnapshotLocked(0, 0);
                }
            }
            finally { if (cleanup != null) cleanup.Dispose(); }
        }

        internal object Read(string sessionToken, long since, int clientSession, int waitMilliseconds, Func<bool> stillValid)
        {
            EnsureDesktopAvailable();
            if (since < 0) throw new ToolsHttp.HttpError(400, "终端偏移量无效");
            long deadline = Stopwatch.GetTimestamp() + Math.Max(0, Math.Min(waitMilliseconds, 500)) * Stopwatch.Frequency / 1000L;
            while (true)
            {
                if (stillValid != null && !stillValid()) throw new ToolsHttp.HttpError(401, "控制已停止");
                lock (gate)
                {
                    if (IsDisposed) throw new ToolsHttp.HttpError(401, "控制已停止");
                    if (ownerToken != sessionToken || sessionId == 0)
                        return new
                        {
                            running = false, session = 0, shell = "cmd", offset = 0L,
                            reset = true, output = "", exitCode = (int?)null
                        };
                    if (!IsRunning || sessionId != clientSession || since < bufferStart || since < totalChars)
                        return SnapshotLocked(since, clientSession);
                    long remainingTicks = deadline - Stopwatch.GetTimestamp();
                    if (remainingTicks <= 0) return SnapshotLocked(since, clientSession);
                    int waitMs = Math.Max(1, (int)(remainingTicks * 1000L / Stopwatch.Frequency));
                    Monitor.Wait(gate, Math.Min(waitMs, 100));
                }
            }
        }

        internal object WriteInput(string sessionToken, string text, Func<bool> authorized = null)
        {
            EnsureDesktopAvailable();
            int commandLength = text == null ? 0 : text.Length;
            // 网页提交时附加的一个回车不占正文额度；正文里的换行仍计入上限。
            if (text != null && text.EndsWith("\n", StringComparison.Ordinal))
                commandLength -= text.EndsWith("\r\n", StringComparison.Ordinal) ? 2 : 1;
            if (text == null || commandLength > MaxInputChars || text.IndexOf('\0') >= 0)
                throw new ToolsHttp.HttpError(400, "终端命令最多 4000 字，不能包含空字符");
            try { new UTF8Encoding(false, true).GetByteCount(text); }
            catch (EncoderFallbackException) { throw new ToolsHttp.HttpError(400, "终端命令编码无效"); }
            StreamWriter writer;
            int currentSession;
            lock (gate)
            {
                if (IsDisposed) throw new ObjectDisposedException("RemoteTerminal");
                if (ownerToken != sessionToken || !IsRunning || inputWriter == null)
                    throw new ToolsHttp.HttpError(409, "终端未运行，请先开启或重启终端");
                writer = inputWriter;
                currentSession = sessionId;
            }
            string normalized = MessageText.NormalizeCarriageReturns(text).Replace("\n", "\r\n");
            try
            {
                lock (writer)
                {
                    if (authorized != null && !authorized()) throw new ToolsHttp.HttpError(401, "控制已停止");
                    writer.Write(normalized);
                    writer.Flush();
                }
            }
            catch (IOException) { throw new ToolsHttp.HttpError(409, "终端已结束，请重新开启"); }
            catch (ObjectDisposedException) { throw new ToolsHttp.HttpError(409, "终端已结束，请重新开启"); }
            lock (gate)
            {
                return new { ok = true, session = currentSession, running = IsRunning };
            }
        }

        internal object Interrupt(string sessionToken)
        {
            EnsureDesktopAvailable();
            int rootPid;
            DateTime started;
            StreamWriter writer;
            int currentSession;
            lock (gate)
            {
                if (IsDisposed) throw new ObjectDisposedException("RemoteTerminal");
                if (ownerToken != sessionToken || !IsRunning || process == null)
                    throw new ToolsHttp.HttpError(409, "终端未运行");
                rootPid = processId;
                started = processStartUtc;
                writer = inputWriter;
                currentSession = sessionId;
            }
            int killed = KillDescendants(rootPid, started, false);
            AppendChunk(currentSession, "^C\n");
            if (killed == 0 && writer != null)
            {
                try
                {
                    lock (writer)
                    {
                        writer.Write("\r\n");
                        writer.Flush();
                    }
                }
                catch (IOException) { }
                catch (ObjectDisposedException) { }
            }
            lock (gate) { return new { ok = true, interrupted = killed, session = currentSession, running = IsRunning }; }
        }

        internal object Clear(string sessionToken)
        {
            EnsureDesktopAvailable();
            lock (gate)
            {
                if (ownerToken != sessionToken) return new { ok = true, offset = 0L, session = 0 };
                buffer.Clear();
                bufferStart = totalChars;
                Monitor.PulseAll(gate);
                return new { ok = true, offset = totalChars, session = sessionId };
            }
        }

        internal void Close(string sessionToken = null)
        {
            CleanupHandle cleanup;
            lock (gate)
            {
                if (sessionToken != null && ownerToken != sessionToken) return;
                cleanup = DetachLocked();
            }
            if (cleanup != null) cleanup.Dispose();
        }

        public void Dispose()
        {
            CleanupHandle cleanup;
            lock (gate)
            {
                if (IsDisposed) return;
                state = LifecycleState.Disposed;
                cleanup = DetachLocked();
            }
            if (cleanup != null) cleanup.Dispose();
        }

        private void EnsureDesktopAvailable()
        {
            if (checkDesktop != null)
            {
                if (!checkDesktop()) throw new ToolsHttp.HttpError(409, "桌面已锁定或正在显示系统安全窗口，请在电脑上处理");
                return;
            }
            RemoteDesktop.EnsureDesktop();
        }

        private static Encoding OemEncoding()
        {
            try
            {
                int page = (int)GetOEMCP();
                if (page > 0) return OemEncoding(page);
            }
            catch (ArgumentException) { }
            catch (NotSupportedException) { }
            try { return OemEncoding(CultureInfo.CurrentCulture.TextInfo.OEMCodePage); }
            catch (ArgumentException) { return Encoding.Default; }
        }

        internal static Encoding OemEncoding(int page)
        {
            // cmd 的标准输入是命令流，UTF-8 BOM 会成为首条命令的一部分。
            return page == 65001 ? new UTF8Encoding(false) : Encoding.GetEncoding(page);
        }

        private static string ShellPath()
        {
            string comspec = Environment.GetEnvironmentVariable("ComSpec");
            if (!String.IsNullOrEmpty(comspec) && File.Exists(comspec)) return comspec;
            return Path.Combine(Environment.SystemDirectory, "cmd.exe");
        }

        private static string InitialDirectory()
        {
            string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            if (!String.IsNullOrEmpty(home) && Directory.Exists(home)) return home;
            return Environment.CurrentDirectory;
        }

        private void StartLocked(string sessionToken)
        {
            Encoding encoding = OemEncoding();
            ProcessStartInfo info = new ProcessStartInfo(ShellPath(), "/K")
            {
                WorkingDirectory = InitialDirectory(),
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = encoding,
                StandardErrorEncoding = encoding
            };
            Process started = new Process { StartInfo = info };
            IntPtr job = CreateKillOnCloseJob();
            try
            {
                if (!started.Start()) throw new IOException("无法启动系统终端");
                if (job != IntPtr.Zero && !AssignProcessToJobObject(job, started.Handle))
                {
                    CloseHandle(job);
                    job = IntPtr.Zero;
                }
            }
            catch
            {
                if (job != IntPtr.Zero) CloseHandle(job);
                try { if (!started.HasExited) started.Kill(); } catch { }
                started.Dispose();
                throw;
            }
            process = started;
            jobHandle = job;
            ownerToken = sessionToken;
            sessionId++;
            processId = started.Id;
            try { processStartUtc = started.StartTime.ToUniversalTime(); }
            catch { processStartUtc = DateTime.UtcNow; }
            inputWriter = new StreamWriter(started.StandardInput.BaseStream, encoding) { AutoFlush = true };
            buffer.Clear();
            bufferStart = 0;
            totalChars = 0;
            state = LifecycleState.Running;
            exitCode = null;
            int currentSession = sessionId;
            StartReader(started.StandardOutput, currentSession, true, started);
            StartReader(started.StandardError, currentSession, false, started);
            Monitor.PulseAll(gate);
        }

        private void StartReader(StreamReader reader, int currentSession, bool trackExit, Process tracked)
        {
            Thread thread = new Thread(() =>
            {
                char[] chunk = new char[2048];
                try
                {
                    while (true)
                    {
                        int count = reader.Read(chunk, 0, chunk.Length);
                        if (count <= 0) break;
                        string clean = SanitizeOutput(new string(chunk, 0, count));
                        if (clean.Length > 0) AppendChunk(currentSession, clean);
                    }
                }
                catch (IOException) { }
                catch (ObjectDisposedException) { }
                if (trackExit) MarkExited(currentSession, tracked);
            }) { IsBackground = true, Name = "remote-terminal-reader" };
            thread.Start();
        }

        private static string SanitizeOutput(string raw)
        {
            if (String.IsNullOrEmpty(raw)) return "";
            string stripped = raw.IndexOf('\x1B') >= 0 ? AnsiPattern.Replace(raw, "") : raw;
            return MessageText.NormalizeCarriageReturns(stripped);
        }

        private void AppendChunk(int currentSession, string text)
        {
            lock (gate)
            {
                if (sessionId != currentSession) return;
                buffer.Append(text);
                totalChars += text.Length;
                if (buffer.Length > MaxBufferChars)
                {
                    int remove = buffer.Length - MaxBufferChars;
                    int newline = -1;
                    for (int i = remove; i < Math.Min(buffer.Length, remove + 256); i++)
                    {
                        if (buffer[i] == '\n')
                        {
                            newline = i + 1;
                            break;
                        }
                    }
                    int cut = newline > 0 ? newline : remove;
                    buffer.Remove(0, cut);
                    bufferStart += cut;
                }
                Monitor.PulseAll(gate);
            }
        }

        private void MarkExited(int currentSession, Process tracked)
        {
            int? code = null;
            try
            {
                if (tracked.WaitForExit(1000)) code = tracked.ExitCode;
            }
            catch { }
            lock (gate)
            {
                if (sessionId != currentSession || state != LifecycleState.Running) return;
                state = LifecycleState.Exited;
                exitCode = code;
                Monitor.PulseAll(gate);
            }
        }

        private object SnapshotLocked(long since, int clientSession)
        {
            bool reset = clientSession != sessionId || since < bufferStart || since > totalChars;
            string output;
            if (reset) output = buffer.ToString();
            else
            {
                int index = (int)(since - bufferStart);
                output = index < buffer.Length ? buffer.ToString(index, buffer.Length - index) : "";
            }
            return new
            {
                running = IsRunning,
                session = sessionId,
                shell = "cmd",
                offset = totalChars,
                reset = reset,
                output = output,
                exitCode = exitCode
            };
        }

        private sealed class CleanupHandle : IDisposable
        {
            internal Process Process;
            internal IntPtr Job;
            internal StreamWriter Writer;
            internal int Pid;
            internal DateTime Started;

            public void Dispose()
            {
                if (Job != IntPtr.Zero) CloseHandle(Job);
                else if (Pid > 0) KillDescendants(Pid, Started, true);
                if (Process != null)
                {
                    try { if (!Process.HasExited) Process.Kill(); } catch { }
                }
                // 先结束读取管道的进程，解除可能阻塞的写入，再释放写端。
                if (Writer != null) lock (Writer)
                {
                    try { Writer.Dispose(); }
                    catch (IOException) { }
                    catch (ObjectDisposedException) { }
                }
                if (Process != null) Process.Dispose();
            }
        }

        private CleanupHandle DetachLocked()
        {
            CleanupHandle cleanup = process == null && jobHandle == IntPtr.Zero && inputWriter == null
                ? null
                : new CleanupHandle
                {
                    Process = process,
                    Job = jobHandle,
                    Writer = inputWriter,
                    Pid = processId,
                    Started = processStartUtc
                };
            sessionId++;
            process = null;
            jobHandle = IntPtr.Zero;
            inputWriter = null;
            ownerToken = "";
            processId = 0;
            if (state != LifecycleState.Disposed) state = LifecycleState.Idle;
            exitCode = null;
            buffer.Clear();
            bufferStart = 0;
            totalChars = 0;
            Monitor.PulseAll(gate);
            return cleanup;
        }

        private static IntPtr CreateKillOnCloseJob()
        {
            IntPtr job = CreateJobObject(IntPtr.Zero, null);
            if (job == IntPtr.Zero) return IntPtr.Zero;
            JobExtendedLimitInformation info = new JobExtendedLimitInformation();
            info.BasicLimitInformation.LimitFlags = JobObjectLimitKillOnJobClose;
            if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, ref info,
                (uint)Marshal.SizeOf(typeof(JobExtendedLimitInformation))))
            {
                CloseHandle(job);
                return IntPtr.Zero;
            }
            return job;
        }

        private static int KillDescendants(int rootPid, DateTime rootStartUtc, bool includeRoot)
        {
            if (rootPid <= 0) return 0;
            Dictionary<int, List<int>> children = new Dictionary<int, List<int>>();
            IntPtr snapshot = CreateToolhelp32Snapshot(Th32csSnapProcess, 0);
            if (snapshot == IntPtr.Zero || snapshot == new IntPtr(-1)) return 0;
            try
            {
                ProcessEntry32 entry = new ProcessEntry32 { Size = (uint)Marshal.SizeOf(typeof(ProcessEntry32)) };
                if (Process32First(snapshot, ref entry))
                {
                    do
                    {
                        int parent = (int)entry.ParentProcessId;
                        int child = (int)entry.ProcessId;
                        List<int> list;
                        if (!children.TryGetValue(parent, out list))
                        {
                            list = new List<int>();
                            children[parent] = list;
                        }
                        list.Add(child);
                    } while (Process32Next(snapshot, ref entry));
                }
            }
            finally { CloseHandle(snapshot); }
            List<int> order = new List<int>();
            Queue<int> queue = new Queue<int>();
            HashSet<int> visited = new HashSet<int> { rootPid };
            queue.Enqueue(rootPid);
            while (queue.Count > 0)
            {
                int current = queue.Dequeue();
                List<int> list;
                if (!children.TryGetValue(current, out list)) continue;
                foreach (int child in list)
                {
                    if (!visited.Add(child)) continue;
                    order.Add(child);
                    queue.Enqueue(child);
                }
            }
            order.Reverse();
            if (includeRoot) order.Add(rootPid);
            int killed = 0;
            foreach (int pid in order)
            {
                try
                {
                    using (Process target = Process.GetProcessById(pid))
                    {
                        if (target.StartTime.ToUniversalTime() < rootStartUtc.AddSeconds(-2)) continue;
                        if (!target.HasExited)
                        {
                            target.Kill();
                            killed++;
                        }
                    }
                }
                catch { }
            }
            return killed;
        }
    }
}
