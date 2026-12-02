using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class GlobalHistorySearch : Panel
    {
        private readonly LocalStore store;
        private readonly MainForm main;
        private readonly ConversationList results=new ConversationList{Dock=DockStyle.Fill,AccessibleName="全局聊天记录搜索"};
        private readonly Label heading=Theme.Label("聊天记录",Theme.Small,Theme.Muted);
        private readonly System.Windows.Forms.Timer debounce=new System.Windows.Forms.Timer{Interval=150};
        private CancellationTokenSource reading;
        private Peer[] peers=new Peer[0];
        private string query="";
        internal GlobalHistorySearch(LocalStore store,MainForm main)
        {
            this.store=store;this.main=main;Height=280;Visible=false;Dock=DockStyle.Bottom;
            heading.Dock=DockStyle.Top;heading.Height=28;heading.Padding=new Padding(16,5,0,0);
            Controls.Add(results);Controls.Add(heading);
            debounce.Tick+=async delegate{debounce.Stop();await Search();};
            results.PeerActivated+=async peer=>{
                string expected=query;
                if(!Visible||expected.Length==0||peer.Hidden)return;
                using(var dialog=new HistoryDialog(store,peer,main,expected)) {
                    if(dialog.ShowDialog(main)==DialogResult.OK&&dialog.LocatedRecord!=null){main.OpenChat(peer);await main.ActiveChat.LocateMessageAsync(dialog.LocatedRecord);}
                }
            };
        }
        internal void UpdateQuery(string text,IEnumerable<Peer> contacts)
        {
            query=text.Trim();peers=contacts.Where(p=>!p.Hidden).ToArray();
            if(reading!=null)reading.Cancel();debounce.Stop();results.SetItems(new ConversationList.Item[0]);
            Visible=query.Length>0;
            if(Visible){heading.Text="聊天记录 · 搜索中…";debounce.Start();}
        }
        private async Task Search()
        {
            var request=new CancellationTokenSource();reading=request;
            string expected=query;Peer[] snapshot=peers;
            try {
                var matches=await Task.Run(()=>Find(store,snapshot,expected,request.Token),request.Token);
                if(IsDisposed||request.IsCancellationRequested)return;
                results.SetItems(matches);results.EmptyText="没有匹配的聊天记录";results.EmptyHint="可搜索消息正文或文件名";
                heading.Text="聊天记录 · "+matches.Count+" 个会话";
            }catch(OperationCanceledException){}
            catch(Exception error){if(!IsDisposed&&!request.IsCancellationRequested)heading.Text="搜索失败："+error.Message;}
            finally{if(reading==request)reading=null;request.Dispose();}
        }
        internal static List<ConversationList.Item> Find(LocalStore store,IEnumerable<Peer> peers,string query,CancellationToken cancel)
        {
            var rows=new List<ConversationList.Item>();
            foreach(Peer peer in peers.Where(p=>!p.Hidden)) {
                cancel.ThrowIfCancellationRequested();
                var found=store.ReadArchive(peer.Id,query,0,null,cancel);
                if(found.Total==0)continue;
                ChatRecord latest=found.Records.Last();
                rows.Add(new ConversationList.Item{Peer=peer,Preview=found.Total+" 条匹配 · "+latest.ReplySummary(),Time=latest.Time});
            }
            return rows.OrderByDescending(item=>item.Time).ToList();
        }
        protected override void Dispose(bool disposing){if(disposing){debounce.Dispose();if(reading!=null)reading.Cancel();}base.Dispose(disposing);}
        internal static bool MatchesCategory(ChatRecord record,int category)
        {
            if(category==0)return true;
            if(category==1)return (record.AttachmentNames??new string[0]).Concat((record.Transfers??new FileTransferState[0]).Select(f=>f.Name)).Any(MediaPreview.Supported);
            if(category==2)return record.HasAttachments||(record.Transfers!=null&&record.Transfers.Length>0);
            return category==3&&MessageLinks.Find(record.DisplayText()).Count>0;
        }
    }
}
