using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm : Form
    {
        private sealed class ReceivedFile { public long Packet; public Attachment File; public ChatRecord Record; public readonly HashSet<string> PartialPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase); public readonly Dictionary<string, string> PartialRoots = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase); public bool AutomaticPending = true, AutoRetry, OfferCanceled, Rejected, CancelRequested, PauseRequested, ShutdownRequested, NetworkInterrupted; public int NetworkEpoch; public ReceiveCoordinator.Source Origin = ReceiveCoordinator.Source.AutoReceive; public long QueueOrder; public CancellationTokenSource Cancellation; public TaskCompletionSource<bool> Finished; public string Status = "待接收"; public override string ToString() { return File.Name; } }
        private readonly Peer peer;
        private readonly LanService network;
        private readonly LocalStore store;
        private readonly MainForm main;
        private readonly BubbleHistory history = new BubbleHistory();
        private readonly Panel latestBar;
        private readonly Button returnToLatest;
        private bool showingArchive;
        private int locationVersion;
        private readonly ChatEditor editor = new ChatEditor();
        private readonly ListBox files = new ListBox();
        private readonly Dictionary<string,ReceivedFile> receivedFiles = new Dictionary<string,ReceivedFile>();
        private readonly Dictionary<long,ChatRecord> queuedChanges = new Dictionary<long,ChatRecord>();
        private static long nextReceiveOrder;
        private bool queueFlushPosted;
        private ReceivedFile FindReceived(long packet,int fileId) { ReceivedFile item;receivedFiles.TryGetValue(packet+":"+fileId,out item);return item; }
        private void AddReceived(ReceivedFile item) { receivedFiles.Add(item.Packet+":"+item.File.Id,item);files.Items.Add(item); }
        private void RemoveReceived(ReceivedFile item) { receivedFiles.Remove(item.Packet+":"+item.File.Id);files.Items.Remove(item); }
        private void QueueState(ReceivedFile item,string status)
        {
            item.Status=status;
            FileTransferState state=(item.Record.Transfers??new FileTransferState[0]).FirstOrDefault(file=>file.Id==item.File.Id);
            if(state==null)return;
            state.Status=status;state.MarkCurrent();queuedChanges[item.Packet]=item.Record;
            if(queueFlushPosted)return;
            queueFlushPosted=true;main.Ui(FlushQueueChanges);
        }
        private void FlushQueueChanges()
        {
            queueFlushPosted=false;if(IsDisposed)return;
            ChatRecord[] batch=queuedChanges.Values.Take(8).ToArray();
            foreach(ChatRecord record in batch){queuedChanges.Remove(record.Packet);main.TrySave(record);}
            history.Deliveries(batch);
            if(queuedChanges.Count>0){queueFlushPosted=true;main.Ui(FlushQueueChanges);}
        }
        private readonly Label queued = Theme.Label("", Theme.Small, Theme.Muted);
        private readonly Label fileStatus = Theme.Label("", Theme.Small, Theme.Muted);
        private readonly Button emojiButton, attachButton, sendButton;
        private readonly PictureBox avatar;
        private readonly Label peerName = Theme.Label("", Theme.Title, Theme.Ink);
        private readonly Label peerStatus = Theme.Label("", Theme.Small, Theme.Muted);
        private string avatarIdentity;
        private string avatarValue;
        private bool avatarOnline;
        private Font chatFont;
        internal void ApplyAppearance() {
            int size=Math.Max(9,Math.Min(18,network.Settings.ChatFontSize));
            // Control.Font 会忽略值相同的赋值；只有字号真正改变时才替换并释放旧字体，避免控件仍引用已释放对象。
            if(chatFont==null||chatFont.Size!=size) {
                Font old=chatFont;chatFont=new Font(Theme.Body.FontFamily,size);
                editor.Font=chatFont;history.Font=chatFont;if(old!=null)old.Dispose();
            }
            ResizeComposer();
            history.SetWallpaper(network.Settings.ChatBackground,network.Settings.BackgroundImage);
            history.SetAvatars(peer.Id, peer.Avatar, "device:" + network.Settings.DeviceId, network.Settings.Avatar);
        }
        private readonly TableLayoutPanel root, head, compose, queue;
        private readonly Panel middle;
        private readonly DropOverlay dropOverlay = new DropOverlay();
        private readonly List<string> attachments = new List<string>();
        private readonly HashSet<string> pastedImages = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly System.Windows.Forms.Timer draftTimer = new System.Windows.Forms.Timer { Interval = 500 };
        private readonly System.Windows.Forms.Timer storageTimer = new System.Windows.Forms.Timer { Interval = 3000 };
        private readonly ToolTip headTips = new ToolTip();
        private ContextMenuStrip chatMenu;
        private EmojiPicker emojiPicker;
        private readonly RoundedPanel inputShell = new RoundedPanel { Dock = DockStyle.Fill, Radius = 20, Raised = true, Padding = new Padding(18, 12, 16, 12), Margin = new Padding(12, 7, 12, 9) };
        private readonly Label sendHint = Theme.Label("Enter 发送", Theme.Small, Theme.Muted);
        private ChatRecord replyTarget;
        private readonly Panel replyBar = new Panel { Dock=DockStyle.Top,Height=38,Visible=false,BackColor=Theme.SurfaceContainerLow,AccessibleName="引用回复预览" };
        private readonly Label replyLabel = Theme.Label("",Theme.Small,Theme.Ink);
        public ChatForm(Peer peer, LanService network, LocalStore store, MainForm main)
        {
            this.peer = peer; this.network = network; this.store = store; this.main = main;
            Theme.Apply(this); DoubleBuffered = true; Text = peer.Nickname; FormBorderStyle = FormBorderStyle.None; ClientSize = new Size(760, 720); MinimumSize = Size.Empty;
            root = new BufferedLayoutTable { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 4, Margin = Padding.Empty, BackColor = Theme.Surface };
            root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); root.RowStyles.Add(new RowStyle(SizeType.Absolute, 74)); root.RowStyles.Add(new RowStyle(SizeType.Percent, 100)); root.RowStyles.Add(new RowStyle(SizeType.Absolute, 0)); root.RowStyles.Add(new RowStyle(SizeType.Absolute, 112)); Controls.Add(root);
            head = new BufferedLayoutTable { Dock = DockStyle.Fill, ColumnCount = 6, RowCount = 1, Padding = new Padding(16, 8, 12, 8), Margin = Padding.Empty, BackColor = Theme.Surface };
            head.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 58)); head.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); for (int i = 0; i < 4; i++) head.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 44)); head.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            avatar = new PictureBox { Image = Theme.ContactAvatar(46, peer.Id, peer.Online, peer.Avatar), AccessibleName = "聊天联系人头像", Size = new Size(56, 56), Margin = Padding.Empty, SizeMode = PictureBoxSizeMode.Zoom, Anchor = AnchorStyles.Left }; head.Controls.Add(avatar, 0, 0);
            TableLayoutPanel identity = new TableLayoutPanel { Dock = DockStyle.Fill, RowCount = 2, ColumnCount = 1, Margin = Padding.Empty }; identity.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); identity.RowStyles.Add(new RowStyle(SizeType.Percent, 56)); identity.RowStyles.Add(new RowStyle(SizeType.Percent, 44));
            peerName.Dock = DockStyle.Fill; peerName.AutoEllipsis = true; peerName.AccessibleName = "聊天联系人昵称"; identity.Controls.Add(peerName, 0, 0);
            peerStatus.Dock = DockStyle.Fill; peerStatus.AccessibleName = "聊天联系人状态"; identity.Controls.Add(peerStatus, 0, 1); head.Controls.Add(identity, 1, 0);
            avatarIdentity = peer.Id; avatarValue = peer.Avatar; avatarOnline = peer.Online; RefreshPeer();
            avatar.Cursor = Cursors.Hand;
            avatar.Click += delegate { main.ShowContactProfile(peer); };
            Button guestButton = Theme.IconButton("link", "临时浏览器传输", delegate { main.OpenGuest(); }, false); guestButton.Dock = DockStyle.Fill; guestButton.Margin = Padding.Empty; head.Controls.Add(guestButton, 2, 0);
            Button transferButton = Theme.IconButton("transfer", "传输任务", delegate { main.OpenTransfers(peer.Id); }, false); transferButton.Dock = DockStyle.Fill; transferButton.Margin = Padding.Empty; head.Controls.Add(transferButton, 3, 0);
            Button search = Theme.IconButton("history", "聊天记录", ShowHistory, false); search.Dock = DockStyle.Fill; search.Margin = Padding.Empty; head.Controls.Add(search, 4, 0);
            Button menu = Theme.IconButton("more", "会话菜单", ShowMenu, false); menu.Dock = DockStyle.Fill; menu.Margin = Padding.Empty; head.Controls.Add(menu, 5, 0);
            foreach (Button button in new[] { guestButton, transferButton, search, menu }) headTips.SetToolTip(button, button.AccessibleName);
            root.Controls.Add(head, 0, 0);
            head.Paint += delegate(object sender, PaintEventArgs e) { using (Pen line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, head.Height - 1, head.Width, head.Height - 1); };
            middle = new Panel { Dock = DockStyle.Fill, Margin = Padding.Empty, BackColor = Theme.Wallpaper };
            history.RetryRequested += RetryMessage;
            history.CanCancelSend = record => record != null && record.Outgoing && network.CanCancelOutgoing(peer.Id, record.Packet);
            history.CancelSendRequested += CancelSendMessage;
            history.CanCancelFile=(record,id)=>record.Outgoing&&network.CanCancelOutgoingFile(peer.Id,record.Packet,id);
            history.CancelFileRequested+=(record,id)=>main.CancelTransfer(record,id);
            history.QuoteRequested+=SetReply;
            history.ReplyLocationRequested+=async record=>{await LocateMessageAsync(new ChatRecord{PeerId=peer.Id,Packet=record.ReplyPacket,Outgoing=record.ReplyOutgoing});};
            history.IsPathMissing = main.IsLocalFileMissing;
            history.MissingFileDetected += (record, path) => main.ReportMissingLocalFile(record, path);
            history.CanRejectFiles = record=>CanRejectFiles(record);
            history.CanRejectFile = (record,id)=>CanRejectFiles(record,id);
            history.RejectFilesRequested += record=>RejectFilesFromMenu(record);
            history.RejectFileRequested += (record,id)=>RejectFilesFromMenu(record,id);
            history.AvatarClicked += outgoing => { if (outgoing) main.OpenSettings(); else main.ShowContactProfile(peer); };
            history.FileRequested += async (record, id) => {
                try
                {
                    if(record.State=="已导入记录"){main.FileReceiveStatus("备份只包含附件记录，请让对方重新发送文件。");return;}
                    record = main.CurrentTransferRecord(record);
                    FileTransferState requested = (record.Transfers ?? new FileTransferState[0]).FirstOrDefault(file => file.Id == id);
                    if (!record.Outgoing && requested != null && (requested.Status == "本机文件已删除" || main.IsLocalFileMissing(requested.LocalPath))) { QueueTask(record, id); return; }
                    ReceivedFile item = FindReceived(record.Packet,id);
                    if (item == null) {
                        QueueTask(record,id);
                        return;
                    }
                    if (TaskReceiving(item.Packet,item.File.Id))
                    {
                        // 事件处理器没有上层调用者；断点清理失败必须在此收口，不能成为未处理异常。
                        await CancelReceiveTask(record, id);
                        return;
                    }
                    await ReceiveAsync(item, false);
                }
                catch (Exception error) { if (IsDisposed) main.FileReceiveStatus("接收文件未完成：" + error.Message); else Error("接收文件未完成", error.Message); }
            };
            history.ForwardRequested += delegate(ChatRecord record) { main.Forward(record); };
            history.DeleteRequested += DeleteMessages;
            history.DeleteAttachmentRequested += (record,id)=>main.DeleteAttachmentRecord(peer,record,id);
            history.DeleteFileRequested += (record,path)=>main.DeleteReceivedFile(peer,record,path);
            history.DeleteFilesRequested += records => main.DeleteReceivedFiles(peer, records);
            history.Dock = DockStyle.Fill; history.Margin = Padding.Empty; middle.Controls.Add(history);
            latestBar=new Panel { Dock=DockStyle.Bottom, Height=44, Padding=new Padding(12,5,12,5), Visible=false, BackColor=Theme.Surface };
            latestBar.Paint+=delegate(object sender,PaintEventArgs e){using(Pen line=new Pen(Theme.Line))e.Graphics.DrawLine(line,0,0,latestBar.Width,0);};
            returnToLatest=Theme.Button("回到最新消息",delegate {LoadLatest();},false);
            ((RoundedButton)returnToLatest).Radius=16;returnToLatest.BackColor=Theme.Sky;returnToLatest.ForeColor=Theme.OnPrimaryContainer;
            returnToLatest.Size=new Size(132,32);returnToLatest.Visible=false;
            latestBar.SizeChanged+=delegate { CenterReturnToLatest(); };
            latestBar.Controls.Add(returnToLatest);middle.Controls.Add(latestBar);
            dropOverlay.Dock = DockStyle.Fill; middle.Controls.Add(dropOverlay); dropOverlay.BringToFront();
            // ListBox 仅保留旧接收状态机的任务集合，不再加入聊天控件树。
            files.Visible = false;
            TableLayoutPanel selectionBar = new TableLayoutPanel { Dock = DockStyle.Top, Height = 50, ColumnCount = 5, RowCount = 1, Padding = new Padding(12, 7, 12, 7), Visible = false, BackColor = Theme.SurfaceContainerLow, AccessibleName = "消息多选操作栏" };
            selectionBar.Paint += delegate(object sender, PaintEventArgs e) { using (Pen line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, selectionBar.Height - 1, selectionBar.Width, selectionBar.Height - 1); };
            selectionBar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            foreach(int width in new[] { 68, 88, 68, 68 }) selectionBar.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, width));
            selectionBar.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            Label selectedCount = Theme.Label("已选 0 条", Theme.Section, Theme.Ink); selectedCount.Dock = DockStyle.Fill; selectedCount.AutoEllipsis = true; selectionBar.Controls.Add(selectedCount, 0, 0);
            Button selectAll = Theme.Button("全选", delegate { history.SelectAllMessages(); }, false);
            Button deleteSelected = Theme.Button("删除", delegate { history.DeleteMarkedOrSelected(); }, false); deleteSelected.ForeColor = Theme.Danger;
            Button deleteFiles = Theme.Button("删除文件", delegate { history.DeleteSelectedFiles(); }, false); deleteFiles.AccessibleName = "批量删除本机文件"; deleteFiles.ForeColor = Theme.Danger;
            Button cancelSelection = Theme.Button("取消", delegate { history.EndSelection(); }, false);
            int selectionColumn = 1;
            foreach(Button button in new[] { selectAll, deleteFiles, deleteSelected, cancelSelection }) { DialogLayout.StyleSecondary(button); if(button==deleteSelected||button==deleteFiles)button.ForeColor=Theme.Danger; button.Dock = DockStyle.Fill; button.Margin = new Padding(4, 0, 0, 0); selectionBar.Controls.Add(button, selectionColumn++, 0); }
            history.SelectionChanged += delegate { selectionBar.Visible = history.SelectionMode; selectedCount.Text = "已选 " + history.SelectionCount + " 条"; deleteSelected.Enabled = history.SelectionCount > 0; deleteFiles.Enabled = history.SelectionCount > 0 && history.HasSelectedReceivedFiles; };
            middle.Controls.Add(selectionBar);
            root.Controls.Add(middle, 0, 1);
            queue = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, Padding = new Padding(18, 2, 10, 2), Margin = Padding.Empty, Visible = false, BackColor = Theme.SurfaceContainerLow }; queue.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); queue.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 36)); queue.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            queue.Paint += delegate(object sender, PaintEventArgs e) { using (Pen line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, 0, queue.Width, 0); };
            queued.Dock = DockStyle.Fill; queued.AutoEllipsis = true; queue.Controls.Add(queued, 0, 0); Button remove = Theme.IconButton("close", "移除附件", delegate { attachments.Clear(); ClearPastedImages(true); UpdateQueued(); SaveDraft(); }, false); remove.Dock = DockStyle.Fill; remove.Margin = Padding.Empty; queue.Controls.Add(remove, 1, 0); root.Controls.Add(queue, 0, 2);
            compose = new BufferedLayoutTable { Dock = DockStyle.Bottom, ColumnCount = 4, RowCount = 1, Height = 46, Padding = new Padding(0, 6, 0, 0), Margin = Padding.Empty };
            compose.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 40)); compose.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 40)); compose.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); compose.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 40)); compose.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            emojiButton = Theme.IconButton("smile", "表情", ShowEmoji, false); emojiButton.Anchor = AnchorStyles.Left; emojiButton.Margin = Padding.Empty; compose.Controls.Add(emojiButton, 0, 0);
            inputShell.MouseDown += delegate { editor.Focus(); };
            inputShell.MouseWheel += delegate(object sender, MouseEventArgs e) { editor.ScrollByWheel(e.Delta); };
            editor.BorderStyle = BorderStyle.None; editor.Dock = DockStyle.Fill; editor.TabIndex = 0; editor.ForeColor = Theme.Ink; editor.Font = Theme.Body; editor.MaxLength = MessageText.InputLimit; editor.AccessibleName = "消息输入框"; editor.DetectUrls = false; editor.ScrollBars = RichTextBoxScrollBars.None; editor.Placeholder = "输入消息…";
            Theme.AttachEditMenu(editor, PasteClipboard);
            editor.ContextMenuStrip.Items.Add("推送文本到剪贴板",null,async delegate {await PushClipboardText(editor.SelectedText.Length>0?editor.SelectedText:editor.Text);});
            editor.KeyDown += delegate(object sender, KeyEventArgs e)
            {
                if (editor.IsComposing) return;
                if ((e.Control && e.KeyCode == Keys.V) || (e.Shift && e.KeyCode == Keys.Insert)) { e.SuppressKeyPress = true; PasteClipboard(); }
                else if (e.KeyCode == Keys.Enter)
                {
                    e.SuppressKeyPress = true;
                    if (e.Shift) { if (!editor.ReadOnly) editor.SelectedText = "\n"; }
                    else SendMessage();
                }
            };
            editor.GotFocus += delegate { UpdateComposerBorder(); }; editor.LostFocus += delegate { UpdateComposerBorder(); };
            draftTimer.Tick += delegate { draftTimer.Stop(); SaveDraft(); };
            editor.HandleCreated += delegate { ResizeComposer(); };
            editor.ContentsResized += delegate { ResizeComposer(); };
            editor.TextChanged += delegate { draftTimer.Stop(); if (editor.IsComposing) return; draftTimer.Start(); ResizeComposer(); UpdateQueued(); };
            editor.CompositionEnded += delegate { draftTimer.Stop(); draftTimer.Start(); ResizeComposer(); UpdateQueued(); };
            editor.Resize += delegate { ResizeComposer(); };
            attachButton = Theme.IconButton("paperclip", "发送文件", SelectFiles, false); attachButton.Anchor = AnchorStyles.Left; attachButton.Margin = Padding.Empty; compose.Controls.Add(attachButton, 1, 0);
            sendHint.Dock = DockStyle.Fill; sendHint.TextAlign = ContentAlignment.MiddleRight; sendHint.Margin = new Padding(0, 0, 10, 0); sendHint.TabStop = false; sendHint.MouseDown += delegate { editor.Focus(); }; compose.Controls.Add(sendHint, 2, 0);
            sendButton = Theme.IconButton("send-right", "发送消息", delegate { SendMessage(); }, true); sendButton.Anchor = AnchorStyles.Right; sendButton.Margin = Padding.Empty; ((RoundedButton)sendButton).Radius = 24; compose.Controls.Add(sendButton, 3, 0);
            headTips.SetToolTip(emojiButton, "表情"); headTips.SetToolTip(attachButton, "添加待发送文件"); headTips.SetToolTip(sendButton, "Enter 发送，Shift+Enter 换行");
            compose.TabIndex = 1; emojiButton.TabIndex = 0; attachButton.TabIndex = 1; sendButton.TabIndex = 2;
            inputShell.Controls.Add(editor); inputShell.Controls.Add(compose); root.Controls.Add(inputShell, 0, 3);
            replyLabel.Dock=DockStyle.Fill;replyLabel.AutoEllipsis=true;replyLabel.TextAlign=ContentAlignment.MiddleLeft;replyBar.Controls.Add(replyLabel);
            Button cancelReply=Theme.IconButton("close","取消引用回复",delegate{SetReply(null);},false);cancelReply.Dock=DockStyle.Right;cancelReply.Width=32;cancelReply.Margin=Padding.Empty;replyBar.Controls.Add(cancelReply);inputShell.Controls.Add(replyBar);
            ClientSizeChanged += delegate { ResizeComposer(); };
            Theme.Changed += ApplyComposerColors; ApplyComposerColors();
            editor.EnableAutoDragDrop = false;
            RegisterFileDrop(this);
            ApplyAppearance();
            try { var records = store.History(peer.Id, 150).Select(record => { ChatRecord outgoing=record.Outgoing?network.OutgoingRecord(peer.Id,record.Packet):null;if(outgoing!=null&&record.State=="已送达")outgoing.State=record.State;ChatRecord shown=outgoing??record;store.FilterDeletedAttachments(shown);return shown; }).ToList(); history.SetRecords(records); editor.Text = store.LoadDraft(peer.Id);
                foreach(ChatRecord record in records.Where(r=>!r.Outgoing))foreach(FileTransferState file in record.Transfers??new FileTransferState[0]) {
                    if(files.Items.Count>=network.Settings.PendingFileLimit)break;
                    if(file.Status=="已拒绝"||file.Status=="对方已取消发送"||file.Status=="本机文件已删除"||file.Status=="已保存"||!String.IsNullOrEmpty(file.LocalPath)||!SecureIdentity.ValidFingerprint(file.Sha256))continue;
                    if(FileTransferState.ActiveStage(file.Status)||file.Status=="排队中")file.Status="已恢复 · 点击续传";
                    file.MarkCurrent();
                    AddReceived(new ReceivedFile{Packet=record.Packet,Record=record,File=new Attachment{Id=file.Id,Name=file.Name,Size=file.Size,Modified=file.Modified,Sha256=file.Sha256,RelativePath=file.RelativePath},AutomaticPending=false,Status=file.Status});
                }
                if(files.Items.Count>0)files.SelectedIndex=0;
                RestorePreparationDrafts();
            } catch (Exception e) { Error("本地记录", e.Message); }
            RefreshLocalFilesAsync();
            storageTimer.Tick += delegate {
                if (Visible && main.Visible && main.WindowState != FormWindowState.Minimized && main.ActiveChat == this && history.Records.Any(record => record.GetLocalFiles().Concat((record.Transfers ?? new FileTransferState[0]).Select(file => file.LocalPath)).Any(path => MainForm.NormalizeLocalPath(path) != null))) RefreshLocalFilesAsync();
            };
            storageTimer.Start();
        }
        private bool resizingComposer;
        private async Task PushClipboardText(string text)
        {
            try
            {
                string result=await Task.Run(()=>network.PushClipboard(peer,text));
                if(IsDisposed||Disposing||main.IsDisposed||main.Disposing)return;
                main.FileReceiveStatus(ClipboardDelivery.ResultText(result));
            }
            catch(Exception error)
            {
                if(!IsDisposed&&!Disposing&&!main.IsDisposed&&!main.Disposing)Error("推送剪贴板未完成",error.GetBaseException().Message);
            }
        }
        private void SetReply(ChatRecord record)
        {
            if(record!=null&&(record.Deleted||record.PeerId!=peer.Id))return;
            replyTarget=record==null?null:record.Snapshot();replyBar.Visible=replyTarget!=null;
            replyLabel.Text=replyTarget==null?"":replyTarget.Sender+" · "+replyTarget.ReplySummary();ResizeComposer();if(main.ActiveChat==this)editor.Focus();
        }
        private float composeScale;
        private void ApplyComposerColors()
        {
            replyBar.BackColor=Theme.SurfaceContainerLow;replyLabel.ForeColor=Theme.Ink;
            root.BackColor = inputShell.BackColor = Theme.Dark ? Theme.Surface : Theme.SurfaceContainerLow;
            inputShell.Fill = editor.BackColor = compose.BackColor = emojiButton.BackColor = attachButton.BackColor = Theme.Dark ? Theme.Ice : Theme.Surface;
            emojiButton.ForeColor = attachButton.ForeColor = sendHint.ForeColor = Theme.Muted;
            sendButton.BackColor = Theme.Dark ? Theme.Blend(Theme.Muted, Theme.Surface, .52F) : Theme.Blend(Theme.Ink, Theme.Muted, .65F);
            sendButton.ForeColor = Color.White;
            UpdateComposerBorder();
        }
        private void UpdateComposerBorder()
        {
            inputShell.Border = editor.Focused ? Theme.Blend(Theme.Muted, Theme.OutlineVariant, .20F) : Theme.OutlineVariant;
            inputShell.Invalidate();
        }
        private void ResizeComposer()
        {
            if(resizingComposer || IsDisposed || Disposing || editor.IsDisposed || editor.Disposing || editor.IsComposing || root==null || root.RowStyles.Count<4 || !editor.IsHandleCreated)return;
            resizingComposer=true;
            try {
                float scale; using (Graphics g = editor.CreateGraphics()) scale = Math.Max(DeviceDpi, g.DpiX) / 96F;
                if (Math.Abs(composeScale - scale) > .01F)
                {
                    composeScale = scale;
                    replyBar.Height=(int)Math.Round(38*scale);
                    int toolSize = (int)Math.Round(36 * scale), sendSize = (int)Math.Round(40 * scale);
                    inputShell.Margin = new Padding((int)Math.Round(12 * scale), (int)Math.Round(7 * scale), (int)Math.Round(12 * scale), (int)Math.Round(9 * scale));
                    inputShell.Padding = new Padding((int)Math.Round(18 * scale), (int)Math.Round(12 * scale), (int)Math.Round(16 * scale), (int)Math.Round(12 * scale));
                    compose.Padding = new Padding(0, (int)Math.Round(6 * scale), 0, 0); compose.Height = sendSize + compose.Padding.Vertical;
                    compose.ColumnStyles[0].Width = compose.ColumnStyles[1].Width = compose.ColumnStyles[3].Width = sendSize;
                    emojiButton.Size = attachButton.Size = new Size(toolSize, toolSize);
                    sendButton.Size = new Size(sendSize, sendSize);
                    sendHint.Margin = new Padding(0, 0, (int)Math.Round(10 * scale), 0);
                }
                sendHint.Visible = compose.ClientSize.Width - compose.ColumnStyles[0].Width - compose.ColumnStyles[1].Width - compose.ColumnStyles[3].Width >= (int)Math.Ceiling(80 * scale) + sendHint.Margin.Horizontal;
                int lines=Math.Max(1,editor.GetLineFromCharIndex(editor.TextLength)+1);
                // Font.Height 不包含 RichEdit 实际 DPI/字体回退的行高；高度不足会让每次输入先滚走首行再被拉回。
                int contentHeight=editor.ContentHeight;
                if(lines>3)contentHeight=editor.GetPositionFromCharIndex(editor.GetFirstCharIndexFromLine(3)).Y-editor.GetPositionFromCharIndex(0).Y;
                int chrome = compose.Height + inputShell.Margin.Vertical + inputShell.Padding.Vertical+(replyBar.Visible?replyBar.Height:0);
                int singleLine = Math.Max(editor.Font.Height + (int)Math.Ceiling(4 * scale), (int)Math.Round(26 * scale));
                int historyReserve = (int)Math.Round(110 * scale);
                int roomForText = ClientSize.Height - head.Height - (int)root.RowStyles[2].Height - historyReserve - chrome;
                int textLimit = Math.Max(singleLine, Math.Min(ClientSize.Height / 3, roomForText));
                float nextHeight = chrome + Math.Min(textLimit, Math.Max(singleLine, contentHeight));
                if(Math.Abs(root.RowStyles[3].Height-nextHeight)>.5F) root.RowStyles[3].Height=nextHeight;
                // 引用条改变上方 Dock 区域时，父行与输入卡片须在同一轮重新排版。
                root.PerformLayout();inputShell.PerformLayout();
            } finally {resizingComposer=false;}
        }
        public void SaveDraft() {
            draftTimer.Stop();if(editor.IsComposing){if(!Disposing)draftTimer.Start();return;}
            main.SaveDraft(peer.Id,editor.Text);
            if(editorPreparationDraft==null||editorPreparationDraft.DraftId==null)return;
            if(attachments.Count==0&&!MessageText.AsFile(editor.Text)){
                RemovePreparationDraft(editorPreparationDraft);editorPreparationDraft=null;return;
            }
            try {
                store.SavePreparationDraft(peer.Id,editorPreparationDraft.DraftId,new ChatRecord{PeerId=peer.Id,Text=editor.Text,LocalFiles=attachments.ToArray(),
                    ReplyPacket=replyTarget==null?0:replyTarget.Packet,ReplyOutgoing=replyTarget!=null&&replyTarget.Outgoing,
                    ReplySender=replyTarget==null?null:replyTarget.Sender,ReplyPreview=replyTarget==null?null:replyTarget.ReplySummary()});
            }catch(Exception error){main.FileReceiveStatus("附件草稿未保存，原副本保留："+error.Message);}
        }
        public void RefreshPeer()
        {
            history.SetAvatars(peer.Id, peer.Avatar, "device:" + network.Settings.DeviceId, network.Settings.Avatar);
            Text = peer.DisplayName; peerName.Text = peer.DisplayName;
            peerStatus.Text = (peer.Online ? "在线" : "离线") + (peer.Fingerprint==null?" · 旧版不支持":" · TLS 加密");
            peerStatus.ForeColor = peer.Online ? Theme.Online : Theme.Muted;
            peerName.AccessibleDescription=peer.DisplayName+" · "+peer.Id;
            avatar.AccessibleDescription = peer.Online ? "在线" : "离线";
            if (avatarIdentity != peer.Id || avatarOnline != peer.Online || avatarValue != peer.Avatar)
            {
                Image old = avatar.Image; avatar.Image = Theme.ContactAvatar(46, peer.Id, peer.Online, peer.Avatar);
                avatarIdentity = peer.Id; avatarValue = peer.Avatar; avatarOnline = peer.Online; if (old != null) old.Dispose();
            }
        }
        public void FocusEditor() { editor.Focus(); }
        public void Append(ChatRecord record) {
            if(showingArchive){if(record.Outgoing)LoadLatest();return;}
            history.Append(record);
        }
        private void CenterReturnToLatest()
        {
            returnToLatest.Left=Math.Max(0,(latestBar.ClientSize.Width-returnToLatest.Width)/2);
            returnToLatest.Top=Math.Max(0,(latestBar.ClientSize.Height-returnToLatest.Height)/2);
        }
        private void SetReturnToLatestVisible(bool visible)
        {
            latestBar.Visible=visible;
            returnToLatest.Visible=visible;
            if(visible)CenterReturnToLatest();
        }
        private void LoadLatest() {
            locationVersion++;
            var records=store.History(peer.Id,150).Select(record=>{ChatRecord outgoing=record.Outgoing?network.OutgoingRecord(peer.Id,record.Packet):null;if(outgoing!=null&&record.State=="已送达")outgoing.State=record.State;ChatRecord shown=outgoing??record;store.FilterDeletedAttachments(shown);return shown;});
            history.SetRecords(records);showingArchive=false;SetReturnToLatestVisible(false);UpdatePreparations(false);
            RefreshLocalFilesAsync();
        }
        internal void RefreshHistory(){LoadLatest();}
        public void ClearHistory() { locationVersion++;showingArchive=false;SetReturnToLatestVisible(false);history.Clear(); }
        private void DeleteMessages(ChatRecord[] records) { main.DeleteMessages(peer, records); }
        private void CancelSendMessage(ChatRecord record)
        {
            if(record==null||!record.Outgoing||!network.CanCancelOutgoing(peer.Id,record.Packet))return;
            using(ConfirmDialog confirm=new ConfirmDialog("取消发送？",record.HasAttachments?"将停止发送并撤销对方尚未接收的文件邀请；本机原文件会保留。":"将停止继续发送这条尚未确认送达的消息。","取消发送",true)) {
                if(confirm.ShowDialog(main)!=DialogResult.OK)return;
                try { if(!network.CancelOutgoing(peer.Id,record.Packet,record.State,true))main.FileReceiveStatus("此消息已发送完成或已结束，无需取消。"); }
                catch(Exception error) { Error("取消发送失败",error.Message); }
            }
        }
        internal void RemoveMessages(ChatRecord[] records) { history.RemoveRecords(records); }
        internal void EndSelection() { history.EndSelection(); }
        internal bool HasPendingMessages(ChatRecord[] records) {
            return records.Any(r => (!r.Outgoing && files.Items.Cast<ReceivedFile>().Any(f => f.Packet == r.Packet)) ||
                (r.Outgoing&&network.HasActiveOutgoingTransfer(peer.Id,r.Packet)) ||
                (r.Transfers ?? new FileTransferState[0]).Any(f => FileTransferState.ActiveStage(f.DisplayStatus())));
        }
        public void Delivery(ChatRecord record) { history.Delivery(record); }
        internal void RefreshLocalFilesAsync() { main.CheckLocalFilesAsync(history.Records); }
        internal void NotifyLocalFilesChanged(IEnumerable<string> paths) { history.NotifyLocalFilesChanged(paths); }
        internal bool CanRejectFiles(ChatRecord record,int? fileId=null)
        {
            if(record.State=="已导入记录")return false;
            return !record.Outgoing && (record.Transfers ?? new FileTransferState[0]).Any(file => {
                if(fileId.HasValue&&file.Id!=fileId.Value)return false;
                string status = history.EffectiveStatus(record, file);
                return !new[] { "已保存", "本机文件已删除", "已拒绝", "对方已取消发送" }.Contains(status) && (String.IsNullOrEmpty(file.LocalPath) || main.IsLocalFileMissing(file.LocalPath));
            });
        }
        private bool rejectingFiles;
        private async void RejectFilesFromMenu(ChatRecord record,int? fileId=null)
        {
            if (rejectingFiles || !CanRejectFiles(record,fileId)) return;
            if (!InvokeRequired && !(SynchronizationContext.Current is WindowsFormsSynchronizationContext)) SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            rejectingFiles = true;
            try
            {
                string detail=fileId.HasValue?record.Transfers.First(file=>file.Id==fileId.Value).Name+"\n将拒绝此文件并清理它的接收断点，同批其他文件和聊天记录保留。":"将拒绝这条消息中尚未保存的附件，并清理接收断点；已保存文件和聊天记录保留。";
                using (var confirm = new ConfirmDialog(fileId.HasValue?"拒绝此文件？":"拒绝这批文件？", detail, "拒绝", true))
                    if (confirm.ShowDialog(main) != DialogResult.OK) return;
                if (!(SynchronizationContext.Current is WindowsFormsSynchronizationContext)) SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
                await RejectTransfer(main.CurrentTransferRecord(record),fileId);
            }
            catch (Exception error) { if (IsDisposed || Disposing) main.FileReceiveStatus("拒绝文件未完成：" + error.Message); else Error("拒绝文件未完成", error.Message); }
            finally { rejectingFiles = false; }
        }
        internal bool TaskReceiving(long packet, int fileId) { return main.Receives.IsActive(ReceiveCoordinator.Key(peer.Id,packet,fileId)); }
        internal void PauseTask(ChatRecord record, int fileId)
        {
            if(record.Outgoing||record.PeerId!=peer.Id)return;
            ReceivedFile item = FindReceived(record.Packet,fileId);
            record = main.CurrentTransferRecord(item != null ? item.Record : record);
            if(item!=null)item.Record=record;
            FileTransferState state=(record.Transfers??new FileTransferState[0]).FirstOrDefault(f=>f.Id==fileId);
            if(state==null||!String.IsNullOrEmpty(state.LocalPath)||new[]{"已拒绝","对方已取消发送","本机文件已删除","已保存"}.Contains(state.Status)||item!=null&&(item.Rejected||item.CancelRequested))return;
            if(item==null){item=new ReceivedFile{Packet=record.Packet,Record=record,File=new Attachment{Id=state.Id,Name=state.Name,Size=state.Size,Modified=state.Modified,Sha256=state.Sha256,RelativePath=state.RelativePath}};AddReceived(item);}
            item.AutomaticPending = false;
            if (item.Cancellation != null) { bool active=TaskReceiving(item.Packet,item.File.Id);item.PauseRequested = true; item.Cancellation.Cancel(); main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));if(!active){item.Status="已暂停";FileState(item,null,"已暂停");main.TrySave(item.Record);} }
            else { item.Status = "已暂停"; FileState(item, null, "已暂停"); main.TrySave(item.Record); }
        }
        internal async Task CancelReceiveTask(ChatRecord record, int fileId)
        {
            if(record.Outgoing||record.PeerId!=peer.Id)return;
            ReceivedFile item=FindReceived(record.Packet,fileId);
            record=main.CurrentTransferRecord(item!=null?item.Record:record);
            if(item!=null)item.Record=record;
            FileTransferState state=(record.Transfers??new FileTransferState[0]).FirstOrDefault(f=>f.Id==fileId);
            if(state==null||!String.IsNullOrEmpty(state.LocalPath)||new[]{"已保存","本机文件已删除","已拒绝","对方已取消发送"}.Contains(state.Status))return;
            if(item==null){item=new ReceivedFile{Packet=record.Packet,Record=record,File=new Attachment{Id=state.Id,Name=state.Name,Size=state.Size,Modified=state.Modified,Sha256=state.Sha256,RelativePath=state.RelativePath}};AddReceived(item);}
            if(item.Rejected||item.CancelRequested)return;
            item.AutomaticPending=false;item.CancelRequested=true;
            if(!main.InvokeRequired&&SynchronizationContext.Current==null)SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            try
            {
                if(TaskReceiving(record.Packet,fileId))
                {
                    Task finished=item.Finished.Task;item.PauseRequested=false;item.Cancellation.Cancel();
                    // 下载任务完成后独占句柄才释放，不能在 Cancel() 后立刻删除断点。
                    await finished;
                }
                else if(item.Cancellation!=null)
                {
                    // 移出等待队列会同步执行接收收尾，先保留随后可能被清空的完成任务。
                    Task finished = item.Finished.Task;
                    item.Cancellation.Cancel();
                    main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));
                    await finished;
                }
                if(IsDisposed||item.Rejected||item.OfferCanceled||!String.IsNullOrEmpty(state.LocalPath)||state.Status=="已保存")return;
                DeletePartials(item);item.Status="已取消，可重试";
                FileState(item,0,"已取消 · 点击重试");main.TrySave(item.Record);
                main.FileReceiveStatus("已取消接收并清理断点。");
            }
            finally{item.CancelRequested=false;}
        }
        internal async Task RejectTransfer(ChatRecord record,int? fileId=null)
        {
            if(record.Outgoing||record.PeerId!=peer.Id)return;
            ReceivedFile[] pending=files.Items.Cast<ReceivedFile>().Where(f=>f.Packet==record.Packet&&(!fileId.HasValue||f.File.Id==fileId.Value)).ToArray();
            record=main.CurrentTransferRecord(pending.Select(f=>f.Record).FirstOrDefault()??record);
            foreach(ReceivedFile item in pending){item.Record=record;item.AutomaticPending=false;item.Rejected=true;}
            if(!main.InvokeRequired&&SynchronizationContext.Current==null)SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            Task[] finishedReceives=pending.Where(item=>item.Cancellation!=null).Select(item=>item.Finished.Task).ToArray();
            foreach(ReceivedFile item in pending)if(item.Cancellation!=null){item.PauseRequested=false;item.Cancellation.Cancel();main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));}
            await Task.WhenAll(finishedReceives);
            if(IsDisposed)return;
            bool hasSaved=record.GetLocalFiles().Length>0||(record.Transfers??new FileTransferState[0]).Any(f=>!String.IsNullOrEmpty(f.LocalPath)||f.Status=="已保存"||f.Status=="本机文件已删除"||f.SavedBefore);
            Exception cleanupError=null;
            foreach(FileTransferState state in record.Transfers??new FileTransferState[0])
            {
                if(fileId.HasValue&&state.Id!=fileId.Value)continue;
                if(!String.IsNullOrEmpty(state.LocalPath)||state.Status=="已保存"||state.Status=="本机文件已删除")continue;
                ReceivedFile item=pending.FirstOrDefault(f=>f.File.Id==state.Id)??new ReceivedFile{Packet=record.Packet,Record=record,File=new Attachment{Id=state.Id,Name=state.Name,Size=state.Size,Modified=state.Modified,Sha256=state.Sha256,RelativePath=state.RelativePath}};
                try{DeletePartials(item);}catch(Exception error){if(cleanupError==null)cleanupError=error;}
                // 重新接收途中拒绝：此前已保存过的附件回到删除态，不抹掉接收历史。
                state.LocalPath=null;state.Percent=0;state.Status=state.SavedBefore?"本机文件已删除":"已拒绝";state.BytesPerSecond=0;state.Error=null;state.MarkCurrent();
            }
            foreach(ReceivedFile item in pending)RemoveReceived(item);
            if(files.Items.Count>0&&files.SelectedIndex<0)files.SelectedIndex=0;
            if(!hasSaved&&!fileId.HasValue)record.State="已拒绝";
            main.TrySave(record);history.Delivery(record);fileStatus.Text="已拒绝";
            main.FileReceiveStatus(fileId.HasValue?"已拒绝此文件，同批其他文件保留。":"已拒绝这批尚未保存的附件。");
            try{network.RejectFiles(peer,record.Packet,fileId);}
            catch(Exception error){main.FileReceiveStatus("已本地拒收并清理断点；拒绝通知未送达："+error.Message);}
            if(cleanupError!=null)throw new IOException("已本地拒收；断点清理未完成："+cleanupError.Message,cleanupError);
        }
        internal void QueueTask(ChatRecord record, int fileId, bool autoRetry = false)
        {
            if(record.State=="已导入记录"){main.FileReceiveStatus("备份只包含附件记录，请让对方重新发送文件。");return;}
            if(record.Outgoing||record.PeerId!=peer.Id||main.IncomingOfferCanceled(peer.Id,record.Packet,fileId))return;
            ReceivedFile item = FindReceived(record.Packet,fileId);
            record = main.CurrentTransferRecord(item != null ? item.Record : record);
            if (item != null) item.Record = record;
            FileTransferState state = (record.Transfers ?? new FileTransferState[0]).FirstOrDefault(f => f.Id == fileId);
            if (state != null && !String.IsNullOrEmpty(state.LocalPath) && main.IsLocalFileMissing(state.LocalPath)) main.CommitMissingReceivedFileForRetry(record, fileId);
            if (state == null || !String.IsNullOrEmpty(state.LocalPath) || new[] { "已拒绝", "对方已取消发送", "已保存" }.Contains(state.Status) || item!=null&&(item.Rejected||item.CancelRequested)) return;
            if (item == null) {
                if(PendingFileCount>=network.Settings.PendingFileLimit){main.FileReceiveStatus("待接收文件已达设置上限，请先处理现有任务或调大上限。");return;}
                if(!SecureIdentity.ValidFingerprint(state.Sha256)){main.FileReceiveStatus("此文件缺少有效校验信息，请让对方重新发送。");return;}
                item = new ReceivedFile { Packet = record.Packet, Record = record, File = new Attachment { Id = state.Id, Name = state.Name, Size = state.Size, Modified = state.Modified, Sha256 = state.Sha256, RelativePath = state.RelativePath } };
                AddReceived(item);
            }
            if(TaskReceiving(record.Packet,fileId))return;
            if(state.Status=="本机文件已删除")state.SavedBefore=true;
            if (item.Cancellation != null)
            {
                item.AutoRetry = autoRetry;
                if(!autoRetry){item.Origin=ReceiveCoordinator.Source.Manual;main.Receives.PromoteWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));}
                return;
            }
            ReceiveCoordinator.Source origin=autoRetry?ReceiveCoordinator.Source.AutoRetry:ReceiveCoordinator.Source.Manual;
            if(!item.AutomaticPending||item.QueueOrder==0||item.Origin!=origin)item.QueueOrder=++nextReceiveOrder;
            item.AutoRetry=autoRetry;item.Origin=origin;
            item.AutomaticPending=true;QueueState(item,"排队中");main.ScheduleReceives();
        }
        internal bool QueueAutoRetryTask(ChatRecord record, int fileId)
        {
            ReceivedFile existing = FindReceived(record.Packet,fileId);
            if (existing != null) record = existing.Record;
            FileTransferState state = (record.Transfers ?? new FileTransferState[0]).FirstOrDefault(f => f.Id == fileId);
            if (state == null || !String.IsNullOrEmpty(state.LocalPath) || !AppSettings.AutoRetryReceiveState(state.Status, network.Settings.AutoReceiveFiles) ||
                TaskReceiving(record.Packet, fileId) || existing == null && PendingFileCount >= network.Settings.PendingFileLimit) return false;
            QueueTask(record, fileId, true);
            return true;
        }
        public void AddAttachments(IncomingMessage message)
        {
            foreach(Attachment file in message.Files) {
                if(main.IncomingOfferCanceled(peer.Id,message.Record.Packet,file.Id))continue;
                ReceivedFile restored=FindReceived(message.Record.Packet,file.Id);
                if(restored!=null){
                    // 首次入站先落盘再创建聊天页，构造函数已经预加载了同一邀请。
                    restored.Record=message.Record;restored.AutomaticPending=true;restored.Origin=ReceiveCoordinator.Source.AutoReceive;restored.QueueOrder=++nextReceiveOrder;
                    if(network.Settings.AutoReceiveFiles)QueueState(restored,"排队中");
                    continue;
                }
                if(files.Items.Count>=network.Settings.PendingFileLimit){fileStatus.Text="待接收文件已达设置上限，可在设置中调大";break;}
                var item=new ReceivedFile{Packet=message.Record.Packet,File=file,Record=message.Record,QueueOrder=++nextReceiveOrder};AddReceived(item);
                if(network.Settings.AutoReceiveFiles)QueueState(item,"排队中");
            }
            if (files.Items.Count > 0 && files.SelectedIndex < 0) files.SelectedIndex = 0;
            main.ScheduleReceives();
        }
        private void QueueFiles(IEnumerable<string> paths)
        {
            foreach (string path in paths)
            {
                if (attachments.Count >= network.Settings.BatchFileLimit) { Error("附件数量", "单批最多 "+network.Settings.BatchFileLimit+" 项，可在设置中调整。"); break; }
                if ((File.Exists(path)||Directory.Exists(path)) && !attachments.Contains(path)) attachments.Add(path);
            } UpdateQueued();if(editorPreparationDraft!=null)SaveDraft();
        }
        internal void QueueSharedFiles(IEnumerable<string> paths){QueueFiles(paths);}
        private void PasteClipboard()
        {
            if (editor.ReadOnly) return;
            try
            {
                if (Clipboard.ContainsImage())
                {
                    if(attachments.Count>=network.Settings.BatchFileLimit)throw new InvalidOperationException("单批最多选择 "+network.Settings.BatchFileLimit+" 项，请先发送或移除附件。");
                    string folder = Path.Combine(store.Root, "pasted-images");
                    Directory.CreateDirectory(folder);
                    long used=Directory.GetFiles(folder).Sum(p=>new FileInfo(p).Length);
                    const long limit=128L*1024*1024;
                    using(Image image=Clipboard.GetImage()) {
                        if(image==null)return;
                        if((long)image.Width*image.Height>40000000)throw new IOException("图片超过 4000 万像素，请保存为文件后发送。");
                        using(MemoryStream encoded=new MemoryStream()) {
                            image.Save(encoded,System.Drawing.Imaging.ImageFormat.Png);
                            if(used+encoded.Length>limit)throw new IOException("粘贴图片缓存已达 128 MiB，请将图片保存为文件后发送。已有图片保留于：\n"+folder);
                            string path=Path.Combine(folder,"粘贴图片-"+DateTime.Now.ToString("yyyyMMdd-HHmmss")+"-"+Guid.NewGuid().ToString("N").Substring(0,8)+".png");
                            try {using(FileStream output=new FileStream(path,FileMode.CreateNew,FileAccess.Write)){encoded.Position=0;encoded.CopyTo(output);}pastedImages.Add(path);attachments.Add(path);}
                            catch {if(File.Exists(path))File.Delete(path);throw;}
                        }
                    }
                    UpdateQueued();
                    return;
                }
                Theme.PasteText(editor);
            }
            catch (Exception error) { Error("粘贴失败", error.Message); }
        }
        private void ClearPastedImages(bool onlyRemoved = false)
        {
            // 只清理本会话尚未发送的副本；已发图片和待重发草稿保留给文件服务、历史打开与重发。
            var inPreparation = new HashSet<string>(sendQueue.SelectMany(entry => entry.Paths), StringComparer.OrdinalIgnoreCase);
            inPreparation.UnionWith(failedPreparations.SelectMany(entry=>entry.Paths));
            if (onlyRemoved) inPreparation.UnionWith(attachments);
            foreach(string path in pastedImages.Where(path => !inPreparation.Contains(path)).ToArray())try {File.Delete(path);pastedImages.Remove(path);}catch(IOException){}catch(UnauthorizedAccessException){}
        }
        private void RegisterFileDrop(Control target)
        {
            target.AllowDrop=true;target.DragEnter+=FileDragEnter;target.DragOver+=FileDragEnter;target.DragLeave+=FileDragLeave;target.DragDrop+=FileDropped;
            foreach(Control child in target.Controls)RegisterFileDrop(child);
        }
        private void FileDragEnter(object sender,DragEventArgs e)
        {
            bool copy=!history.IsDraggingFile&&e.Data!=null&&e.Data.GetDataPresent(DataFormats.FileDrop)&&(e.AllowedEffect&DragDropEffects.Copy)!=0;
            e.Effect=copy?DragDropEffects.Copy:DragDropEffects.None;
            if(copy&&sender!=dropOverlay&&IsHandleCreated)
            {
                bool auto = network.Settings.AutoSendDroppedFiles;
                dropOverlay.Title = auto ? (HasPreparingSends ? "松开以排队发送" : "松开以发送文件") : "松开以添加附件";
                dropOverlay.Detail = auto ? "只发送本次拖入的文件，保留输入框草稿" : "附件会先加入待发送列表";
                dropOverlay.Visible=true;
            }
        }
        private void FileDragLeave(object sender,EventArgs e)
        {
            // 子控件之间移动也会触发 DragLeave；仅当指针真的离开窗口时才收起提示。
            if(sender==dropOverlay||!ClientRectangle.Contains(PointToClient(Cursor.Position)))dropOverlay.Visible=false;
        }
        private void FileDropped(object sender,DragEventArgs e)
        {
            // RichEdit 若收到 Copy 会继续插入 OLE 占位空格；文件已由本程序处理，拒绝它的默认插入。
            e.Effect=DragDropEffects.None; dropOverlay.Visible=false;
            if(history.IsDraggingFile||e.Data==null||(e.AllowedEffect&DragDropEffects.Copy)==0)return;
            string[] paths=e.Data.GetData(DataFormats.FileDrop) as string[];
            if(paths==null||paths.Length==0)return;
            if(!network.Settings.AutoSendDroppedFiles){QueueFiles(paths);if(!(sender is RichTextBox))e.Effect=DragDropEffects.Copy;return;}
            // 自动发送只使用这次拖入的附件，不把未完成的文字和已排队附件一起发出去。
            try {if(ForwardContent("",paths.Distinct(StringComparer.OrdinalIgnoreCase).ToArray()) && !(sender is RichTextBox))e.Effect=DragDropEffects.Copy;}
            catch(Exception error){Error("拖入文件发送失败",error.Message);}
        }
        private void UpdateQueued()
        {
            bool longText = MessageText.AsFile(editor.Text), show = attachments.Count > 0 || longText;
            queue.Visible = show;
            float height=0;if(show)using(Graphics dc=Graphics.FromHwnd(IsHandleCreated?Handle:IntPtr.Zero))height=(float)Math.Round(40*dc.DpiY/96F);
            if (root.RowStyles[2].Height != height) { root.RowStyles[2].Height = height; ResizeComposer(); }
            queued.Text = (longText ? "长文本将作为 TXT 附件发送  " : "") + String.Join("、", attachments.Select(path=>{string name=Path.GetFileName(path.TrimEnd('\\','/'));return String.IsNullOrEmpty(name)?path:name;}));
        }
        private void SelectFiles(object sender, EventArgs e) { using (OpenFileDialog dialog = new OpenFileDialog { Title = "发送文件", Multiselect = true, CheckFileExists = true }) if (dialog.ShowDialog(this) == DialogResult.OK) QueueFiles(dialog.FileNames); }
        private void ShowEmoji(object sender, EventArgs e)
        {
            if (emojiPicker == null) emojiPicker = new EmojiPicker(delegate(string text) { if(!InsertEmoji(text)) Error("输入已满","空间不足，未插入表情；请先删去部分文字。"); });
            emojiPicker.ShowFor((Control)sender);
        }
        internal bool InsertEmoji(string text)
        {
            if(editor.TextLength-editor.SelectionLength+text.Length>editor.MaxLength) return false;
            editor.SelectedText=text; editor.Focus(); return true;
        }
        private void ShowMenu(object sender, EventArgs e)
        {
            if (chatMenu == null)
            {
                chatMenu = Theme.Menu(); chatMenu.MinimumSize = new Size((int)(236 * DeviceDpi / 96F), 0);
                chatMenu.Items.Add("设置备注…", null, delegate { main.EditConversation(peer); });
                ToolStripItem pin = chatMenu.Items.Add(peer.Pinned ? "取消置顶" : "置顶会话", null, delegate { main.ToggleConversationPin(peer); });
                chatMenu.Opening += delegate { pin.Text = peer.Pinned ? "取消置顶" : "置顶会话"; };
                chatMenu.Items.Add(new ToolStripSeparator());
                chatMenu.Items.Add("发送文件", null, SelectFiles);
                var sync=new ToolStripMenuItem("剪贴板同步"){AccessibleName="剪贴板同步",Tag="switch"};
                bool syncBusy=false;
                sync.Click+=async delegate {
                    if(syncBusy)return;
                    if(network.ClipboardSyncEnabled(peer)) {
                        try {main.SetClipboardSync(peer,false);sync.Checked=network.ClipboardSyncEnabled(peer);}
                        catch(Exception error){Error("剪贴板同步未更改",error.Message);}
                        return;
                    }
                    bool trusted=network.Security!=null&&network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint);
                    string detail=trusted?"信任「"+peer.DisplayName+"」并开启剪贴板同步？开启后允许与该设备双向同步文字和图片，不写入聊天记录。":"确认信任「"+peer.DisplayName+"」并开启剪贴板同步？将先核对设备配对身份，开启后允许双向同步文字和图片，不写入聊天记录。";
                    using(ConfirmDialog confirm=new ConfirmDialog("开启剪贴板同步",detail,"确认信任",false))
                        if(confirm.ShowDialog(this)!=DialogResult.OK)return;
                    syncBusy=true;
                    try {
                        int epoch=network.TransportEpoch;
                        if(network.Security!=null&&!network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint)) {
                            await Task.Run(()=>network.VerifyPeer(peer));
                            if(IsDisposed||epoch!=network.TransportEpoch)return;
                        }
                        main.SetClipboardSync(peer,true);sync.Checked=network.ClipboardSyncEnabled(peer);
                    }
                    catch(Exception error){if(!IsDisposed)Error("剪贴板同步未更改",error.Message);}
                    finally{syncBusy=false;}
                };
                chatMenu.Items.Add(sync);
                chatMenu.Opening+=delegate {sync.Checked=network.ClipboardSyncEnabled(peer);};
                chatMenu.Items.Add("发送文件夹…",null,delegate {using(FolderBrowserDialog dialog=new FolderBrowserDialog{Description="选择发送的文件夹，保留内部目录结构"})if(dialog.ShowDialog(this)==DialogResult.OK)QueueFiles(new[]{dialog.SelectedPath});});
                chatMenu.Items.Add("浏览共享文件…", null, delegate { main.OpenShared(peer); });
                chatMenu.Items.Add("控制 Android 手机…", null, delegate { main.OpenPhone(peer); });
                chatMenu.Items.Add(new ToolStripSeparator());
                chatMenu.Items.Add("管理会话…",null,delegate { main.ShowConversationMenu(peer, true); });
                ToolStripMenuItem font = new ToolStripMenuItem("字号");
                foreach (int size in Enumerable.Range(9, 10)) { int value = size; font.DropDownItems.Add(new ToolStripMenuItem(size.ToString(), null, delegate { main.SetChatFontSize(value); }) { Tag = size }); }
                ToolStripDropDownMenu sizes = (ToolStripDropDownMenu)font.DropDown; sizes.ShowImageMargin = false; sizes.ShowCheckMargin = true; sizes.MinimumSize = new Size((int)(112 * DeviceDpi / 96F), 0);
                Action updateSize = delegate { foreach (ToolStripMenuItem item in font.DropDownItems) item.Checked = (int)item.Tag == network.Settings.ChatFontSize; };
                chatMenu.Opening += delegate { updateSize(); }; font.DropDownOpening += delegate { updateSize(); };
                chatMenu.Items.Add(font);
                chatMenu.Items.Add("外观设置…",null,delegate {main.OpenSettings(SettingsPage.Appearance);});
                chatMenu.Items.Add(new ToolStripSeparator());
                chatMenu.Items.Add("关闭会话", null, delegate { main.CloseChat(this); });
            }
            ShowPopup(chatMenu, (Control)sender);
        }
        // 弹出菜单由会话持有；隐藏会话仍保留它，最终在 Dispose 中统一释放。
        private static void ShowPopup(ContextMenuStrip menu, Control source)
        {
            Theme.StyleMenu(menu); menu.PerformLayout();
            menu.Show(source, new Point(source.Width, source.Height + 4), ToolStripDropDownDirection.BelowLeft);
        }
        private async void ShowHistory(object sender, EventArgs e)
        {
            locationVersion++;
            using (HistoryDialog dialog = new HistoryDialog(store, peer, main))
                if(dialog.ShowDialog(main)==DialogResult.OK&&dialog.LocatedRecord!=null) {
                    main.OpenChat(peer);
                    await LocateMessageAsync(dialog.LocatedRecord);
                }
        }
        internal async Task LocateMessageAsync(ChatRecord target)
        {
            if(target.PeerId!=peer.Id)return;
            int request=++locationVersion;
            if(!InvokeRequired&&SynchronizationContext.Current==null)SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            try
            {
                bool found;
                if(store.LargeHistory(peer.Id))
                {
                    var context=await Task.Run(()=>store.ReadArchive(peer.Id,"",0,target,CancellationToken.None));
                    if(IsDisposed||main.IsDisposed||main.ActiveChat!=this||request!=locationVersion)return;
                    found=ShowLocation(target,context.Records,context.HasNewer);
                }
                else found=LocateMessage(target);
                if(!found)Error("无法定位","这条消息已删除。");
            }
            catch(IOException error){if(!IsDisposed&&!main.IsDisposed&&main.ActiveChat==this&&request==locationVersion)Error("读取聊天记录失败",error.Message);}
            catch(UnauthorizedAccessException error){if(!IsDisposed&&!main.IsDisposed&&main.ActiveChat==this&&request==locationVersion)Error("读取聊天记录失败",error.Message);}
        }
        internal bool LocateMessage(ChatRecord target)
        {
            if(target.PeerId!=peer.Id)return false;
            var records=store.History(peer.Id,500);
            bool older=!records.Any(record=>record.Packet==target.Packet&&record.Outgoing==target.Outgoing);
            if(older)records=store.ReadArchive(peer.Id,"",0,target,CancellationToken.None).Records;
            return ShowLocation(target,records,older);
        }
        private bool ShowLocation(ChatRecord target,List<ChatRecord> records,bool older)
        {
            if(!records.Any(record=>record.Packet==target.Packet&&record.Outgoing==target.Outgoing))return false;
            showingArchive=older;SetReturnToLatestVisible(older);UpdatePreparations(false);
            history.RecordLimit=500;history.CharacterLimit=Int32.MaxValue;
            history.SetRecords(records.Select(record=>{ChatRecord outgoing=record.Outgoing?network.OutgoingRecord(peer.Id,record.Packet):null;if(outgoing!=null&&record.State=="已送达")outgoing.State=record.State;ChatRecord shown=outgoing??record;store.FilterDeletedAttachments(shown);return shown;}));
            RefreshLocalFilesAsync();
            return history.RevealRecord(target);
        }
        private void Error(string title, string text) { if (IsDisposed || Disposing || main.IsDisposed || main.Disposing) return; using (NoticeDialog dialog = new NoticeDialog(title, text)) dialog.ShowDialog(main); }
        public int PendingFileCount { get { return files.Items.Count; } }
        private bool CanStartAutomatic(ReceivedFile item) {
            if(!item.AutomaticPending||item.Cancellation!=null)return false;
            if(item.Origin==ReceiveCoordinator.Source.Manual)return true;
            return (item.Origin==ReceiveCoordinator.Source.AutoRetry?network.Settings.AutoRetryTransfers:network.Settings.AutoReceiveFiles)
                &&peer.Online&&network.Security!=null&&network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint);
        }
        public bool HasAutomaticFile { get { return receivedFiles.Values.Any(CanStartAutomatic); } }
        internal bool HasQueuedFile { get { return receivedFiles.Values.Any(item=>item.AutomaticPending&&item.Cancellation==null&&item.Status=="排队中"); } }
        internal long ManualReceiveOrder { get { return receivedFiles.Values.Where(item=>CanStartAutomatic(item)&&item.Origin==ReceiveCoordinator.Source.Manual).Select(item=>item.QueueOrder).DefaultIfEmpty(Int64.MaxValue).Min(); } }
        internal void RefreshReceiveEligibility() {
            if(network.Settings.AutoRetryTransfers)return;
            foreach(ReceivedFile item in receivedFiles.Values)if(item.AutomaticPending&&item.Origin==ReceiveCoordinator.Source.AutoRetry&&item.Cancellation==null){item.AutomaticPending=false;QueueState(item,"连接已断开");}
        }
        public Task ReceiveNextAutomaticAsync()
        {
            ReceivedFile next=receivedFiles.Values.Where(CanStartAutomatic).OrderBy(item=>item.Origin==ReceiveCoordinator.Source.Manual?0:1).ThenBy(item=>item.QueueOrder).First();
            return ReceiveAsync(next,true);
        }
        private sealed class UiProgress : IProgress<TransferProgress>
        {
            private readonly MainForm host;
            private readonly Action<TransferProgress> callback;
            public UiProgress(MainForm host, Action<TransferProgress> callback) { this.host = host; this.callback = callback; }
            public void Report(TransferProgress value) { host.Ui(() => callback(value)); }
        }
        private async Task ReceiveAsync(ReceivedFile selected, bool automatic)
        {
            if (IsDisposed || selected.OfferCanceled || selected.Rejected || selected.CancelRequested || main.IncomingOfferCanceled(peer.Id,selected.Packet,selected.File.Id)) { selected.AutomaticPending=false; return; }
            if (selected.Cancellation != null)
            {
                if (!automatic) {selected.AutoRetry=false;selected.Origin=ReceiveCoordinator.Source.Manual;main.Receives.PromoteWaiting(ReceiveCoordinator.Key(peer.Id,selected.Packet,selected.File.Id));}
                return;
            }
            if (!main.InvokeRequired && !(SynchronizationContext.Current is WindowsFormsSynchronizationContext)) SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            if(!automatic){selected.AutoRetry=false;selected.Origin=ReceiveCoordinator.Source.Manual;}
            selected.AutomaticPending=false;selected.Status="排队中";selected.PauseRequested=false;
            selected.NetworkInterrupted=false;selected.NetworkEpoch=network.TransportEpoch;
            CancellationTokenSource cancel=new CancellationTokenSource();selected.Cancellation=cancel;
            var finished=new TaskCompletionSource<bool>();selected.Finished=finished;
            FileState(selected,null,"排队中");
            int epoch=network.TransportEpoch;
            try { await main.Receives.Enqueue(ReceiveCoordinator.Key(peer.Id,selected.Packet,selected.File.Id),async ()=>{
                if(selected.AutoRetry&&!network.Settings.AutoRetryTransfers){selected.Status="连接已断开";FileState(selected,null,selected.Status);main.TrySave(selected.Record);return;}
                if(epoch!=network.TransportEpoch){selected.Status="连接已断开";FileState(selected,null,selected.Status);main.TrySave(selected.Record);return;}
                await ReceiveStartedAsync(selected,automatic,cancel);
            },selected.Origin,()=>peer.Online&&network.Security!=null&&network.Security.IsTrusted(peer.DeviceId,peer.Fingerprint),()=>QueueState(selected,"连接已断开")); }
            finally { selected.Cancellation=null;selected.Finished=null;cancel.Dispose();finished.TrySetResult(true);main.ScheduleAutoRetry(); }
        }
        private async Task ReceiveStartedAsync(ReceivedFile selected,bool automatic,CancellationTokenSource cancel)
        {
            if(IsDisposed||cancel.IsCancellationRequested||selected.OfferCanceled||selected.Rejected)return;
            selected.Status="接收中";files.SelectedItem=selected;
            FileState(selected, 0, "连接中 · 点击取消");
            try
            {
                string receiveRoot = network.Settings.ReceiveFolder;
                string destination = SendBatch.Destination(receiveRoot, selected.File);
                string part = LanService.PartialPath(peer, selected.Packet, selected.File, destination);
                selected.PartialPaths.Add(part); selected.PartialRoots[part] = receiveRoot;
                fileStatus.Text = "连接中";
                string saved = await network.ReceiveFileAsync(peer, selected.Packet, selected.File, destination, null, cancel.Token, true, new UiProgress(main, p => {
                    if (!IsDisposed && selected.Cancellation == cancel && !cancel.IsCancellationRequested && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested && selected.Status != "已保存") {
                        FileState(selected, p.Percent, p.Stage ?? "接收中 · 点击取消", null, p.BytesPerSecond);
                        selected.Status = p.Percent + "% · " + (p.Stage ?? (p.BytesPerSecond > 0 ? Theme.SizeText((long)p.BytesPerSecond) + "/s" : "接收中"));
                        fileStatus.Text = selected.Status; files.Invalidate();
                    }
                }), () => (selected.PauseRequested||selected.ShutdownRequested||selected.NetworkInterrupted||selected.NetworkEpoch!=network.TransportEpoch) && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested,selected.AutoRetry);
                if (IsDisposed) return;
                selected.Status = "已保存";
                selected.Record.LocalFiles = selected.Record.GetLocalFiles().Concat(new[] { saved }).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                FileState(selected, 100, "已保存", saved);
                selected.Record.State=ReceivedBatchStatus(selected.Record.Transfers);
                // 完成状态与本地附件回写原邀请，不另造一条聊天消息或重复媒体卡片。
                main.TrySave(selected.Record); history.Delivery(selected.Record);
                files.SelectedIndex=-1;RemoveReceived(selected); if (files.Items.Count > 0) files.SelectedIndex = 0;
                fileStatus.Text = "已保存"; main.FileReceiveStatus("文件已保存：" + Path.GetFileName(saved));
            }
            catch (OfferRevokedException) { if (!IsDisposed) OfferCanceled(selected.Packet,selected.File.Id); }
            catch (OperationCanceledException) {
                if (!IsDisposed && !selected.OfferCanceled && !selected.Rejected) {
                    bool keep=(selected.PauseRequested||selected.ShutdownRequested||selected.NetworkInterrupted||selected.NetworkEpoch!=network.TransportEpoch)&&!selected.CancelRequested;
                    selected.Status=selected.PauseRequested?"已暂停":keep?"连接已断开":"已取消 · 点击重试";
                    fileStatus.Text=keep?selected.Status+"，保留断点":"已取消，可重新接收";
                    FileState(selected,keep?(int?)null:0,selected.Status);main.TrySave(selected.Record);
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed && !selected.OfferCanceled && !selected.Rejected && !selected.CancelRequested)
                {
                    if(selected.NetworkInterrupted||selected.NetworkEpoch!=network.TransportEpoch){selected.Status=selected.PauseRequested?"已暂停":"连接已断开";FileState(selected,null,selected.Status);main.TrySave(selected.Record);return;}
                    Exception cause=error.GetBaseException();
                    if(cause is SecureIdentity.TrustException||cause is UnauthorizedAccessException) {
                        selected.Status=cause is SecureIdentity.TrustException?"设备身份核对未通过":"保存目录不可访问，请检查权限";
                        fileStatus.Text=selected.Status;
                        FileTransferState blocked=selected.Record.Transfers.FirstOrDefault(f=>f.Id==selected.File.Id);if(blocked!=null)blocked.Error=cause.Message;
                        FileState(selected,null,selected.Status);main.TrySave(selected.Record);main.FileReceiveStatus(selected.Status+"："+selected.File.Name);
                        if(!automatic)Error("接收未完成",cause.Message);
                        return;
                    }
                    selected.Status = "失败，可续传"; fileStatus.Text = "重试时继续已有断点";
                    FileTransferState failed=selected.Record.Transfers.FirstOrDefault(f=>f.Id==selected.File.Id);if(failed!=null)failed.Error=error.GetBaseException().Message;
                    FileState(selected, null, "接收失败 · 点击续传"); main.TrySave(selected.Record);
                    // 更新卡片期间可能派发取消回调，旧失败提示不能覆盖已生效的取消状态。
                    if (selected.OfferCanceled) return;
                    main.FileReceiveStatus("接收失败：" + selected.File.Name + " — " + error.GetBaseException().Message);
                    // 后台自动接收失败不能弹窗抢焦点，也不能无限重试同一个失败任务。
                    if (!automatic) Error("接收失败", error.GetBaseException().Message);
                }
            }
            finally
            {
                if (selected.OfferCanceled)
                {
                    // 取消回调先移除队列；下载 finally 释放独占句柄后再兜底清理。
                    try {
                        DeletePartials(selected);
                        // 下载退出后写回最终状态，收敛插入取消通知之前已经开始的失败回调。
                        main.CancelIncomingOffer(peer, selected.Record, false,selected.Record.State=="对方已取消发送"?(int?)null:selected.File.Id);
                    }
                    catch (Exception e) { main.FileReceiveStatus("对方已取消发送；断点清理未完成：" + e.Message); }
                }
            }
        }
        internal static string ReceivedBatchStatus(FileTransferState[] transfers) {
            var files=transfers.GroupBy(file=>file.Id).Select(group=>group.First()).ToArray();
            int saved=files.Count(file=>file.Status=="已保存"&&!String.IsNullOrEmpty(file.LocalPath));
            int deleted=files.Count(file=>file.Status=="本机文件已删除"||file.SavedBefore&&String.IsNullOrEmpty(file.LocalPath));
            int refused=files.Count(file=>file.Status=="已拒绝"),canceled=files.Count(file=>file.Status=="对方已取消发送");
            if(saved==files.Length)return "已保存";
            return "已接收 "+(saved+deleted)+" / "+files.Length+(deleted>0?" · 本机已删除 "+deleted:"")+(refused>0?" · 已拒绝 "+refused:"")+(canceled>0?" · 对方已取消发送 "+canceled:"");
        }
        private void DeletePartials(ReceivedFile item)
        {
            foreach(string root in item.PartialRoots.Values.Concat(new[]{network.Settings.ReceiveFolder}).Distinct(StringComparer.OrdinalIgnoreCase))
                LanService.DiscardPartial(peer,item.Packet,item.File,root,item.PartialPaths.Where(part=>item.PartialRoots.ContainsKey(part)&&String.Equals(root,item.PartialRoots[part],StringComparison.OrdinalIgnoreCase)));
        }
        internal void OfferCanceled(long packet,int? fileId=null)
        {
            List<ReceivedFile> pending = files.Items.Cast<ReceivedFile>().Where(f => f.Packet == packet&&(!fileId.HasValue||f.File.Id==fileId.Value)).ToList();
            bool active=pending.Any(item=>TaskReceiving(item.Packet,item.File.Id));
            ChatRecord record = pending.Select(f => f.Record).FirstOrDefault() ?? store.IncomingAttachments(peer.Id, packet).FirstOrDefault();
            if (record == null) return;
            foreach (ReceivedFile item in pending)
            {
                item.OfferCanceled = true; item.AutomaticPending = false; item.Status = "对方已取消发送";
                if(item.Cancellation!=null){item.Cancellation.Cancel();main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));}
                if (!TaskReceiving(item.Packet,item.File.Id))
                    try { DeletePartials(item); }
                    catch (Exception e) { main.FileReceiveStatus("对方已取消发送；断点清理未完成：" + e.Message); }
                RemoveReceived(item);
            }
            main.CancelIncomingOffer(peer, record, !active,fileId); history.Delivery(record);
            fileStatus.Text = (record.Transfers ?? new FileTransferState[0]).Any(f => f.Status == "对方已取消发送") ? "对方已取消发送" : "原邀请已失效，请让对方重新发送";
        }
        internal void NetworkInterrupted() {
            foreach(ReceivedFile item in receivedFiles.Values.ToArray()) {
                if(item.OfferCanceled||item.Rejected||item.CancelRequested||item.PauseRequested||!item.AutomaticPending&&item.Cancellation==null)continue;
                item.NetworkInterrupted=true;item.AutomaticPending=false;QueueState(item,"连接已断开");
                if(item.Cancellation!=null){item.Cancellation.Cancel();main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));}
            }
        }
        internal void PrepareForShutdown() {foreach(ReceivedFile item in files.Items.Cast<ReceivedFile>())item.ShutdownRequested=true;foreach(ChatRecord record in queuedChanges.Values)main.TrySave(record);queuedChanges.Clear();}
        private void CancelAllReceives() { PrepareForShutdown();foreach(ReceivedFile item in files.Items.Cast<ReceivedFile>().ToArray())if(item.Cancellation!=null){item.Cancellation.Cancel();main.Receives.CancelWaiting(ReceiveCoordinator.Key(peer.Id,item.Packet,item.File.Id));} }
        protected override void OnFormClosing(FormClosingEventArgs e) { if (e.CloseReason == CloseReason.UserClosing) { e.Cancel = true; main.CloseChat(this); return; } CancelAllReceives(); base.OnFormClosing(e); }
        private void FileState(ReceivedFile item, int? percent, string status, string path = null, double bytesPerSecond = 0)
        {
            FileTransferState state = item.Record.Transfers == null ? null : item.Record.Transfers.FirstOrDefault(f => f.Id == item.File.Id);
            if (state == null) return;
            if (!String.IsNullOrEmpty(state.LocalPath) && status != "已保存") return;
            // 传输失败/进度可能晚于取消通知派发；终态只能被真实保存完成推进。
            if ((state.Status == "对方已取消发送" || state.Status == "已拒绝") && status != state.Status && status != "已保存") return;
            if (state.Status != status || path != null) main.InvalidateLocalFileCheck(state.LocalPath);
            if (percent.HasValue) state.Percent = percent.Value; state.Status = status; state.BytesPerSecond = bytesPerSecond; if (path != null) state.LocalPath = path;
            if (path != null) { main.InvalidateLocalFileCheck(path); if (status == "已保存") main.SetLocalFileMissing(path, false); }
            state.MarkCurrent();if(status=="已保存"||status.StartsWith("连接中"))state.Error=null;
            main.TrackTransfer(item.Record);
            history.Delivery(item.Record);
        }
        protected override void Dispose(bool disposing) { if (disposing && !IsDisposed) { StopSendQueue();Theme.Changed -= ApplyComposerColors; ClearPastedImages(); SaveDraft(); draftTimer.Dispose(); storageTimer.Dispose(); headTips.Dispose(); if (emojiPicker != null) emojiPicker.Dispose(); if (chatMenu != null) chatMenu.Dispose(); CancelAllReceives(); files.Dispose(); fileStatus.Dispose(); if (avatar != null && avatar.Image != null) avatar.Image.Dispose(); } base.Dispose(disposing); if(disposing&&chatFont!=null){chatFont.Dispose();chatFont=null;} }
    }
}
