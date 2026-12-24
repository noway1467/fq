using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class HistoryContactsDialog : ModernWindow
    {
        private readonly ModernListBox list=new ModernListBox{Dock=DockStyle.Fill,BorderStyle=BorderStyle.None,DrawMode=DrawMode.OwnerDrawFixed,SelectionMode=SelectionMode.MultiSimple,IntegralHeight=false,AccessibleName=I18n.T("备份联系人多选")};
        private readonly HistoryBackup.Contact[] contacts;
        internal ISet<string> Selected {get{return new HashSet<string>(list.SelectedIndices.Cast<int>().Select(index=>contacts[index].id));}}
        internal HistoryContactsDialog(HistoryBackup.Contact[] contacts,bool importing) {
            if(importing)contacts=contacts.Where(contact=>contact.messages.Length>0).ToArray();
            this.contacts=contacts;
            Text=I18n.T(importing?"导入聊天记录":"导出聊天记录");MinimumSize=Size.Empty;ResizeWindow=false;ClientSize=new Size(484,190+Math.Max(1,Math.Min(6,contacts.Length))*64);StartPosition=FormStartPosition.CenterParent;
            list.BackColor=Theme.SurfaceContainerLow;list.ForeColor=Theme.Ink;list.Font=Theme.Body;list.ItemHeight=64;
            foreach(var contact in contacts)list.Items.Add(String.IsNullOrEmpty(contact.note)?contact.name:contact.note);
            var toolbar=new TableLayoutPanel{Dock=DockStyle.Top,Height=52,ColumnCount=2,RowCount=1,Padding=new Padding(24,2,24,6),BackColor=Theme.Surface};
            toolbar.RowStyles.Add(new RowStyle(SizeType.Percent,100));
            toolbar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));toolbar.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,112));
            var count=Theme.Label("",Theme.Body,Theme.Muted);count.AutoSize=false;count.Dock=DockStyle.Fill;count.Margin=Padding.Empty;count.TextAlign=ContentAlignment.MiddleRight;count.AccessibleName=I18n.T("已选择联系人数量");
            var switches=new FlowLayoutPanel{Dock=DockStyle.Fill,WrapContents=false,Margin=Padding.Empty};
            Button all=Theme.Button(I18n.T("全选"),delegate{list.BeginUpdate();for(int i=0;i<list.Items.Count;i++)list.SetSelected(i,true);list.EndUpdate();},false),none=Theme.Button(I18n.T("全不选"),delegate{list.ClearSelected();},false);
            all.Width=84;none.Width=86;all.Margin=new Padding(0,0,8,0);none.Margin=Padding.Empty;switches.Controls.Add(all);switches.Controls.Add(none);toolbar.Controls.Add(switches,0,0);toolbar.Controls.Add(count,1,0);
            var frame=new Panel{Dock=DockStyle.Fill,Padding=new Padding(24,0,24,14),BackColor=Theme.Surface};
            var shell=new RoundedPanel{Dock=DockStyle.Fill,Fill=Theme.SurfaceContainerLow,Border=Color.Empty,Radius=8,Padding=new Padding(4)};list.AttachTo(shell);frame.Controls.Add(shell);Surface.Controls.Add(frame);Surface.Controls.Add(toolbar);
            list.DrawItem+=delegate(object sender,DrawItemEventArgs e){
                if(e.Index<0)return;HistoryBackup.Contact contact=contacts[e.Index];bool chosen=list.GetSelected(e.Index);float scale=e.Graphics.DpiX/96F;Graphics g=e.Graphics;
                g.SmoothingMode=SmoothingMode.AntiAlias;using(var background=new SolidBrush(Theme.SurfaceContainerLow))g.FillRectangle(background,e.Bounds);
                RectangleF row=new RectangleF(e.Bounds.Left+2*scale,e.Bounds.Top+2*scale,e.Bounds.Width-14*scale,e.Bounds.Height-4*scale);
                if(chosen)using(GraphicsPath shape=Theme.RoundedF(row,6*scale))using(var fill=new SolidBrush(Theme.Sky))g.FillPath(fill,shape);
                int edge=(int)(40*scale),left=e.Bounds.Left+(int)(12*scale),top=e.Bounds.Top+(e.Bounds.Height-edge)/2;
                g.DrawImageUnscaled(Theme.CachedAvatar(edge,contact.id,false,contact.avatar),left-Theme.AvatarHalo(edge),top-Theme.AvatarHalo(edge));
                Rectangle check=new Rectangle(e.Bounds.Right-(int)(38*scale),e.Bounds.Top+(e.Bounds.Height-(int)(20*scale))/2,(int)(20*scale),(int)(20*scale));
                using(GraphicsPath outline=Theme.RoundedF(check,4*scale))using(var fill=new SolidBrush(chosen?Theme.Blue:Theme.Surface))using(var pen=new Pen(chosen?Theme.Blue:Theme.OutlineVariant,scale)){g.FillPath(fill,outline);g.DrawPath(pen,outline);}
                if(chosen)Theme.Glyph(g,"check",check,Color.White);
                int textLeft=left+edge+(int)(12*scale);Rectangle title=new Rectangle(textLeft,e.Bounds.Top+(int)((importing?9:20)*scale),Math.Max(1,check.Left-textLeft-(int)(12*scale)),(int)(24*scale));
                ColorEmoji.DrawSingleLine(g,(string)list.Items[e.Index],Theme.Section,title,Theme.Ink,TextFormatFlags.NoPrefix|TextFormatFlags.EndEllipsis|TextFormatFlags.SingleLine|TextFormatFlags.VerticalCenter);
                if(importing)TextRenderer.DrawText(g,I18n.Tf("{0} 条记录",contact.messages.Length),Theme.Small,new Rectangle(title.Left,e.Bounds.Top+(int)(34*scale),title.Width,(int)(20*scale)),Theme.Muted,TextFormatFlags.NoPrefix|TextFormatFlags.SingleLine);
                if((e.State&DrawItemState.Focus)!=0&&list.Focused){Rectangle focus=Rectangle.Round(row);focus.Inflate(-2,-2);ControlPaint.DrawFocusRectangle(g,focus,Theme.Blue,chosen?Theme.Sky:Theme.SurfaceContainerLow);}
            };
            if(contacts.Length==0){list.Visible=false;var empty=Theme.Label(I18n.T("暂无可选择的联系人"),Theme.Body,Theme.Muted);empty.Dock=DockStyle.Fill;empty.TextAlign=ContentAlignment.MiddleCenter;empty.BackColor=Theme.SurfaceContainerLow;shell.Controls.Add(empty);}
            Button accept=Theme.Button(I18n.T(importing?"导入所选":"导出所选"),delegate{DialogResult=DialogResult.OK;},true),cancel=Theme.Button(I18n.T("取消"),delegate{DialogResult=DialogResult.Cancel;},false);DialogLayout.Actions(this,accept,cancel);frame.BringToFront();
            Action update=()=>{count.Text=I18n.Tf("已选 {0} / {1}",list.SelectedIndices.Count,list.Items.Count);accept.Enabled=list.SelectedIndices.Count>0;};list.SelectedIndexChanged+=delegate{update();};
            for (int i = 0; i < list.Items.Count; i++) list.SetSelected(i, true);
            update();
            Load += delegate
            {
                list.ItemHeight=(int)Math.Round(64*DeviceDpi/96F);
                // 标题栏、底栏和容器内边距均已完成 DPI 缩放；以实际列表高度补足整行，避免第二行半露。
                int visibleRows=Math.Max(1,Math.Min(6,contacts.Length));
                int desired=ClientSize.Height+visibleRows*list.ItemHeight-list.ClientSize.Height;
                ClientSize=new Size(ClientSize.Width,Math.Min(desired,(int)(Screen.FromControl(this).WorkingArea.Height*.85)));
                PerformLayout();
            };
            Shown += delegate { list.Focus(); };
        }
    }
    internal sealed class HistoryStorageDialog : ModernWindow
    {
        private string AskPassword(bool creating)
        {
            using (var dialog = new ModernWindow())
            {
                dialog.Text = I18n.T(creating ? "设置备份口令" : "输入备份口令");
                dialog.StartPosition = FormStartPosition.CenterParent;
                dialog.MinimumSize = Size.Empty;
                dialog.ResizeWindow = false;
                dialog.ClientSize = new Size(480, creating ? 292 : 240);
                var fields = new FlowLayoutPanel {
                    Dock = DockStyle.Fill, Padding = new Padding(24, 12, 24, 0), BackColor = Theme.Surface
                };
                var hint = Theme.Label(I18n.Dynamic(HistoryBackup.PasswordHint), Theme.Small, Theme.Muted);
                hint.AutoSize = false;
                hint.Size = new Size(420, 36);
                fields.Controls.Add(hint);
                Func<string, TextBox> field = label => new TextBox {
                    AccessibleName = label, UseSystemPasswordChar = true, Font = Theme.Body,
                    BackColor = Theme.SurfaceContainerLow, ForeColor = Theme.Ink, Width = 414,
                    Margin = new Padding(3, 6, 3, 10)
                };
                TextBox password = field(I18n.T("备份口令")), confirm = field(I18n.T("再次输入口令"));
                fields.Controls.Add(password);
                if (creating) fields.Controls.Add(confirm);
                else confirm.Dispose();
                dialog.Surface.Controls.Add(fields);
                Button ok = Theme.Button(I18n.T(creating ? "加密导出" : "校验备份"), delegate {
                    if (!HistoryBackup.ValidPassword(password.Text)) hint.Text = I18n.Dynamic(HistoryBackup.PasswordHint);
                    else if (creating && password.Text != confirm.Text) hint.Text = I18n.T("两次口令不一致，请重新输入。");
                    else dialog.DialogResult = DialogResult.OK;
                    hint.ForeColor = Theme.Blue;
                }, true);
                Button cancel = Theme.Button(I18n.T("取消"), delegate { dialog.DialogResult = DialogResult.Cancel; }, false);
                DialogLayout.Actions(dialog, ok, cancel);
                fields.BringToFront();
                dialog.AcceptButton = ok;
                dialog.CancelButton = cancel;
                return dialog.ShowDialog(this) == DialogResult.OK ? password.Text : null;
            }
        }

        private bool busy;
        internal HistoryStorageDialog(LocalStore store, LanService network, Action imported)
        {
            Text=I18n.T("聊天记录管理");ClientSize=new Size(620,380);MinimumSize=new Size(540,360);StartPosition=FormStartPosition.CenterParent;
            var body=new TableLayoutPanel{Dock=DockStyle.Fill,ColumnCount=1,RowCount=6,Padding=new Padding(24),BackColor=Theme.Surface};body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent,100));
            foreach(int height in new[]{28,60,54,56,54})body.RowStyles.Add(new RowStyle(SizeType.Absolute,height));body.RowStyles.Add(new RowStyle(SizeType.Percent,100));
            body.Controls.Add(Theme.Label(I18n.T("聊天记录保存位置"),Theme.Section,Theme.Ink),0,0);
            var path=Theme.Label(store.HistoryRoot,Theme.Body,Theme.Muted);path.Dock=DockStyle.Fill;path.AutoEllipsis=true;path.AccessibleName=I18n.T("聊天记录目录");body.Controls.Add(path,0,1);
            var moveRow=new FlowLayoutPanel{Dock=DockStyle.Fill};Button move=Theme.Button(I18n.T("选择文件夹并迁移"),null,false);move.Width=184;moveRow.Controls.Add(move);body.Controls.Add(moveRow,0,2);
            var hint = Theme.Label(I18n.T(HistoryBackup.MergeHint), Theme.Small, Theme.Muted);
            hint.Dock = DockStyle.Fill;
            body.Controls.Add(hint, 0, 3);
            var actions = new FlowLayoutPanel { Dock = DockStyle.Fill };
            Button export = Theme.Button(I18n.T(HistoryBackup.ExportLabel), null, false);
            Button locked = Theme.Button(I18n.T(HistoryBackup.ProtectedLabel), null, true);
            Button import = Theme.Button(I18n.T(HistoryBackup.ImportLabel), null, false);
            foreach (Button action in new[] { export, locked, import })
            {
                action.Width = 146;
                action.Margin = new Padding(0, 4, 10, 4);
                actions.Controls.Add(action);
            }
            body.Controls.Add(actions, 0, 4);
            var status=Theme.Label("",Theme.Small,Theme.Muted);status.Dock=DockStyle.Fill;status.AccessibleName=I18n.T("聊天记录操作结果");body.Controls.Add(status,0,5);Surface.Controls.Add(body);
            Func<string, Func<Task>, Task> run = async (label, job) => {
                busy = true;
                move.Enabled = actions.Enabled = false;
                status.Text = I18n.T(label);
                try { await job(); }
                catch (Exception error) { status.Text = I18n.Dynamic("操作未完成：" + error.Message); }
                finally
                {
                    busy = false;
                    if (!IsDisposed) move.Enabled = actions.Enabled = true;
                }
            };
            move.Click+=async delegate {
                using(var picker=new FolderBrowserDialog{Description=I18n.T("选择聊天记录保存文件夹；迁移后原副本保留"),SelectedPath=store.HistoryRoot}) {
                    if(picker.ShowDialog(this)!=DialogResult.OK)return;string destination=picker.SelectedPath;
                    await run("正在复制并校验聊天记录…",async ()=>{string old=store.HistoryRoot;string next=await Task.Run(()=>store.MigrateHistory(destination));path.Text=next;status.Text=I18n.Dynamic("已迁移并切换保存位置。原副本保留在："+old);});
                }
            };
            EventHandler save = async (sender, args) => {
                Peer[] peers=network.Peers.ToArray();
                using(var choose=new HistoryContactsDialog(peers.Select(HistoryBackup.FromPeer).ToArray(),false)) {
                    if(choose.ShowDialog(this)!=DialogResult.OK)return;ISet<string> selected=choose.Selected;
                    string password = sender == locked ? AskPassword(true) : null;
                    if (sender == locked && password == null) return;
                    using(var picker=new SaveFileDialog{Filter="飞Q聊天备份 (*.fqh)|*.fqh",FileName="飞Q聊天记录-"+DateTime.Now.ToString("yyyyMMdd-HHmm")+".fqh",AddExtension=true,DefaultExt="fqh"}) {
                        if(picker.ShowDialog(this)!=DialogResult.OK)return;string target=picker.FileName;
                        await run("正在压缩并加密…", async () => {
                            int length = await Task.Run(() => {
                                var bundle = store.ExportHistory(peers.Where(peer => selected.Contains(peer.Id)));
                                if (!bundle.contacts.Any(contact => contact.messages.Length > 0))
                                    throw new IOException("所选联系人没有可导出的聊天记录。");
                                byte[] bytes = HistoryBackup.Encode(bundle, password);
                                SecureIdentity.AtomicBytes(target, bytes);
                                return bytes.Length;
                            });
                            status.Text = I18n.Tf("已导出 {0} 个联系人 · {1}", selected.Count, Theme.SizeText(length));
                        });
                    }
                }
            };
            export.Click += save;
            locked.Click += save;
            import.Click+=async delegate {
                using(var picker=new OpenFileDialog{Filter="飞Q聊天备份 (*.fqh)|*.fqh",CheckFileExists=true}) {
                    if(picker.ShowDialog(this)!=DialogResult.OK)return;string source=picker.FileName;
                    await run("正在校验备份…",async ()=>{
                        byte[] bytes = await Task.Run(() => HistoryBackup.ReadFile(source));
                        bool needsPassword = HistoryBackup.Protected(bytes);
                        string password = needsPassword ? AskPassword(false) : null;
                        if (needsPassword && password == null)
                        {
                            status.Text = I18n.T("已取消导入");
                            return;
                        }
                        var bundle = await Task.Run(() => HistoryBackup.Decode(bytes, password));
                        if(!bundle.contacts.Any(contact=>contact.messages.Length>0)){status.Text=I18n.T("备份中没有可导入的聊天记录。");return;}
                        using(var choose=new HistoryContactsDialog(bundle.contacts,true)){if(choose.ShowDialog(this)!=DialogResult.OK){status.Text=I18n.T("已取消导入");return;}ISet<string> selected=choose.Selected;
                            status.Text=I18n.T("正在合并记录…");int added=await Task.Run(()=>store.ImportHistory(bundle,selected));imported();path.Text=store.HistoryRoot;status.Text=added==0?I18n.T("没有新增记录，重复或已删除的记录已跳过。"):I18n.Tf("已导入 {0} 条记录，重复或已删除记录已跳过。", added);
                        }
                    });
                }
            };
            FormClosing+=delegate(object sender,FormClosingEventArgs e){if(busy)e.Cancel=true;};
        }
    }
}
