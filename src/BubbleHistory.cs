using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.IO;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    // 仅绘制可见消息，避免为几百条记录各创建一组原生窗口句柄。
    // 同向、五分钟内的连续消息合为一组：组内圆角收窄，只有最后一条带尾角；跨天插入日期胶囊。
    public sealed class BubbleHistory : SmoothScrollView
    {
        private sealed class Measure { internal string Key, ContentKey; internal MessageLayout Layout; internal Size TextSize; internal Size[] Media; internal bool Solo; internal int TextMax, ContentWidth, Width, Height,ReplyHeight; }
        private sealed class Item { internal string DateLabel; internal Rectangle DateBounds; internal bool First, Last; internal Measure M; }
        private readonly List<ChatRecord> records = new List<ChatRecord>();
        private readonly List<Rectangle> bounds = new List<Rectangle>();
        private readonly List<MessageLayout> textLayouts=new List<MessageLayout>();
        private readonly List<Item> items=new List<Item>();
        internal sealed class Preparation { internal string Name, Title, Status, ActionText; internal Action Cancel; }
        private readonly List<Tuple<Rectangle,Action>> preparationCancelHits = new List<Tuple<Rectangle,Action>>();
        private readonly List<Tuple<Rectangle,ChatRecord>> replyHits=new List<Tuple<Rectangle,ChatRecord>>();
        public event Action<ChatRecord> QuoteRequested;
        public event Action<ChatRecord> ReplyLocationRequested;
        private Preparation[] preparations = new Preparation[0];
        private Rectangle firstPreparation;
        internal void SetPreparations(Preparation[] next, bool reveal)
        {
            if (preparations.Length == 0 && next.Length == 0) return;
            bool resized = preparations.Length != next.Length;
            bool bottom = reveal || AtBottom(Dp(55));
            var anchor = bottom ? null : TopAnchor();
            preparations = next;
            string description = next.Length == 0 ? null : next[0].Title + " · " + next[0].Status;
            if (next.Length > 1) description += "；另有 " + (next.Length - 1) + " 批，" + next[next.Length - 1].Title + " · " + next[next.Length - 1].Status;
            AccessibleDescription = description;
            if (resized) Arrange();
            if (bottom) JumpTo(AutoScrollMinSize.Height); else if (resized) Restore(anchor);
            Invalidate();
        }
        private Dictionary<ChatRecord,Measure> measures=new Dictionary<ChatRecord,Measure>();
        private int arrangedBubbleWidth;
        private string peerIdentity, peerAvatar, ownIdentity, ownAvatar;
        internal void SetAvatars(string incomingIdentity, string incomingAvatar, string outgoingIdentity, string outgoingAvatar)
        {
            if (peerIdentity == incomingIdentity && peerAvatar == incomingAvatar && ownIdentity == outgoingIdentity && ownAvatar == outgoingAvatar) return;
            bool first = peerIdentity == null;
            peerIdentity = incomingIdentity; peerAvatar = incomingAvatar; ownIdentity = outgoingIdentity; ownAvatar = outgoingAvatar;
            // 换头像只重绘；首次绑定才为头像留位置，避免资料更新打断阅读。
            if (first) Arrange();
            Invalidate();
        }
        private readonly List<Tuple<Rectangle,string>> linkHits=new List<Tuple<Rectangle,string>>();
        private readonly List<Tuple<Rectangle,ChatRecord,int>> fileHits=new List<Tuple<Rectangle,ChatRecord,int>>();
        private readonly List<Tuple<Rectangle,ChatRecord>> stampHits=new List<Tuple<Rectangle,ChatRecord>>();
        private readonly List<Tuple<Rectangle,int>> retryHits=new List<Tuple<Rectangle,int>>();
        private readonly List<Tuple<Rectangle,bool>> avatarHits=new List<Tuple<Rectangle,bool>>();
        private bool pressedAvatar;
        private string dragFilePath;
        private Point dragStart;
        private bool fileDragStarted;
        internal bool IsDraggingFile { get; private set; }
        private Action pressedAction;
        private string highlightText = "";
        private sealed class FileHighlight { internal string Name,Query;internal Font Font;internal float Dpi;internal MessageLayout Layout; }
        private readonly System.Runtime.CompilerServices.ConditionalWeakTable<FileTransferState,FileHighlight> fileHighlights=new System.Runtime.CompilerServices.ConditionalWeakTable<FileTransferState,FileHighlight>();
        private readonly List<Tuple<Rectangle,string>> fileLabelLinks=new List<Tuple<Rectangle,string>>();
        internal int RecordLimit = 200;
        internal int CharacterLimit = 200000;
        public string HighlightText { get { return highlightText; } set { highlightText = MessageText.NormalizeLineBreaks(value); Arrange(); Invalidate(); } }
        private int selected = -1;
        private readonly HashSet<ChatRecord> marked = new HashSet<ChatRecord>();
        private int selectionAnchor = -1;
        private bool multiSelectMode;
        private readonly Timer longPress = new Timer { Interval = 500 };
        private ChatRecord pressedRecord;
        // 气泡正文内联拖选：保存原文字符索引，缩放或改字号后自动重排到同一段文字。
        private ChatRecord textSelectionRecord;
        private int textSelectionAnchor = -1, textSelectionActive = -1;
        private bool textSelecting, textSelectionPending;
        private int textPressIndex = -1, textPressOffset = -1;
        private bool floatingTextSelection, longPressHandled;
        private int draggingTextHandle = -1;
        private MessageActionPopup messagePopup;
        private readonly Dictionary<string,ToolStripItem> popupCommands = new Dictionary<string,ToolStripItem>();
        private string wallpaperPattern="none", wallpaperKey="";
        private int wallpaperThemeVersion=-1;
        private ChatWallpaper.Asset wallpaperImage;
        // 新消息入场：整列内容从旧位置平滑上移；跳到最新按钮的显隐；离开底部后新到消息计数。
        private double appearFrom, appearStart;
        private readonly Func<bool> appearStep;
        private readonly Tween jump;
        private int unseen;
        private double scrolledAt = -100000;
        private readonly ToolTip tips = new ToolTip { InitialDelay = 450, ReshowDelay = 120, AutoPopDelay = 8000 };
        private string tipText;
        public void SetWallpaper(string pattern,string path) {
            string nextPattern=pattern??"none", nextKey="";
            if(nextPattern=="image"&&!string.IsNullOrEmpty(path)) {
                try{FileInfo fi=new FileInfo(path);if(fi.Exists)nextKey=fi.FullName+"|"+fi.LastWriteTimeUtc.Ticks+"|"+fi.Length;}catch{}
            }
            if(wallpaperPattern==nextPattern&&wallpaperKey==nextKey&&wallpaperThemeVersion==Theme.Version&&(nextPattern!="image"||wallpaperImage!=null)) return;
            ChatWallpaper.Asset next=null;if(nextPattern=="image")try{next=ChatWallpaper.Acquire(path);}catch(Exception){nextPattern="orbits";nextKey="";}
            ChatWallpaper.Release(wallpaperImage);wallpaperImage=next;wallpaperPattern=nextPattern;wallpaperKey=next==null?"":next.Key;wallpaperThemeVersion=Theme.Version;Invalidate();
        }
        private readonly Dictionary<string,Bitmap> previews = new Dictionary<string,Bitmap>();
        private readonly HashSet<string> missingPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        public Func<string, bool> IsPathMissing;
        public event Action<ChatRecord, string> MissingFileDetected;
        public Func<ChatRecord, bool> CanRejectFiles;
        public event Action<ChatRecord> RejectFilesRequested;
        public Func<ChatRecord, int, bool> CanRejectFile;
        public event Action<ChatRecord, int> RejectFileRequested;
        public event Action<ChatRecord, int> DeleteAttachmentRequested;
        internal ChatRecord[] Records { get { return records.ToArray(); } }
        private bool IsMissing(string path)
        {
            string full = MainForm.NormalizeLocalPath(path);
            return full != null && (missingPaths.Contains(full) || IsPathMissing != null && IsPathMissing(full));
        }
        internal string EffectiveStatus(ChatRecord record, FileTransferState file)
        {
            string status = file.DisplayStatus() ?? "等待接收";
            if (!String.IsNullOrEmpty(file.LocalPath) && IsMissing(file.LocalPath))
            {
                if (!record.Outgoing && !FileTransferState.ActiveStage(status)) return "本机文件已删除";
                if (record.Outgoing && !FileTransferState.OutgoingEnded(file.Status) && !FileTransferState.MovingBytes(status) && !FileTransferState.Finishing(status)) return "文件已删除或不可用";
            }
            return status;
        }
        internal int EffectivePercent(ChatRecord record, FileTransferState file)
        {
            string status = EffectiveStatus(record, file);
            return status == "本机文件已删除" || status == "文件已删除或不可用" ? 0 : file.DisplayPercent;
        }
        private bool HasAvailableLocalFile(ChatRecord record, FileTransferState file) { return !String.IsNullOrEmpty(file.LocalPath) && !IsMissing(file.LocalPath); }
        internal void NotifyLocalFilesChanged(IEnumerable<string> changedPaths = null)
        {
            string[] changed = changedPaths == null ? records.SelectMany(record => record.GetLocalFiles().Concat((record.Transfers ?? new FileTransferState[0]).Select(file => file.LocalPath))).Select(MainForm.NormalizeLocalPath).Where(path => path != null).ToArray() : changedPaths.ToArray();
            var paths = new HashSet<string>(changed, StringComparer.OrdinalIgnoreCase);
            if (!records.Any(record => record.GetLocalFiles().Concat((record.Transfers ?? new FileTransferState[0]).Select(file => file.LocalPath)).Any(path => paths.Contains(MainForm.NormalizeLocalPath(path))))) return;
            foreach (string path in changed) if (IsPathMissing != null && !IsPathMissing(path)) missingPaths.Remove(path);
            foreach (string path in previews.Keys.Where(path => paths.Contains(MainForm.NormalizeLocalPath(path))).ToArray())
            {
                Bitmap bitmap = previews[path]; previews.Remove(path); if (bitmap != null) bitmap.Dispose();
            }
            bool bottom = AtBottom(Dp(55)); var anchor = bottom ? null : TopAnchor();
            Arrange(); if (bottom) JumpTo(AutoScrollMinSize.Height); else Restore(anchor); Invalidate();
        }
        private void DetectMissingFile(ChatRecord record, string path)
        {
            string full = MainForm.NormalizeLocalPath(path); if (full == null) return;
            missingPaths.Add(full);
            if (MissingFileDetected != null) MissingFileDetected(record, path);
            NotifyLocalFilesChanged(new[] { full });
        }
        private void OpenLocalFile(ChatRecord record, string path, bool choose, bool reveal = false)
        {
            bool missing = reveal ? MediaPreview.RevealFileAndCheckMissing(this, path) : MediaPreview.OpenFileAndCheckMissing(this, path, choose);
            if (missing) DetectMissingFile(record, path);
        }
        private readonly HashSet<string> pending = new HashSet<string>();
        private readonly List<Tuple<Rectangle,string>> mediaHits = new List<Tuple<Rectangle,string>>();
        private void LoadPreview(string path)
        {
            if(previews.ContainsKey(path)||pending.Contains(path)||pending.Count>=8||previews.Count>=64) return;
            pending.Add(path);
            System.Threading.Tasks.Task.Run(()=>MediaPreview.Thumbnail(path)).ContinueWith(task=>{
                Bitmap bitmap=task.Status==System.Threading.Tasks.TaskStatus.RanToCompletion?task.Result:null;
                if(IsDisposed||!IsHandleCreated) {if(bitmap!=null)bitmap.Dispose();return;}
                try {BeginInvoke((MethodInvoker)delegate{
                    pending.Remove(path);if(IsDisposed||IsMissing(path)){if(bitmap!=null)bitmap.Dispose();return;}previews[path]=bitmap;
                    // 缩略图就绪后按比例重排，仍保留正在阅读的消息和相对位置。
                    bool bottom=AtBottom(Dp(55));Tuple<ChatRecord,int> anchor=bottom?null:TopAnchor();
                    Arrange();if(bottom)JumpTo(AutoScrollMinSize.Height);else Restore(anchor);Invalidate();
                });}
                catch(InvalidOperationException){if(bitmap!=null)bitmap.Dispose();}
            });
        }
        private int previousHeight;
        public event Action<ChatRecord> RetryRequested;
        public Func<ChatRecord,bool> CanCancelSend;
        public event Action<ChatRecord> CancelSendRequested;
        public Func<ChatRecord,int,bool> CanCancelFile;
        public event Action<ChatRecord,int> CancelFileRequested;
        public event Action<bool> AvatarClicked;
        public event Action<ChatRecord> RecordActivated;
        public event Action<ChatRecord> ForwardRequested;
        public event Action<ChatRecord,int> FileRequested;
        public event Action<ChatRecord[]> DeleteRequested;
        public event Action<ChatRecord,string> DeleteFileRequested;
        public event Action<ChatRecord[]> DeleteFilesRequested;
        public event Action SelectionChanged;
        public bool SelectionMode { get { return multiSelectMode; } }
        public int SelectionCount { get { return marked.Count; } }
        internal ChatRecord[] SelectedMessages { get { return records.Where(marked.Contains).ToArray(); } }
        internal bool HasSelectedReceivedFiles { get { return marked.Any(r=>r.HasReceivedAttachments); } }
        public int TextLength { get { return Text.Length; } }
        private readonly Action prepareContextMenu;
        public BubbleHistory()
        {
            TabStop = true; BackColor = Theme.Wallpaper;
            Font=Theme.Body; AccessibleRole = AccessibleRole.List; AccessibleName = "聊天记录";
            jump = new Tween(this, 180, 0);
            appearStep = delegate { if (IsDisposed) return false; Invalidate(); return Motion.Now - appearStart < 280; };
            longPress.Tick += delegate {
                ChatRecord record = pressedRecord; CancelLongPress();
                if (record == null || !Capture || multiSelectMode || DeleteRequested == null) return;
                int index = records.IndexOf(record); if (index < 0) return;
                selected = index; pressedAction = null; dragFilePath = null;
                textSelecting=false;textSelectionPending=false;
                MessageLayout layout=items[index].M.Layout;
                if(layout!=null&&layout.SourceText.Length>0&&!fileHits.Any(hit=>hit.Item1.Contains(dragStart))) {
                    textSelectionRecord=record;textSelectionAnchor=0;textSelectionActive=layout.SourceText.Length;floatingTextSelection=true;
                }
                longPressHandled=true;Capture=false;Invalidate();
                ShowMessagePopup(record,dragStart);
            };
            ContextMenuStrip menu = Theme.Menu();
            ToolStripItem copy = menu.Items.Add("复制消息", null, delegate { CopySelected(); });
            ((ToolStripMenuItem)copy).ShortcutKeyDisplayString = "Ctrl+C";
            ToolStripItem copyAll = menu.Items.Add("复制整条消息", null, delegate { ChatRecord record = SelectedRecord; if (record != null) CopyText(MessageText.NormalizeLineBreaks(record.Text)); });
            ToolStripItem full = menu.Items.Add("查看全文 / 选段复制", null, delegate { ShowFullText(); });
            ToolStripItem forward = menu.Items.Add("转发…", null, delegate { if (SelectedRecord != null && ForwardRequested != null) ForwardRequested(SelectedRecord); });
            ToolStripItem quote=menu.Items.Add("引用回复",null,delegate{if(SelectedRecord!=null&&QuoteRequested!=null)QuoteRequested(SelectedRecord);});
            ToolStripMenuItem selectMode = new ToolStripMenuItem("选择多条消息");
            selectMode.Click += delegate { if (multiSelectMode) EndSelection(); else BeginSelection(); };
            menu.Items.Add(selectMode);
            ToolStripMenuItem delete = new ToolStripMenuItem("删除这条消息");
            delete.Click += delegate { DeleteMarkedOrSelected(); };
            menu.Items.Add(delete);
            ToolStripItem deleteFiles=menu.Items.Add("删除所选本机文件",null,delegate {DeleteSelectedFiles();});deleteFiles.ForeColor=Theme.Danger;
            ToolStripSeparator fileGroup = new ToolStripSeparator(), retryGroup = new ToolStripSeparator();
            menu.Items.Add(fileGroup);
            ToolStripMenuItem open=new ToolStripMenuItem("打开文件"),openWith=new ToolStripMenuItem("打开方式…");
            menu.Items.Add(open);menu.Items.Add(openWith);
            open.Click+=delegate {if(open.Tag is string)OpenLocalFile(SelectedRecord,(string)open.Tag,false);};
            openWith.Click+=delegate {if(openWith.Tag is string)OpenLocalFile(SelectedRecord,(string)openWith.Tag,true);};
            ToolStripMenuItem folder = new ToolStripMenuItem("打开文件所在目录");
            folder.Click += delegate { if (folder.Tag is string) OpenLocalFile(SelectedRecord, (string)folder.Tag, false, true); };
            menu.Items.Add(folder);
            ToolStripMenuItem path = new ToolStripMenuItem("复制文件路径"); menu.Items.Add(path);
            path.Click += delegate { if (path.Tag is string[]) CopyText(String.Join(Environment.NewLine, (string[])path.Tag)); };
            menu.Items.Add(retryGroup);
            ToolStripItem retry=menu.Items.Add("重新发送（可能重复）",null,delegate {if(SelectedRecord!=null&&RetryRequested!=null)RetryRequested(SelectedRecord);});
            ToolStripItem cancelSend=menu.Items.Add("取消发送",null,delegate {if(SelectedRecord!=null&&CancelSendRequested!=null)CancelSendRequested(SelectedRecord);});
            ToolStripMenuItem cancelFile=new ToolStripMenuItem("取消此文件");menu.Items.Add(cancelFile);
            cancelFile.Click+=delegate {var target=cancelFile.Tag as Tuple<ChatRecord,int>;if(target!=null&&CancelFileRequested!=null)CancelFileRequested(target.Item1,target.Item2);};
            ToolStripMenuItem receiveAgain = new ToolStripMenuItem("重新接收"); menu.Items.Add(receiveAgain);
            receiveAgain.Click += delegate { var target = receiveAgain.Tag as Tuple<ChatRecord, int>; if (target != null && FileRequested != null) FileRequested(target.Item1, target.Item2); };
            ToolStripItem rejectFiles = menu.Items.Add("拒绝这批文件", null, delegate { if (SelectedRecord != null && RejectFilesRequested != null) RejectFilesRequested(SelectedRecord); }); rejectFiles.ForeColor = Theme.Danger;
            ToolStripMenuItem rejectFile=new ToolStripMenuItem("拒绝单个文件"){ForeColor=Theme.Danger};menu.Items.Add(rejectFile);
            ToolStripMenuItem deleteFile=new ToolStripMenuItem("删除本机文件");menu.Items.Add(deleteFile);
            deleteFile.Click+=delegate {var target=deleteFile.Tag as Tuple<ChatRecord,string>;if(target!=null&&DeleteFileRequested!=null)DeleteFileRequested(target.Item1,target.Item2);};
            popupCommands.Add("复制",copy);popupCommands.Add("转发",forward);popupCommands.Add("引用",quote);
            popupCommands.Add("删除",delete);popupCommands.Add("多选",selectMode);popupCommands.Add("文件操作",open);
            prepareContextMenu = delegate
            {
                ChatRecord record = SelectedRecord;
                // 未选中气泡时不弹出全是禁用项的空菜单。
                if (record == null) return;
                forward.Enabled = ForwardRequested != null;
                quote.Visible=!multiSelectMode&&!record.Deleted&&QuoteRequested!=null;
                full.Enabled = !String.IsNullOrEmpty(record.DisplayText());
                selectMode.Text = multiSelectMode ? "退出多选" : "选择多条消息";
                selectMode.Visible = delete.Visible = DeleteRequested != null;
                delete.Text = multiSelectMode ? "删除选中的 " + marked.Count + " 条消息" : "删除这条消息";
                delete.Enabled = !multiSelectMode || marked.Count > 0;
                deleteFiles.Visible=multiSelectMode&&DeleteFilesRequested!=null;
                deleteFiles.Enabled=marked.Count>0&&HasSelectedReceivedFiles;
                retry.Visible=RetryRequested!=null&&record.CanRetryManually;
                cancelSend.Visible=CancelSendRequested!=null&&CanCancelSend!=null&&!multiSelectMode&&record.Outgoing&&CanCancelSend(record);
                FileTransferState[] cancelable=(record.Transfers??new FileTransferState[0]).Where(file=>CanCancelFile!=null&&CanCancelFile(record,file.Id)).ToArray();
                cancelSend.Text=cancelable.Length>=2?"取消本条全部未完成文件":"取消发送";
                cancelFile.Visible=!multiSelectMode&&CancelFileRequested!=null&&cancelable.Length>0;
                foreach(ToolStripItem child in cancelFile.DropDownItems.Cast<ToolStripItem>().ToArray())child.Dispose();cancelFile.DropDownItems.Clear();
                cancelFile.Tag=cancelable.Length==1?Tuple.Create(record,cancelable[0].Id):null;
                if(cancelable.Length>1)foreach(FileTransferState file in cancelable){int id=file.Id;cancelFile.DropDownItems.Add(Protocol.Prefix(file.Name,48).Replace("&","&&"),null,delegate {CancelFileRequested(record,id);});}
                bool hasTextSel = !multiSelectMode && HasTextSelection && textSelectionRecord == record;
                copy.Text = hasTextSel ? "复制所选文字" : "复制消息";
                copy.Enabled = hasTextSel || !String.IsNullOrEmpty(record.Text);
                copyAll.Visible = hasTextSel && !String.IsNullOrEmpty(record.Text);
                string[] paths = record.GetLocalFiles().Concat((record.Transfers ?? new FileTransferState[0]).Select(file => file.LocalPath).Where(local => !String.IsNullOrEmpty(local))).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
                // 单选即时核验；多选仍按确认前的登记路径规划删除，不提前订正记录。
                if (!multiSelectMode) foreach (string local in paths)
                {
                    string fullPath = MainForm.NormalizeLocalPath(local); if (fullPath == null) continue;
                    if ((record.Transfers ?? new FileTransferState[0]).Any(file => String.Equals(MainForm.NormalizeLocalPath(file.LocalPath), fullPath, StringComparison.OrdinalIgnoreCase) && FileTransferState.ActiveStage(file.DisplayStatus()))) continue;
                    bool missing = !File.Exists(fullPath);
                    bool changed = missing ? missingPaths.Add(fullPath) : missingPaths.Remove(fullPath);
                    if (MissingFileDetected != null) MissingFileDetected(record, fullPath);
                    if (changed) NotifyLocalFilesChanged(new[] { fullPath });
                }
                paths = paths.Where(local => !IsMissing(local)).ToArray();
                path.Tag = paths;
                FileTransferState[] deleted = (record.Transfers ?? new FileTransferState[0]).Where(file => EffectiveStatus(record, file) == "本机文件已删除").ToArray();
                receiveAgain.Visible = !record.Outgoing && !multiSelectMode && FileRequested != null && record.PeerId != "browser-guests" && deleted.Length > 0;
                foreach (ToolStripItem child in receiveAgain.DropDownItems.Cast<ToolStripItem>().ToArray()) child.Dispose(); receiveAgain.DropDownItems.Clear();
                receiveAgain.Tag = deleted.Length == 1 ? Tuple.Create(record, deleted[0].Id) : null;
                if (receiveAgain.Available && deleted.Length > 1) foreach (FileTransferState file in deleted)
                {
                    int id = file.Id; receiveAgain.DropDownItems.Add(Protocol.Prefix(file.Name, 48).Replace("&", "&&"), null, delegate { FileRequested(record, id); });
                }
                rejectFiles.Visible = !record.Outgoing && !multiSelectMode && RejectFilesRequested != null && CanRejectFiles != null && CanRejectFiles(record);
                foreach(ToolStripItem child in rejectFile.DropDownItems.Cast<ToolStripItem>().ToArray())child.Dispose();rejectFile.DropDownItems.Clear();
                if(!multiSelectMode&&RejectFileRequested!=null&&CanRejectFile!=null)foreach(FileTransferState file in record.Transfers??new FileTransferState[0])if(CanRejectFile(record,file.Id)) {
                    int id=file.Id;ToolStripItem action=rejectFile.DropDownItems.Add(Protocol.Prefix(file.Name,48).Replace("&","&&"),null,delegate{if(CanRejectFile(record,id))RejectFileRequested(record,id);});action.ToolTipText=file.Name;
                }
                rejectFile.Visible=rejectFile.DropDownItems.Count>0;
                retryGroup.Visible = retry.Available || cancelSend.Available || cancelFile.Available || receiveAgain.Available || rejectFiles.Available || rejectFile.Available;
                deleteFile.Visible=DeleteFileRequested!=null&&!record.Outgoing&&!multiSelectMode&&paths.Length>0;
                foreach(ToolStripItem child in deleteFile.DropDownItems.Cast<ToolStripItem>().ToArray())child.Dispose();deleteFile.DropDownItems.Clear();
                deleteFile.Tag=paths.Length==1?Tuple.Create(record,paths[0]):null;
                if(deleteFile.Available&&paths.Length>1)foreach(string local in paths){string file=local;ToolStripItem action=deleteFile.DropDownItems.Add(Protocol.Prefix(Path.GetFileName(file),48).Replace("&","&&"),null,delegate{if(DeleteFileRequested!=null)DeleteFileRequested(record,file);});action.ToolTipText=file;}
                fileGroup.Visible = folder.Visible = path.Visible = open.Visible = openWith.Visible = paths.Length > 0; folder.Tag = null;
                foreach(ToolStripMenuItem action in new[]{open,openWith}){foreach(ToolStripItem child in action.DropDownItems.Cast<ToolStripItem>().ToArray())child.Dispose();action.DropDownItems.Clear();action.Tag=paths.Length==1?paths[0]:null;if(paths.Length>1)foreach(string local in paths){string file=local;bool choose=action==openWith;action.DropDownItems.Add(Protocol.Prefix(Path.GetFileName(file),48).Replace("&","&&"),null,delegate{OpenLocalFile(record,file,choose);});}}
                foreach (ToolStripItem item in folder.DropDownItems.Cast<ToolStripItem>().ToArray()) item.Dispose();
                folder.DropDownItems.Clear();
                if (paths.Length == 1) folder.Tag = paths[0];
                else foreach (string local in paths)
                {
                    string file = local, name = Path.GetFileName(file), caption = Protocol.Prefix(name, 48);
                    if(caption.Length<name.Length) caption += "…";
                    ToolStripItem item = folder.DropDownItems.Add(caption.Replace("&", "&&"), null, delegate { OpenLocalFile(record, file, false, true); }); item.ToolTipText = file;
                }
                Theme.StyleMenu(menu);
                menu.PerformLayout();
            };
            menu.Opening += delegate(object sender, System.ComponentModel.CancelEventArgs e)
            {
                if (SelectedRecord == null) { e.Cancel = true; return; }
                prepareContextMenu();
            };
            ContextMenuStrip = menu;
        }
        protected override void WndProc(ref Message message)
        {
            // WinForms 在 Opening 前按旧尺寸钳制坐标；必须先更新可见项，首次及跨消息弹出才不会用上一次的高度。
            if (message.Msg == 0x007B && prepareContextMenu != null) prepareContextMenu();
            base.WndProc(ref message);
        }
        private ChatRecord SelectedRecord { get { return selected >= 0 && selected < records.Count ? records[selected] : null; } }
        internal int MarkedCount { get { return marked.Count; } }
        internal bool HasTextSelection { get { return textSelectionRecord != null && textSelectionAnchor >= 0 && textSelectionActive >= 0 && textSelectionAnchor != textSelectionActive; } }
        internal string SelectedTextValue { get { return SelectedTextSubstring(); } }
        private void ClearTextSelection() { textSelectionRecord = null; textSelectionAnchor = textSelectionActive = -1; textSelecting = textSelectionPending = floatingTextSelection = false; textPressIndex = textPressOffset = draggingTextHandle = -1; CloseMessagePopup(); }
        internal MessageActionPopup FloatingMessageMenu { get { return messagePopup; } }
        private void CloseMessagePopup()
        {
            MessageActionPopup popup=messagePopup;messagePopup=null;
            if(popup!=null&&!popup.IsDisposed){popup.Close();if(!popup.IsDisposed)popup.Dispose();}
        }
        private void ShowMessagePopup(ChatRecord record,Point pressedAt)
        {
            if(record!=SelectedRecord||record.Deleted)return;
            CloseMessagePopup();prepareContextMenu();
            var actions=new List<MessageActionPopup.ActionItem>();
            var pressedFile=fileHits.FirstOrDefault(hit=>hit.Item2==record&&hit.Item1.Contains(pressedAt));
            FileTransferState file=pressedFile==null?null:(record.Transfers??new FileTransferState[0]).FirstOrDefault(item=>item.Id==pressedFile.Item3);
            foreach(string name in new[]{"复制","转发","引用","删除"}) {
                ToolStripItem command=popupCommands[name];
                if(!command.Available)continue;
                actions.Add(new MessageActionPopup.ActionItem {Text=name=="删除"?(file==null?"删除消息":"删除记录"):name,Glyph=name=="复制"?"copy":name=="转发"?"forward":name=="引用"?"quote":"trash",
                    Enabled=command.Enabled&&(name!="删除"||file==null||DeleteAttachmentRequested!=null),Danger=name=="删除",Invoke=delegate{
                        if(SelectedRecord!=record)return;
                        if(name=="删除"&&file!=null){if(DeleteAttachmentRequested!=null)DeleteAttachmentRequested(record,file.Id);}
                        else command.PerformClick();
                    }});
            }
            string[] localPaths=record.GetLocalFiles().Concat((record.Transfers??new FileTransferState[0]).Select(item=>item.LocalPath)).Where(path=>!String.IsNullOrEmpty(path)&&!IsMissing(path)).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
            string filePath=file==null?null:file.LocalPath;
            bool localFile=!record.Outgoing&&(file!=null?HasAvailableLocalFile(record,file):localPaths.Length>0);
            if(localFile&&(DeleteFilesRequested!=null||DeleteFileRequested!=null&&(file!=null||localPaths.Length==1)))actions.Add(new MessageActionPopup.ActionItem {
                Text="删除文件",Glyph="file-delete",Danger=true,Invoke=delegate{
                    if(SelectedRecord!=record)return;
                    if(file!=null&&DeleteFileRequested!=null)DeleteFileRequested(record,filePath);
                    else if(DeleteFilesRequested!=null)DeleteFilesRequested(new[]{record});
                    else if(localPaths.Length==1&&DeleteFileRequested!=null)DeleteFileRequested(record,localPaths[0]);
                }
            });
            ToolStripItem multiple=popupCommands["多选"];
            if(multiple.Available)actions.Add(new MessageActionPopup.ActionItem {Text="多选",Glyph="multi-select",Invoke=delegate{if(SelectedRecord==record)multiple.PerformClick();}});
            if(file!=null) {
                if(RejectFileRequested!=null&&CanRejectFile!=null&&CanRejectFile(record,file.Id))actions.Add(new MessageActionPopup.ActionItem {
                    Text="拒绝此文件",Glyph="cancel",Danger=true,Invoke=delegate{if(SelectedRecord==record&&CanRejectFile(record,file.Id))RejectFileRequested(record,file.Id);}
                });
            } else if(!record.Outgoing&&RejectFilesRequested!=null&&CanRejectFiles!=null&&CanRejectFiles(record))actions.Add(new MessageActionPopup.ActionItem {
                Text="拒绝这批",Glyph="cancel",Danger=true,Invoke=delegate{if(SelectedRecord==record&&CanRejectFiles(record))RejectFilesRequested(record);}
            });
            if(record.HasAttachments||record.GetLocalFiles().Length>0)actions.Add(new MessageActionPopup.ActionItem {
                Text="文件操作",Glyph="file",Invoke=delegate{if(SelectedRecord==record){prepareContextMenu();ContextMenuStrip.Show(this,pressedAt);}}
            });
            int index=records.IndexOf(record);
            Rectangle anchor=bounds[index];anchor.Offset(0,-ScrollOffset+Shift);
            anchor=Rectangle.Intersect(ClientRectangle,anchor);
            if(anchor.IsEmpty)return;
            var popup=new MessageActionPopup(actions,DpiScale);
            popup.Closed+=delegate(object sender,ToolStripDropDownClosedEventArgs args){
                if(messagePopup==popup)messagePopup=null;
                bool outside=args.CloseReason==ToolStripDropDownCloseReason.AppClicked||args.CloseReason==ToolStripDropDownCloseReason.AppFocusChange||args.CloseReason==ToolStripDropDownCloseReason.Keyboard;
                if(outside&&TextHandleAt(PointToClient(Cursor.Position))<0){ClearTextSelection();Invalidate();}
                // 原生 ToolStrip 在 Click 返回后还会完成隐藏和重挂窗口，不能在 Closed 中提前释放句柄。
                if(IsDisposed||!IsHandleCreated)popup.Dispose();
                else BeginInvoke((MethodInvoker)delegate{if(!popup.IsDisposed)popup.Dispose();});
            };
            messagePopup=popup;popup.ShowNear(this,anchor);
        }
        private string SelectedTextSubstring()
        {
            if (!HasTextSelection) return "";
            Measure m;
            if (!measures.TryGetValue(textSelectionRecord, out m) || m.Layout == null) return "";
            return m.Layout.Slice(textSelectionAnchor, textSelectionActive);
        }
        private void ClearMarked() { marked.Clear(); selectionAnchor = -1; }
        private void NotifySelection() { Invalidate(); if (SelectionChanged != null) SelectionChanged(); }
        public void BeginSelection()
        {
            ClearTextSelection(); multiSelectMode = true; ClearMarked(); selectionAnchor = selected;
            if (SelectedRecord != null) marked.Add(SelectedRecord); NotifySelection();
        }
        public void EndSelection() { multiSelectMode = false; ClearMarked(); NotifySelection(); }
        public void SelectAllMessages() { ClearTextSelection(); multiSelectMode = true; marked.Clear(); marked.UnionWith(records); NotifySelection(); }
        public void DeleteMarkedOrSelected()
        {
            ChatRecord[] values = multiSelectMode ? records.Where(marked.Contains).ToArray() : (SelectedRecord == null ? new ChatRecord[0] : new[] { SelectedRecord });
            if (values.Length > 0 && DeleteRequested != null) DeleteRequested(values);
        }
        internal void DeleteSelectedFiles()
        {
            if(multiSelectMode&&HasSelectedReceivedFiles&&DeleteFilesRequested!=null)DeleteFilesRequested(SelectedMessages);
        }
        public static void RevealFile(Control owner, string path)
        {
            MediaPreview.RevealFile(owner, path);
        }
        public void Clear() { CancelLongPress(); ClearTextSelection(); records.Clear(); bounds.Clear(); textLayouts.Clear(); items.Clear(); measures.Clear(); linkHits.Clear(); mediaHits.Clear(); fileHits.Clear(); stampHits.Clear(); retryHits.Clear(); avatarHits.Clear(); pressedAction=null; pressedAvatar=false; dragFilePath=null; Text = ""; AutoScrollMinSize = Size.Empty; selected = -1; EndSelection(); unseen = 0; appearFrom = 0; Invalidate(); }
        public bool HasDelivery(string state) { return records.Any(r => r.State == state); }
        // 自己发送后回到最新：近处平滑滚动，远处先贴近再滑行；逻辑位置立即落到底部。
        public void ScrollToLatest() { unseen = 0; SmoothTo(AutoScrollMinSize.Height); }
        internal bool RevealRecord(ChatRecord record)
        {
            int index=records.FindIndex(item=>item.PeerId==record.PeerId&&item.Packet==record.Packet&&item.Outgoing==record.Outgoing);
            if(index<0)return false;
            CancelLongPress();EndSelection();selected=index;appearFrom=0;
            Rectangle target=bounds[index];
            JumpTo(target.Top-Math.Max(Dp(12),(ClientSize.Height-Math.Min(target.Height,ClientSize.Height-Dp(24)))/2));
            Focus();Invalidate();return true;
        }
        // 批量载入：只排版一次，打开会话或搜索几百条记录不再逐条重排。
        public void SetRecords(IEnumerable<ChatRecord> values) { SetRecords(values, highlightText); }
        public void SetRecords(IEnumerable<ChatRecord> values, string highlight)
        {
            CancelLongPress(); ClearTextSelection();
            records.Clear(); records.AddRange(values); highlightText = MessageText.NormalizeLineBreaks(highlight);
            Trim(); selected = -1; EndSelection(); unseen = 0; appearFrom = 0; pressedAction = null; dragFilePath = null;
            UpdateText(); Arrange(); JumpTo(AutoScrollMinSize.Height); Invalidate();
        }
        private void Trim()
        {
            int characters = records.Sum(r => (r.Text ?? "").Length);
            bool changed = false;
            while (records.Count > RecordLimit || (records.Count > 1 && characters > CharacterLimit)) { characters -= (records[0].Text ?? "").Length; changed |= marked.Remove(records[0]); records.RemoveAt(0); selected--; selectionAnchor--; }
            if(changed) NotifySelection();
        }
        private void UpdateText() { Text = String.Join("\n", records.Select(r => r.Sender + "  " + r.Text)); }
        private bool AtBottom(int tolerance) { return -AutoScrollPosition.Y + ClientSize.Height >= AutoScrollMinSize.Height - tolerance; }
        // 浏览旧消息时以视口顶部的记录为锚：上方重排、裁剪旧记录都不会让正在阅读的内容跳动。
        private Tuple<ChatRecord,int> TopAnchor()
        {
            int top = -AutoScrollPosition.Y;
            for (int i = 0; i < bounds.Count; i++) if (bounds[i].Bottom > top) return Tuple.Create(records[i], bounds[i].Y - top);
            return null;
        }
        private void Restore(Tuple<ChatRecord,int> anchor)
        {
            if (anchor == null) return;
            int index = records.IndexOf(anchor.Item1); if (index < 0 || index >= bounds.Count) return;
            OffsetScroll(bounds[index].Y - anchor.Item2 - (-AutoScrollPosition.Y));
        }
        private int ScreenY(int index) { return index >= 0 && index < bounds.Count ? bounds[index].Y - ScrollOffset + Shift : 0; }
        public override bool Busy { get { return base.Busy || appearFrom != 0; } }
        private int Shift { get { if (appearFrom == 0) return 0; double t = Motion.Progress(appearStart, 280); if (t >= 1) { appearFrom = 0; return 0; } return (int)Math.Round(appearFrom * (1 - Motion.EaseOut(t))); } }
        public void Append(ChatRecord record)
        {
            bool bottom = records.Count == 0 || AtBottom(Dp(70));
            Tuple<ChatRecord,int> anchor = bottom ? null : TopAnchor();
            int before = records.Count > 0 ? ScreenY(records.Count - 1) : 0; ChatRecord last = records.Count > 0 ? records[records.Count - 1] : null;
            records.Add(record); Trim(); UpdateText(); Arrange();
            if (bottom)
            {
                JumpTo(AutoScrollMinSize.Height);
                int index = last == null ? -1 : records.IndexOf(last);
                if (index >= 0 && Motion.Enabled && IsHandleCreated && Visible)
                {
                    int moved = before - (bounds[index].Y - ScrollOffset);
                    if (moved > 0 && moved < ClientSize.Height * 2) { appearFrom = moved; appearStart = Motion.Now; Motion.Run(appearStep); }
                }
            }
            else { Restore(anchor); if (!record.Outgoing) unseen++; UpdateJump(); }
            Invalidate();
        }
        public void Delivery(ChatRecord record)
        {
            Deliveries(new[]{record});
        }
        internal void Deliveries(IEnumerable<ChatRecord> updates)
        {
            bool changed=false;
            foreach(ChatRecord record in updates) {
                ChatRecord current = records.FirstOrDefault(r => r.PeerId == record.PeerId && r.Packet == record.Packet && r.Outgoing == record.Outgoing);
                if (current == null) continue;
                current.State = record.State; current.LocalFiles = record.LocalFiles; current.Transfers = record.Transfers;
                current.Text=record.Text;current.HasAttachments=record.HasAttachments;current.AttachmentNames=record.AttachmentNames;current.DeletedAttachmentIds=record.DeletedAttachmentIds;
                changed=true;
            }
            if(!changed)return;
            bool bottom = AtBottom(Dp(55)); Tuple<ChatRecord,int> anchor = bottom ? null : TopAnchor();
            Arrange(); if (bottom) JumpTo(AutoScrollMinSize.Height); else Restore(anchor); Invalidate();
        }
        public void RemoveRecords(IEnumerable<ChatRecord> values)
        {
            ChatRecord[] remove = values.ToArray();
            Func<ChatRecord, bool> deleting = r => remove.Any(v => v.PeerId == r.PeerId && v.Packet == r.Packet && v.Outgoing == r.Outgoing);
            if (!records.Any(deleting)) return;
            bool bottom = AtBottom(Dp(55)); Tuple<ChatRecord, int> anchor = bottom ? null : TopAnchor();
            if(anchor != null && deleting(anchor.Item1)) {
                int next = records.FindIndex(records.IndexOf(anchor.Item1), r => !deleting(r));
                anchor = next < 0 ? null : Tuple.Create(records[next], bounds[next].Y + AutoScrollPosition.Y);
            }
            records.RemoveAll(r => deleting(r)); if (textSelectionRecord != null && deleting(textSelectionRecord)) ClearTextSelection(); selected = -1; appearFrom = 0; pressedAction = null; dragFilePath = null; UpdateText(); Arrange(); EndSelection();
            if (bottom) JumpTo(AutoScrollMinSize.Height); else Restore(anchor); Invalidate();
        }
        protected override void OnResize(EventArgs e)
        {
            bool bottom = previousHeight == 0 || -AutoScrollPosition.Y + previousHeight >= AutoScrollMinSize.Height - Dp(55);
            Tuple<ChatRecord,int> anchor = bottom ? null : TopAnchor();
            base.OnResize(e); Arrange(true); previousHeight = ClientSize.Height;
            if (bottom) JumpTo(AutoScrollMinSize.Height); else Restore(anchor); Invalidate();
        }
        private const TextFormatFlags Tight = TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine;
        private int PadX { get { return Dp(11); } }
        private int PadTop { get { return Dp(7); } }
        private int PadBottom { get { return Dp(7); } }
        private int AvatarSize { get { return Dp(54); } }
        private int FileRow { get { return Dp(52); } }
        private int Caption { get { return Dp(20); } }
        private int stampHeight, stampDpi;
        private int StampHeight { get { if (stampDpi != DeviceDpi || stampHeight == 0) { stampDpi = DeviceDpi; stampHeight = TextRenderer.MeasureText("08:00", Theme.Small, Size.Empty, Tight).Height; } return stampHeight; } }
        private static string StampTime(ChatRecord r) { return r.Time == default(DateTime) ? "" : r.Time.ToString("HH:mm"); }
        private int StampWidth(ChatRecord r)
        {
            string label = StatusLabel(r), time = StampTime(r); bool glyph = StatusGlyph(r).Length > 0;
            // 拖动边框时每帧都要重排全部消息；时间与状态文字只有少数几种，按字体与 DPI 缓存宽度，避免逐条重复测量。
            if (!ReferenceEquals(stampFont, Theme.Small) || stampWidthDpi != DeviceDpi) { stampWidths.Clear(); stampFont = Theme.Small; stampWidthDpi = DeviceDpi; }
            string key = label + "\u0001" + time + (glyph ? "\u0001g" : "");
            int width; if (stampWidths.TryGetValue(key, out width)) return width;
            if (label.Length > 0)
                width = (time.Length > 0 ? TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width + Dp(7) : 0) + Dp(10) + TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight).Width;
            else width = TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width + (glyph ? Dp(19) : 0);
            if (stampWidths.Count >= 4096) stampWidths.Clear();
            stampWidths[key] = width; return width;
        }
        private readonly Dictionary<string, int> stampWidths = new Dictionary<string, int>();
        private Font stampFont;
        private int stampWidthDpi;
        private static string StatusLabel(ChatRecord r) { return r.Outgoing && (r.State ?? "").Contains("取消") ? "已取消发送" : ""; }
        // 状态图标只表达本机能确认的事实：时钟=等待 ACK，单勾=对方程序已收到（不是已读），红色感叹号=未确认送达。
        private static string StatusGlyph(ChatRecord r)
        {
            if (!r.Outgoing) return "";
            string state = r.State ?? "";
            if (StatusLabel(r).Length > 0) return "canceled";
            if (r.CanRetryManually || state.Contains("失败")) return "error";
            if (state == "等待确认") return "clock";
            if (state.Contains("送达")) return "check";
            return "";
        }
        private static string StateDescription(ChatRecord r)
        {
            string state = r.State ?? "";
            if (!r.Outgoing) return state;
            if (state == "等待确认") return "等待对方确认";
            if (state.Contains("送达") && !state.Contains("未确认")) return state + "（对方程序已收到，不代表已读）";
            return state;
        }
        private static bool Failed(ChatRecord r) { return r.CanRetryManually; }
        private bool CardMedia(ChatRecord record, FileTransferState file) { return HasAvailableLocalFile(record, file) && MediaPreview.Supported(file.LocalPath); }
        private static bool Continues(ChatRecord previous, ChatRecord next)
        {
            if (previous.Outgoing != next.Outgoing || (!next.Outgoing && previous.Sender != next.Sender)) return false;
            double minutes = (next.Time - previous.Time).TotalMinutes; return minutes > -1 && minutes < 5;
        }
        private static string DateLabel(DateTime time)
        {
            DateTime today = DateTime.Today;
            if (time.Date == today) return "今天";
            if (time.Date == today.AddDays(-1)) return "昨天";
            return time.Year == today.Year ? time.ToString("M月d日") : time.ToString("yyyy年M月d日");
        }
        private Measure MeasureRecord(ChatRecord r, int maxBubble)
        {
            string display = DisplayText(r);
            bool cards = r.Transfers != null && r.Transfers.Length > 0;
            string[] media = cards ? new string[0] : r.GetLocalFiles().Where(path => !IsMissing(path) && MediaPreview.Supported(path)).ToArray();
            string[] paths=cards?r.Transfers.Select(f=>CardMedia(r,f)?f.LocalPath:null).ToArray():media;
            int stamp = StampWidth(r);
            string contentKey = display + "\u0001" + Font.Name + Font.Size + Font.Style + Font.Unit + "\u0001" + highlightText + "\u0001" + r.State + "\u0001" + stamp + "\u0001" + String.Join("|",paths.Select(p=>{Bitmap image;return p==null?"f":p+(previews.TryGetValue(p,out image)&&image!=null?image.Size.ToString():"pending");})) + "\u0001" + DeviceDpi;
            if (cards) contentKey += "\u0001" + String.Join("|", r.Transfers.Select(file => EffectiveStatus(r, file) + ":" + HasAvailableLocalFile(r, file)));
            contentKey+="\u0001"+r.ReplyPacket+"/"+r.ReplyOutgoing+"/"+r.ReplySender+"/"+r.ReplyPreview;
            string key = contentKey + "\u0001" + maxBubble;
            Measure m; if (measures.TryGetValue(r, out m) && m.Key == key) return m;
            MessageLayout previous = m != null && m.ContentKey == contentKey ? m.Layout : null;
            m = new Measure { Key = key, ContentKey = contentKey, TextMax = Math.Max(Dp(40), maxBubble - PadX * 2) };
            m.Solo=r.ReplyPacket==0&&display.Length==0&&paths.Length==1&&paths[0]!=null;
            m.ReplyHeight=r.ReplyPacket>0?Theme.Small.Height*2+Dp(16):0;
            int inset=m.Solo?Dp(3):PadX;
            m.Media=paths.Select(p=>p==null?Size.Empty:MediaSize(p,maxBubble-inset*2,m.Solo)).ToArray();
            if (display.Length > 0)
            {
                m.Layout = previous == null ? new MessageLayout(display, Font, m.TextMax, highlightText) : previous.Reflow(m.TextMax);
                m.TextSize = new Size(m.Layout.Width, m.Layout.Height);
            }
            int content = Math.Max(m.TextSize.Width, stamp);
            if(cards&&r.Transfers.Any(f=>!CardMedia(r,f)))content=Math.Max(content,Dp(240));
            foreach(Size size in m.Media)content=Math.Max(content,size.Width);
            if(m.ReplyHeight>0)content=Math.Max(content,Dp(220));
            if(m.Solo){m.ContentWidth=m.Media[0].Width;m.Width=m.ContentWidth+inset*2;m.Height=m.Media[0].Height+inset*2;return m;}
            m.ContentWidth = Math.Min(Math.Max(content, Dp(24)), m.TextMax);
            int height = PadTop + m.TextSize.Height+m.ReplyHeight;
            if (cards) height += (display.Length > 0 ? Dp(6) : Dp(1)) + m.Media.Sum(size => size.IsEmpty ? FileRow : size.Height + Caption + Dp(4)) + Dp(4) * (r.Transfers.Length - 1);
            if(cards&&r.Transfers.Length>1)height+=Dp(20);
            if (media.Length > 0) height += (display.Length > 0 ? Dp(6) : Dp(1)) + m.Media.Sum(size=>size.Height) + Dp(6) * (media.Length - 1);
            // 时间独占底部一行，短数字、单行链接也能清楚区分正文与状态。
            height += Dp(4) + StampHeight;
            m.Height = height + PadBottom; m.Width = m.ContentWidth + PadX * 2;
            return m;
        }
        private Size MediaSize(string path,int available,bool solo)
        {
            Bitmap bitmap;int width=1600,height=900;
            if(!MediaPreview.Video(path)&&previews.TryGetValue(path,out bitmap)&&bitmap!=null){width=bitmap.Width;height=bitmap.Height;}
            int maxWidth=Math.Min(Dp(solo?288:260),available),maxHeight=Dp(solo?320:240);
            double scale=Math.Min(DpiScale,Math.Min((double)maxWidth/width,(double)maxHeight/height));
            return new Size(Math.Max(Math.Min(Dp(solo?148:120),maxWidth),(int)Math.Round(width*scale)),Math.Max(Dp(solo?100:76),(int)Math.Round(height*scale)));
        }
        private Size PillSize(string text, Font font) { Size size = TextRenderer.MeasureText(text, font, Size.Empty, Tight); return new Size(size.Width + Dp(20), size.Height + Dp(8)); }
        private void Arrange(bool resizing = false)
        {
            if (ClientSize.Width < 50) return;
            int width = ClientSize.Width, side = Dp(14), tail = Dp(7);
            int avatarGutter = peerIdentity == null ? 0 : AvatarSize + Dp(8);
            int maxBubble = Math.Max(Dp(120), Math.Min(Dp(540), (int)((width - side * 2 - tail) * .78)));
            if (avatarGutter > 0) maxBubble = Math.Min(maxBubble, Math.Max(Dp(40) + PadX * 2, width - side * 2 - tail - avatarGutter));
            bounds.Clear(); textLayouts.Clear(); items.Clear();
            Dictionary<ChatRecord,Measure> next = new Dictionary<ChatRecord,Measure>();
            int y = Dp(10); DateTime day = DateTime.MinValue;
            for (int i = 0; i < records.Count; i++)
            {
                ChatRecord r = records[i]; Item item = new Item();
                // 时间为空（旧记录或导入数据）时不画“0001年”日期胶囊，也不显示 00:00。
                bool newDay = r.Time != default(DateTime) && (i == 0 || r.Time.Date != day);
                if (newDay)
                {
                    item.DateLabel = DateLabel(r.Time); day = r.Time.Date; if (i > 0) y += Dp(10);
                    Size pill = PillSize(item.DateLabel, Theme.Small); item.DateBounds = new Rectangle((width - pill.Width) / 2, y, pill.Width, pill.Height); y += pill.Height + Dp(10);
                }
                else y += i > 0 && Continues(records[i - 1], r) ? Dp(3) : Dp(10);
                item.First = i == 0 || item.DateLabel != null || !Continues(records[i - 1], r);
                Measure m;
                if(!resizing || arrangedBubbleWidth!=maxBubble || !measures.TryGetValue(r,out m))m=MeasureRecord(r,maxBubble);
                next[r] = m; item.M = m;
                int rowHeight = Math.Max(m.Height, avatarGutter > 0 ? AvatarSize : 0);
                bounds.Add(new Rectangle(r.Outgoing ? width - side - tail - avatarGutter - m.Width : side + tail + avatarGutter, y + rowHeight - m.Height, m.Width, m.Height));
                textLayouts.Add(m.Layout); items.Add(item); y += rowHeight;
            }
            for (int i = 0; i < items.Count; i++) items[i].Last = i == items.Count - 1 || !items[i + 1].First;
            if (textSelectionRecord != null)
            {
                Measure selectedMeasure;
                if (!next.TryGetValue(textSelectionRecord, out selectedMeasure) || selectedMeasure.Layout == null || selectedMeasure.Layout.SourceText.Length == 0) ClearTextSelection();
                else
                {
                    textSelectionAnchor = Math.Max(0, Math.Min(selectedMeasure.Layout.SourceText.Length, textSelectionAnchor));
                    textSelectionActive = Math.Max(0, Math.Min(selectedMeasure.Layout.SourceText.Length, textSelectionActive));
                }
            }
            measures = next; arrangedBubbleWidth=maxBubble;
            if (preparations.Length > 0)
            {
                int bubbleWidth = Math.Min(maxBubble, Dp(292));
                int bubbleHeight = Math.Max(Dp(64), Font.Height + Theme.Small.Height + Dp(22));
                firstPreparation = new Rectangle(width - side - tail - avatarGutter - bubbleWidth, y + Dp(8), bubbleWidth, bubbleHeight);
                y += (bubbleHeight + Dp(8)) * preparations.Length;
            }
            y += Dp(14);
            // 内容不足一屏时贴底显示，与聊天输入区相邻。
            int pad = Math.Max(0, ClientSize.Height - y);
            if (preparations.Length > 0) firstPreparation.Offset(0, pad);
            if (pad > 0) for (int i = 0; i < bounds.Count; i++) { Rectangle r = bounds[i]; r.Offset(0, pad); bounds[i] = r; if (items[i].DateLabel != null) { Rectangle d = items[i].DateBounds; d.Offset(0, pad); items[i].DateBounds = d; } }
            AutoScrollMinSize = new Size(0, y + pad); UpdateJump();
        }
        // 尾角与主体使用同一轮廓，选中描边不会在接缝处穿过气泡。
        internal static GraphicsPath BubblePath(Rectangle body, int radius, int tail, bool outgoing) { return BubbleShape(body, radius, radius, radius, tail, outgoing); }
        // 远离尾角一侧固定大圆角；尾角一侧按组内位置使用小圆角，组尾画出向外弯的尾巴。
        internal static GraphicsPath BubbleShape(RectangleF body, float radius, float joinTop, float joinBottom, float tail, bool outgoing)
        {
            float w = body.Width, h = body.Height; GraphicsPath path = new GraphicsPath();
            Corner(path, 0, 0, Math.Min(radius, h / 2), 180);
            Corner(path, w, 0, Math.Min(joinTop, h / 2), 270);
            if (tail > 0)
            {
                float rise = Math.Min(h - Math.Min(joinTop, h / 2), tail * 2.4F);
                path.AddLine(w, Math.Min(joinTop, h / 2), w, h - rise);
                path.AddBezier(w, h - rise, w, h - rise * .32F, w + tail * .42F, h - tail * .06F, w + tail, h);
                path.AddLine(w + tail, h, w - 1, h);
            }
            else Corner(path, w, h, Math.Min(joinBottom, h / 2), 0);
            Corner(path, 0, h, Math.Min(radius, h / 2), 90);
            path.CloseFigure();
            using (Matrix transform = outgoing ? new Matrix(1, 0, 0, 1, body.X, body.Y) : new Matrix(-1, 0, 0, 1, body.Right, body.Y)) path.Transform(transform);
            return path;
        }
        private static void Corner(GraphicsPath path, float x, float y, float r, float start)
        {
            if (r < .5F) { path.AddLine(x, y, x, y); return; }
            float d = r * 2, left = start == 180 || start == 90 ? x : x - d, top = start == 180 || start == 270 ? y : y - d;
            path.AddArc(left, top, d, d, start, 90);
        }
        private GraphicsPath Shape(int index, Rectangle body)
        {
            Item item = index < items.Count ? items[index] : null; float big = Dp(Theme.BubbleRadius), small = Dp(6);
            if (item == null) return BubblePath(body, Dp(Theme.BubbleRadius), Dp(7), records[index].Outgoing);
            return BubbleShape(body, big, item.First ? big : small, small, item.Last ? Dp(7) : 0, records[index].Outgoing);
        }
        protected override void OnPaintBackground(PaintEventArgs e) { }
        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            ChatWallpaper.Draw(g, ClientRectangle, wallpaperPattern, wallpaperImage, DpiScale, ModernWindow.IsResizing(this));
            mediaHits.Clear(); linkHits.Clear(); fileHits.Clear(); stampHits.Clear(); retryHits.Clear(); avatarHits.Clear();preparationCancelHits.Clear();replyHits.Clear();
            g.SmoothingMode = SmoothingMode.AntiAlias; g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;
            int dy = -ScrollOffset + Shift, first = FirstVisible(-dy - Math.Max(Dp(48), AvatarSize));
            for (int i = first; i < records.Count && i < bounds.Count; i++)
            {
                Item item = items[i];
                if (item.DateLabel != null) { Rectangle date = item.DateBounds; date.Offset(0, dy); if (date.Top > ClientSize.Height) break; if (date.Bottom >= 0) DrawPill(g, date, item.DateLabel, 255); }
                Rectangle r = bounds[i]; r.Offset(0, dy);
                if (Math.Min(r.Top, peerIdentity == null ? r.Top : r.Bottom - AvatarSize) > ClientSize.Height) break; if (r.Bottom < -Dp(4)) continue;
                DrawMessage(g, i, r, item);
                if (peerIdentity != null)DrawPortrait(g,r,records[i].Outgoing);
            }
            if (preparations.Length > 0 && firstPreparation.Width > 0) DrawPreparations(g, dy);
            DrawFloatingDate(g, dy);
            DrawTextHandles(g);
            DrawJump(g);
            DrawScrollbar(g);
        }
        private void DrawPortrait(Graphics graphics,Rectangle bubble,bool outgoing) {
            int size=AvatarSize,halo=Theme.AvatarHalo(size),left=outgoing?ClientSize.Width-Dp(14)-size:Dp(14);
            Bitmap portrait=Theme.CachedAvatar(size,outgoing?ownIdentity:peerIdentity,false,outgoing?ownAvatar:peerAvatar);
            graphics.DrawImageUnscaled(portrait,left-halo,bubble.Bottom-size-halo);
            avatarHits.Add(Tuple.Create(new Rectangle(left,bubble.Bottom-size,size,size),outgoing));
        }
        private void DrawPreparations(Graphics graphics, int offset)
        {
            Rectangle card = firstPreparation;
            card.Offset(0, offset);
            foreach (Preparation entry in preparations)
            {
                if (card.Top > ClientSize.Height) break;
                if (card.Bottom > 0)
                {
                    if(peerIdentity!=null)DrawPortrait(graphics,card,true);
                    using (GraphicsPath path = BubblePath(card, Dp(Theme.BubbleRadius), Dp(7), true))
                    using (var fill = new SolidBrush(Theme.Outgoing)) graphics.FillPath(fill, path);
                    int size = Dp(38);
                    var badge = new Rectangle(card.Left + Dp(12), card.Top + (card.Height - size) / 2, size, size);
                    Theme.DrawFileBadge(graphics, badge, entry.Name);
                    int left = badge.Right + Dp(10), width = Math.Max(1, card.Right - left - Dp(entry.Cancel == null ? 10 : 82));
                    if (entry.Cancel != null)
                    {
                        var cancel = new Rectangle(card.Right - Dp(78), card.Top, Dp(68), card.Height);
                        TextRenderer.DrawText(graphics, entry.ActionText??"取消发送", Theme.Small, cancel, Theme.OnPrimaryContainer, Tight | TextFormatFlags.VerticalCenter | TextFormatFlags.HorizontalCenter);
                        preparationCancelHits.Add(Tuple.Create(cancel, entry.Cancel));
                    }
                    var flags = Tight | TextFormatFlags.EndEllipsis | TextFormatFlags.VerticalCenter;
                    int textTop = card.Top + (card.Height - Font.Height - Theme.Small.Height - Dp(4)) / 2;
                    TextRenderer.DrawText(graphics, entry.Title, Font, new Rectangle(left, textTop, width, Font.Height), Theme.Ink, flags);
                    TextRenderer.DrawText(graphics, entry.Status, Theme.Small, new Rectangle(left, textTop + Font.Height + Dp(4), width, Theme.Small.Height), Theme.OutgoingMeta, flags);
                }
                card.Offset(0, card.Height + Dp(8));
            }
        }
        private int FirstVisible(int top)
        {
            int low = 0, high = bounds.Count - 1, answer = bounds.Count;
            while (low <= high) { int middle = (low + high) / 2; if (bounds[middle].Bottom >= top) { answer = middle; high = middle - 1; } else low = middle + 1; }
            // 日期胶囊位于气泡上方，向前多取一条以免顶部胶囊被跳过。
            return Math.Max(0, answer - 1);
        }
        private void DrawPill(Graphics g, Rectangle bounds, string text, int alpha)
        {
            Color fill = Theme.ServiceFill;
            using (GraphicsPath path = Theme.RoundedF(bounds, bounds.Height / 2F)) using (SolidBrush b = new SolidBrush(Color.FromArgb(fill.A * alpha / 255, fill))) g.FillPath(b, path);
            if (alpha >= 255) TextRenderer.DrawText(g, text, Theme.Small, bounds, Color.White, TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | Tight);
            else using (SolidBrush ink = new SolidBrush(Color.FromArgb(alpha, Color.White))) using (StringFormat format = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center }) g.DrawString(text, Theme.Small, ink, bounds, format);
        }
        // 滚动时顶部浮出当前日期，停下约一秒后淡出。
        private void DrawFloatingDate(Graphics g, int dy)
        {
            double idle = Motion.Now - scrolledAt; if (idle > 1300 || MaxScroll <= 0 || bounds.Count == 0) return;
            int index = FirstVisible(Dp(8) - dy); if (index < bounds.Count - 1 && bounds[index].Bottom + dy < Dp(8)) index++;
            if (index >= records.Count) return;
            string label = DateLabel(records[index].Time);
            for (int i = Math.Max(0, index - 1); i <= Math.Min(items.Count - 1, index + 1); i++)
                if (items[i].DateLabel == label) { Rectangle own = items[i].DateBounds; own.Offset(0, dy); if (own.Top > -own.Height && own.Top < Dp(40)) return; }
            Size size = PillSize(label, Theme.Small); Rectangle pill = new Rectangle((ClientSize.Width - size.Width) / 2, Dp(8), size.Width, size.Height);
            int alpha = idle < 1000 ? 255 : (int)(255 * (1 - (idle - 1000) / 300)); if (alpha <= 0) return;
            DrawPill(g, pill, label, alpha);
        }
        private void DrawMessage(Graphics g, int i, Rectangle r, Item item)
        {
            ChatRecord record = records[i]; Measure m = item.M; bool outgoing = record.Outgoing;
            bool checkedMessage = marked.Contains(record);
            bool textSelectedHere = !multiSelectMode && HasTextSelection && textSelectionRecord == record;
            if ((!multiSelectMode && i == selected && Focused && !textSelectedHere) || checkedMessage) using (SolidBrush band = new SolidBrush(Color.FromArgb(Theme.Dark ? 58 : 38, Theme.Blue))) {
                int height=peerIdentity==null?r.Height:Math.Max(r.Height,AvatarSize);g.FillRectangle(band,0,r.Bottom-height-Dp(2),ClientSize.Width,height+Dp(4));
            }
            using (GraphicsPath path = Shape(i, r))
            {
                using (GraphicsPath shadow = (GraphicsPath)path.Clone()) using (Matrix down = new Matrix(1, 0, 0, 1, 0, Math.Max(1, Dp(1))))
                { shadow.Transform(down); using (SolidBrush b = new SolidBrush(Color.FromArgb(Theme.Dark ? 70 : 26, Theme.Dark ? Color.Black : Theme.Blend(Color.Black, Theme.Blue, .7F)))) g.FillPath(b, shadow); }
                using (SolidBrush b = new SolidBrush(outgoing ? Theme.Outgoing : Theme.Surface)) g.FillPath(b, path);
                if (checkedMessage) using (Pen border = new Pen(Theme.Blue, Dp(2))) g.DrawPath(border, path);
            }
            Point origin = new Point(r.X + (m.Solo?Dp(3):PadX), r.Y + (m.Solo?Dp(3):PadTop));
            if(m.ReplyHeight>0) {
                Rectangle reply=new Rectangle(origin.X,origin.Y,m.ContentWidth,m.ReplyHeight-Dp(6));
                using(var replyBrush=new SolidBrush(Theme.Blend(Theme.Blue,outgoing?Theme.Outgoing:Theme.Surface,.08F)))g.FillRectangle(replyBrush,reply);
                using(var line=new SolidBrush(Theme.Blue))g.FillRectangle(line,new Rectangle(reply.X,reply.Y,Dp(3),reply.Height));
                var flags=Tight|TextFormatFlags.EndEllipsis|TextFormatFlags.SingleLine;
                TextRenderer.DrawText(g,record.ReplySender??"引用消息",Theme.Small,new Rectangle(reply.X+Dp(9),reply.Y+Dp(3),Math.Max(1,reply.Width-Dp(14)),Theme.Small.Height),Theme.Ink,flags);
                TextRenderer.DrawText(g,record.ReplyPreview??"原消息未在本机历史中",Theme.Small,new Rectangle(reply.X+Dp(9),reply.Y+Theme.Small.Height+Dp(4),Math.Max(1,reply.Width-Dp(14)),Theme.Small.Height),Theme.Ink,flags);
                replyHits.Add(Tuple.Create(reply,record));origin.Y+=m.ReplyHeight;
            }
            if (m.Layout != null) m.Layout.Draw(g, origin, Font, linkHits, textSelectedHere ? textSelectionAnchor : -1, textSelectedHere ? textSelectionActive : -1);
            int y = origin.Y + m.TextSize.Height + (m.Solo?0:m.TextSize.Height > 0 ? Dp(6) : Dp(1));
            Color meta = outgoing ? Theme.OutgoingMeta : Theme.Muted, back = outgoing ? Theme.Outgoing : Theme.Surface;
            if(record.Transfers!=null&&record.Transfers.Length>1){
                double total=record.Transfers.Sum(f=>(double)Math.Max(1,f.Size)),done=record.Transfers.Sum(f=>(double)Math.Max(1,f.Size)*EffectivePercent(record,f)/100.0);
                int saved=record.Transfers.Count(f=>EffectiveStatus(record,f)=="已保存"||EffectiveStatus(record,f)=="对方已校验保存");
                TextRenderer.DrawText(g,"总进度 "+(int)(done*100/total)+"% · 已保存 "+saved+" / "+record.Transfers.Length,Theme.Small,new Rectangle(origin.X,y,m.ContentWidth,Dp(20)),meta,Tight|TextFormatFlags.EndEllipsis);y+=Dp(20);
            }
            if (record.Transfers != null && record.Transfers.Length > 0)
                for(int fileIndex=0;fileIndex<record.Transfers.Length;fileIndex++)
                {
                    FileTransferState file=record.Transfers[fileIndex];Size size=m.Media[fileIndex];
                    Rectangle area = new Rectangle(origin.X, y, size.IsEmpty?m.ContentWidth:size.Width, size.IsEmpty?FileRow:size.Height+(m.Solo?0:Caption+Dp(4)));
                    if (CardMedia(record,file)) DrawMediaCard(g, area, record, file, meta,m.Solo,item);
                    else DrawFileCard(g, area, record, file, meta, back);
                    fileHits.Add(Tuple.Create(area, record, file.Id)); y = area.Bottom + Dp(4);
                }
            else
            {
                string[] media = record.GetLocalFiles().Where(path => !IsMissing(path) && MediaPreview.Supported(path)).ToArray();
                for(int mediaIndex=0;mediaIndex<media.Length;mediaIndex++){Rectangle preview=new Rectangle(new Point(origin.X,y),m.Media[mediaIndex]);DrawPreview(g,preview,media[mediaIndex],null,m.Solo?item:null,outgoing);y=preview.Bottom+Dp(6);}
            }
            int stampWidth = Math.Min(StampWidth(record), m.ContentWidth), stampHeight = StampHeight;
            Rectangle stamp = new Rectangle(r.Right - PadX - stampWidth, r.Bottom - PadBottom - stampHeight, stampWidth, stampHeight);
            if(m.Solo) {
                stampWidth=Math.Min(stampWidth,m.ContentWidth-Dp(26));stamp=new Rectangle(r.Right-Dp(16)-stampWidth,r.Bottom-Dp(11)-stampHeight,stampWidth,stampHeight);
                using(GraphicsPath pill=Theme.RoundedF(Rectangle.Inflate(stamp,Dp(7),Dp(2)),Dp(10)))using(SolidBrush shade=new SolidBrush(Color.FromArgb(115,Color.Black)))g.FillPath(shade,pill);
            }
            DrawStamp(g, stamp, record, m.Solo?Color.White:meta,m.Solo);
            stampHits.Add(Tuple.Create(stamp, record));
            if (outgoing && Failed(record))
            {
                int size = Dp(20); Rectangle badge = new Rectangle(r.X - Dp(10) - size, r.Bottom - size - Dp(2), size, size);
                Theme.Glyph(g, "error", badge, Theme.Danger); retryHits.Add(Tuple.Create(Rectangle.Inflate(badge, Dp(3), Dp(3)), i));
            }
        }
        private void DrawStamp(Graphics g, Rectangle stamp, ChatRecord record, Color meta,bool onScrim=false)
        {
            string glyph = StatusGlyph(record), time = StampTime(record);
            Color dangerColor=onScrim?Color.FromArgb(255,110,110):Theme.Danger;
            string label = StatusLabel(record);
            if (label.Length > 0)
            {
                int labelWidth = TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight).Width;
                int timeWidth = time.Length > 0 ? TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width : 0;
                int timeGap = timeWidth > 0 ? Dp(7) : 0;
                // 极窄的历史窗口先保留取消状态；所有文字和红点限制在底部状态区内。
                int prefixWidth = timeWidth > 0 && timeWidth + timeGap + Dp(10) + labelWidth <= stamp.Width ? timeWidth + timeGap : 0;
                GraphicsState clip = g.Save(); g.SetClip(stamp, CombineMode.Intersect);
                try
                {
                    if (prefixWidth > 0) TextRenderer.DrawText(g, time, Theme.Small, new Rectangle(stamp.X, stamp.Y, timeWidth, stamp.Height), meta, Tight | TextFormatFlags.VerticalCenter);
                    int dot = Dp(6), left = stamp.X + prefixWidth;
                    using (SolidBrush danger = new SolidBrush(dangerColor)) g.FillEllipse(danger, left, stamp.Y + (stamp.Height - dot) / 2, dot, dot);
                    TextRenderer.DrawText(g, label, Theme.Small, new Rectangle(left + Dp(10), stamp.Y, Math.Max(0, stamp.Right - left - Dp(10)), stamp.Height), dangerColor, Tight | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
                }
                finally { g.Restore(clip); }
                return;
            }
            int iconSize = Dp(15), textWidth = stamp.Width - (glyph.Length > 0 ? Dp(19) : 0);
            TextRenderer.DrawText(g, time, Theme.Small, new Rectangle(stamp.X, stamp.Y, textWidth, stamp.Height), meta, Tight | TextFormatFlags.VerticalCenter);
            if (glyph.Length == 0) return;
            Rectangle icon = new Rectangle(stamp.Right - iconSize, stamp.Y + (stamp.Height - iconSize) / 2, iconSize, iconSize);
            if (glyph == "error") Theme.Glyph(g, "error", icon, dangerColor);
            else Theme.Glyph(g, glyph, icon, glyph == "check"&&!onScrim ? (Theme.Dark ? Theme.Blend(Color.White, Theme.Blue, .55F) : Theme.Blue) : meta);
        }
        internal static string FileProgressLabel(FileTransferState file)
        {
            return FileProgressLabel(file, file.DisplayStatus() ?? "等待接收", file.DisplayPercent);
        }
        internal string FileProgressLabel(ChatRecord record, FileTransferState file) { return FileProgressLabel(file, EffectiveStatus(record, file), EffectivePercent(record, file)); }
        private static string FileProgressLabel(FileTransferState file, string state, int percent)
        {
            string prefix = FileTransferState.ShowsPercent(state, percent) ? percent + "% · " : "";
            if (FileTransferState.MovingBytes(state) && file.BytesPerSecond > 0) return prefix + Theme.SizeText((long)file.BytesPerSecond) + "/s · " + state;
            return prefix + state + " · " + Theme.SizeText(file.Size);
        }
        private static bool Receivable(ChatRecord record, FileTransferState file) { string status = file.DisplayStatus() ?? ""; return !record.Outgoing && String.IsNullOrEmpty(file.LocalPath) && (status.StartsWith("待接收") || status.Contains("重试") || status.Contains("续传") || status.Contains("点击接收")); }
        private void DrawFileCard(Graphics g, Rectangle area, ChatRecord record, FileTransferState file, Color meta, Color back)
        {
            int circle = Dp(44); Rectangle icon = new Rectangle(area.X, area.Y + (area.Height - circle) / 2, circle, circle);
            string status = EffectiveStatus(record, file);
            bool active = FileTransferState.ActiveStage(status), ended = status == "本机文件已删除" || record.Outgoing && status == "文件已删除或不可用" || !active && !Receivable(record, file) && !HasAvailableLocalFile(record, file) && !record.Outgoing;
            string glyph = active ? (record.Outgoing ? "arrow-up" : "close") : Receivable(record, file) ? "download" : null;
            Theme.DrawFilePage(g, icon, file.Name, ended, active ? file.DisplayPercent : -1, glyph);
            int left = icon.Right + Dp(10), width = Math.Max(Dp(20), area.Right - left);
            Rectangle name = new Rectangle(left, area.Y + Dp(7), width, Dp(20));
            if (highlightText.Length > 0)
            {
                GraphicsState clip = g.Save(); g.SetClip(name, CombineMode.Intersect);
                FileHighlight cached=fileHighlights.GetValue(file,key=>new FileHighlight());
                if(cached.Layout==null||cached.Name!=file.Name||cached.Query!=highlightText||cached.Font!=Theme.Section||cached.Dpi!=g.DpiX) {
                    cached.Name=file.Name;cached.Query=highlightText;cached.Font=Theme.Section;cached.Dpi=g.DpiX;
                    cached.Layout=new MessageLayout(file.Name,Theme.Section,Int32.MaxValue/2,highlightText);
                }
                fileLabelLinks.Clear();cached.Layout.Draw(g,name.Location,Theme.Section,fileLabelLinks);g.Restore(clip);
            }
            else TextRenderer.DrawText(g, file.Name, Theme.Section, name, Theme.Ink, TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
            string label = FileProgressLabel(record,file);
            TextRenderer.DrawText(g, label, Theme.Small, new Rectangle(left, area.Y + Dp(28), width, Dp(18)), meta, TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
        }
        private void DrawMediaCard(Graphics g, Rectangle area, ChatRecord record, FileTransferState file, Color meta,bool solo,Item item)
        {
            Rectangle preview = new Rectangle(area.X, area.Y, area.Width, area.Height-(solo?0:Caption+Dp(4)));
            DrawPreview(g, preview, file.LocalPath, FileTransferState.ActiveStage(file.DisplayStatus()) ? file : null,solo?item:null,record.Outgoing);
            string label = FileProgressLabel(record,file);
            Size labelSize = TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight);
            Rectangle pill=new Rectangle(preview.X+Dp(6),preview.Y+Dp(6),Math.Min(labelSize.Width+Dp(14),preview.Width-Dp(12)),labelSize.Height+Dp(4));
            using(GraphicsPath shape=Theme.RoundedF(pill,Dp(10)))using(SolidBrush shade=new SolidBrush(Color.FromArgb(115,Color.Black)))g.FillPath(shade,shape);
            TextRenderer.DrawText(g,label,Theme.Small,Rectangle.Inflate(pill,-Dp(7),0),Color.White,TextFormatFlags.EndEllipsis|Tight|TextFormatFlags.VerticalCenter);
            if(!solo)TextRenderer.DrawText(g,file.Name,Theme.Small,new Rectangle(area.X,preview.Bottom+Dp(4),area.Width,Caption),meta,TextFormatFlags.EndEllipsis|Tight|TextFormatFlags.VerticalCenter);
        }
        // 预览按“铺满裁切”显示并圆角；系统缩略图异步生成，未就绪时显示占位而不阻塞绘制。
        private void DrawPreview(Graphics g, Rectangle preview, string path, FileTransferState progress,Item solo,bool outgoing)
        {
            using (GraphicsPath shape = solo==null?Theme.RoundedF(preview, Dp(10)):BubbleShape(preview,Dp(12),Dp(solo.First?12:4),Dp(4),0,outgoing))
            {
                using (SolidBrush background = new SolidBrush(Theme.Blend(Theme.Ink, Theme.Surface, Theme.Dark ? .12F : .06F))) g.FillPath(background, shape);
                Bitmap bitmap;
                if (previews.TryGetValue(path, out bitmap) && bitmap != null)
                {
                    double ratio = Math.Max((double)preview.Width / bitmap.Width, (double)preview.Height / bitmap.Height);
                    int w = (int)Math.Ceiling(bitmap.Width * ratio), h = (int)Math.Ceiling(bitmap.Height * ratio);
                    GraphicsState state = g.Save(); g.SetClip(shape, CombineMode.Intersect); g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                    g.DrawImage(bitmap, new Rectangle(preview.X + (preview.Width - w) / 2, preview.Y + (preview.Height - h) / 2, w, h)); g.Restore(state);
                }
                else
                {
                    if (!previews.ContainsKey(path)) LoadPreview(path);
                    int icon = Dp(34); Theme.Glyph(g, MediaPreview.Video(path) ? "play" : "image", new Rectangle(preview.X + (preview.Width - icon) / 2, preview.Y + (preview.Height - icon) / 2 - Dp(8), icon, icon), Theme.Muted);
                    TextRenderer.DrawText(g, previews.ContainsKey(path) ? "预览不可用" : "正在生成预览", Theme.Small, new Rectangle(preview.X, preview.Y + preview.Height / 2 + Dp(16), preview.Width, Dp(18)), Theme.Muted, TextFormatFlags.HorizontalCenter | Tight);
                }
                using(Pen rim=new Pen(Color.FromArgb(Theme.Dark?36:20,Theme.Dark?Color.White:Color.Black),Math.Max(1,DpiScale)))g.DrawPath(rim,shape);
            }
            int button = Dp(46); Rectangle center = new Rectangle(preview.X + (preview.Width - button) / 2, preview.Y + (preview.Height - button) / 2, button, button);
            if (progress != null)
            {
                using (SolidBrush shade = new SolidBrush(Color.FromArgb(120, 0, 0, 0))) g.FillEllipse(shade, center);
                RectangleF ring = RectangleF.Inflate(center, -Dp(5), -Dp(5));
                using (Pen track = new Pen(Color.FromArgb(80, Color.White), 2.4F * DpiScale)) g.DrawEllipse(track, ring);
                using (Pen done = new Pen(Color.White, 2.4F * DpiScale) { StartCap = LineCap.Round, EndCap = LineCap.Round }) g.DrawArc(done, ring, -90, 360F * Math.Max(2, progress.DisplayPercent) / 100F);
            }
            else if (MediaPreview.Video(path) && previews.ContainsKey(path) && previews[path] != null)
            {
                using (SolidBrush shade = new SolidBrush(Color.FromArgb(120, 0, 0, 0))) g.FillEllipse(shade, center);
                Theme.Glyph(g, "play", Rectangle.Inflate(center, -Dp(13), -Dp(13)), Color.White);
            }
            mediaHits.Add(Tuple.Create(preview, path));
        }
        private Rectangle JumpBounds() { int size = Dp(42); return new Rectangle(ClientSize.Width - size - Dp(18), ClientSize.Height - size - Dp(14), size, size); }
        private void UpdateJump() { jump.Set(MaxScroll - ScrollOffset > Math.Max(Dp(120), ClientSize.Height / 2) ? 1 : 0); }
        private void DrawJump(Graphics g)
        {
            double v = jump.Value; if (v <= .01) return;
            Rectangle bounds = JumpBounds(); float grow = (float)(.75 + .25 * v);
            RectangleF circle = new RectangleF(bounds.X + bounds.Width * (1 - grow) / 2, bounds.Y + bounds.Height * (1 - grow) / 2 + (float)((1 - v) * Dp(10)), bounds.Width * grow, bounds.Height * grow);
            int alpha = (int)(255 * v);
            using (SolidBrush shadow = new SolidBrush(Color.FromArgb(alpha * 40 / 255, Color.Black))) g.FillEllipse(shadow, circle.X, circle.Y + Dp(1.5), circle.Width, circle.Height);
            using (SolidBrush fill = new SolidBrush(Color.FromArgb(alpha, Theme.Surface))) g.FillEllipse(fill, circle);
            Theme.Glyph(g, "arrow-down", RectangleF.Inflate(circle, -circle.Width * .26F, -circle.Height * .26F), Color.FromArgb(alpha, Theme.Muted));
            if (unseen > 0)
            {
                string count = unseen > 99 ? "99+" : unseen.ToString();
                SizeF text = g.MeasureString(count, Theme.Small); float width = Math.Max(Dp(20), text.Width + Dp(6));
                RectangleF badge = new RectangleF(circle.X + (circle.Width - width) / 2, circle.Y - Dp(10), width, Dp(20));
                using (GraphicsPath pill = Theme.RoundedF(badge, badge.Height / 2)) using (SolidBrush b = new SolidBrush(Color.FromArgb(alpha, Theme.Blue))) g.FillPath(b, pill);
                using (SolidBrush ink = new SolidBrush(Color.FromArgb(alpha, Color.White))) using (StringFormat format = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center }) g.DrawString(count, Theme.Small, ink, badge, format);
            }
        }
        private bool JumpVisible { get { return jump.Target > 0; } }
        protected override void OnScrollChanged()
        {
            CancelLongPress();CloseMessagePopup();
            scrolledAt = Motion.Now; if (MaxScroll - ScrollOffset < Dp(24)) unseen = 0;
            UpdateJump(); Invalidate();
        }
        private string DisplayText(ChatRecord record)
        {
            string text=MessageText.NormalizeLineBreaks(record.DisplayText()), preview=MessageText.Preview(text);
            if(highlightText.Length==0||preview.IndexOf(highlightText,StringComparison.OrdinalIgnoreCase)>=0)return preview;
            int index=text.IndexOf(highlightText,StringComparison.OrdinalIgnoreCase);if(index<0)return preview;
            // 命中摘要之外时展示上下文，搜索结果不应只剩一条看不见关键词的气泡。
            int start=Math.Max(0,index-60);if(start>0&&Char.IsLowSurrogate(text[start]))start--;
            int end=Math.Min(text.Length,index+Math.Max(highlightText.Length,180));if(end<text.Length&&Char.IsHighSurrogate(text[end-1]))end--;
            return (start>0?"… ":"")+text.Substring(start,end-start)+(end<text.Length?" …":"");
        }
        private int HitBubble(Point client)
        {
            Point point = new Point(client.X, client.Y + ScrollOffset - Shift);
            for (int i = FirstVisible(point.Y - Dp(40)); i < bounds.Count; i++)
            {
                if (bounds[i].Top > point.Y + Dp(4)) break;
                if (!Rectangle.Inflate(bounds[i], Dp(8), Dp(2)).Contains(point)) continue;
                using (GraphicsPath path = Shape(i, bounds[i])) if (path.IsVisible(point)) return i;
            }
            return -1;
        }
        private void SelectMessage(int hit, MouseButtons button, Keys modifiers)
        {
            if (hit < 0) { if (!multiSelectMode) selected = -1; return; }
            int previous = selected; selected = hit;
            if (button == MouseButtons.Right) { if (multiSelectMode && !marked.Contains(records[hit])) { marked.Clear(); marked.Add(records[hit]); selectionAnchor = hit; } NotifySelection(); return; }
            if (button != MouseButtons.Left) return;
            if ((modifiers & (Keys.Control | Keys.Shift)) != 0 && !multiSelectMode)
            {
                multiSelectMode = true;
                if (previous >= 0) { marked.Add(records[previous]); selectionAnchor = previous; }
            }
            if (multiSelectMode)
            {
                if ((modifiers & Keys.Shift) != 0 && selectionAnchor >= 0) {
                    marked.Clear(); for(int i = Math.Min(selectionAnchor, hit); i <= Math.Max(selectionAnchor, hit); i++) marked.Add(records[i]);
                }
                else { if(!marked.Add(records[hit])) marked.Remove(records[hit]); selectionAnchor = hit; }
            }
            else selectionAnchor = hit;
            NotifySelection();
        }
        private Point TextOrigin(int index) { return new Point(bounds[index].X + PadX, bounds[index].Y - ScrollOffset + Shift + PadTop+items[index].M.ReplyHeight); }
        private Rectangle TextArea(int index)
        {
            if (index < 0 || index >= items.Count || index >= bounds.Count) return Rectangle.Empty;
            Measure m = items[index].M;
            if (m == null || m.Layout == null || m.TextSize.Height <= 0) return Rectangle.Empty;
            Point origin = TextOrigin(index);
            return new Rectangle(origin.X, origin.Y, Math.Max(m.TextSize.Width, m.ContentWidth), m.TextSize.Height);
        }
        private bool OverTextArea(int index, Point client)
        {
            Rectangle area = TextArea(index);
            return !area.IsEmpty && Rectangle.Inflate(area, Dp(2), Dp(2)).Contains(client)
                && !fileHits.Any(h => h.Item1.Contains(client))
                && !mediaHits.Any(h => h.Item1.Contains(client))
                && !stampHits.Any(h => h.Item1.Contains(client));
        }
        private int HitTextBubble(Point client)
        {
            int hit = HitBubble(client);
            return hit >= 0 && OverTextArea(hit, client) ? hit : -1;
        }
        private int HitTestRecord(int index, Point client)
        {
            if (index < 0 || index >= items.Count || index >= bounds.Count) return 0;
            Measure m = items[index].M;
            if (m == null || m.Layout == null) return 0;
            Point origin = TextOrigin(index);
            return m.Layout.HitTest(new Point(client.X - origin.X, client.Y - origin.Y));
        }
        private Rectangle TextHandleCaret(int end)
        {
            if(!floatingTextSelection||!HasTextSelection)return Rectangle.Empty;
            int index=records.IndexOf(textSelectionRecord);if(index<0)return Rectangle.Empty;
            MessageLayout layout=items[index].M.Layout;if(layout==null)return Rectangle.Empty;
            int offset=end==0?Math.Min(textSelectionAnchor,textSelectionActive):Math.Max(textSelectionAnchor,textSelectionActive);
            Rectangle caret=layout.CaretBounds(offset,end!=0);caret.Offset(TextOrigin(index));return caret;
        }
        private Rectangle TextHandleBounds(int end)
        {
            Rectangle caret=TextHandleCaret(end);if(caret.IsEmpty)return Rectangle.Empty;
            return new Rectangle(caret.Left-Dp(7),caret.Bottom,Dp(14),Dp(14));
        }
        private int TextHandleAt(Point point)
        {
            for(int end=0;end<2;end++) {
                Rectangle bounds=TextHandleBounds(end);
                if(!bounds.IsEmpty&&Rectangle.Inflate(bounds,Dp(4),Dp(4)).Contains(point))return end;
            }
            return -1;
        }
        private void DrawTextHandles(Graphics graphics)
        {
            if(!floatingTextSelection||!HasTextSelection)return;
            using(SolidBrush brush=new SolidBrush(Theme.Blue))foreach(int end in new[]{0,1}) {
                Rectangle caret=TextHandleCaret(end),handle=TextHandleBounds(end);
                if(caret.IsEmpty||!ClientRectangle.IntersectsWith(handle))continue;
                graphics.FillRectangle(brush,new Rectangle(caret.Left,caret.Top,Dp(2),caret.Height+Dp(7)));
                graphics.FillEllipse(brush,handle);
            }
        }
        protected override void OnMouseDown(MouseEventArgs e)
        {
            CancelLongPress();longPressHandled=false;
            base.OnMouseDown(e); Focus();
            int handle=TextHandleAt(e.Location);
            if(e.Button==MouseButtons.Left&&handle>=0) {
                CloseMessagePopup();
                int start=Math.Min(textSelectionAnchor,textSelectionActive),end=Math.Max(textSelectionAnchor,textSelectionActive);
                textSelectionAnchor=start;textSelectionActive=end;draggingTextHandle=handle;
                textPressIndex=records.IndexOf(textSelectionRecord);pressedAction=null;dragFilePath=null;Capture=true;return;
            }
            CloseMessagePopup();
            if (ScrollbarMouseDown(e)) return;
            var reply=replyHits.FirstOrDefault(item=>item.Item1.Contains(e.Location));
            if(reply!=null&&e.Button==MouseButtons.Left&&ReplyLocationRequested!=null){ReplyLocationRequested(reply.Item2);return;}
            pressedAction=null;pressedAvatar=false;dragFilePath=null;fileDragStarted=false;textSelecting=false;textSelectionPending=false;textPressIndex=-1;textPressOffset=-1;
            var preparationCancel = preparations.Length == 0 ? null : preparationCancelHits.FirstOrDefault(entry => entry.Item1.Contains(e.Location));
            if (preparationCancel != null && e.Button == MouseButtons.Left)
            {
                ClearTextSelection();dragStart=e.Location;pressedAction=preparationCancel.Item2;Capture=true;return;
            }
            if (JumpVisible && JumpBounds().Contains(e.Location)) { ClearTextSelection(); if (e.Button == MouseButtons.Left) ScrollToLatest(); return; }
            var avatar = avatarHits.FirstOrDefault(item => item.Item1.Contains(e.Location));
            if (avatar != null && e.Button == MouseButtons.Left && AvatarClicked != null)
            {
                ClearTextSelection(); dragStart = e.Location; pressedAvatar = true; Capture = true;
                pressedAction = delegate { AvatarClicked(avatar.Item2); };
                return;
            }
            int activate=HitBubble(e.Location);
            if(RecordActivated!=null&&activate>=0&&e.Button==MouseButtons.Left&&!multiSelectMode)
            {
                ClearTextSelection(); ChatRecord target=records[activate];selected=activate;dragStart=e.Location;Capture=true;
                pressedAction=delegate {RecordActivated(target);};Invalidate();return;
            }
            var retry = retryHits.FirstOrDefault(item => item.Item1.Contains(e.Location));
            if (retry != null && !multiSelectMode && ModifierKeys == Keys.None) { ClearTextSelection(); selected = retry.Item2; Invalidate(); prepareContextMenu(); ContextMenuStrip.Show(this, e.Location); return; }
            int hit = HitBubble(e.Location);
            // 在已有文字选区的同一气泡内右键弹出菜单时保留选区，方便直接「复制所选文字」。
            if (!(e.Button == MouseButtons.Right && hit >= 0 && HasTextSelection && textSelectionRecord == records[hit])) ClearTextSelection();
            SelectMessage(hit, e.Button, ModifierKeys);
            Invalidate();
            if(e.Button!=MouseButtons.Left || multiSelectMode)return;
            dragStart=e.Location;
            if (hit >= 0 && DeleteRequested != null) { pressedRecord = records[hit]; Capture = true; longPress.Start(); }
            var link=linkHits.FirstOrDefault(item=>item.Item1.Contains(e.Location));
            bool onText = hit >= 0 && RecordActivated == null && OverTextArea(hit, e.Location);
            if (onText)
            {
                textSelectionPending = true; textPressIndex = hit; textPressOffset = HitTestRecord(hit, e.Location); Capture = true;
            }
            if(link!=null){pressedAction=delegate{MessageLinks.Open(this,link.Item2);};Capture=true;return;}
            if (onText) return;
            var fileHit=fileHits.FirstOrDefault(item=>item.Item1.Contains(e.Location));
            if(fileHit!=null) {
                FileTransferState file=fileHit.Item2.Transfers.FirstOrDefault(f=>f.Id==fileHit.Item3);if(file==null)return;
                dragFilePath=ValidDragPath(file.LocalPath);
                pressedAction=delegate {
                    if(!String.IsNullOrEmpty(file.LocalPath))
                    {
                        if (!fileHit.Item2.Outgoing && IsMissing(file.LocalPath) && FileRequested != null) FileRequested(fileHit.Item2, fileHit.Item3);
                        else OpenLocalFile(fileHit.Item2,file.LocalPath,false);
                    }
                    else if(!fileHit.Item2.Outgoing&&FileRequested!=null)FileRequested(fileHit.Item2,fileHit.Item3);
                };
            } else {
                var media=mediaHits.FirstOrDefault(item=>item.Item1.Contains(e.Location));
                if(media!=null){dragFilePath=ValidDragPath(media.Item2);ChatRecord record=SelectedRecord;pressedAction=delegate{OpenLocalFile(record,media.Item2,false);};}
                else if(SelectedRecord!=null&&SelectedRecord.GetLocalFiles().Length==1)dragFilePath=ValidDragPath(SelectedRecord.GetLocalFiles()[0]);
            }
            if(pressedAction!=null||dragFilePath!=null)Capture=true;
        }
        protected override void OnMouseUp(MouseEventArgs e)
        {
            CancelLongPress();
            base.OnMouseUp(e);
            if (ScrollbarMouseUp(e)) return;
            if (e.Button != MouseButtons.Left) return;
            if(longPressHandled){longPressHandled=false;pressedAction=null;dragFilePath=null;Capture=false;return;}
            if(draggingTextHandle>=0) {
                draggingTextHandle=-1;Capture=false;Invalidate();
                if(HasTextSelection)ShowMessagePopup(textSelectionRecord,e.Location);
                return;
            }
            if (textSelecting)
            {
                if (textPressIndex >= 0 && textPressIndex < records.Count) textSelectionActive = HitTestRecord(textPressIndex, e.Location);
                textSelecting = false; textSelectionPending = false; pressedAction = null; Capture = false;
                if (textSelectionAnchor == textSelectionActive) ClearTextSelection();
                Invalidate();
                return;
            }
            textSelectionPending = false; textPressIndex = -1; textPressOffset = -1;
            Action action=pressedAction;
            bool avatarClick=pressedAvatar;
            bool click=!fileDragStarted&&!MovedPastDragThreshold(e.Location);
            pressedAction=null;pressedAvatar=false;dragFilePath=null;fileDragStarted=false;Capture=false;
            if(click&&(!multiSelectMode||avatarClick)&&action!=null)action();
        }
        private void CancelLongPress() { longPress.Stop(); pressedRecord = null; }
        protected override void OnMouseCaptureChanged(EventArgs e) { base.OnMouseCaptureChanged(e); if (!Capture) { CancelLongPress(); textSelecting = false; textSelectionPending = false; draggingTextHandle = -1; pressedAction = null; pressedAvatar = false; } }
        private static string ValidDragPath(string path) { return !String.IsNullOrEmpty(path)&&Path.IsPathRooted(path)&&File.Exists(path)?Path.GetFullPath(path):null; }
        private bool MovedPastDragThreshold(Point point) { Size size=SystemInformation.DragSize;return !new Rectangle(dragStart.X-size.Width/2,dragStart.Y-size.Height/2,size.Width,size.Height).Contains(point); }
        internal static DataObject FileDragData(string path) {
            string valid=ValidDragPath(path);return valid==null?null:new DataObject(DataFormats.FileDrop,new[]{valid});
        }
        private void ShowFullText()
        {
            ChatRecord record = SelectedRecord;
            if (record != null && !String.IsNullOrEmpty(record.DisplayText()))
                using (MessageTextDialog dialog = new MessageTextDialog(record.DisplayText())) dialog.ShowDialog(FindForm());
        }
        protected override void OnMouseDoubleClick(MouseEventArgs e)
        {
            base.OnMouseDoubleClick(e);
            if (!multiSelectMode && e.Button == MouseButtons.Left && !InScrollbar(e.Location) && !(JumpVisible && JumpBounds().Contains(e.Location)) && !avatarHits.Any(h => h.Item1.Contains(e.Location)) && !mediaHits.Any(h => h.Item1.Contains(e.Location)) && !fileHits.Any(h => h.Item1.Contains(e.Location))) { ClearTextSelection(); ShowFullText(); }
        }
        protected override void OnMouseMove(MouseEventArgs e) {
            base.OnMouseMove(e);
            if(e.Button==MouseButtons.Left&&draggingTextHandle>=0&&textPressIndex>=0) {
                int offset=HitTestRecord(textPressIndex,new Point(e.X,e.Y-Dp(8)));
                if(draggingTextHandle==0)textSelectionAnchor=offset;else textSelectionActive=offset;
                Invalidate();Cursor=Cursors.IBeam;return;
            }
            if (pressedRecord != null && MovedPastDragThreshold(e.Location)) CancelLongPress();
            if (ScrollbarMouseMove(e) && e.Button == MouseButtons.Left && dragFilePath == null && !textSelecting && !textSelectionPending) { Cursor = Cursors.Default; return; }
            if (e.Button == MouseButtons.Left && (textSelecting || (textSelectionPending && MovedPastDragThreshold(e.Location))) && textPressIndex >= 0 && textPressIndex < records.Count)
            {
                if (!textSelecting)
                {
                    textSelecting = true; textSelectionPending = false; pressedAction = null; CancelLongPress();
                    textSelectionRecord = records[textPressIndex]; textSelectionAnchor = textPressOffset;
                }
                if (e.Location.Y < Dp(8)) SmoothBy(-Dp(24));
                else if (e.Location.Y > ClientSize.Height - Dp(8)) SmoothBy(Dp(24));
                int nextOffset = HitTestRecord(textPressIndex, e.Location);
                if (nextOffset != textSelectionActive) { textSelectionActive = nextOffset; Invalidate(); }
                Cursor = Cursors.IBeam;
                return;
            }
            bool hand = preparationCancelHits.Any(hit=>hit.Item1.Contains(e.Location))||(RecordActivated!=null&&HitBubble(e.Location)>=0)||linkHits.Any(h=>h.Item1.Contains(e.Location))||fileHits.Any(h=>h.Item1.Contains(e.Location))||mediaHits.Any(h=>h.Item1.Contains(e.Location))||retryHits.Any(h=>h.Item1.Contains(e.Location))||(AvatarClicked!=null&&avatarHits.Any(h=>h.Item1.Contains(e.Location)))||(JumpVisible&&JumpBounds().Contains(e.Location));
            bool textHover = !hand && !multiSelectMode && RecordActivated == null && HitTextBubble(e.Location) >= 0;
            Cursor = hand ? Cursors.Hand : textHover ? Cursors.IBeam : Cursors.Default;
            var stamp = stampHits.FirstOrDefault(h => h.Item1.Contains(e.Location));
            string tip = stamp == null ? null : stamp.Item2.Time.ToString("yyyy-MM-dd HH:mm:ss") + (String.IsNullOrEmpty(stamp.Item2.State) ? "" : " · " + StateDescription(stamp.Item2));
            var media=mediaHits.FirstOrDefault(h=>h.Item1.Contains(e.Location));
            if(media!=null)tip=Path.GetFileName(media.Item2)+(tip==null?"":"\n"+tip);
            var fileHit=fileHits.FirstOrDefault(h=>h.Item1.Contains(e.Location));
            if(fileHit!=null&&media!=null){FileTransferState file=fileHit.Item2.Transfers.FirstOrDefault(f=>f.Id==fileHit.Item3);if(file!=null)tip=(tip??file.Name)+"\n"+FileProgressLabel(fileHit.Item2,file)+(FileTransferState.MovingBytes(file.DisplayStatus())&&file.BytesPerSecond>0?" · "+Theme.SizeText(file.Size):"");}
            if (tip != tipText) { tipText = tip; tips.SetToolTip(this, tip); }
            if(e.Button==MouseButtons.Left&&dragFilePath!=null&&!fileDragStarted&&MovedPastDragThreshold(e.Location)) {
                DataObject data=FileDragData(dragFilePath);fileDragStarted=true;pressedAction=null;Capture=false;
                try { IsDraggingFile=true;if(data!=null)DoDragDrop(data,DragDropEffects.Copy); }
                finally { IsDraggingFile=false;dragFilePath=null; }
            }
        }
        protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); Invalidate(); }
        protected override void OnLostFocus(EventArgs e) { CancelLongPress(); base.OnLostFocus(e); Invalidate(); }
        protected override void OnFontChanged(EventArgs e) { base.OnFontChanged(e);if(records!=null&&bounds!=null&&textLayouts!=null){Arrange();Invalidate();} }
        protected override void OnKeyDown(KeyEventArgs e)
        {
            if(e.Control&&e.KeyCode==Keys.A&&floatingTextSelection&&HasTextSelection) {
                MessageLayout layout=items[records.IndexOf(textSelectionRecord)].M.Layout;
                textSelectionAnchor=0;textSelectionActive=layout.SourceText.Length;Invalidate();e.Handled=e.SuppressKeyPress=true;return;
            }
            if(e.KeyCode == Keys.Escape && HasTextSelection) { ClearTextSelection(); Invalidate(); e.Handled = e.SuppressKeyPress = true; return; }
            if(e.KeyCode == Keys.Escape && multiSelectMode) { EndSelection(); e.Handled = e.SuppressKeyPress = true; return; }
            if(e.Control && e.KeyCode == Keys.A && DeleteRequested != null) { SelectAllMessages(); e.Handled = e.SuppressKeyPress = true; return; }
            if(e.KeyCode == Keys.Delete && DeleteRequested != null) { DeleteMarkedOrSelected(); e.Handled = e.SuppressKeyPress = true; return; }
            if (e.Control && e.KeyCode == Keys.C) { CopySelected(); e.Handled = true; }
            if (e.KeyCode == Keys.Enter) { ShowFullText(); e.Handled = true; }
            if (e.KeyCode == Keys.End) { ScrollToLatest(); e.Handled = true; }
            if (e.KeyCode == Keys.Home) { SmoothTo(0); e.Handled = true; }
            if (e.KeyCode == Keys.Down) { SmoothBy(Dp(64)); e.Handled = true; }
            if (e.KeyCode == Keys.Up) { SmoothBy(-Dp(64)); e.Handled = true; }
            base.OnKeyDown(e);
        }
        private void CopySelected()
        {
            if(multiSelectMode) CopyText(MessageText.NormalizeLineBreaks(String.Join(Environment.NewLine, records.Where(marked.Contains).Select(r => r.Text))));
            else if (HasTextSelection) CopyText(SelectedTextSubstring());
            else { ChatRecord record = SelectedRecord; if (record != null) CopyText(MessageText.NormalizeLineBreaks(record.Text)); }
        }
        private static void CopyText(string text)
        {
            if (String.IsNullOrEmpty(text)) return;
            try { Clipboard.SetText(text); } catch (System.Runtime.InteropServices.ExternalException) { System.Media.SystemSounds.Beep.Play(); }
        }
        protected override void Dispose(bool disposing) { if(disposing) {CloseMessagePopup();longPress.Dispose();ChatWallpaper.Release(wallpaperImage);wallpaperImage=null;foreach(Bitmap bitmap in previews.Values) if(bitmap!=null)bitmap.Dispose();previews.Clear();tips.Dispose();} if (disposing && ContextMenuStrip != null) ContextMenuStrip.Dispose(); base.Dispose(disposing); }
    }
}
