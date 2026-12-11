using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace FeiqLight
{
    public sealed class HistoryCompactionResult
    {
        public int Conversations, BeforeLines, AfterLines;
        public long BytesReleased;
        public string Backup;
    }
    public sealed partial class LocalStore
    {
        private readonly HashSet<string> compactionChecked = new HashSet<string>();
        private readonly Dictionary<string,int> compactionAppends = new Dictionary<string,int>();
        internal Action<string> CompactionBeforeReplace = null;
        internal bool AutomaticHistoryCompaction = true;

        private void ScheduleHistoryCompaction(string peerId,long bytes,int lines)
        {
            if(!AutomaticHistoryCompaction||bytes<2L*1024*1024&&lines<500||!compactionChecked.Add(peerId))return;
            Task.Run(()=>{
                ThreadPriority previous=Thread.CurrentThread.Priority;
                try {Thread.CurrentThread.Priority=ThreadPriority.BelowNormal;CompactHistory(peerId,false);}
                catch(IOException) {lock(gate)Warning="聊天记录整理未完成，原记录保留，可稍后手动重试。";}
                catch(UnauthorizedAccessException) {lock(gate)Warning="聊天记录整理未完成，请检查资料目录权限。";}
                finally {Thread.CurrentThread.Priority=previous;}
            });
        }
        public HistoryCompactionResult CompactHistory(string peerId,bool force=true)
        {
            lock(gate)
            {
                string path=HistoryPath(peerId);var result=new HistoryCompactionResult();
                if(!File.Exists(path))return result;
                long before=new FileInfo(path).Length;
                var order=new List<string>();var latest=new Dictionary<string,ChatRecord>();var deleted=new HashSet<string>();bool damaged=false;
                foreach(string line in File.ReadLines(path,Encoding.UTF8))
                {
                    result.BeforeLines++;ChatRecord record;
                    try {record=json.Deserialize<ChatRecord>(line);}
                    catch(ArgumentException){damaged=true;continue;}
                    catch(InvalidOperationException){damaged=true;continue;}
                    if(record==null||record.PeerId!=peerId||record.Text==null&&!record.Deleted){damaged=true;continue;}
                    string key=RecordKey(record);
                    if(!latest.ContainsKey(key))order.Add(key);
                    if(record.Deleted)deleted.Add(key);
                    // 删除标记一旦出现，后来的旧快照也不能恢复正文。
                    if(record.Deleted||!deleted.Contains(key))latest[key]=record;
                }
                result.AfterLines=latest.Count;
                int redundant=result.BeforeLines-result.AfterLines;
                if(!force&&!(result.BeforeLines>=500&&redundant>=result.BeforeLines*.4||before>=2L*1024*1024&&redundant>=200))return result;
                if(redundant==0&&!damaged)return result;
                string temporary=Path.Combine(HistoryRoot,"history-compact-"+Guid.NewGuid().ToString("N")+".tmp");
                try
                {
                    if(damaged) {result.Backup=Path.Combine(HistoryRoot,"history-recovery-"+Guid.NewGuid().ToString("N")+".jsonl");File.Copy(path,result.Backup);}
                    using(FileStream output=new FileStream(temporary,FileMode.CreateNew,FileAccess.Write,FileShare.None))
                    {
                        using(StreamWriter writer=new StreamWriter(output,new UTF8Encoding(false),65536,true))
                        {
                            foreach(string key in order)writer.WriteLine(json.Serialize(latest[key]));writer.Flush();
                        }
                        output.Flush(true);
                    }
                    if(CompactionBeforeReplace!=null)CompactionBeforeReplace(temporary);
                    File.Replace(temporary,path,null);
                    attachmentIndexes.Remove(peerId);
                    replyRevision++;replyTargets.Remove(peerId);
                    largeHistories.Remove(peerId);deletedRecords.Remove(peerId);compactionAppends.Remove(peerId);compactionChecked.Add(peerId);
                    result.Conversations=1;result.BytesReleased=Math.Max(0,before-new FileInfo(path).Length);return result;
                }
                finally {if(File.Exists(temporary))File.Delete(temporary);}
            }
        }
        public HistoryCompactionResult CompactHistories()
        {
            var result=new HistoryCompactionResult();string[] paths;
            lock(gate)paths=Directory.GetFiles(HistoryRoot,"history-*.jsonl");
            foreach(string path in paths)
            {
                string peerId=null;
                lock(gate)foreach(string line in File.ReadLines(path,Encoding.UTF8))
                {
                    ChatRecord record;try{record=json.Deserialize<ChatRecord>(line);}catch(ArgumentException){continue;}catch(InvalidOperationException){continue;}
                    if(record!=null&&!String.IsNullOrEmpty(record.PeerId)&&String.Equals(path,HistoryPath(record.PeerId),StringComparison.OrdinalIgnoreCase)){peerId=record.PeerId;break;}
                }
                if(peerId==null)continue;
                HistoryCompactionResult next=CompactHistory(peerId);
                result.Conversations+=next.Conversations;result.BeforeLines+=next.BeforeLines;result.AfterLines+=next.AfterLines;result.BytesReleased+=next.BytesReleased;
                if(next.Backup!=null)result.Backup=next.Backup;
            }
            return result;
        }
    }
}
