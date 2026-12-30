using System;
using System.Collections.Generic;
using System.Net;
using System.Net.Sockets;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed partial class LanService
    {
        private sealed class UnicastProbe
        {
            internal IPEndPoint Target;
            internal int Epoch;
            internal bool Urgent, Refresh, Started;
            internal HashSet<Peer> Heartbeats;
            internal LinkedListNode<UnicastProbe> Waiting;
        }

        private sealed class UnicastLane
        {
            internal const int Capacity = 8;
            internal readonly LinkedList<UnicastProbe> Waiting = new LinkedList<UnicastProbe>();
            internal int Available = Capacity;

            internal void Clear()
            {
                Waiting.Clear();
                Available = Capacity;
            }
        }

        // 由 gate 保护。同一地址从排队到发送完成只占一项，离线地址不能耗尽在线复核名额。
        private readonly Dictionary<IPEndPoint, UnicastProbe> unicasts = new Dictionary<IPEndPoint, UnicastProbe>();
        private readonly UnicastLane onlineUnicasts = new UnicastLane();
        private readonly UnicastLane offlineUnicasts = new UnicastLane();

        private void ClearUnicasts()
        {
            unicasts.Clear();
            onlineUnicasts.Clear();
            offlineUnicasts.Clear();
        }

        private void QueueUnicast(IPEndPoint target, int epoch, bool online, bool urgent, Peer heartbeat)
        {
            UnicastLane lane;
            UnicastProbe probe;
            bool start = false;
            bool expediteTcp;
            lock (gate)
            {
                if (disposed || epoch != transportEpoch) return;
                if (heartbeat != null && clock.Elapsed - heartbeat.Probed < HeartbeatRetry) return;
                lane = online ? onlineUnicasts : offlineUnicasts;
                bool added = !unicasts.TryGetValue(target, out probe);
                if (added)
                {
                    probe = new UnicastProbe { Target = target, Epoch = epoch };
                    unicasts.Add(target, probe);
                }
                // 离线排队期间可能经广播或 TCP 上线，尚未开始的任务转到在线队列。
                bool promote = online && probe.Waiting != null && probe.Waiting.List == offlineUnicasts.Waiting;
                if (added || promote)
                {
                    if (promote) offlineUnicasts.Waiting.Remove(probe.Waiting);
                    start = lane.Available > 0;
                    if (start)
                    {
                        lane.Available--;
                        probe.Waiting = null;
                    }
                    else probe.Waiting = lane.Waiting.AddLast(probe);
                }
                if (heartbeat != null)
                {
                    if (probe.Heartbeats == null) probe.Heartbeats = new HashSet<Peer>();
                    probe.Heartbeats.Add(heartbeat);
                }
                else probe.Refresh = true;
                expediteTcp = probe.Started && urgent && !probe.Urgent;
                probe.Urgent |= urgent;
            }
            if (start)
            {
                // 包括 SendAsync 返回前的同步部分，整次提交都在限并发的后台任务中执行。
                Task.Run(() => SendUnicasts(lane, probe)).ContinueWith(faulted =>
                    System.Diagnostics.Trace.TraceError("UDP 发现任务失败：{0}", faulted.Exception.GetBaseException().HResult),
                    TaskContinuationOptions.OnlyOnFaulted);
            }
            else if (expediteTcp) QueueTcpProbe(target, true, epoch);
        }

        private Task<int> StartUnicast(UnicastProbe probe)
        {
            bool urgent;
            lock (gate)
            {
                if (disposed || probe.Epoch != transportEpoch) return null;
                probe.Started = true;
                urgent = probe.Urgent;
            }
            try
            {
                return StartDatagram(DiscoveryPacket(), probe.Target, null, false, probe.Epoch);
            }
            finally
            {
                // 排队中的地址尚未尝试 UDP，等它取得名额再启动 TCP 回退。
                QueueTcpProbe(probe.Target, urgent, probe.Epoch);
            }
        }

        private async Task SendUnicasts(UnicastLane lane, UnicastProbe probe)
        {
            while (true)
            {
                TimeSpan started = clock.Elapsed;
                string nickname = Settings.Nickname, group = Settings.Group, avatar = Settings.Avatar;
                Exception failure = null;
                try
                {
                    Task<int> sending = StartUnicast(probe);
                    if (sending == null) return;
                    await sending.ConfigureAwait(false);
                }
                catch (Exception error)
                {
                    failure = error;
                }

                bool report;
                lock (gate)
                {
                    if (disposed || probe.Epoch != transportEpoch) return;
                    if (probe.Heartbeats != null)
                    {
                        foreach (Peer peer in probe.Heartbeats)
                        {
                            // 等待发送期间收到的在线证据优先，排队和重复请求不消耗复核次数。
                            if (!peer.Endpoint.Equals(probe.Target) || peer.Seen > started) continue;
                            peer.Probed = clock.Elapsed;
                            // 已实际尝试但主机不可达也要进入失联复核，TCP 回应仍会清零。
                            if (peer.Online) peer.Misses++;
                        }
                    }
                    report = failure != null && (probe.Refresh || !(failure is SocketException));
                    // 用户在旧报文发出后保存了新资料，合并刷新时仍要补发最终值。
                    AppSettings current = Settings;
                    if (probe.Refresh && (nickname != current.Nickname || group != current.Group || avatar != current.Avatar))
                    {
                        probe.Heartbeats = null;
                        probe.Started = false;
                        probe.Waiting = lane.Waiting.AddLast(probe);
                    }
                    else unicasts.Remove(probe.Target);
                    if (lane.Waiting.Count > 0)
                    {
                        probe = lane.Waiting.First.Value;
                        lane.Waiting.RemoveFirst();
                        probe.Waiting = null;
                    }
                    else
                    {
                        lane.Available++;
                        probe = null;
                    }
                }
                if (report)
                {
                    try { Report("刷新联系人失败：" + failure.Message); }
                    catch (Exception error) { System.Diagnostics.Trace.TraceError("报告单播错误失败：{0}", error.HResult); }
                }
                if (probe == null) return;
            }
        }
    }
}
