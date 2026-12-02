using System;
using System.Collections.Generic;
using System.Threading.Tasks;

namespace FeiqLight
{
    // 由主窗 UI 线程调度；手动和自动接收共享额度，任务结束后才释放槽位。
    internal sealed class ReceiveCoordinator
    {
        private sealed class Entry
        {
            internal string Key;
            internal Func<Task> Run;
            internal bool Manual;
            internal readonly TaskCompletionSource<bool> Finished = new TaskCompletionSource<bool>();
        }
        private readonly Func<int> limit;
        private readonly Func<bool> automaticAllowed;
        private readonly Dictionary<string, Entry> active = new Dictionary<string, Entry>();
        private readonly List<Entry> waiting = new List<Entry>();
        internal Action Changed = null;
        internal ReceiveCoordinator(Func<int> limit, Func<bool> automaticAllowed = null)
        {
            this.limit = limit;
            this.automaticAllowed = automaticAllowed ?? (() => true);
        }
        internal int ActiveCount { get { return active.Count; } }
        internal bool IsActive(string key) { return active.ContainsKey(key); }
        internal static string Key(string peer, long packet, int file) { return peer + ":" + packet + ":" + file; }
        internal Task Enqueue(string key, Func<Task> run, bool manual)
        {
            Entry known;
            if (active.TryGetValue(key, out known)) return known.Finished.Task;
            known = waiting.Find(item => item.Key == key);
            if (known != null)
            {
                if (manual) PromoteWaiting(key);
                return known.Finished.Task;
            }
            Entry entry = new Entry { Key = key, Run = run, Manual = manual };
            if (manual) waiting.Insert(0, entry); else waiting.Add(entry);
            Drain(); return entry.Finished.Task;
        }
        internal bool CancelWaiting(string key)
        {
            Entry entry = waiting.Find(item => item.Key == key);
            if (entry == null) return false;
            waiting.Remove(entry); entry.Finished.TrySetResult(false); return true;
        }
        internal void PromoteWaiting(string key)
        {
            Entry entry = waiting.Find(item => item.Key == key);
            if (entry == null) return;
            entry.Manual = true;
            waiting.Remove(entry); waiting.Insert(0, entry);
            Drain();
        }
        internal void Drain()
        {
            while (waiting.Count > 0 && active.Count < limit())
            {
                int index = waiting.FindIndex(item => item.Manual || automaticAllowed());
                if (index < 0) break;
                Entry entry = waiting[index]; waiting.RemoveAt(index); active.Add(entry.Key, entry); Execute(entry);
            }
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
