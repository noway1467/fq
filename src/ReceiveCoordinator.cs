using System;
using System.Collections.Generic;
using System.Threading.Tasks;

namespace FeiqLight
{
    // 由主窗 UI 线程调度；手动和自动接收共享额度，任务结束后才释放槽位。
    internal sealed class ReceiveCoordinator
    {
        internal enum Source { Manual, AutoReceive, AutoRetry }
        private sealed class Entry
        {
            internal string Key;
            internal Func<Task> Run;
            internal Source Origin;
            internal Func<bool> Ready;
            internal Action Dropped;
            internal LinkedListNode<Entry> Position;
            internal readonly TaskCompletionSource<bool> Finished = new TaskCompletionSource<bool>();
        }
        private readonly Func<int> limit;
        private readonly Func<bool> automaticAllowed;
        private readonly Func<bool> retryAllowed;
        private readonly Dictionary<string, Entry> active = new Dictionary<string, Entry>();
        private readonly Dictionary<string, Entry> waiting = new Dictionary<string, Entry>();
        private readonly LinkedList<Entry> manual = new LinkedList<Entry>(), automatic = new LinkedList<Entry>();
        private bool draining;
        internal Action Changed = null;
        internal ReceiveCoordinator(Func<int> limit, Func<bool> automaticAllowed = null, Func<bool> retryAllowed = null)
        {
            this.limit = limit;
            this.automaticAllowed = automaticAllowed ?? (() => true);
            this.retryAllowed = retryAllowed ?? (() => true);
        }
        internal int ActiveCount { get { return active.Count; } }
        internal int ScheduledCount { get { return active.Count + waiting.Count; } }
        internal bool IsActive(string key) { return active.ContainsKey(key); }
        internal static string Key(string peer, long packet, int file) { return peer + ":" + packet + ":" + file; }
        internal Task Enqueue(string key, Func<Task> run, bool manual)
        {
            return Enqueue(key,run,manual?Source.Manual:Source.AutoReceive);
        }
        internal Task Enqueue(string key, Func<Task> run, Source origin, Func<bool> ready = null, Action dropped = null)
        {
            Entry known;
            if (active.TryGetValue(key, out known)) return known.Finished.Task;
            if (waiting.TryGetValue(key,out known))
            {
                if (origin==Source.Manual) PromoteWaiting(key);
                return known.Finished.Task;
            }
            Entry entry = new Entry { Key = key, Run = run, Origin = origin, Ready = ready, Dropped = dropped };
            entry.Position=(origin==Source.Manual?manual:automatic).AddLast(entry);waiting.Add(key,entry);
            Drain(); return entry.Finished.Task;
        }
        internal bool CancelWaiting(string key)
        {
            Entry entry;
            if (!waiting.TryGetValue(key,out entry)) return false;
            waiting.Remove(key);entry.Position.List.Remove(entry.Position);entry.Finished.TrySetResult(false);return true;
        }
        internal void PromoteWaiting(string key)
        {
            Entry entry;
            if (!waiting.TryGetValue(key,out entry)||entry.Origin==Source.Manual) return;
            entry.Origin=Source.Manual;entry.Position.List.Remove(entry.Position);entry.Position=manual.AddLast(entry);
            Drain();
        }
        internal void Drain()
        {
            if(draining)return;
            draining=true;
            try {
                // 关重试开关立即收敛等待项，不必等正在下载的大文件结束。
                if(!retryAllowed())for(var position=automatic.First;position!=null;) {
                    var next=position.Next;Entry entry=position.Value;
                    if(entry.Origin==Source.AutoRetry){waiting.Remove(entry.Key);automatic.Remove(position);if(entry.Dropped!=null)entry.Dropped();entry.Finished.TrySetResult(false);}
                    position=next;
                }
                while(waiting.Count>0&&active.Count<limit()) {
                    LinkedListNode<Entry> position=manual.First;
                    if(position==null)for(position=automatic.First;position!=null;position=position.Next) {
                        Entry candidate=position.Value;
                        bool allowed=candidate.Origin==Source.AutoRetry?retryAllowed():automaticAllowed();
                        if(allowed&&(candidate.Ready==null||candidate.Ready()))break;
                    }
                    if(position==null)break;
                    Entry entry=position.Value;position.List.Remove(position);waiting.Remove(entry.Key);active.Add(entry.Key,entry);Execute(entry);
                }
            } finally {draining=false;}
        }
        private async void Execute(Entry entry)
        {
            Exception failure = null;
            try { await entry.Run(); }
            catch (Exception error) { failure = error; }
            finally
            {
                active.Remove(entry.Key);
                if (failure == null) entry.Finished.TrySetResult(true); else entry.Finished.TrySetException(failure);
                Drain(); if (Changed != null) Changed();
            }
        }
    }
}
