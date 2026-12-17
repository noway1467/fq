using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    // 飞Q通用格式使用应用内置格式密钥；方便跨设备导入，不等于持有备份者无法解密。
    internal static class HistoryBackup
    {
        internal const int MaxFileBytes=64*1024*1024,MaxPlainBytes=128*1024*1024,MaxMessages=100000;
        private const string FormatKey="FeiQ portable history format 1 / application-managed encryption";
        private static readonly byte[] Magic=Encoding.ASCII.GetBytes("FQHIST01");
        private static readonly byte[] ProtectedMagic = Encoding.ASCII.GetBytes("FQHIST02");
        internal const string ExportLabel = "导出聊天记录";
        internal const string ProtectedLabel = "口令加密导出";
        internal const string ImportLabel = "导入聊天记录";
        internal const string MergeHint = "导入会合并新记录，保留本机记录和删除标记。附件文件需另行保存。";
        internal const string PasswordHint = "口令需为 8～128 位，不能全为空白。遗忘后无法恢复。";
        internal const string InvalidBackup = "口令错误或备份损坏，原记录未更改";

        internal static bool Protected(byte[] bytes)
        {
            return bytes != null && bytes.Take(8).SequenceEqual(ProtectedMagic);
        }

        internal static bool ValidPassword(string password)
        {
            return !String.IsNullOrWhiteSpace(password) && password.Length >= 8 && password.Length <= 128;
        }
        internal sealed class Bundle { public int format=1; public Contact[] contacts=new Contact[0]; }
        internal sealed class Contact {
            public string id,name,note,avatar,deviceId,endpoint,login,host,group;
            public Entry[] messages=new Entry[0];
        }
        internal sealed class Entry {
            public long packet,time,replyPacket;
            public bool outgoing,replyOutgoing;
            public string text,sender,replySender,replyPreview;
            public FileEntry[] files=new FileEntry[0];
        }
        internal sealed class FileEntry { public int id; public string name; public long size; }
        internal static Contact FromPeer(Peer peer) {
            return new Contact{id=peer.Id,name=peer.Nickname,note=peer.Note,avatar=peer.Avatar,deviceId=peer.DeviceId,endpoint=peer.Endpoint.ToString(),login=peer.Login,host=peer.Host,group=peer.Group};
        }
        internal static Entry FromRecord(ChatRecord record)
        {
            if (record.Transfers == null || record.Transfers.Length == 0)
            {
                string[] names = record.HistoryAttachmentNames().ToArray();
                if (names.Length > 0)
                {
                    // 旧记录缺少大小时保留格式默认值，不用现在的磁盘文件推测当时的大小。
                    // 只归一化导出快照，让正文去附件摘要与当前记录共用同一入口。
                    record = record.Snapshot();
                    if (record.IsLegacySavedNotice() && record.GetLocalFiles().Contains(record.Text.Substring(4)))
                        record.Text = "";
                    record.Transfers = names.Select((name, index) => new FileTransferState
                    {
                        Id = index,
                        Name = name,
                        Size = 0
                    }).ToArray();
                }
            }
            DateTime utc = record.Time.ToUniversalTime();
            long time = utc < new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)
                ? 0L : new DateTimeOffset(utc).ToUnixTimeMilliseconds();
            return new Entry
            {
                packet = record.Packet,
                time = time,
                outgoing = record.Outgoing,
                text = record.DisplayText(),
                sender = record.Sender,
                replyPacket = record.ReplyPacket,
                replyOutgoing = record.ReplyOutgoing,
                replySender = record.ReplySender,
                replyPreview = record.ReplyPreview,
                files = (record.Transfers ?? new FileTransferState[0]).Select(file => new FileEntry
                {
                    id = file.Id,
                    name = file.Name,
                    size = file.Size
                }).ToArray()
            };
        }
        internal static ChatRecord ToRecord(Contact contact,Entry item) {
            var files=item.files.Select(file=>new FileTransferState{Id=file.id,Name=file.name,Size=file.size,Status="已导入记录"}).ToArray();
            return new ChatRecord{PeerId=contact.id,Packet=item.packet,Time=DateTimeOffset.FromUnixTimeMilliseconds(item.time).UtcDateTime,Outgoing=item.outgoing,Sender=item.sender??contact.name,
                Text=item.text+(files.Length==0?"":(item.text.Length>0?"\n":"")+"[文件] "+String.Join("、",files.Select(file=>file.Name))),State="已导入记录",HasAttachments=files.Length>0,
                AttachmentNames=files.Select(file=>file.Name).ToArray(),Transfers=files,LocalFiles=new string[0],ReplyPacket=item.replyPacket,ReplyOutgoing=item.replyOutgoing,ReplySender=item.replySender,ReplyPreview=item.replyPreview};
        }
        internal static SavedConversation ToConversation(Contact contact) {
            return new SavedConversation{ConversationId=contact.id,DeviceId=Protocol.NormalizeStoredDeviceId(contact.deviceId),Avatar=Protocol.NormalizeAvatar(contact.avatar),Nickname=contact.name,Note=contact.note,
                Endpoint=AppSettings.ParseKnownPeer(contact.endpoint)==null?"127.0.0.1:2425":contact.endpoint,Login=contact.login??"history",Host=contact.host??"",Group=contact.group??"",Hidden=false};
        }
        internal static Bundle Associate(Contact source,Contact target) {
            var copy=new JavaScriptSerializer{MaxJsonLength=MaxPlainBytes};
            Contact linked=copy.Deserialize<Contact>(copy.Serialize(source));
            foreach(Entry message in linked.messages){
                message.packet=AssociatedPacket(source.id,message.packet,message.outgoing);
                if(message.replyPacket>0)message.replyPacket=AssociatedPacket(source.id,message.replyPacket,message.replyOutgoing);
            }
            linked.id=target.id;linked.deviceId=target.deviceId;linked.endpoint=target.endpoint;linked.login=target.login;linked.host=target.host;linked.name=target.name;linked.note=target.note;linked.avatar=target.avatar;linked.group=target.group;
            return new Bundle{contacts=new[]{linked}};
        }
        private static long AssociatedPacket(string peer,long packet,bool outgoing) {
            byte[] hash;using(var sha=SHA256.Create())hash=sha.ComputeHash(Encoding.UTF8.GetBytes("FeiQ history association 1\n"+peer+"\n"+packet.ToString(System.Globalization.CultureInfo.InvariantCulture)+"\n"+(outgoing?"1":"0")));
            long value=0;for(int index=0;index<7;index++)value=(value<<8)|hash[index];return (1L<<60)|value;
        }
        internal static void Validate(Bundle bundle) {
            if(bundle==null||bundle.format!=1||bundle.contacts==null||bundle.contacts.Length>2000)throw new IOException("备份格式或联系人数量无效。");
            var contacts=new HashSet<string>();int total=0;
            foreach(Contact contact in bundle.contacts) {
                if(contact==null||String.IsNullOrEmpty(contact.id)||contact.id.Length>256||contact.id.IndexOf('\0')>=0||!contacts.Add(contact.id)||contact.messages==null)throw new IOException("备份联系人信息无效或重复。");
                if((contact.name??"").Length>128||(contact.note??"").Length>64||(contact.avatar??"").Length>256000)throw new IOException("备份联系人资料超过限制。");
                contact.name=contact.name??"历史联系人";contact.note=contact.note??"";
                total+=contact.messages.Length;if(total>MaxMessages)throw new IOException("单份备份最多包含 100000 条消息，请分联系人导出。");
                var messages=new HashSet<string>();
                foreach(Entry entry in contact.messages) {
                    if(entry==null||entry.packet<=0||entry.time<0||entry.time>253402214400000L||entry.text==null||entry.text.Length>MessageText.InputLimit||entry.text.IndexOf('\0')>=0||entry.files==null||entry.files.Length>20||!messages.Add(entry.packet+":"+entry.outgoing))throw new IOException("备份消息内容、编号或时间无效。");
                    if((entry.sender??"").Length>128||(entry.replySender??"").Length>128||(entry.replyPreview??"").Length>512||entry.replyPacket<0)throw new IOException("备份引用字段无效。");
                    var files=new HashSet<int>();
                    foreach(FileEntry file in entry.files)if(file==null||file.id<0||!files.Add(file.id)||file.size<0||!Protocol.SafeFileName(file.name))throw new IOException("备份附件信息无效。");
                }
            }
        }
        internal static byte[] Encode(Bundle bundle, string password = null) {
            Validate(bundle);
            byte[] plain=new UTF8Encoding(false,true).GetBytes(new JavaScriptSerializer{MaxJsonLength=MaxPlainBytes}.Serialize(bundle));
            if(plain.Length>MaxPlainBytes)throw new IOException("记录超过单份备份大小限制，请分联系人导出。");
            byte[] compressed;
            using(var buffer=new MemoryStream()){using(var gzip=new GZipStream(buffer,CompressionMode.Compress,true))gzip.Write(plain,0,plain.Length);compressed=buffer.ToArray();}
            byte[] salt=new byte[16],iv=new byte[16];using(var rng=RandomNumberGenerator.Create()){rng.GetBytes(salt);rng.GetBytes(iv);}
            byte[] keys = Keys(salt, password), cipher;
            using(var aes=Aes.Create()){aes.Key=keys.Take(32).ToArray();aes.IV=iv;aes.Mode=CipherMode.CBC;aes.Padding=PaddingMode.PKCS7;using(var encrypt=aes.CreateEncryptor())cipher=encrypt.TransformFinalBlock(compressed,0,compressed.Length);}
            byte[] header = password == null ? Magic : ProtectedMagic;
            byte[] body = header.Concat(salt).Concat(iv).Concat(cipher).ToArray();
            if(body.Length+32>MaxFileBytes)throw new IOException("备份超过 64 MiB，请分联系人导出。");
            using(var mac=new HMACSHA256(keys.Skip(32).ToArray()))return body.Concat(mac.ComputeHash(body)).ToArray();
        }
        internal static Bundle Decode(byte[] bytes, string password = null) {
            if (bytes == null || bytes.Length < 88 || bytes.Length > MaxFileBytes || (bytes.Length - 72) % 16 != 0)
                throw new IOException("不是有效的飞Q聊天备份。");
            bool locked = Protected(bytes);
            if (!locked && !bytes.Take(8).SequenceEqual(Magic)) throw new IOException("不是有效的飞Q聊天备份。");
            if (locked != (password != null)) throw new IOException(InvalidBackup);
            byte[] keys = Keys(bytes.Skip(8).Take(16).ToArray(), password);
            int bodyLength = bytes.Length - 32;
            byte[] expected;
            using(var mac=new HMACSHA256(keys.Skip(32).ToArray()))expected=mac.ComputeHash(bytes,0,bodyLength);
            int difference=0;for(int i=0;i<32;i++)difference|=expected[i]^bytes[bodyLength+i];
            if (difference != 0) throw new IOException(locked ? InvalidBackup : "备份校验失败：文件损坏或被修改，原记录未更改。");
            try {
                byte[] compressed;
                using(var aes=Aes.Create()){aes.Key=keys.Take(32).ToArray();aes.IV=bytes.Skip(24).Take(16).ToArray();aes.Mode=CipherMode.CBC;aes.Padding=PaddingMode.PKCS7;using(var decrypt=aes.CreateDecryptor())compressed=decrypt.TransformFinalBlock(bytes,40,bodyLength-40);}
                using(var input=new MemoryStream(compressed))using(var gzip=new GZipStream(input,CompressionMode.Decompress))using(var output=new MemoryStream()) {
                    byte[] block=new byte[65536];int read;while((read=gzip.Read(block,0,block.Length))>0){if(output.Length+read>MaxPlainBytes)throw new IOException("备份解压大小超过 128 MiB。");output.Write(block,0,read);}
                    Bundle bundle=new JavaScriptSerializer{MaxJsonLength=MaxPlainBytes}.Deserialize<Bundle>(new UTF8Encoding(false,true).GetString(output.ToArray()));Validate(bundle);return bundle;
                }
            }catch(CryptographicException failure){throw new IOException("备份解密失败，原记录未更改。",failure);}
             catch(ArgumentException failure){throw new IOException("备份内容格式无效，原记录未更改。",failure);}
        }
        internal static byte[] ReadFile(string path) {
            using(var input=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read)){if(input.Length>MaxFileBytes)throw new IOException("备份文件超过 64 MiB。");byte[] bytes=new byte[(int)input.Length];int offset=0,read;while(offset<bytes.Length&&(read=input.Read(bytes,offset,bytes.Length-offset))>0)offset+=read;if(offset!=bytes.Length)throw new IOException("备份读取不完整。");return bytes;}
        }
        private static byte[] Keys(byte[] salt, string password)
        {
            if (password != null)
            {
                if (!ValidPassword(password)) throw new IOException(PasswordHint);
                byte[] utf8 = new UTF8Encoding(false, true).GetBytes(password);
                try
                {
                    using (var kdf = new Rfc2898DeriveBytes(utf8, salt, 220000, HashAlgorithmName.SHA512))
                        return kdf.GetBytes(64);
                }
                finally
                {
                    Array.Clear(utf8, 0, utf8.Length);
                }
            }
            byte[] master;
            using (var sha = SHA512.Create()) master = sha.ComputeHash(Encoding.UTF8.GetBytes(FormatKey));
            using (var mac = new HMACSHA512(master)) return mac.ComputeHash(salt);
        }
    }
}
