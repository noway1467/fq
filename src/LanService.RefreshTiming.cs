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
        Start, Queue, Verify, Scan, PublishWait, ApplyLinks, Reset, Broadcast, Targets, Unicast,
        SendWait, Route, BroadcastUdp, UnicastUdp, ScheduleTcp, UiWait, RefreshPeers, Status
    }

    // 每次刷新独占一条时间线。读取在途快照时只访问计数器，不获取网络锁。
    internal sealed class RefreshTiming
    {
        private static readonly string[] Names = Enum.GetNames(typeof(RefreshPhase));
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
            if (Source != RefreshSource.Timer || elapsed.ElapsedMilliseconds >= 500 || failedAt.HasValue)
                completed(this);
        }

        private static string Milliseconds(long ticks)
        {
            return (ticks * 1000.0 / Stopwatch.Frequency).ToString("0.###", CultureInfo.InvariantCulture);
        }

        internal string Snapshot()
        {
            lock (sync)
            {
                long now = elapsed.ElapsedTicks;
                var line = new StringBuilder(Started.ToString("O", CultureInfo.InvariantCulture));
                line.Append(" Refresh source=").Append(Source);
                line.Append(" result=").Append(elapsed.IsRunning ? "Running" : failedAt.HasValue ? "Error" : "OK");
                line.Append(" totalMs=").Append(Milliseconds(now));
                if (elapsed.IsRunning) line.Append(" current=").Append(phase);
                if (failedAt.HasValue) line.Append(" errorAt=").Append(failedAt).Append(" code=").Append(errorCode);
                line.Append(" socketErrors=").Append(socketErrors);
                line.Append(" workersBusy=").Append(busyWorkers).Append(" workersMin=").Append(minWorkers);
                line.Append(" links=").Append(Links).Append(" peers=").Append(Peers).Append(" online=").Append(Online);
                line.Append(" broadcasts=").Append(Broadcasts).Append(" unicasts=").Append(Unicasts);
                for (int i = 0; i < durations.Length; i++)
                {
                    long ticks = durations[i] + (i == (int)phase ? now - last : 0);
                    if (ticks > 0) line.Append(' ').Append(Names[i]).Append("Ms=").Append(Milliseconds(ticks));
                }
                return line.ToString();
            }
        }
    }
}
