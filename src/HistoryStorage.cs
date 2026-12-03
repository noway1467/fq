using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        public string HistoryRoot { get; private set; }
        internal Action<string> BeforeHistorySwitch=null;
        private void LoadHistoryDirectory() {
            string pointer=Path.Combine(Root,"history-location.json");HistoryRoot=Root;
            if(!File.Exists(pointer))return;
            if(new FileInfo(pointer).Length>16384)throw new IOException("聊天记录目录配置损坏，原资料保留。");
            string configured=json.Deserialize<string>(File.ReadAllText(pointer,Encoding.UTF8));
            if(String.IsNullOrEmpty(configured)||!Path.IsPathRooted(configured))throw new IOException("聊天记录目录配置无效。");
            HistoryRoot=Path.GetFullPath(configured);
            if(!Directory.Exists(HistoryRoot))throw new IOException("聊天记录目录不可用，请恢复磁盘连接后启动："+HistoryRoot);
        }
        private string[] HistoryFiles() {
            return Directory.GetFiles(HistoryRoot,"history-*.jsonl").Concat(Directory.GetFiles(HistoryRoot,"history-*.draft.txt"))
                .Concat(File.Exists(Path.Combine(HistoryRoot,"history-contacts.json"))?new[]{Path.Combine(HistoryRoot,"history-contacts.json")}:new string[0]).ToArray();
        }
        private string CopyHistoryDirectory(string parent) {
            parent=ReceiveStorage.Folder(parent);
            if(ReceiveStorage.LinkedDirectory(parent))throw new IOException("请选择实际文件夹，聊天记录目录不能使用链接或联接。");
            Directory.CreateDirectory(parent);
            string destination=Path.Combine(parent,"FeiQ-History-"+Guid.NewGuid().ToString("N"));Directory.CreateDirectory(destination);
            foreach(string source in HistoryFiles()) {
                if((File.GetAttributes(source)&FileAttributes.ReparsePoint)!=0)throw new IOException("历史文件包含链接，迁移已停止。");
                string target=Path.Combine(destination,Path.GetFileName(source));File.Copy(source,target,false);
                if(new FileInfo(source).Length!=new FileInfo(target).Length||SecureIdentity.HashFile(source)!=SecureIdentity.HashFile(target))throw new IOException("历史文件复制校验失败，原目录继续使用。");
            }
            return destination;
        }
        private void SwitchHistoryDirectory(string destination) {
            if(BeforeHistorySwitch!=null)BeforeHistorySwitch(destination);
            SecureIdentity.AtomicBytes(Path.Combine(Root,"history-location.json"),Encoding.UTF8.GetBytes(json.Serialize(destination)));
            HistoryRoot=destination;largeHistories.Clear();deletedRecords.Clear();deletedAttachments.Clear();incomingPackets.Clear();compactionAppends.Clear();compactionChecked.Clear();
        }
        internal string MigrateHistory(string parent) {
            lock(gate) {
                string normalized=ReceiveStorage.Folder(parent);
                if(String.Equals(normalized.TrimEnd('\\'),HistoryRoot.TrimEnd('\\'),StringComparison.OrdinalIgnoreCase))return HistoryRoot;
                string destination=CopyHistoryDirectory(normalized);
                SwitchHistoryDirectory(destination);return destination;
            }
        }
        private List<ChatRecord> FullHistory(string peer) {
            var records=new Dictionary<string,ChatRecord>();var order=new List<string>();string path=HistoryPath(peer);
            if(!File.Exists(path))return new List<ChatRecord>();
            foreach(string line in File.ReadLines(path,Encoding.UTF8)) {
                if(String.IsNullOrWhiteSpace(line))continue;
                ChatRecord record;
                try{record=json.Deserialize<ChatRecord>(line);}catch(Exception error){if(!(error is ArgumentException||error is InvalidOperationException))throw;throw new IOException("历史中有损坏记录，请先整理索引再导出。",error);}
                if(record==null||record.PeerId!=peer||record.Text==null)throw new IOException("历史记录格式无效，原文件保留。");
                string key=RecordKey(record);ChatRecord previous;
                if(!records.TryGetValue(key,out previous))order.Add(key);
                if(previous==null||!previous.Deleted)records[key]=record;
            }
            return order.Select(key=>records[key]).ToList();
        }
        internal HistoryBackup.Bundle ExportHistory(IEnumerable<Peer> peers) {
            lock(gate) {
                var contacts=new List<HistoryBackup.Contact>();
                foreach(Peer peer in peers) {
                    HistoryBackup.Contact contact=HistoryBackup.FromPeer(peer);
                    contact.messages=FullHistory(peer.Id).Where(record=>!record.Deleted).Select(HistoryBackup.FromRecord).ToArray();contacts.Add(contact);
                }
                var bundle=new HistoryBackup.Bundle{contacts=contacts.ToArray()};HistoryBackup.Validate(bundle);return bundle;
            }
        }
        internal SavedConversation[] ImportedConversations() {
            lock(gate){string path=Path.Combine(HistoryRoot,"history-contacts.json");return File.Exists(path)?SavedConversation.Normalize(json.Deserialize<SavedConversation[]>(File.ReadAllText(path,Encoding.UTF8))):new SavedConversation[0];}
        }
        internal int ImportHistory(HistoryBackup.Bundle bundle,ISet<string> selected) {
            HistoryBackup.Validate(bundle);
            lock(gate) {
                HistoryBackup.Contact[] contacts=bundle.contacts.Where(contact=>selected.Contains(contact.id)).ToArray();if(contacts.Length==0)throw new IOException("请至少选择一个联系人。");
                var originals=contacts.ToDictionary(contact=>contact.id,contact=>FullHistory(contact.id));
                var knownByContact=originals.ToDictionary(item=>item.Key,item=>new HashSet<string>(item.Value.Select(RecordKey)));
                SavedConversation[] existingContacts=ImportedConversations();
                var catalogIds=new HashSet<string>(existingContacts.Select(contact=>contact.Id));
                bool anyNew=contacts.Any(contact=>!catalogIds.Contains(contact.id)||contact.messages.Any(entry=>!knownByContact[contact.id].Contains(entry.outgoing+":"+entry.packet)));
                if(!anyNew)return 0;
                string parent=HistoryRoot==Root?Root:Path.GetDirectoryName(HistoryRoot)??Root;
                string destination=CopyHistoryDirectory(parent);int added=0;
                foreach(HistoryBackup.Contact contact in contacts) {
                    List<ChatRecord> original=originals[contact.id];HashSet<string> known=knownByContact[contact.id];
                    var additions=contact.messages.Select(entry=>HistoryBackup.ToRecord(contact,entry)).Where(record=>known.Add(RecordKey(record))).ToArray();
                    string target=Path.Combine(destination,Path.GetFileName(HistoryPath(contact.id)));
                    // 导入使用全新副本；按时间合并旧历史，但相同时间保留已有记录的先后顺序。
                    ChatRecord[] combined=original.Concat(additions).OrderBy(record=>record.Time).ToArray();
                    using(var stream=new FileStream(target,FileMode.Create,FileAccess.Write,FileShare.Read)) {
                        using(var writer=new StreamWriter(stream,new UTF8Encoding(false),65536,true))foreach(ChatRecord record in combined)writer.WriteLine(json.Serialize(record));
                        stream.Flush(true);
                    }
                    added+=additions.Length;
                }
                SavedConversation[] catalog=SavedConversation.Normalize(existingContacts.Concat(contacts.Select(HistoryBackup.ToConversation)));
                File.WriteAllText(Path.Combine(destination,"history-contacts.json"),json.Serialize(catalog),new UTF8Encoding(false));
                SwitchHistoryDirectory(destination);return added;
            }
        }
    }
}
