using System;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight
{
    public sealed partial class LocalStore
    {
        internal string[] IncomingCancellations()
        {
            lock(gate) {
                string path=Path.Combine(Root,"incoming-cancellations.json");
                if(!File.Exists(path))return new string[0];
                if(new FileInfo(path).Length>2*1024*1024)throw new IOException("取消记录超过大小限制。");
                string[] keys=json.Deserialize<string[]>(File.ReadAllText(path,Encoding.UTF8));
                if(keys==null||keys.Length>2048||keys.Any(key=>String.IsNullOrEmpty(key)||key.Length>512))throw new IOException("取消记录格式无效。");
                return keys;
            }
        }
        internal void SaveIncomingCancellations(string[] keys)
        {
            lock(gate)SecureIdentity.AtomicBytes(Path.Combine(Root,"incoming-cancellations.json"),Encoding.UTF8.GetBytes(json.Serialize(keys)));
        }
    }
}
