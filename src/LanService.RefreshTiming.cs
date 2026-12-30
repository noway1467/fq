using System;
using System.Diagnostics;
using System.Globalization;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace FeiqLight
{
    internal enum RefreshSource { Manual, Profile, Startup, NetworkChange, Timer }
    internal enum RefreshPhase
    {
        Start, Queue, Verify, Scan, PublishWait, ApplyLinks, Reset, Broadcast, Targets,
        SendWait, Route, BroadcastUdp, UnicastUdp, UiWait, RefreshPeers, Status
    }

    // 每次刷新独占一条时间线。读取在途快照时只访问计数器，不获取网络锁。
    internal sealed class RefreshTiming
    {
        private const int SlowMs = 500;
        private static readonly string[] Sources = { "手动刷新", "资料变更", "启动刷新", "网络变化", "定时刷新" };
        private static readonly string[] Names =
        {
            "开始", "后台排队", "联系人复核", "网卡扫描", "等待更新网卡锁", "更新网卡", "重置网络", "准备广播", "整理目标",
            "等待发送锁", "配置路由", "UDP广播", "提交UDP单播", "等待界面", "刷新联系人列表", "更新状态"
        };
        private readonly long[] durations = new long[Names.Length];
        private readonly object sync = new object();
        private readonly Stopwatch elapsed = Stopwatch.StartNew();
        private readonly Action<RefreshTiming> completed;
        private readonly int busyWorkers;
        private readonly int minWorkers;
        private long last;
        private RefreshPhase phase;
        private RefreshPhase? failedAt;
        private int errorCode;
        private int socketErrors;
        internal readonly RefreshSource Source;
        internal readonly DateTime Started = DateTime.UtcNow;
        internal int Links, Peers, Online, Broadcasts, Unicasts;

        internal RefreshTiming(RefreshSource source, Action<RefreshTiming> completed)
        {
            Source = source;
            this.completed = completed;
            int maximum, available, io;
            ThreadPool.GetMaxThreads(out maximum, out io);
            ThreadPool.GetAvailableThreads(out available, out io);
            ThreadPool.GetMinThreads(out minWorkers, out io);
            busyWorkers = maximum - available;
        }

        internal void Step(RefreshPhase next)
        {
            lock (sync)
            {
                long now = elapsed.ElapsedTicks;
                durations[(int)phase] += now - last;
                last = now;
                phase = next;
            }
        }

        internal void Error(Exception error)
        {
            lock (sync)
            {
                var socket = error as SocketException;
                if (socket != null) socketErrors++;
                if (failedAt.HasValue) return;
                failedAt = phase;
                errorCode = socket == null ? error.HResult : socket.ErrorCode;
            }
        }

        internal void Finish()
        {
            lock (sync) elapsed.Stop();
            if (Source != RefreshSource.Timer || elapsed.ElapsedMilliseconds >= SlowMs || failedAt.HasValue)
                completed(this);
        }

        private static long Milliseconds(long ticks)
        {
            return (long)(ticks * 1000.0 / Stopwatch.Frequency);
        }

        internal static string LocalTimestamp(DateTime time)
        {
            return time.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss.fff", CultureInfo.InvariantCulture);
        }

        internal string Snapshot()
        {
            lock (sync)
            {
                long now = elapsed.ElapsedTicks;
                long total = Milliseconds(now);
                var line = new StringBuilder(LocalTimestamp(Started));
                line.Append(" [").Append(Sources[(int)Source]).Append("] ");
                line.Append(elapsed.IsRunning ? "已耗时 " : "总耗时 ").Append(total).Append("ms");
                if (elapsed.IsRunning) line.Append(" | 当前步骤 ").Append(Names[(int)phase]);
                if (failedAt.HasValue)
                {
                    line.Append(" | 出错步骤 ").Append(Names[(int)failedAt.Value]).Append(" 错误码 ").Append(errorCode);
                    if (socketErrors > 0) line.Append(" | 套接字错误 ").Append(socketErrors);
                }
                else if (!elapsed.IsRunning)
                {
                    line.Append(" | 正常完成");
                    if (total < SlowMs) return line.ToString();
                }
                for (int i = 0; i < durations.Length; i++)
                {
                    long ms = Milliseconds(durations[i] + (i == (int)phase ? now - last : 0));
                    if (ms == 0) continue;
                    line.Append(" | ").Append(Names[i]).Append(' ').Append(ms).Append("ms");
                    if (i == (int)RefreshPhase.Queue && ms >= SlowMs)
                        line.Append("（忙线程 ").Append(busyWorkers).Append("，最小线程数 ").Append(minWorkers).Append('）');
                }
                line.Append(" | 网卡 ").Append(Links).Append(" | 联系人 ").Append(Peers).Append(" | 在线 ").Append(Online);
                line.Append(" | 广播 ").Append(Broadcasts).Append(" | 单播 ").Append(Unicasts);
                return line.ToString();
            }
        }
    }
}
