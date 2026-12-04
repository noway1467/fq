using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
public sealed class MainForm : ModernWindow
    {
        internal bool PlainToolsForTests;
        private readonly LanService network;
        private readonly LocalStore store;
        private readonly Diagnostics diagnostics;
        private readonly Dictionary<string, ChatForm> chats = new Dictionary<string, ChatForm>();
        private long networkRecoveryEpoch;
        private readonly Dictionary<string, long> peerOnlineGeneration = new Dictionary<string, long>();
        private HashSet<string> lastOnlinePeers = new HashSet<string>();
        private sealed class AutoRetryAttempt { internal string Token; internal int Count; internal DateTime Next; }
        private readonly Dictionary<string, AutoRetryAttempt> autoRetriedReceives = new Dictionary<string, AutoRetryAttempt>(), autoRetriedSends = new Dictionary<string, AutoRetryAttempt>();
        private readonly Queue<string> autoReceiveOrder = new Queue<string>(), autoSendOrder = new Queue<string>();
        private bool autoRetryScanning, autoRetryAgain;
        private readonly System.Threading.SemaphoreSlim retryPreparationSlots=new System.Threading.SemaphoreSlim(2,2);
        private readonly Timer autoRetryTimer = new Timer { Interval = 2000 };
        private readonly Dictionary<string, int> unread = new Dictionary<string, int>();
        private readonly Dictionary<string, string> previews = new Dictionary<string, string>();
        private readonly Dictionary<string, DateTime> times = new Dictionary<string, DateTime>();
        private readonly List<string> recent = new List<string>();
        private readonly ConversationList contacts = new ConversationList();
        private readonly TableLayoutPanel layout;
        private readonly SidebarDivider sidebarDivider = new SidebarDivider { Dock = DockStyle.Fill, Margin = Padding.Empty };
        private const int MinimumWindowWidth = 720, MinimumWindowHeight = 520;
        private readonly TextBox search;
        private readonly Label status = Theme.Label("连接中", Theme.Small, Theme.Muted);
        private readonly RoundedButton refresh;
        private readonly ChatHost chatHost = new ChatHost { Dock = DockStyle.Fill, BackColor = Theme.Wallpaper };
        private readonly Panel homeHeader = new Panel { Dock = DockStyle.Top, Height = 74, Padding = new Padding(16, 8, 12, 8), BackColor = Theme.Surface };
        private readonly ToolTip homeTips = new ToolTip();
        private readonly NotifyIcon tray;
        private Keys registeredMainHotkey;
        private string mainHotkeyFailure;
        private int mainHotkeyId = 942;
        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool RegisterHotKey(IntPtr window, int id, uint modifiers, uint key);
        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool UnregisterHotKey(IntPtr window, int id);
        internal static bool ValidMainWindowHotkey(Keys keys)
        {
            if (keys == Keys.None) return true;
            Keys key = keys & Keys.KeyCode;
            return (keys & ~(Keys.KeyCode | Keys.Control | Keys.Alt | Keys.Shift)) == 0 &&
                (keys & (Keys.Control | Keys.Alt)) != 0 && Enum.IsDefined(typeof(Keys), key) &&
                key >= Keys.Back && (int)key <= 254 && key != Keys.ShiftKey && key != Keys.ControlKey && key != Keys.Menu &&
                key != Keys.LShiftKey && key != Keys.RShiftKey && key != Keys.LControlKey && key != Keys.RControlKey &&
                key != Keys.LMenu && key != Keys.RMenu && key != Keys.LWin && key != Keys.RWin &&
                key != Keys.F12 && key != Keys.ProcessKey && key != Keys.Packet &&
                !(key == Keys.Delete && (keys & (Keys.Control | Keys.Alt)) == (Keys.Control | Keys.Alt));
        }
        internal string SetMainWindowHotkey(Keys keys)
        {
            if (!ValidMainWindowHotkey(keys)) return "快捷键须包含 Ctrl 或 Alt；不可使用 F12 或 Ctrl+Alt+Delete";
            if (keys == registeredMainHotkey) { mainHotkeyFailure = null; return null; }
            int nextId = mainHotkeyId == 942 ? 943 : 942;
            uint modifiers = 0x4000;
            if ((keys & Keys.Alt) != 0) modifiers |= 1;
            if ((keys & Keys.Control) != 0) modifiers |= 2;
            if ((keys & Keys.Shift) != 0) modifiers |= 4;
            if (keys != Keys.None && !RegisterHotKey(Handle, nextId, modifiers, (uint)(keys & Keys.KeyCode)))
            {
                int error = Marshal.GetLastWin32Error();
                return error == 1409 ? "快捷键已被其他程序占用，请更换组合键" : "快捷键注册失败（Windows 错误 " + error + "）";
            }
            // 先取得新组合，再释放旧组合，注册冲突不会丢失原来的快捷键。
            if (registeredMainHotkey != Keys.None && !UnregisterHotKey(Handle, mainHotkeyId))
            {
                int error = Marshal.GetLastWin32Error();
                if (keys != Keys.None) UnregisterHotKey(Handle, nextId);
                return "原快捷键释放失败（Windows 错误 " + error + "）";
            }
            registeredMainHotkey = keys;
            mainHotkeyFailure = null;
            mainHotkeyId = nextId;
            return null;
        }
        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            if (network != null)
            {
                mainHotkeyFailure = SetMainWindowHotkey((Keys)network.Settings.MainWindowHotkey);
                if (mainHotkeyFailure != null) status.Text = mainHotkeyFailure;
            }
        }
        protected override void OnHandleDestroyed(EventArgs e)
        {
            if (registeredMainHotkey != Keys.None) UnregisterHotKey(Handle, mainHotkeyId);
            registeredMainHotkey = Keys.None;
            base.OnHandleDestroyed(e);
        }
        protected override void WndProc(ref Message message)
        {
            if (message.Msg == 0x0312 && message.WParam.ToInt32() == mainHotkeyId && registeredMainHotkey != Keys.None)
            {
                Restore();
                if (ActiveChat != null && Enabled) ActiveChat.FocusEditor();
                message.Result = IntPtr.Zero;
                return;
            }
            base.WndProc(ref message);
        }
        private readonly TabStrip tabs = new TabStrip { Dock = DockStyle.Fill, Padding = new Padding(14, 0, 8, 0), Margin = Padding.Empty };
        private ContextMenuStrip mainMenu, conversationMenu;
        private ToolStripMenuItem nightItem;
        private ProfileMenuItem profileItem;
        private ToolsWindow toolsWindow;
        private TransferWindow transferWindow;
        private GuestWindow guestWindow;
        private long guestPacket=DateTime.UtcNow.Ticks;
        internal void GuestReceived(string path,string name)
        {
            SetLocalFileMissing(path, false);
            var file=new FileTransferState { Id=0,Name=name,Size=new FileInfo(path).Length,Percent=100,Status="已保存",LocalPath=path };
            TrySave(new ChatRecord { Packet=++guestPacket,PeerId="browser-guests",Sender="浏览器访客",Time=DateTime.Now,Text="[文件] "+name,State="已保存",HasAttachments=true,AttachmentNames=new[]{name},LocalFiles=new[]{path},Transfers=new[]{file} });
        }
        internal void OpenGuest()
        {
            try
            {
                if(guestWindow==null||guestWindow.IsDisposed)guestWindow=new GuestWindow(this,network);
                else guestWindow.ReloadAddresses();
                guestWindow.Show();
                if(guestWindow.WindowState==FormWindowState.Minimized)guestWindow.WindowState=guestWindow.RestoreMaximized?FormWindowState.Maximized:FormWindowState.Normal;
                guestWindow.Activate();
            }
            catch(Exception e){OnError("临时传输未开启："+e.Message);}
        }
        private readonly Dictionary<string, ChatRecord> transferRecords = new Dictionary<string, ChatRecord>();
        private readonly Dictionary<string,ChatRecord> retrySnapshots=new Dictionary<string,ChatRecord>();
        private readonly object localFilesGate = new object();
        private readonly HashSet<string> missingLocalPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly Dictionary<string, long> localFileRevisions = new Dictionary<string, long>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<ChatRecord> pendingLocalFileRecords = new HashSet<ChatRecord>();
        private bool checkingLocalFiles;
        internal event Action<string[]> LocalFilesChanged;
        private sealed class LocalFileCheck
        {
            internal string Path;
            internal long Revision;
            internal readonly List<Tuple<ChatRecord, FileTransferState, string>> Sources = new List<Tuple<ChatRecord, FileTransferState, string>>();
        }
        internal static string NormalizeLocalPath(string path)
        {
            try { return !String.IsNullOrEmpty(path) && Path.IsPathRooted(path) ? Path.GetFullPath(path) : null; }
            catch (ArgumentException) { return null; }
            catch (NotSupportedException) { return null; }
            catch (PathTooLongException) { return null; }
            catch (System.Security.SecurityException) { return null; }
        }
        internal bool IsLocalFileMissing(string path)
        {
            string full = NormalizeLocalPath(path);
            if (full == null) return false;
            lock (localFilesGate) return missingLocalPaths.Contains(full);
        }
        internal void InvalidateLocalFileCheck(string path)
        {
            string full = NormalizeLocalPath(path); if (full == null) return;
            lock (localFilesGate) { long revision; localFileRevisions.TryGetValue(full, out revision); localFileRevisions[full] = revision + 1; }
        }
        private bool UpdateLocalFileMissing(string full, bool missing)
        {
            lock (localFilesGate)
            {
                long revision; localFileRevisions.TryGetValue(full, out revision); localFileRevisions[full] = revision + 1;
                return missing ? missingLocalPaths.Add(full) : missingLocalPaths.Remove(full);
            }
        }
        private void NotifyLocalFilesChanged(string[] paths)
        {
            foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.NotifyLocalFilesChanged(paths);
            if (LocalFilesChanged != null) LocalFilesChanged(paths);
        }
        internal bool SetLocalFileMissing(string path, bool missing)
        {
            string full = NormalizeLocalPath(path);
            if (full == null) return false;
            bool changed = UpdateLocalFileMissing(full, missing);
            if (changed)
            {
                if (!InvokeRequired && !IsDisposed && !Disposing) NotifyLocalFilesChanged(new[] { full });
                else Ui(() => NotifyLocalFilesChanged(new[] { full }));
            }
            return changed;
        }
        internal void ReportMissingLocalFile(ChatRecord record, string path)
        {
            string full = NormalizeLocalPath(path);
            if (full != null) SetLocalFileMissing(full, !File.Exists(full));
        }
        internal ChatRecord CurrentTransferRecord(ChatRecord record)
        {
            ChatRecord current; return transferRecords.TryGetValue(TransferKey(record), out current) ? current : record;
        }
        internal void CheckLocalFilesAsync(IEnumerable<ChatRecord> records)
        {
            if (IsDisposed || Disposing || !IsHandleCreated) return;
            if (InvokeRequired) { ChatRecord[] copy = records.ToArray(); Ui(() => CheckLocalFilesAsync(copy)); return; }
            foreach (ChatRecord record in records) pendingLocalFileRecords.Add(CurrentTransferRecord(record));
            if (checkingLocalFiles) return;
            var checks = new Dictionary<string, LocalFileCheck>(StringComparer.OrdinalIgnoreCase);
            var busyPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (ChatRecord record in pendingLocalFileRecords.Select(CurrentTransferRecord).Distinct())
            {
                bool transfers = record.Transfers != null && record.Transfers.Length > 0;
                foreach (FileTransferState file in transfers ? record.Transfers : new FileTransferState[0])
                {
                    string full = NormalizeLocalPath(file.LocalPath); if (full == null) continue;
                    if (ReceivingAttachment(record, file)) { busyPaths.Add(full); continue; }
                    LocalFileCheck check;
                    if (!checks.TryGetValue(full, out check)) checks[full] = check = new LocalFileCheck { Path = full };
                    check.Sources.Add(Tuple.Create(record, file, file.DisplayStatus()));
                }
                if (!transfers) foreach (string path in record.GetLocalFiles())
                {
                    string full = NormalizeLocalPath(path); if (full == null) continue;
                    LocalFileCheck check;
                    if (!checks.TryGetValue(full, out check)) checks[full] = check = new LocalFileCheck { Path = full };
                    check.Sources.Add(Tuple.Create(record, (FileTransferState)null, record.State));
                }
            }
            pendingLocalFileRecords.Clear();
            LocalFileCheck[] snapshot = checks.Values.Where(check => !busyPaths.Contains(check.Path)).ToArray();
            if (snapshot.Length == 0) return;
            lock (localFilesGate) foreach (LocalFileCheck check in snapshot) localFileRevisions.TryGetValue(check.Path, out check.Revision);
            checkingLocalFiles = true;
            System.Threading.Tasks.Task.Run(() => snapshot.Select(check => !File.Exists(check.Path)).ToArray()).ContinueWith(task => Ui(() =>
            {
                try
                {
                    if (task.IsFaulted) { FileReceiveStatus("文件状态核验失败：" + task.Exception.GetBaseException().Message); return; }
                    var changed = new List<string>();
                    var activePaths = new HashSet<string>(TransferRecords.SelectMany(record => (record.Transfers ?? new FileTransferState[0]).Where(file => ReceivingAttachment(record, file)).Select(file => NormalizeLocalPath(file.LocalPath))).Where(path => path != null), StringComparer.OrdinalIgnoreCase);
                    for (int index = 0; index < snapshot.Length; index++)
                    {
                        LocalFileCheck check = snapshot[index]; long revision;
                        lock (localFilesGate) localFileRevisions.TryGetValue(check.Path, out revision);
                        if (revision != check.Revision) continue;
                        // 慢查盘不能覆盖刚开始的传输、新保存结果或前台点击的核验结果。
                        if (activePaths.Contains(check.Path)) continue;
                        bool current = check.Sources.Any(source => {
                            ChatRecord record = CurrentTransferRecord(source.Item1); FileTransferState file = source.Item2;
                            if (file == null) return record.State == source.Item3 && (record.Transfers == null || record.Transfers.Length == 0) && record.GetLocalFiles().Any(path => String.Equals(NormalizeLocalPath(path), check.Path, StringComparison.OrdinalIgnoreCase));
                            return (record.Transfers ?? new FileTransferState[0]).Contains(file) && file.DisplayStatus() == source.Item3 && String.Equals(NormalizeLocalPath(file.LocalPath), check.Path, StringComparison.OrdinalIgnoreCase) && !ReceivingAttachment(record, file);
                        });
                        if (current && UpdateLocalFileMissing(check.Path, task.Result[index])) changed.Add(check.Path);
                    }
                    if (changed.Count > 0) NotifyLocalFilesChanged(changed.ToArray());
                }
                finally
                {
                    checkingLocalFiles = false;
                    if (pendingLocalFileRecords.Count > 0) CheckLocalFilesAsync(new ChatRecord[0]);
                }
            }));
        }
        internal bool CommitMissingReceivedFileForRetry(ChatRecord record, int fileId)
        {
            record = CurrentTransferRecord(record);
            FileTransferState file = (record.Transfers ?? new FileTransferState[0]).FirstOrDefault(state => state.Id == fileId);
            if (record.Outgoing || file == null || ReceivingAttachment(record, file)) return false;
            string full = NormalizeLocalPath(file.LocalPath);
            if (full == null || !IsLocalFileMissing(full)) return false;
            if (File.Exists(full)) { SetLocalFileMissing(full, false); return false; }
            file.SavedBefore = true;
            store.DeleteReceivedFile(record, full, false);
            TrackTransfer(record);
            ChatForm chat; if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
            InvalidateLocalFileCheck(full);
            NotifyLocalFilesChanged(new[] { full });
            return true;
        }
        private readonly HashSet<string> canceledIncomingOffers = new HashSet<string>();
        private readonly Queue<string> canceledIncomingOrder = new Queue<string>();
        private int transferArchiveRevision;
        private static string TransferKey(ChatRecord record) { return record.PeerId + "/" + record.Packet + "/" + record.Outgoing; }
        private void NotifyTransfersChanged() { if (transferWindow != null && !transferWindow.IsDisposed) transferWindow.NotifyRecordsChanged(); }
        internal void TrackTransfer(ChatRecord record) {
            store.FilterDeletedAttachments(record);
            if(!record.Deleted&&record.Transfers!=null&&record.Transfers.Length>0)transferRecords[TransferKey(record)]=record;
            else transferRecords.Remove(TransferKey(record));
            NotifyTransfersChanged();
        }
        internal ChatRecord[] TransferRecords { get { return transferRecords.Values.ToArray(); } }
        internal Peer TransferPeer(string id) { return network.Peers.FirstOrDefault(p=>p.Id==id); }
        internal async System.Threading.Tasks.Task LoadTransfers()
        {
            int revision=transferArchiveRevision;
            string[] peers = network.Peers.Select(p=>p.Id).Concat(new[]{"browser-guests"}).ToArray();
            var records = await System.Threading.Tasks.Task.Run(()=>peers.SelectMany(p=>store.AttachmentHistory(p)).ToArray());
            if(IsDisposed)return;
            if(revision!=transferArchiveRevision){await LoadTransfers();return;}
            foreach(ChatRecord record in records)if(!transferRecords.ContainsKey(TransferKey(record)))TrackTransfer(record.Outgoing?network.OutgoingRecord(record.PeerId,record.Packet)??record:record);
        }
        internal bool ReceivingTask(ChatRecord record,int fileId) { ChatForm chat;return chats.TryGetValue(record.PeerId,out chat)&&!chat.IsDisposed&&chat.TaskReceiving(record.Packet,fileId); }
        internal void TransferAction(ChatRecord record,int fileId,bool pause)
        {
            ChatForm chat;
            if(!chats.TryGetValue(record.PeerId,out chat)||chat.IsDisposed){Peer peer=TransferPeer(record.PeerId);if(peer==null)throw new IOException("联系人已移除，请重新添加后继续。");chat=GetOrCreateChat(peer);}
            if(pause)chat.PauseTask(record,fileId);else chat.QueueTask(record,fileId);
        }
        internal System.Threading.Tasks.Task CancelReceiveTask(ChatRecord record,int fileId)
        {
            if(record.Outgoing)return System.Threading.Tasks.Task.FromResult(false);
            ChatForm chat;
            if(!chats.TryGetValue(record.PeerId,out chat)||chat.IsDisposed){Peer peer=TransferPeer(record.PeerId);if(peer==null)throw new IOException("联系人已移除，请重新添加后处理断点。");chat=GetOrCreateChat(peer);}
            return chat.CancelReceiveTask(record,fileId);
        }
        internal System.Threading.Tasks.Task RejectTransfer(ChatRecord record,int? fileId=null)
        {
            if(record.Outgoing)return System.Threading.Tasks.Task.FromResult(false);
            ChatForm chat;
            if(!chats.TryGetValue(record.PeerId,out chat)||chat.IsDisposed){Peer peer=TransferPeer(record.PeerId);if(peer==null)throw new IOException("联系人已移除，请重新添加后处理文件邀请。");chat=GetOrCreateChat(peer);}
            return chat.RejectTransfer(record,fileId);
        }
        internal bool CanCancelTransfer(ChatRecord record, int fileId){return record.Outgoing&&network.CanCancelOutgoingFile(record.PeerId,record.Packet,fileId);}
        internal void CancelTransfer(ChatRecord record, int fileId)
        {
            using(var confirm=new ConfirmDialog("取消发送此文件？","同批其他文件不受影响，本机原文件保留。","取消此文件",true))
                if(confirm.ShowDialog(this)==DialogResult.OK)network.CancelOutgoingFile(record.PeerId,record.Packet,fileId,record.State,true);
        }
        internal void OpenTransfers(string sourceId = null)
        {
            if(transferWindow==null||transferWindow.IsDisposed)transferWindow=new TransferWindow(this);
            if(sourceId!=null)transferWindow.SelectSource(sourceId);
            if(transferWindow.WindowState==FormWindowState.Minimized)
                transferWindow.WindowState=transferWindow.RestoreMaximized?FormWindowState.Maximized:FormWindowState.Normal;
            transferWindow.Show();transferWindow.Activate();
        }
        internal WindowPlacement TransferWindowPlacement { get { return network.Settings.TransferWindow; } }
        internal void SaveTransferWindowPlacement(WindowPlacement placement)
        {
            network.Settings.TransferWindow = placement;
            try { store.SaveSettings(network.Settings); }
            catch (Exception error) { status.Text = "传输窗口状态保存失败：" + error.Message; }
        }
        internal WindowPlacement GuestWindowPlacement { get { return network.Settings.GuestWindow; } }
        internal WindowPlacement HistoryWindowPlacement { get { return network.Settings.HistoryWindow; } }
        internal void SaveHistoryWindowPlacement(WindowPlacement placement)
        {
            WindowPlacement previous=network.Settings.HistoryWindow;
            network.Settings.HistoryWindow=placement;
            try {store.SaveSettings(network.Settings);}
            catch(Exception error){network.Settings.HistoryWindow=previous;FileReceiveStatus("聊天记录窗口尺寸保存失败："+error.Message);}
        }
        internal void SaveGuestLifetime(int minutes)
        {
            if (minutes < 1 || minutes > AppSettings.MaxGuestLifetimeMinutes) throw new ArgumentException("请输入 1–1440 的整数分钟数（最多 24 小时）。");
            int previous = network.Settings.GuestLifetimeMinutes;
            network.Settings.GuestLifetimeMinutes = minutes;
            try { store.SaveSettings(network.Settings); }
            catch { network.Settings.GuestLifetimeMinutes = previous; throw; }
        }
        internal void SaveGuestWindowPlacement(WindowPlacement placement)
        {
            network.Settings.GuestWindow = placement;
            try { store.SaveSettings(network.Settings); }
            catch (Exception error) { status.Text = "临时传输窗口状态保存失败：" + error.Message; }
        }
        private readonly List<ToolsGateway> gateways=new List<ToolsGateway>();
        private bool toolsRestored;
        private readonly List<RoundedButton> filters = new List<RoundedButton>();
        private bool exiting, started, automaticReceiving;
        internal readonly ReceiveCoordinator Receives;
        private bool windowLoaded;
        private readonly WindowsStartup startup;
        private string startupFailure;
        private bool startInTray;
        private int peersRefreshQueued;
        private readonly Timer windowSaveTimer = new Timer { Interval = 500 };
        private readonly Timer shareTimer=new Timer{Interval=1000};
        private readonly ClipboardSync clipboardSync;
        internal void SetClipboardSync(Peer peer,bool enabled){clipboardSync.SetEnabled(peer,enabled);}
        private int filter;
        private string fingerprint;
        private Peer latestSender;
        public ChatForm ActiveChat { get; private set; }
        private GlobalHistorySearch globalSearch;
        public MainForm(LanService network, LocalStore store, WindowsStartup startup = null, bool startInTray = false)
        {
            this.startup = startup; this.startInTray = startInTray;
            Receives = new ReceiveCoordinator(() => network.Settings.ConcurrentReceiveLimit, () => network.Settings.AutoReceiveFiles, () => network.Settings.AutoRetryTransfers); Receives.Changed = ScheduleReceives;
            diagnostics=new Diagnostics(store.Root,()=>network.Settings.DiagnosticsEnabled);
            this.network = network; this.store = store; Text = "飞Q"; ClientSize = new Size(1120, 760); MinimumSize = new Size(MinimumWindowWidth, MinimumWindowHeight);
            clipboardSync=new ClipboardSync(network,store,FileReceiveStatus);
            network.ReceiveClipboard=(peer,text,authorized)=>ClipboardDelivery.Receive(this,peer,text,authorized,FileReceiveStatus,clipboardSync.Received);
            network.ReceiveClipboardImage=(peer,png,authorized)=>ClipboardDelivery.ReceiveImage(this,peer,png,authorized,FileReceiveStatus,clipboardSync.ReceivedImage);
            foreach(string key in store.IncomingCancellations()){canceledIncomingOffers.Add(key);canceledIncomingOrder.Enqueue(key);}
            Activated += delegate { if (ActiveChat != null && ActiveChat.Visible) ActiveChat.RefreshLocalFilesAsync(); };
            HashSet<string> restored=new HashSet<string>(network.Peers.Select(p=>p.Id));
            foreach(SavedConversation item in SavedConversation.Normalize(network.Settings.Conversations).OrderByDescending(c=>c.MessageUtcTicks))
            {
                if(!restored.Contains(item.Id))continue;
                if(item.MessageUtcTicks>0){times[item.Id]=new DateTime(item.MessageUtcTicks,DateTimeKind.Utc).ToLocalTime();recent.Add(item.Id);}
                if(!String.IsNullOrEmpty(item.Preview))previews[item.Id]=item.Preview;
                if(item.Unread>0)unread[item.Id]=item.Unread;
            }
            windowSaveTimer.Tick += delegate { windowSaveTimer.Stop(); SaveWindowPlacement(); };
            LocationChanged += TrackWindowPlacement; SizeChanged += TrackWindowPlacement;
            layout = new BufferedLayoutTable { Dock = DockStyle.Fill, ColumnCount = 3, RowCount = 1, Margin = Padding.Empty, BackColor = Theme.Surface };
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 336)); layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 8)); layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100)); Surface.Controls.Add(layout);
            TableLayoutPanel sidebar = new TableLayoutPanel { Dock = DockStyle.Fill, RowCount = 4, ColumnCount = 1, BackColor = Theme.Surface, Margin = Padding.Empty };
            sidebar.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 64)); sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 50)); sidebar.RowStyles.Add(new RowStyle(SizeType.Percent, 100)); sidebar.RowStyles.Add(new RowStyle(SizeType.Absolute, 50));
            layout.Controls.Add(sidebar, 0, 0); layout.Controls.Add(sidebarDivider, 1, 0); chatHost.Margin = Padding.Empty; layout.Controls.Add(chatHost, 2, 0);
            sidebarDivider.WidthRequested += SetSidebarWidth;
            sidebarDivider.ResetRequested += delegate { SetSidebarWidth((int)Math.Round(336 * SidebarScale)); };
            layout.SizeChanged += delegate { ApplySidebarWidth(); };
            TableLayoutPanel top = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 3, RowCount = 1, Padding = new Padding(8, 10, 10, 8), Margin = Padding.Empty, BackColor = Theme.Surface };
            top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 44)); top.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100)); top.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 42)); top.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            Button menu = Theme.IconButton("menu", "菜单", ShowMenu, false); menu.Dock = DockStyle.Fill; menu.Margin = Padding.Empty; top.Controls.Add(menu, 0, 0);
            SearchBox query = new SearchBox { Dock = DockStyle.Fill, Margin = new Padding(4, 2, 6, 2) }; search = query.Input; search.AccessibleName = "查找联系人"; search.MaxLength = 100; query.Placeholder = "搜索联系人或消息"; search.TextChanged += delegate { RefreshPeers(); };
            top.Controls.Add(query, 1, 0);
            sidebar.SizeChanged += delegate {
                float scale=SidebarScale;bool compact = sidebar.Width < 280 * scale;
                Func<int,int> pixel=value=>(int)Math.Round(value*scale);
                top.Padding = new Padding(pixel(compact?4:8),pixel(10),pixel(compact?4:10),pixel(8));
                top.ColumnStyles[0].Width = pixel(compact?36:44); top.ColumnStyles[2].Width = pixel(compact?36:42);
                query.Placeholder = compact ? "搜索" : "搜索联系人或消息"; query.Invalidate();
                tabs.Padding = new Padding(pixel(compact?4:14),0,pixel(compact?4:8),0);
            };
            Button add = Theme.IconButton("plus", "添加联系人", delegate { AddPeer(); }, false); add.Dock = DockStyle.Fill; add.Margin = Padding.Empty; top.Controls.Add(add, 2, 0); sidebar.Controls.Add(top, 0, 0);
            string[] names = { "全部", "未读", "在线" };
            for (int i = 0; i < names.Length; i++) { int value = i; RoundedButton button = (RoundedButton)Theme.Button(names[i], delegate { filter = value; RefreshFilters(); RefreshPeers(); }, false); button.Size = new Size(88, 44); button.Margin = Padding.Empty; filters.Add(button); tabs.Add(button); }
            sidebar.Controls.Add(tabs, 0, 1); contacts.Dock = DockStyle.Fill; contacts.Margin = Padding.Empty; contacts.PeerActivated += OpenChat; contacts.PeerMenuRequested += ShowConversationMenu;
            Panel contactArea=new Panel{Dock=DockStyle.Fill,Margin=Padding.Empty};
            globalSearch=new GlobalHistorySearch(store,this);contactArea.Controls.Add(contacts);contactArea.Controls.Add(globalSearch);sidebar.Controls.Add(contactArea,0,2);
            Panel footer = new Panel { Dock = DockStyle.Fill, Padding = new Padding(14, 1, 10, 0), Margin = Padding.Empty, BackColor = Theme.Surface };
            footer.Paint += delegate(object sender, PaintEventArgs e)
            {
                using (Pen line = new Pen(Theme.Line)) e.Graphics.DrawLine(line, 0, 0, footer.Width, 0);
            };
            status.Dock = DockStyle.Fill; status.AutoEllipsis = true; status.Padding = Padding.Empty; footer.Controls.Add(status);
            Panel connectionDot = new Panel { Dock = DockStyle.Left, Width = 16, AccessibleName = "连接状态指示" };
            connectionDot.Paint += delegate(object sender, PaintEventArgs e) {
                float scale = e.Graphics.DpiX / 96F; float diameter = 6 * scale;
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                using(SolidBrush dot = new SolidBrush(started ? Theme.Online : Theme.Muted)) e.Graphics.FillEllipse(dot, 0, (connectionDot.Height - diameter) / 2, diameter, diameter);
            }; footer.Controls.Add(connectionDot);
            status.TextChanged += delegate { connectionDot.Invalidate(); };
            refresh = (RoundedButton)Theme.IconButton("refresh", "刷新", delegate { RefreshNetwork(); }, false); refresh.PlainHover = true; refresh.Dock = DockStyle.Right; refresh.Size = new Size(40, 40); refresh.Margin = Padding.Empty; footer.Controls.Add(refresh);
            RoundedButton settings = (RoundedButton)Theme.IconButton("settings", "设置", delegate { OpenSettings(); }, false); settings.PlainHover = true; settings.Dock = DockStyle.Right; settings.Size = new Size(40, 40); settings.Margin = new Padding(0, 0, 4, 0); footer.Controls.Add(settings);
            sidebar.Controls.Add(footer, 0, 3);
            chatHost.Hint = "选择联系人开始聊天";
            Button homeTransfers = Theme.IconButton("transfer", "传输任务", delegate { OpenTransfers(); }, false);
            Button homeGuest = Theme.IconButton("link", "临时浏览器传输", delegate { OpenGuest(); }, false);
            foreach (Button button in new[] { homeGuest, homeTransfers })
            {
                button.Dock = DockStyle.Right; button.Width = 44; button.Margin = Padding.Empty;
                homeHeader.Controls.Add(button); homeTips.SetToolTip(button, button.AccessibleName);
            }
            chatHost.Controls.Add(homeHeader);
            tray = new NotifyIcon { Icon = Theme.TrayIcon, Text = "飞Q", Visible = true };
            ContextMenuStrip trayMenu = Theme.Menu(120); trayMenu.Items.Add("打开", null, delegate { Restore(); }); trayMenu.Items.Add("设置", null, delegate { OpenSettings(); }); trayMenu.Items.Add("退出", null, delegate { Ui(ExitApplication); }); tray.ContextMenuStrip = trayMenu;
            // NotifyIcon 在 Opening 之前按菜单当前尺寸计算弹出位置，先排好版，首次右键也从鼠标处向上展开。
            Theme.StyleMenu(trayMenu, 120);
            tray.DoubleClick += delegate { Restore(); }; tray.BalloonTipClicked += delegate { Restore(); if (latestSender != null) OpenChat(latestSender); };
            network.PeersChanged += OnPeersChanged; network.MessageReceived += OnMessage; network.OfferCanceled += OnOfferCanceled; network.OfferFileCanceled += OnOfferFileCanceled; network.DeliveryChanged += OnDelivery; network.Error += OnError; network.TransferChanged += OnTransfer;
            autoRetryTimer.Tick += delegate { autoRetryTimer.Stop(); TriggerAutoRetry(); };
            network.ConnectionInterrupted += OnConnectionInterrupted;
            RefreshFilters();
            ApplyWallpaper();
            shareTimer.Tick+=delegate {if(!started||!network.Peers.Any(p=>p.Online))return;try{string[] files=WindowsShare.Take(store.Root);if(files==null)return;Show();WindowState=FormWindowState.Normal;Activate();using(ForwardDialog dialog=new ForwardDialog(network.Peers.Where(p=>p.Online).ToArray(),files.Length))if(dialog.ShowDialog(this)==DialogResult.OK){OpenChat(dialog.Target);ActiveChat.QueueSharedFiles(files);}}catch(Exception e){OnError("系统分享未完成："+e.Message);}};shareTimer.Start();
            Theme.Changed += ApplyWallpaper;
            Microsoft.Win32.SystemEvents.UserPreferenceChanged += SystemThemeChanged;
            // ModernWindow 可能在基类构造时创建句柄，此时 network 尚未赋值。
            if (IsHandleCreated)
            {
                mainHotkeyFailure = SetMainWindowHotkey((Keys)network.Settings.MainWindowHotkey);
                if (mainHotkeyFailure != null) status.Text = mainHotkeyFailure;
            }
            if (startup != null && network.Settings.StartWithWindows)
            {
                // 交付 EXE 带版本号；用户原来开启过自启动时，首次运行新版就迁移快捷方式，不能等再次保存设置。
                try { startup.SetEnabled(true); }
                catch (Exception error) { startupFailure = "开机自启动更新失败：" + error.Message; status.Text = startupFailure; }
            }
        }
        private void SystemThemeChanged(object sender, Microsoft.Win32.UserPreferenceChangedEventArgs e) { Ui(ApplySystemTheme); }
        private void ApplySystemTheme() {
            if(!network.Settings.FollowSystemTheme || Theme.Dark == Theme.SystemDark) return;
            Theme.Change(Theme.SystemDark, network.Settings.Accent); foreach(ChatForm chat in chats.Values) chat.ApplyAppearance(); RefreshFilters();
        }
        // 主界面未打开会话时的背景与聊天页保持一致，切换主题或背景设置后立即刷新。
        private void ApplyWallpaper()
        {
            string pattern = network.Settings.ChatBackground ?? "orbits";
            chatHost.Pattern = pattern == "image" || pattern == "none" ? "orbits" : pattern;
            chatHost.Invalidate();
        }
        internal void Ui(Action action)
        {
            if (IsDisposed || Disposing || !IsHandleCreated) return;
            try { BeginInvoke((MethodInvoker)delegate { if (!IsDisposed && !Disposing) action(); }); } catch (InvalidOperationException) { }
        }
        public void NetworkStarted()
        {
            bool firstStart = !started;
            if (firstStart) networkRecoveryEpoch++;
            if(!started)RestoreCompletedOutgoingHistory();
            if(!started)diagnostics.Record(DiagnosticEvent.Started); started = true; System.Threading.Interlocked.Exchange(ref peersRefreshQueued,0); RefreshPeers(); if (store.Warning != null) status.Text = store.Warning;
            if (!toolsRestored)
            {
                toolsRestored = true;
                try
                {
                    ToolsPreferences.State saved = new ToolsPreferences(store.Root).Value;
                    if (saved.ShareEnabled || saved.RemoteEnabled) { toolsWindow = new ToolsWindow(network.Port, network.LoopbackOnly, store.Root, PlainToolsForTests?null:network.Security); toolsWindow.PrepareRestoredWindow(); }
                }
                catch (Exception e) { status.Text = "共享与远控未恢复：" + e.Message; }
            }
            UpdateAutoRetryPresence();
            // 启动前已处理过在线通知时，在线集合不会再变化，仍须补扫已保存的失败任务。
            if (firstStart) TriggerAutoRetry();
        }
        internal void RestoreCompletedOutgoingHistory()
        {
            foreach(var group in network.CompletedOutgoingRecords().GroupBy(record=>record.PeerId))
            {
                Dictionary<long,ChatRecord> saved=store.AttachmentHistory(group.Key).Where(record=>record.Outgoing&&!record.Deleted).ToDictionary(record=>record.Packet);
                foreach(ChatRecord completed in group)
                {
                    ChatRecord current;
                    if(!saved.TryGetValue(completed.Packet,out current))continue;
                    bool changed=false;
                    foreach(FileTransferState restored in completed.Transfers??new FileTransferState[0])
                    {
                        if(restored.Status!="对方已校验保存"||restored.Percent!=100)continue;
                        FileTransferState file=current.Transfers.FirstOrDefault(value=>value.Id==restored.Id&&value.Size==restored.Size&&value.Sha256==restored.Sha256);
                        if(file==null||(file.Status==restored.Status&&file.Percent==100))continue;
                        file.Status=restored.Status;
                        file.Percent=100;
                        file.BytesPerSecond=0;
                        file.Error=null;
                        file.MarkCurrent();
                        changed=true;
                    }
                    if(changed)TrySave(current);
                }
            }
        }
        internal void PrepareNetworkCallbacks() { if(!IsHandleCreated)CreateHandle();network.NetworkReset+=OnNetworkReset; }
        // 网关自己在网络回调中同步关闭；延后的 UI 清理只能移除旧实例，不能误关新网关。
        private void OnNetworkReset(){ToolsWindow current=toolsWindow;if(current!=null&&!current.IsDisposed)current.NetworkReset();Ui(()=>{
            networkRecoveryEpoch++; lastOnlinePeers.Clear();
            foreach(ChatForm chat in chats.Values.ToArray())if(!chat.IsDisposed)chat.NetworkInterrupted();
            gateways.RemoveAll(gateway=>gateway.IsClosed);
            bool anyChanged=false;
            foreach(ChatRecord record in transferRecords.Values) {
                bool changed=false;
                foreach(FileTransferState file in record.Transfers??new FileTransferState[0])changed=file.ClearReplay()||changed;
                anyChanged=anyChanged||changed;
                ChatForm chat;if(changed&&chats.TryGetValue(record.PeerId,out chat)&&!chat.IsDisposed)chat.Delivery(record);
            }
            if(anyChanged)NotifyTransfersChanged();
        });}
        private bool RememberPeerAddresses()
        {
            List<Peer> peers=network.Peers;Peer.UpdateConversationNames(peers);
            string[] previous = network.Settings.KnownPeers ?? new string[0];
            string[] next = AppSettings.NormalizeKnownPeers(peers.Select(p => p.Endpoint.ToString()).Concat(previous));
            SavedConversation[] old=SavedConversation.Normalize(network.Settings.Conversations);
            SavedConversation[] current=SavedConversation.Normalize(peers.Select(p=>new SavedConversation {
                Endpoint=p.Endpoint.ToString(),Login=p.Login,Host=p.Host,Nickname=p.Nickname,Group=p.Group,Note=p.Note,Pinned=p.Pinned,Hidden=p.Hidden,ConversationNumber=p.ConversationNumber,
                DeviceId=p.DeviceId,Avatar=p.Avatar,Fingerprint=p.Fingerprint,ConversationId=p.Id,
                Preview=previews.ContainsKey(p.Id)?previews[p.Id]:"",Unread=unread.ContainsKey(p.Id)?unread[p.Id]:0,
                MessageUtcTicks=times.ContainsKey(p.Id)&&times[p.Id]!=default(DateTime)?times[p.Id].ToUniversalTime().Ticks:0 }));
            if (new HashSet<string>(previous).SetEquals(next)&&old.Length==current.Length&&old.Zip(current,(a,b)=>a.SameAs(b)).All(equal=>equal)) return true;
            network.Settings.KnownPeers = next;network.Settings.Conversations=current;
            try { store.SaveSettings(network.Settings);return true; }
            catch (Exception e) { network.Settings.KnownPeers = previous;network.Settings.Conversations=old; status.Text = "会话资料保存失败：" + e.Message;return false; }
        }
        private void OnPeersChanged()
        {
            if(!IsHandleCreated||IsDisposed||Disposing||System.Threading.Interlocked.Exchange(ref peersRefreshQueued,1)!=0)return;
            // 广播应答可能成批到达，只排一个刷新，避免联系人快照与配置写入占满 UI 队列。
            Ui(() => { System.Threading.Interlocked.Exchange(ref peersRefreshQueued,0); RefreshPeers(); foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.RefreshPeer(); UpdateAutoRetryPresence(); ScheduleReceives(); });
        }
        private void UpdateAutoRetryPresence()
        {
            var online = new HashSet<string>(network.Peers.Where(p => p.Online).Select(p => p.Id));
            bool newOnline = false;
            foreach (string id in online.Except(lastOnlinePeers))
            {
                long generation; peerOnlineGeneration.TryGetValue(id, out generation);
                peerOnlineGeneration[id] = generation + 1; newOnline = true;
            }
            lastOnlinePeers = online;
            if (newOnline) TriggerAutoRetry();
        }
        private bool AutoRetryReady(Dictionary<string, AutoRetryAttempt> tried, string key, string token)
        {
            AutoRetryAttempt previous;
            if (!tried.TryGetValue(key, out previous) || previous.Token != token) return true;
            if (previous.Count >= 4) return false;
            if (DateTime.UtcNow >= previous.Next) return true;
            ScheduleAutoRetry();
            return false;
        }
        private static void MarkAutoRetry(Dictionary<string, AutoRetryAttempt> tried, Queue<string> order, string key, string token)
        {
            AutoRetryAttempt previous;
            if (!tried.ContainsKey(key))
            {
                if (tried.Count >= 4096) tried.Remove(order.Dequeue());
                order.Enqueue(key);
            }
            if (!tried.TryGetValue(key, out previous) || previous.Token != token) previous = new AutoRetryAttempt { Token = token };
            previous.Count++;
            previous.Next = DateTime.UtcNow.AddSeconds(previous.Count == 1 ? 2 : previous.Count == 2 ? 5 : 15);
            tried[key] = previous;
        }
        internal void ScheduleAutoRetry()
        {
            // 上线回调可能早于旧任务失败；收尾后再扫，真正启动前不消耗尝试次数。
            if (!IsDisposed && !exiting && started && network.Settings.AutoRetryTransfers && !autoRetryTimer.Enabled) autoRetryTimer.Start();
        }
        internal async void TriggerAutoRetry()
        {
            if (exiting || !started || !network.Settings.AutoRetryTransfers || !network.NetworkAvailable) return;
            if (autoRetryScanning) { autoRetryAgain = true; return; }
            autoRetryScanning = true;
            int epoch = network.TransportEpoch;
            long recovery = networkRecoveryEpoch;
            var peers = network.Peers.Where(p => p.Online && SecureIdentity.ValidFingerprint(p.Fingerprint)).ToArray();
            var tokens = peers.ToDictionary(p => p.Id, p => recovery + ":" + (peerOnlineGeneration.ContainsKey(p.Id) ? peerOnlineGeneration[p.Id] : 0));
            try
            {
                var records = await System.Threading.Tasks.Task.Run(() => peers.ToDictionary(p => p.Id, p => store.AttachmentHistory(p.Id, includeUnconfirmed: true)));
                var sending=new List<Task>();
                foreach (Peer snapshot in peers)
                {
                    if (IsDisposed || exiting || epoch != network.TransportEpoch || recovery != networkRecoveryEpoch || !network.Settings.AutoRetryTransfers) break;
                    Peer peer = TransferPeer(snapshot.Id);
                    if (peer == null || !peer.Online || peer.Fingerprint != snapshot.Fingerprint) continue;
                    // 静默恢复只沿用已核对的身份，不在后台打开配对确认框。
                    if (!network.Security.IsTrusted(peer.DeviceId, peer.Fingerprint)) continue;
                    foreach (ChatRecord saved in records[peer.Id].OrderBy(r => r.Time))
                    {
                        if (epoch != network.TransportEpoch || recovery != networkRecoveryEpoch || !network.Settings.AutoRetryTransfers || !peer.Online) break;
                        ChatRecord record;
                        if (!transferRecords.TryGetValue(TransferKey(saved), out record)) record = saved;
                        if (!record.Outgoing)
                        {
                            foreach (FileTransferState file in record.Transfers ?? new FileTransferState[0])
                            {
                                if (!chats.ContainsKey(peer.Id) && (FileTransferState.ActiveStage(file.Status) || file.Status == "排队中")) file.Status = "已恢复 · 点击续传";
                                if (!String.IsNullOrEmpty(file.LocalPath) || !SecureIdentity.ValidFingerprint(file.Sha256) || !AppSettings.AutoRetryReceiveState(file.Status, network.Settings.AutoReceiveFiles)) continue;
                                string key = peer.Id + "/" + record.Packet + "/" + file.Id;
                                if (AutoRetryReady(autoRetriedReceives, key, tokens[peer.Id]))
                                {
                                    if (GetOrCreateChat(peer).QueueAutoRetryTask(record, file.Id)) MarkAutoRetry(autoRetriedReceives, autoReceiveOrder, key, tokens[peer.Id]);
                                    else ScheduleAutoRetry();
                                }
                            }
                        }
                        else if (AppSettings.AutoRetrySendState(record.State, true) &&
                            AutoRetryReady(autoRetriedSends, peer.Id + "/" + record.Packet, tokens[peer.Id]))
                        {
                            if (network.PendingMessageCount >= 64) { ScheduleAutoRetry(); break; }
                            if(retrySnapshots.ContainsKey(TransferKey(record)))continue;
                            if(sending.Count>=64||record.HasAttachments&&retryPreparationSlots.CurrentCount==0){ScheduleAutoRetry();continue;}
                            MarkAutoRetry(autoRetriedSends, autoSendOrder, peer.Id + "/" + record.Packet, tokens[peer.Id]);
                            sending.Add(RetryAutomatically(peer,record,epoch,recovery));
                        }
                    }
                }
                ReceiveAutomatically();
                await Task.WhenAll(sending);
            }
            catch (Exception) { diagnostics.Record(DiagnosticEvent.NetworkError); }
            finally
            {
                autoRetryScanning = false;
                if (autoRetryAgain && !IsDisposed) { autoRetryAgain = false; TriggerAutoRetry(); }
            }
        }
        private async Task RetryAutomatically(Peer peer,ChatRecord record,int epoch,long recovery) {
            ChatRecord snapshot=BeginRetry(record);bool fileSlot=record.HasAttachments;
            if(fileSlot)await retryPreparationSlots.WaitAsync();
            try {
                if(IsDisposed||exiting||epoch!=network.TransportEpoch||recovery!=networkRecoveryEpoch||!network.Settings.AutoRetryTransfers||!peer.Online)return;
                await Task.Run(()=>network.RetryMessage(peer,snapshot,epoch,true));
                if(!IsDisposed&&!exiting)MergeRetry(record,snapshot);
            }catch(Exception){diagnostics.Record(DiagnosticEvent.NetworkError);ScheduleAutoRetry();}
            finally{EndRetry(snapshot);if(fileSlot)retryPreparationSlots.Release();}
        }
        private void OnError(string text) { diagnostics.Record(DiagnosticEvent.NetworkError); Ui(() => status.Text = text); }
        private void OnConnectionInterrupted() { diagnostics.Record(DiagnosticEvent.ConnectionInterrupted); }
        internal bool ConfirmSecurity(string name, string code)
        {
            bool scanned=code.StartsWith("QR\n",StringComparison.Ordinal);if(scanned)code=code.Substring(3);
            if(IsDisposed||Disposing||!IsHandleCreated)return false;
            Func<bool> confirm=()=>{
                if(IsDisposed||Disposing)return false;
                using(ConfirmDialog dialog=new ConfirmDialog(scanned?"扫码配对请求":"核对设备安全身份",scanned?"来自 "+name+" 的扫码配对请求，确认允许连接？\n\n配对码（可选复核）：\n"+code:"正在与「"+name+"」建立加密连接。\n请核对两台设备的配对码：\n\n"+code+"\n\n只有两端显示一致才点击信任。此设备的信任会保存，可在联系人菜单撤销。",scanned?"允许连接":"信任并继续", false))
                using(Timer timeout=new Timer{Interval=30000}) {
                    timeout.Tick+=delegate {dialog.DialogResult=DialogResult.Cancel;};timeout.Start();return dialog.ShowDialog(this)==DialogResult.OK;
                }
            };
            try {return InvokeRequired?(bool)Invoke(confirm):confirm();}catch(InvalidOperationException){return false;}
        }
        private void Remember(Peer peer, ChatRecord record) { recent.Remove(peer.Id); recent.Insert(0, peer.Id); if (recent.Count > 1000) recent.RemoveAt(1000); previews[peer.Id] = (record.Outgoing ? "你：" : "") + record.Text; times[peer.Id] = record.Time; }
        private void OnMessage(IncomingMessage message)
        {
            if(message.Record.ReplyPacket>0) {
                ChatRecord reference=new ChatRecord{PeerId=message.Peer.Id,Packet=message.Record.ReplyPacket,Outgoing=message.Record.ReplyOutgoing};
                ChatRecord original=store.FindReplyTarget(message.Peer.Id,reference.Packet,reference.Outgoing);
                message.Record.ReplySender=original==null?(reference.Outgoing?network.Settings.Nickname:message.Peer.DisplayName):original.Sender;
                message.Record.ReplyPreview=original==null?"原消息未在本机历史中":original.ReplySummary();
            }
            Ui(() =>
            {
                message.Record.Transfers = message.Files.Select(f => new FileTransferState { Id = f.Id, Name = f.Name, Size = f.Size, Modified=f.Modified,Sha256=f.Sha256,RelativePath=f.RelativePath,Status = "待接收 · 点击接收" }).ToArray();
                bool canceled=IncomingOfferCanceled(message.Peer.Id,message.Record.Packet);
                if(canceled&&message.Files.Count>0) {
                    message.Record.State="对方已取消发送";
                    foreach(FileTransferState file in message.Record.Transfers)file.Status="对方已取消发送";
                }
                else foreach(FileTransferState file in message.Record.Transfers)
                    if(IncomingOfferCanceled(message.Peer.Id,message.Record.Packet,file.Id))file.Status="对方已取消发送";
                if (message.Files.Count > 0) { message.Record.HasAttachments = true; message.Record.AttachmentNames = message.Files.Select(f => f.Name).ToArray(); message.Record.Text += (String.IsNullOrEmpty(message.Record.Text) ? "" : "\n") + "[文件] " + String.Join("、", message.Files.Select(f => f.Name)); }
                // ACK 已由网络层返回；重复邀请不能回退本机状态、增加未读或再次触发自动接收。
                try { if (!store.AppendIncoming(message.Record)) return; }
                catch (Exception e) { status.Text = "记录保存失败：" + e.Message; }
                if(canceled)try{DeleteIncomingPartials(message.Peer,message.Record);}catch(Exception error){FileReceiveStatus("对方已取消发送；断点清理未完成："+error.Message);}
                TrackTransfer(message.Record);message.Peer.Hidden=false; Remember(message.Peer, message.Record);
                ChatForm chat; chats.TryGetValue(message.Peer.Id, out chat); bool visible = chat != null && chat == ActiveChat && ContainsFocus;
                if (!visible) { if (!unread.ContainsKey(message.Peer.Id)) unread[message.Peer.Id] = 0; unread[message.Peer.Id]++; }
                bool loaded = false;
                if ((chat == null || chat.IsDisposed) && message.Files.Count > 0) { chat = GetOrCreateChat(message.Peer); loaded = true; }
                if (chat != null && !chat.IsDisposed)
                {
                    if (!loaded) chat.Append(message.Record);
                    if(!canceled) {
                        if (chats.Values.Sum(c => c.PendingFileCount) + (loaded?0:message.Files.Count) <= network.Settings.PendingFileLimit) chat.AddAttachments(message);
                        else status.Text = "待接收文件已达设置上限 "+network.Settings.PendingFileLimit+"，可调大上限后从传输任务继续。";
                    }
                }
                latestSender = message.Peer;
                RefreshPeers();
                if (!visible && network.Settings.Notifications) { tray.BalloonTipTitle = message.Peer.DisplayName; tray.BalloonTipText = message.Files.Count > 0 ? "收到文件" : "收到新消息"; tray.ShowBalloonTip(3000); }
            });
        }
        private void OnDelivery(ChatRecord record) { diagnostics.Record(DiagnosticEvent.DeliveryChanged); Ui(() => {
            ChatRecord current=CurrentTransferRecord(record);
            if(record.RetrySubmitted&&!Object.ReferenceEquals(current,record)){MergeRetry(current,record);record=current;}else TrySave(record);
            ChatForm chat;if(chats.TryGetValue(record.PeerId,out chat)&&!chat.IsDisposed)chat.Delivery(record);if(AppSettings.AutoRetrySendState(record.State))ScheduleAutoRetry();
        }); }
        internal bool IncomingOfferCanceled(string peerId,long packet,int? fileId=null)
        {
            return canceledIncomingOffers.Contains(peerId+":"+packet)||fileId.HasValue&&canceledIncomingOffers.Contains(peerId+":"+packet+":"+fileId.Value);
        }
        private void OnOfferCanceled(Peer peer, long packet) { OnIncomingCanceled(peer,packet,null); }
        private void OnOfferFileCanceled(Peer peer,long packet,int fileId) { OnIncomingCanceled(peer,packet,fileId); }
        private void OnIncomingCanceled(Peer peer, long packet, int? fileId)
        {
            Ui(() => {
                string key=peer.Id+":"+packet+(fileId.HasValue?":"+fileId.Value:"");
                if(canceledIncomingOffers.Add(key)) {
                    canceledIncomingOrder.Enqueue(key);
                    while(canceledIncomingOrder.Count>2048)canceledIncomingOffers.Remove(canceledIncomingOrder.Dequeue());
                }
                try
                {
                    ChatForm chat;
                    store.SaveIncomingCancellations(canceledIncomingOrder.ToArray());
                    if (chats.TryGetValue(peer.Id, out chat) && !chat.IsDisposed) chat.OfferCanceled(packet,fileId);
                    else foreach (ChatRecord record in store.IncomingAttachments(peer.Id, packet)) CancelIncomingOffer(peer, record, true,fileId);
                }
                catch (Exception e) { FileReceiveStatus("对方已取消发送；本地处理未完成：" + e.Message); }
            });
        }
        internal void DeleteIncomingPartials(Peer peer, ChatRecord record, int? fileId=null)
        {
            if (record.Outgoing || record.PeerId != peer.Id) return;
            foreach (FileTransferState state in record.Transfers ?? new FileTransferState[0])
            {
                if(fileId.HasValue&&state.Id!=fileId.Value)continue;
                if (!String.IsNullOrEmpty(state.LocalPath)||state.Status=="已保存"||state.Status=="本机文件已删除") continue;
                Attachment file = new Attachment { Id = state.Id, Name = state.Name, Size = state.Size, Modified = state.Modified, Sha256 = state.Sha256, RelativePath = state.RelativePath };
                LanService.DiscardPartial(peer,record.Packet,file,network.Settings.ReceiveFolder);
            }
        }
        internal void CancelIncomingOffer(Peer peer, ChatRecord record, bool cleanup, int? fileId=null)
        {
            FileTransferState[] transfers = (record.Transfers ?? new FileTransferState[0]).Where(f=>!fileId.HasValue||f.Id==fileId.Value).ToArray();
            // 重新接收「本机文件已删除」的附件时邀请失效，只恢复删除态，不把已接收历史改写成对方取消。
            bool expiredOnly = transfers.Any(f => String.IsNullOrEmpty(f.LocalPath) && f.SavedBefore) && !transfers.Any(f => String.IsNullOrEmpty(f.LocalPath) && !f.SavedBefore && f.Status != "本机文件已删除" && f.Status != "已拒绝");
            FileReceiveStatus(expiredOnly ? "原邀请已失效，请让对方重新发送。" : "对方已取消发送；未完成附件不再接收。");
            if (cleanup)
                try { DeleteIncomingPartials(peer, record,fileId); }
                catch (Exception e) { FileReceiveStatus("对方已取消发送；断点清理未完成：" + e.Message); }
            bool changed = false, restored = false;
            foreach (FileTransferState file in transfers)
            {
                if (!String.IsNullOrEmpty(file.LocalPath) || file.Status == "已保存" || file.Status == "本机文件已删除" || file.Status == "已拒绝") continue;
                if (file.SavedBefore) { file.Percent = 0; file.Status = "本机文件已删除"; file.BytesPerSecond = 0; file.Error = null; file.MarkCurrent(); restored = true; continue; }
                file.Percent = 0; file.Status = "对方已取消发送"; file.BytesPerSecond = 0; changed = true;
            }
            if (changed) { record.State = fileId.HasValue ? ChatForm.ReceivedBatchStatus(record.Transfers) : "对方已取消发送"; TrySave(record); }
            else if (restored) TrySave(record);
        }
        private void OnTransfer(ChatRecord record, int id, int percent, string status, double bytesPerSecond)
        {
            Ui(() => {
                record=CurrentTransferRecord(record);
                FileTransferState file = record.Transfers == null ? null : record.Transfers.FirstOrDefault(f => f.Id == id);
                if (file == null) return;
                if(file.Status=="对方已校验保存"&&status!="对方已校验保存"&&status!=FileTransferState.ReplaySending&&status!=FileTransferState.ReplayInterrupted&&status!=FileTransferState.ReplayAwaitingSave)return;
                int previousPercent = file.Percent;
                if (file.DisplayStatus() != status) InvalidateLocalFileCheck(file.LocalPath);
                bool persistent = file.SetOutgoingProgress(percent, status, bytesPerSecond);
                TrackTransfer(record);
                if (persistent && (status != "发送中" || percent / 10 != previousPercent / 10)) TrySave(record);
                ChatForm chat; if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
            });
        }
        internal ChatRecord BeginRetry(ChatRecord source) {
            string key=TransferKey(source);ChatRecord old;if(retrySnapshots.TryGetValue(key,out old))old.RetryInvalidated=true;
            ChatRecord snapshot=source.Snapshot();snapshot.RetryInvalidated=false;snapshot.RetrySubmitted=false;retrySnapshots[key]=snapshot;return snapshot;
        }
        internal bool EndRetry(ChatRecord snapshot) {
            string key=TransferKey(snapshot);ChatRecord current;
            return retrySnapshots.TryGetValue(key,out current)&&current==snapshot&&retrySnapshots.Remove(key);
        }
        internal void MergeRetry(ChatRecord source,ChatRecord snapshot) {
            bool owned=EndRetry(snapshot);
            if(source.Deleted||source.State=="已取消发送"||!snapshot.RetrySubmitted&&!owned)return;
            var live=(source.Transfers??new FileTransferState[0]).ToDictionary(file=>file.Id);
            var removed=new HashSet<int>(source.DeletedAttachmentIds??new int[0]);
            foreach(FileTransferState incoming in snapshot.Transfers??new FileTransferState[0]) {
                if(removed.Contains(incoming.Id))continue;
                FileTransferState current;
                if(live.TryGetValue(incoming.Id,out current)) {
                    bool terminal=FileTransferState.OutgoingEnded(current.Status);
                    bool advanced=current.Session==incoming.Session&&FileTransferState.ActiveStage(current.Status);
                    if(terminal||advanced&&!FileTransferState.OutgoingEnded(incoming.Status))continue;
                }
                live[incoming.Id]=incoming.Copy();
            }
            source.Transfers=(source.Transfers??new FileTransferState[0]).Concat(snapshot.Transfers??new FileTransferState[0]).Select(file=>file.Id).Distinct().Where(id=>!removed.Contains(id)).Select(id=>live[id]).ToArray();
            source.LocalFiles=source.Transfers.Where(file=>!String.IsNullOrEmpty(file.LocalPath)).Select(file=>file.LocalPath).ToArray();
            if(source.State!="已送达")source.State=snapshot.State;
            network.RebindRetryRecord(snapshot,source);TrySave(source);
            ChatForm chat;if(chats.TryGetValue(source.PeerId,out chat)&&!chat.IsDisposed)chat.Delivery(source);
        }
        private void InvalidateRetry(ChatRecord record) {
            string key=TransferKey(record);ChatRecord snapshot;
            if(retrySnapshots.TryGetValue(key,out snapshot)){snapshot.RetryInvalidated=true;retrySnapshots.Remove(key);}
        }
        internal void TrySave(ChatRecord record) { InvalidateRetry(record);TrackTransfer(record);try { store.Append(record); } catch (Exception e) { status.Text = "记录保存失败：" + e.Message; } }
        internal void SaveDraft(string peerId, string text) { try { store.SaveDraft(peerId, text); } catch (Exception e) { status.Text = "草稿保存失败：" + e.Message; } }
        internal void Sent(Peer peer, ChatRecord record) { TrySave(record); Remember(peer, record); RefreshPeers(); }
        internal bool DeleteMessages(Peer peer, ChatRecord[] records)
        {
            ChatForm chat; chats.TryGetValue(peer.Id, out chat);
            Func<bool> busy = () => chat != null ? chat.HasPendingMessages(records) : records.Any(record =>
                record.Outgoing && network.HasActiveOutgoingTransfer(peer.Id, record.Packet) || (record.Transfers ?? new FileTransferState[0]).Any(file => FileTransferState.ActiveStage(file.DisplayStatus())));
            if (busy()) {
                using(NoticeDialog notice = new NoticeDialog("请先处理文件", "选中的消息含有待接收或传输中的文件，请完成、拒绝或取消发送后再删除。")) notice.ShowDialog(this);
                return false;
            }
            string title = records.Length == 1 ? "删除这条消息？" : "删除选中的 " + records.Length + " 条消息？";
            string detail=records.Any(r=>r.Outgoing&&network.HasUndeliveredOutgoing(peer.Id,r.Packet,r.State))?"将停止发送尚未送达的消息并撤销对应文件邀请；仅删除这台电脑上的消息记录，对方已收到的记录和本机附件文件会保留。":"仅删除这台电脑上的消息记录，对方的记录和已保存的附件文件会保留。";
            using(ConfirmDialog confirm = new ConfirmDialog(title, detail, "删除", true))
                if(confirm.ShowDialog(this) != DialogResult.OK) return false;
            try {
                if(busy()) {
                    using(NoticeDialog notice=new NoticeDialog("删除未完成","传输已开始，请等待、拒绝或取消发送后再删除。"))notice.ShowDialog(this);return false;
                }
                HashSet<long> incomingPackets = new HashSet<long>(records.Where(record => !record.Outgoing).Select(record => record.Packet));
                var incoming = incomingPackets.Count == 0 ? new List<ChatRecord>() :
                    store.IncomingAttachments(peer.Id).Where(record => incomingPackets.Contains(record.Packet)).ToList();
                if(incoming.Any(record=>record.HasWaitingInvitation())) {
                    using(NoticeDialog notice=new NoticeDialog("请先处理文件","选中的消息含有待接收文件，请先接收或拒绝。"))notice.ShowDialog(this);
                    return false;
                }
                foreach(ChatRecord record in records)if(record.Outgoing){InvalidateRetry(record);network.CancelUndeliveredOutgoing(peer.Id,record.Packet,record.State,false);}
                foreach (ChatRecord record in incoming) DeleteIncomingPartials(peer, record);
                // 持久化成功后再更新界面，写入失败时仍保留原选区和消息。
                store.DeleteRecords(peer.Id, records);
                foreach(ChatRecord record in records)transferRecords.Remove(TransferKey(record));
                transferArchiveRevision++;
                NotifyTransfersChanged();
                if(chat != null) chat.RemoveMessages(records);
                ChatRecord last = store.History(peer.Id, 1).LastOrDefault();
                if(last == null) { previews.Remove(peer.Id); times.Remove(peer.Id); recent.Remove(peer.Id); }
                else { previews[peer.Id] = (last.Outgoing ? "你：" : "") + last.Text; times[peer.Id] = last.Time; }
                fingerprint = null; RefreshPeers(); return true;
            }
            catch(Exception error) { using(NoticeDialog notice = new NoticeDialog("删除未完成", error.Message)) notice.ShowDialog(this); return false; }
        }
        internal async void DeleteAttachmentRecord(Peer peer,ChatRecord record,int fileId)
        {
            record=CurrentTransferRecord(record);
            FileTransferState file=(record.Transfers??new FileTransferState[0]).FirstOrDefault(item=>item.Id==fileId);
            if(record.PeerId!=peer.Id||file==null||record.Deleted)return;
            using(var confirm=new ConfirmDialog("删除此附件记录？",file.Name+"\n将停止此附件尚未完成的传输并移除记录。同批其他附件、正文和本机文件保留。","删除记录",true))
                if(confirm.ShowDialog(this)!=DialogResult.OK)return;
            try {
                if(!InvokeRequired&&System.Threading.SynchronizationContext.Current==null)System.Threading.SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
                if(record.Outgoing)network.CancelOutgoingFile(peer.Id,record.Packet,fileId,record.State,true);
                else {
                    ChatForm receiving=GetOrCreateChat(peer);
                    if(receiving.CanRejectFiles(record,fileId))await receiving.RejectTransfer(record,fileId);
                }
                if(IsDisposed)return;
                record=CurrentTransferRecord(record);InvalidateRetry(record);
                store.DeleteAttachmentRecord(record,fileId);TrackTransfer(record);transferArchiveRevision++;
                ChatForm chat;if(chats.TryGetValue(peer.Id,out chat)&&!chat.IsDisposed) {
                    if(record.Deleted)chat.RemoveMessages(new[]{record});else chat.Delivery(record);
                }
                ChatRecord last=store.History(peer.Id,1).LastOrDefault();
                if(last==null){previews.Remove(peer.Id);times.Remove(peer.Id);recent.Remove(peer.Id);}
                else {previews[peer.Id]=(last.Outgoing?"你：":"")+last.Text;times[peer.Id]=last.Time;}
                fingerprint=null;RefreshPeers();FileReceiveStatus("已删除此附件记录，本机文件保留。");
            }catch(Exception error){if(!IsDisposed)using(var notice=new NoticeDialog("删除未完成",error.Message))notice.ShowDialog(this);}
        }
        internal void DeleteReceivedFile(Peer peer,ChatRecord record,string path)
        {
            if(record.PeerId!=peer.Id||record.Outgoing)return;
            DeleteTransferFile(record,path);
        }
        internal void DeleteTransferFile(ChatRecord record,string path)
        {
            if(record.Outgoing)return;
            ChatRecord current;if(transferRecords.TryGetValue(TransferKey(record),out current))record=current;
            ChatForm chat;chats.TryGetValue(record.PeerId,out chat);
            if((record.Transfers??new FileTransferState[0]).Any(f=>String.Equals(f.LocalPath,path,StringComparison.OrdinalIgnoreCase)&&ReceivingAttachment(record,f))){using(NoticeDialog notice=new NoticeDialog("请先处理文件","此文件仍在接收，请等待完成或取消后再删除。"))notice.ShowDialog(this);return;}
            using(ConfirmDialog confirm=new ConfirmDialog("删除这个文件？",path+"\n\n仅删除这个本机文件，聊天记录与对方文件保留。此操作无法撤销。","删除文件",true))if(confirm.ShowDialog(this)!=DialogResult.OK)return;
            if((record.Transfers??new FileTransferState[0]).Any(f=>String.Equals(f.LocalPath,path,StringComparison.OrdinalIgnoreCase)&&ReceivingAttachment(record,f))){using(var notice=new NoticeDialog("请先处理文件","此文件仍在接收，请等待完成或取消后再删除。"))notice.ShowDialog(this);return;}
            try{store.DeleteReceivedFile(record,path);TrackTransfer(record);if(chat!=null&&!chat.IsDisposed)chat.Delivery(record);FileReceiveStatus("已删除本机文件："+Path.GetFileName(path));}
            catch(Exception error){using(NoticeDialog notice=new NoticeDialog("文件删除未完成",error.Message))notice.ShowDialog(this);}
        }
        private bool ReceivingAttachment(ChatRecord record,FileTransferState file)
        {
            string state=file.DisplayStatus()??"";
            return ReceivingTask(record,file.Id)||FileTransferState.ActiveStage(state);
        }
        internal void DeleteReceivedFiles(Peer peer,ChatRecord[] records)
        {
            ChatRecord[] incoming=records.Where(record=>record.PeerId==peer.Id&&record.HasReceivedAttachments).Select(record=>{ChatRecord current;return transferRecords.TryGetValue(TransferKey(record),out current)?current:record;}).ToArray();
            if(incoming.Length==0)return;
            try
            {
                ReceivedFilesDeletionResult planned=store.DeleteReceivedFiles(incoming,false,ReceivingAttachment);
                if(planned.DeletedCount==0&&planned.SkippedDeletedCount==0&&planned.FailedCount==0)
                {
                    string detail=planned.SkippedBusyCount>0?planned.Text:"所选消息中的附件尚未接收保存；如需处理待接收文件，请前往「传输任务」接收或拒绝。";
                    using(var notice=new NoticeDialog("没有可删除的本机文件",detail))notice.ShowDialog(this);
                    return;
                }
                using(var confirm=new ConfirmDialog("删除选中的本机文件？","将删除所选消息中已保存的本机接收文件；聊天记录保留，正在接收或处理的文件及已删除文件自动跳过。此操作无法撤销。","删除文件",true))
                    if(confirm.ShowDialog(this)!=DialogResult.OK)return;
                ReceivedFilesDeletionResult result;
                ChatForm chat;chats.TryGetValue(peer.Id,out chat);
                // 确认弹窗期间可能启动新接收，实际删除时按最新状态逐个跳过。
                try{result=store.DeleteReceivedFiles(incoming,true,ReceivingAttachment);}
                finally
                {
                    // 中途失败时已删除的文件也已落盘，聊天气泡与传输任务必须同步刷新。
                    if(chat!=null&&!chat.IsDisposed)foreach(ChatRecord record in incoming)chat.Delivery(record);
                    foreach(ChatRecord record in incoming)TrackTransfer(record);
                }
                // 有失败项时保留多选，便于解除占用后直接重试。
                if(result.FailedCount==0&&result.SkippedBusyCount==0&&chat!=null&&!chat.IsDisposed)chat.EndSelection();
                FileReceiveStatus(result.Text);
                using(var notice=new NoticeDialog(result.FailedCount==0?"文件删除完成":"部分文件未删除",result.Text))notice.ShowDialog(this);
            }
            catch(Exception error){using(var notice=new NoticeDialog("文件删除未完成",error.Message))notice.ShowDialog(this);}
        }
        internal async System.Threading.Tasks.Task CleanReceivedFiles(IWin32Window owner)
        {
            try
            {
                ChatRecord[] records = await System.Threading.Tasks.Task.Run(() => store.ReceivedFileRecords());
                if (IsDisposed || owner is Control && ((Control)owner).IsDisposed) return;
                Action useCurrentRecords = delegate {
                    for (int index = 0; index < records.Length; index++) {
                        ChatRecord current;
                        if (!records[index].Deleted && transferRecords.TryGetValue(TransferKey(records[index]), out current)) records[index] = current;
                    }
                };
                useCurrentRecords();
                var reviewedPaths = new Dictionary<string,bool>(StringComparer.OrdinalIgnoreCase);
                ReceivedFilesDeletionResult planned = store.DeleteReceivedFiles(records, false, ReceivingAttachment, true, reviewedPaths);
                if (reviewedPaths.Count == 0) {
                    string reason = planned.FailedCount > 0 || planned.SkippedBusyCount > 0 ? planned.Text : "没有需要删除的文件或需要更新的保存路径。";
                    using (var notice = new NoticeDialog("没有可清理的已接收文件", reason)) notice.ShowDialog(owner);
                    return;
                }
                int missing = reviewedPaths.Count - planned.DeletedCount;
                string detail = planned.DeletedCount > 0 ? "将删除 " + planned.DeletedCount + " 个已登记的接收文件，包含当前及以前保存目录中的文件。此操作无法撤销。" : "本次不删除磁盘上的文件。";
                if (missing > 0) detail += "\n有 " + missing + " 个文件已移走或删除，将更新其保存记录。";
                detail += "\n聊天记录保留，正在接收、已修改和新收到的文件不删除。";
                if (planned.FailedCount > 0) detail += "\n无法清理：" + planned.FirstError;
                if (records.Any(r => r.PeerId == "browser-guests" && r.GetLocalFiles().Any(path => reviewedPaths.ContainsKey(path) && reviewedPaths[path]))) detail += "\n来自临时浏览器传输的文件清理后无法重新接收。";
                using (var confirm = new ConfirmDialog("清理已接收文件？", detail, planned.DeletedCount > 0 ? "清理文件" : "更新记录", planned.DeletedCount > 0))
                    if (confirm.ShowDialog(owner) != DialogResult.OK) return;
                ReceivedFilesDeletionResult result;
                useCurrentRecords();
                try { result = store.DeleteReceivedFiles(records, true, ReceivingAttachment, true, reviewedPaths); }
                finally {
                    foreach (ChatRecord record in records.Where(r => !r.Deleted)) {
                        TrackTransfer(record); ChatForm chat;
                        if (chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
                    }
                    transferArchiveRevision++;
                    NotifyTransfersChanged();
                }
                result.FailedCount += planned.FailedCount;
                if (result.FirstError == null) result.FirstError = planned.FirstError;
                FileReceiveStatus(result.Text);
                using (var notice = new NoticeDialog(result.FailedCount == 0 ? "接收文件清理完成" : "部分文件已保留", result.Text)) notice.ShowDialog(owner);
            }
            catch (Exception error) {
                if (!IsDisposed) using (var notice = new NoticeDialog("接收文件清理未完成", error.Message)) notice.ShowDialog(owner);
            }
        }
        internal void Forward(ChatRecord original)
        {
            try
            {
                string[] paths = original.GetLocalFiles();
                string text = original.ForwardText();
                using (ForwardDialog dialog = new ForwardDialog(network.Peers.Where(p => p.Online).ToArray(), paths.Length))
                {
                    if (dialog.ShowDialog(this) != DialogResult.OK) return;
                    ChatForm target = GetOrCreateChat(dialog.Target);
                    target.ForwardContent(text, paths); OpenChat(dialog.Target);
                }
            }
            catch (Exception e) { using (NoticeDialog dialog = new NoticeDialog("转发失败", e.Message)) dialog.ShowDialog(this); }
        }
        private ChatForm GetOrCreateChat(Peer peer)
        {
            ChatForm chat;
            if (!chats.TryGetValue(peer.Id, out chat) || chat.IsDisposed)
            {
                chat = new ChatForm(peer, network, store, this) { TopLevel = false, FormBorderStyle = FormBorderStyle.None, Dock = DockStyle.Fill };
                chats[peer.Id] = chat; chatHost.Controls.Add(chat);
                chat.Enter += delegate { unread.Remove(peer.Id); RefreshPeers(); };
            }
            return chat;
        }
        public void OpenChat(Peer peer)
        {
            peer.Hidden=false; ChatForm chat = GetOrCreateChat(peer);
            if (ActiveChat != null && ActiveChat != chat) { ActiveChat.SaveDraft(); ActiveChat.Hide(); } ActiveChat = chat;
            homeHeader.Hide();
            chat.RefreshPeer(); chat.Show(); chat.BringToFront(); chat.FocusEditor(); unread.Remove(peer.Id); contacts.SelectedId = peer.Id; chatHost.Invalidate(); RefreshPeers(); contacts.Invalidate();
            chat.RefreshLocalFilesAsync();
        }
        internal void FileReceiveStatus(string text) { diagnostics.Record(DiagnosticEvent.FileStatus); if (!IsDisposed) status.Text = text; }
        private bool receivesPosted;
        internal void ScheduleReceives() {
            if(receivesPosted||exiting)return;receivesPosted=true;
            Ui(()=>{receivesPosted=false;ReceiveAutomatically();});
        }
        internal void ReceiveAutomatically()
        {
            if (automaticReceiving || exiting) return;
            automaticReceiving = true;
            try
            {
                foreach(ChatForm chat in chats.Values)if(!chat.IsDisposed)chat.RefreshReceiveEligibility();
                Receives.Drain();
                int startedNow=0;
                while (!exiting&&Receives.ActiveCount<network.Settings.ConcurrentReceiveLimit&&startedNow<network.Settings.ConcurrentReceiveLimit)
                {
                    ChatForm next = chats.Values.Where(c=>!c.IsDisposed&&c.HasAutomaticFile).OrderBy(c=>c.ManualReceiveOrder).FirstOrDefault();
                    if (next == null) break;
                    startedNow++;
                    ObserveReceive(next.ReceiveNextAutomaticAsync());
                }
            }
            catch (Exception e) { FileReceiveStatus("自动接收失败：" + e.GetBaseException().Message); }
            finally { automaticReceiving = false; }
        }
        private async void ObserveReceive(Task task)
        {
            try { await task; }
            catch(Exception error) { if(!IsDisposed)FileReceiveStatus("接收未完成："+error.GetBaseException().Message); }
        }
        internal void CloseChat(ChatForm chat) { chat.SaveDraft(); chat.Hide(); if (ActiveChat == chat) { ActiveChat = null; homeHeader.Show(); contacts.SelectedId = null; chatHost.Invalidate(); contacts.Invalidate(); } }
        private void RefreshFilters() { tabs.Active = filter; for (int i = 0; i < filters.Count; i++) { filters[i].Active = i == filter; filters[i].Invalidate(); } }
        private void RefreshPeers()
        {
            bool persisted=RememberPeerAddresses();
            List<Peer> all = network.Peers.Where(p=>!p.Hidden).ToList(); string query = search.Text.Trim();
            string next = filter + "|" + query + "|" + started + "|" + String.Join("|", all.Select(p => p.Id + p.DisplayName + p.Pinned + p.Online + p.Group + p.Endpoint + p.Host + p.Avatar)) + "|" + String.Join("|", recent) + "|" + String.Join("|", unread.Select(p => p.Key + p.Value)) + "|" + String.Join("|", previews.Values);
            if (next == fingerprint) return; fingerprint = next;
            if(globalSearch!=null)globalSearch.UpdateQuery(query,all);
            var rows = all.Where(p => filter != 2 || p.Online).Where(p => filter != 1 || (unread.ContainsKey(p.Id) && unread[p.Id] > 0))
                .Where(p => (p.DisplayName + " " + p.Nickname + " " + p.Group + " " + p.Host + " " + p.Endpoint + " " + (previews.ContainsKey(p.Id) ? previews[p.Id] : "")).IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0)
                // 手动置顶优先，其余在线优先；同组保留最近消息顺序，不把上线当成新消息。
                .OrderBy(p=>p.Pinned?0:p.Online?1:2).ThenBy(p => recent.Contains(p.Id) ? recent.IndexOf(p.Id) : Int32.MaxValue).ThenBy(p => p.DisplayName,StringComparer.OrdinalIgnoreCase).ThenBy(p=>p.Id,StringComparer.Ordinal)
                .Select(p => new ConversationList.Item { Peer = p, Preview = previews.ContainsKey(p.Id) ? previews[p.Id] : (p.Online ? "在线" : "离线"), Unread = unread.ContainsKey(p.Id) ? unread[p.Id] : 0, Time = times.ContainsKey(p.Id) ? times[p.Id] : default(DateTime) });
            bool searching = query.Length > 0;
            contacts.EmptyText = searching ? "没有找到联系人" : filter == 1 ? "没有未读消息" : filter == 2 ? "当前没有在线联系人" : "暂无会话";
            contacts.EmptyHint = searching ? "换个昵称、备注或消息关键词试试" : "同一局域网内启动飞Q的设备会自动出现";
            contacts.SetItems(rows); foreach(ChatForm chat in chats.Values)if(!chat.IsDisposed)chat.RefreshPeer();
            NotifyTransfersChanged();
            if (started && persisted && refresh.Enabled) status.Text = startupFailure ?? mainHotkeyFailure ?? (all.Count(p => p.Online) + " 人在线 · " + contacts.Items.Count + " 个会话");
        }
        internal void ShowConversationMenu(Peer peer)
        {
            ShowConversationMenu(peer, false);
        }
        internal void ShowConversationMenu(Peer peer, bool managementOnly)
        {
            if(conversationMenu==null)conversationMenu=Theme.Menu();
            foreach(ToolStripItem item in conversationMenu.Items.Cast<ToolStripItem>().ToArray())item.Dispose();
            conversationMenu.Items.Clear();
            conversationMenu.Items.Add("设置备注…",null,delegate { EditConversation(peer); });
            conversationMenu.Items.Add(peer.Pinned?"取消置顶":"置顶会话",null,delegate { ToggleConversationPin(peer); });
            if (!managementOnly) {
                conversationMenu.Items.Add(new ToolStripSeparator());
                conversationMenu.Items.Add("关联旧会话…",null,delegate{AssociateConversation(peer);});
                conversationMenu.Items.Add("浏览共享文件…",null,delegate { OpenShared(peer); });
                conversationMenu.Items.Add("控制 Android 手机…",null,delegate { OpenPhone(peer); });
                if(network.Security!=null&&peer.Fingerprint!=null)conversationMenu.Items.Add("撤销设备信任…",null,delegate {using(ConfirmDialog confirm=new ConfirmDialog("撤销设备信任？","下次连接将重新核对配对码，并撤销该设备未完成的文件邀请。","撤销",true))if(confirm.ShowDialog(this)==DialogResult.OK){try{RevokeDeviceTrust(peer);}catch(Exception error){OnError(error.Message);}}});
                conversationMenu.Items.Add(new ToolStripSeparator());
            }
            conversationMenu.Items.Add("清空聊天记录…",null,delegate { DeleteConversation(peer,true); });
            conversationMenu.Items.Add("删除联系人…",null,delegate { DeleteConversation(peer,false); });
            Theme.StyleMenu(conversationMenu); conversationMenu.PerformLayout();
            conversationMenu.Show(Cursor.Position);
        }
        internal void ToggleConversationPin(Peer peer)
        {
            bool old=peer.Pinned;peer.Pinned=!old;if(!RememberPeerAddresses())peer.Pinned=old;fingerprint=null;RefreshPeers();
        }
        internal void EditConversation(Peer peer)
        {
            using(ConversationDialog dialog=new ConversationDialog(peer,false))if(dialog.ShowDialog(this)==DialogResult.OK) SaveConversationNote(peer, dialog.Note);
        }
        private async void AssociateConversation(Peer target)
        {
            if(network.Security==null||!network.Security.IsTrusted(target.DeviceId,target.Fingerprint)){
                using(var notice=new NoticeDialog("请先重新配对","先向当前设备发送一条消息并在两端核对身份，再关联旧会话。"))notice.ShowDialog(this);return;
            }
            Peer[] previous=network.Peers.Where(peer=>peer.Id!=target.Id&&!peer.Online).ToArray();
            if(previous.Length==0){using(var notice=new NoticeDialog("关联旧会话","没有可关联的离线会话。"))notice.ShowDialog(this);return;}
            using(var choose=new ForwardDialog(previous,0,"选择旧会话","选择此会话")){
                if(choose.ShowDialog(this)!=DialogResult.OK)return;Peer source=choose.Target;
                using(var confirm=new ConfirmDialog("关联旧会话","将「"+source.DisplayName+"」的历史合并到「"+target.DisplayName+"」。旧会话保留，附件文件仍从旧会话打开；旧信任和传输任务不会迁移。","关联并合并",false))if(confirm.ShowDialog(this)!=DialogResult.OK)return;
                try{
                    string device=target.DeviceId,pin=target.Fingerprint;
                    int added=await Task.Run(()=>{if(source.Online||!network.Security.IsTrusted(device,pin))throw new IOException("设备状态已变化，请重新选择并核对身份。");return store.AssociateHistory(source,target);});
                    if(IsDisposed)return;RefreshImportedHistory();OpenChat(target);
                    using(var notice=new NoticeDialog("关联旧会话",added==0?"旧会话已关联，没有新增记录。":"已合并 "+added+" 条记录。"))notice.ShowDialog(this);
                }catch(Exception error){if(!IsDisposed)using(var notice=new NoticeDialog("关联未完成",error.Message))notice.ShowDialog(this);}
            }
        }
        internal void ShowContactProfile(Peer peer) { using(ContactProfileDialog dialog = new ContactProfileDialog(peer, note => SaveConversationNote(peer, note))) dialog.ShowDialog(this); }
        private bool SaveConversationNote(Peer peer, string note)
        {
            string old = peer.Note; peer.Note = note; bool saved = RememberPeerAddresses(); if (!saved) peer.Note = old;
            foreach(ChatForm chat in chats.Values)chat.RefreshPeer();fingerprint=null;RefreshPeers();NotifyTransfersChanged();
            return saved;
        }
        private void DeleteConversation(Peer peer,bool clearOnly)
        {
            using(ConversationDialog dialog=new ConversationDialog(peer,true,clearOnly))if(dialog.ShowDialog(this)==DialogResult.OK){
                ChatForm chat;chats.TryGetValue(peer.Id,out chat);
                if(dialog.DeleteHistory&&((chat!=null&&(chat.PendingFileCount>0||chat.HasPreparingSends))||network.HasActiveOutgoingTransfer(peer.Id))){using(NoticeDialog notice=new NoticeDialog("请先处理文件","此会话还有待接收、准备发送或传输中的任务。请先完成或处理这些任务，再清空记录。"))notice.ShowDialog(this);return;}
                try {
                    if(dialog.DeleteHistory){
                        var incoming=store.IncomingAttachments(peer.Id);
                        if(incoming.Any(record=>record.HasWaitingInvitation())) {
                            using(NoticeDialog notice=new NoticeDialog("请先处理文件","此会话还有待接收文件，请先接收或拒绝。"))notice.ShowDialog(this);
                            return;
                        }
                        foreach(ChatRecord snapshot in retrySnapshots.Values.Where(value=>value.PeerId==peer.Id).ToArray())InvalidateRetry(snapshot);
                        network.CancelUndeliveredOutgoingForPeer(peer.Id);foreach(ChatRecord record in incoming)DeleteIncomingPartials(peer,record);store.ClearHistory(peer.Id);
                        foreach(string key in transferRecords.Where(item=>item.Value.PeerId==peer.Id).Select(item=>item.Key).ToArray())transferRecords.Remove(key);
                        transferArchiveRevision++;NotifyTransfersChanged();if(chat!=null)chat.ClearHistory();previews.Remove(peer.Id);times.Remove(peer.Id);recent.Remove(peer.Id);
                    }
                    bool hidden=peer.Hidden;peer.Hidden=!clearOnly;unread.Remove(peer.Id);
                    if(!RememberPeerAddresses()){peer.Hidden=hidden;fingerprint=null;RefreshPeers();return;}
                    if(!clearOnly&&chat!=null)CloseChat(chat);
                    fingerprint=null;RefreshPeers();
                }catch(Exception e){using(NoticeDialog notice=new NoticeDialog("操作未完成",e.Message))notice.ShowDialog(this);}
            }
        }
        private async void RefreshNetwork()
        {
            if (!started || exiting || !refresh.Enabled) return;
            // 网卡扫描和探测可能等待系统网络；所有入口共用一次后台操作，连点不排队。
            refresh.Enabled = false; status.Text = "正在刷新";
            try
            {
                await System.Threading.Tasks.Task.Run(() => network.Revalidate());
                if (IsDisposed || Disposing || exiting) return;
                RefreshPeers();
                // 联系人快照未变时也结束刷新提示，但保留期间出现的实际错误。
                if (status.Text == "正在刷新") status.Text = startupFailure ?? mainHotkeyFailure ?? (network.Peers.Count(p => !p.Hidden && p.Online) + " 人在线 · " + contacts.Items.Count + " 个会话");
            }
            catch (Exception e) { if (!IsDisposed && !Disposing && !exiting) status.Text = "刷新失败：" + e.Message; }
            finally { if (!IsDisposed && !Disposing) refresh.Enabled = true; }
        }
        private async void AddPeer()
        {
            if(!started)return;
            using(AddressDialog dialog=new AddressDialog(network.Port,network.ConnectionCode)) {
                if(dialog.ShowDialog(this)!=DialogResult.OK)return;
                try {
                    if(dialog.ConnectionString==null){network.Probe(dialog.Endpoint);status.Text="正在查找";return;}
                    PairingCode code=PairingCode.Parse(dialog.ConnectionString);status.Text="正在验证连接码，请在对方设备允许连接…";
                    Peer peer=await Task.Run(()=>network.PairFromCode(code));
                    if(!IsDisposed){status.Text="已完成设备配对";if(peer!=null)OpenChat(peer);}
                }catch(Exception error){if(!IsDisposed)status.Text=error.GetBaseException().Message;}
            }
        }
        private bool checkingUpdates;
        private async void CheckUpdates()
        {
            if(checkingUpdates)return;
            checkingUpdates=true;status.Text="正在检查更新…";
            try {
                UpdateChecker result=await Task.Run(()=>UpdateChecker.Check());
                if(IsDisposed||exiting)return;
                Version current=new Version(typeof(MainForm).Assembly.GetName().Version.ToString(3));
                if(result.Version>current) {
                    status.Text="发现新版 "+result.Version;
                    using(var notice=new ConfirmDialog("发现新版 "+result.Version,"当前版本 "+current,"打开下载页",false))
                        if(notice.ShowDialog(this)==DialogResult.OK)System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(result.Page){UseShellExecute=true});
                }else {
                    status.Text="当前已是最新版本 "+current;
                    using(var notice=new NoticeDialog("检查更新",status.Text))notice.ShowDialog(this);
                }
            }catch(Exception error){if(!IsDisposed&&!exiting){status.Text="检查更新失败";using(var notice=new NoticeDialog("检查更新失败",error is IOException?error.Message:"无法读取更新信息，请稍后重试。"))notice.ShowDialog(this);}}
            finally{checkingUpdates=false;}
        }
        internal void SetChatFontSize(int size)
        {
            int old=network.Settings.ChatFontSize;network.Settings.ChatFontSize=Math.Max(9,Math.Min(18,size));
            try {store.SaveSettings(network.Settings);foreach(ChatForm chat in chats.Values)chat.ApplyAppearance();}
            catch(Exception e){network.Settings.ChatFontSize=old;status.Text="字号保存失败："+e.Message;}
        }
        internal void OpenSettings(SettingsPage page = SettingsPage.General)
        {
            bool enabled = network.Settings.StartWithWindows, startupAvailable = startup != null;
            try { enabled = enabled || startup != null && startup.IsEnabled; }
            catch (Exception e) { startupAvailable = false; status.Text = "启动项读取失败，其他设置仍可保存：" + e.Message; }
            bool restoreFront = Visible && WindowState != FormWindowState.Minimized;
            AppSettings previous = network.Settings;
            AppSettings next = null;
            // 编辑时释放本窗快捷键，使用户能重新录入同一组合；取消或保存失败恢复原设置。
            string hotkeyError = SetMainWindowHotkey(Keys.None);
            if (hotkeyError != null) { status.Text = hotkeyError; return; }
            using (SettingsDialog dialog = new SettingsDialog(previous, store.Root, network.Port, startupAvailable, enabled, page, CleanReceivedFiles, SetMainWindowHotkey,()=>Task.Run(()=>store.CompactHistories()),owner=>{using(var manager=new HistoryStorageDialog(store,network,RefreshImportedHistory))manager.ShowDialog(owner);}))
            {
                if (dialog.ShowDialog(this) != DialogResult.OK)
                {
                    hotkeyError = SetMainWindowHotkey((Keys)previous.MainWindowHotkey);
                    mainHotkeyFailure = hotkeyError;
                    if (hotkeyError != null) status.Text = hotkeyError;
                    if (restoreFront && !IsDisposed) Activate();
                    return;
                }
                next = dialog.Value;
            }
            if (restoreFront && !IsDisposed) Activate();
            next.Window = previous.Window;
            next.TransferWindow = previous.TransferWindow;
            next.GuestWindow = previous.GuestWindow;
            next.HistoryWindow = previous.HistoryWindow;
            next.ClipboardSyncPeers = previous.ClipboardSyncPeers;
            next.GuestLifetimeMinutes = previous.GuestLifetimeMinutes;
            next.SidebarWidth = previous.SidebarWidth;
            next.KnownPeers = previous.KnownPeers;
            next.Conversations = previous.Conversations;
            next.DeviceId = previous.DeviceId;
            try
            {
                if (startupAvailable) { startup.SaveSettings(store, previous, next); startupFailure = null; }
                else store.SaveSettings(next);
                network.Settings = next;
                bool nextDark = next.FollowSystemTheme ? Theme.SystemDark : next.DarkMode;
                string nextAccent = Theme.NormalizeAccent(next.Accent);
                bool themeChanged = nextDark != Theme.Dark || nextAccent != Theme.AccentKey;
                bool appearanceChanged = themeChanged || previous.ChatFontSize != next.ChatFontSize ||
                    !string.Equals(previous.ChatBackground ?? "orbits", next.ChatBackground ?? "orbits", StringComparison.Ordinal) ||
                    !string.Equals(previous.BackgroundImage ?? "", next.BackgroundImage ?? "", StringComparison.OrdinalIgnoreCase);
                bool avatarChanged = !string.Equals(previous.Avatar ?? "", next.Avatar ?? "", StringComparison.Ordinal);
                if (themeChanged) Theme.Change(nextDark, nextAccent);
                if (appearanceChanged) ApplyWallpaper();
                if (appearanceChanged || avatarChanged) foreach (ChatForm chat in chats.Values) chat.ApplyAppearance();
                RefreshFilters();
                RefreshNetwork();
                ReceiveAutomatically();
                if (next.AutoRetryTransfers && !previous.AutoRetryTransfers) { networkRecoveryEpoch++; TriggerAutoRetry(); }
            }
            catch (Exception e)
            {
                hotkeyError = SetMainWindowHotkey((Keys)network.Settings.MainWindowHotkey);
                mainHotkeyFailure = hotkeyError;
                status.Text = "设置保存失败：" + e.Message + (hotkeyError == null ? "" : "；" + hotkeyError);
            }
        }
        private void RefreshImportedHistory() {
            network.RestoreHistoryContacts(store.ImportedConversations());
            foreach(Peer peer in network.Peers){ChatRecord last=store.History(peer.Id,1).LastOrDefault();if(last!=null)Remember(peer,last);}
            // 导入只新增历史；在途记录由原任务持有，不能清空任务表导致当前进度消失。
            transferArchiveRevision++;NotifyTransfersChanged();
            foreach(ChatForm chat in chats.Values)if(!chat.IsDisposed)chat.RefreshHistory();
            fingerprint=null;RefreshPeers();
        }
        internal void OpenShared(Peer peer)
        {
            OpenSecureTool(peer,ToolsHttp.PortFor(peer.Endpoint.Port),"share");
        }
        internal void OpenPhone(Peer peer)
        {
            int port = peer.Endpoint.Port >= 65534 ? peer.Endpoint.Port - 2 : peer.Endpoint.Port + 2;
            OpenSecureTool(peer,port,"remote");
        }
        private async void OpenSecureTool(Peer peer,int port,string mode)
        {
            int epoch=network.TransportEpoch;
            try
            {
                await System.Threading.Tasks.Task.Run(()=>network.VerifyPeer(peer));if(IsDisposed||epoch!=network.TransportEpoch)return;
                ToolsGateway gateway=GetToolGateway(peer,port);
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(gateway.Url+"#"+mode){UseShellExecute=true});
            }
            catch (Exception e) { if (!IsDisposed) using (NoticeDialog notice = new NoticeDialog("连接未完成", e.GetBaseException().Message)) notice.ShowDialog(this); }
        }
        internal void RevokeDeviceTrust(Peer peer)
        {
            string revoked=network.ForgetSecurity(peer);
            if(revoked!=null&&(toolsWindow==null||toolsWindow.IsDisposed))new ToolsPairings(store.Root).ForgetFingerprint(revoked);
            gateways.RemoveAll(gateway=>gateway.IsClosed);
        }
        internal ToolsGateway GetToolGateway(Peer peer,int port)
        {
            gateways.RemoveAll(value=>value.IsClosed);
            ToolsGateway gateway=gateways.FirstOrDefault(value=>value.Matches(peer,port));
            if(gateway!=null)return gateway;
            if(gateways.Count>=8)throw new IOException("已打开 8 个设备工具入口，请等待空闲入口回收后重试。");
            gateway=new ToolsGateway(network.Security,peer,port,network.LoopbackOnly,network);
            gateways.Add(gateway);
            return gateway;
        }
        private void OpenTools()
        {
            try { if (toolsWindow == null || toolsWindow.IsDisposed) toolsWindow = new ToolsWindow(network.Port, network.LoopbackOnly, store.Root, PlainToolsForTests?null:network.Security); toolsWindow.Show(); if (toolsWindow.WindowState == FormWindowState.Minimized) toolsWindow.WindowState = FormWindowState.Normal; toolsWindow.Activate(); }
            catch (Exception e) { using (NoticeDialog notice = new NoticeDialog("共享与远控未开启", "请检查额外 TCP 端口是否被占用。\n" + e.Message)) notice.ShowDialog(this); }
        }
        private void ShowMenu(object sender, EventArgs args)
        {
            // Closed 发生时菜单点击派发可能仍在执行；模态窗口还会开启嵌套消息循环。
            // 菜单跟随主窗口复用和释放，不能在 Closed（包括延迟回调）里销毁它。
            if (mainMenu == null)
            {
                mainMenu = Theme.Menu(); mainMenu.MinimumSize = new Size((int)(236 * DeviceDpi / 96F), 0);
                profileItem = new ProfileMenuItem { Text = network.Settings.Nickname, Detail = "本机 · 端口 " + network.Port, Identity = "device:" + network.Settings.DeviceId, Avatar = network.Settings.Avatar };
                profileItem.Click += delegate { OpenSettings(); };
                mainMenu.Items.Add(profileItem);
                mainMenu.Items.Add(new ToolStripSeparator());
                mainMenu.Items.Add("添加联系人", null, delegate { AddPeer(); }); mainMenu.Items.Add("刷新", null, delegate { RefreshNetwork(); });
                nightItem = new ToolStripMenuItem("夜间模式", null, delegate { ToggleNight(); }) { Tag = "switch" };
                mainMenu.Items.Add(nightItem);
                mainMenu.Items.Add("共享与远控…", null, delegate { OpenTools(); });
                mainMenu.Items.Add("传输任务…", null, delegate { OpenTransfers(); });
                mainMenu.Items.Add("添加到 Windows 发送到菜单…",null,delegate {try{WindowsShare.Install(Environment.GetFolderPath(Environment.SpecialFolder.SendTo),Application.ExecutablePath,store.Root,network.Port);using(NoticeDialog notice=new NoticeDialog("已添加","资源管理器右键文件 → 发送到 → 飞Q。选择联系人后再确认发送。"))notice.ShowDialog(this);}catch(Exception e){OnError(e.Message);}});
                mainMenu.Items.Add("已移除的联系人…", null,delegate {using(ForwardDialog dialog=new ForwardDialog(network.Peers.Where(p=>p.Hidden).ToArray(),-1))if(dialog.ShowDialog(this)==DialogResult.OK)OpenChat(dialog.Target);});
                mainMenu.Items.Add("设置", null, delegate { OpenSettings(); });
                mainMenu.Items.Add("关于", null, delegate { using (AboutDialog dialog = new AboutDialog()) dialog.ShowDialog(this); });
                mainMenu.Items.Add("检查更新", null, delegate { CheckUpdates(); });
                mainMenu.Items.Add(new ToolStripSeparator());
                // 退出会销毁窗口与菜单，先让当前菜单事件返回再执行。
                mainMenu.Items.Add("退出", null, delegate { Ui(ExitApplication); });
                mainMenu.Opening += delegate
                {
                    profileItem.Text = network.Settings.Nickname; profileItem.Detail = "本机 · 端口 " + network.Port; profileItem.Avatar = network.Settings.Avatar;
                    nightItem.Checked = Theme.Dark;
                };
            }
            Theme.StyleMenu(mainMenu); mainMenu.PerformLayout();
            mainMenu.Show((Control)sender, new Point(0, ((Control)sender).Height));
        }
        // 菜单里的夜间开关与设置页共用同一持久化字段，切换后立即重绘并保留当前强调色。
        private void ToggleNight()
        {
            bool previous = network.Settings.DarkMode, follow = network.Settings.FollowSystemTheme, dark = !Theme.Dark;
            network.Settings.DarkMode = dark; network.Settings.FollowSystemTheme = false;
            try { store.SaveSettings(network.Settings); }
            catch (Exception e) { network.Settings.DarkMode = previous; network.Settings.FollowSystemTheme = follow; status.Text = "主题保存失败：" + e.Message; return; }
            Theme.Change(dark, network.Settings.Accent);
            foreach (ChatForm chat in chats.Values) chat.ApplyAppearance();
            RefreshFilters(); ApplyWallpaper();
        }
        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            WindowPlacement saved = network.Settings.Window;
            if (saved != null && saved.Width > 0 && saved.Height > 0)
            {
                // 拔掉显示器或改变分辨率后，至少把整个窗口约束回可见工作区。
                Rectangle requested = new Rectangle(Math.Max(-100000, Math.Min(100000, saved.X)), Math.Max(-100000, Math.Min(100000, saved.Y)), Math.Min(100000, saved.Width), Math.Min(100000, saved.Height));
                Rectangle area = Screen.FromRectangle(requested).WorkingArea;
                MinimumSize = new Size(Math.Min(MinimumWindowWidth, area.Width), Math.Min(MinimumWindowHeight, area.Height));
                int width = Math.Min(area.Width, Math.Max(MinimumSize.Width, requested.Width));
                int height = Math.Min(area.Height, Math.Max(MinimumSize.Height, requested.Height));
                StartPosition = FormStartPosition.Manual;
                Bounds = new Rectangle(Math.Max(area.Left, Math.Min(requested.X, area.Right - width)), Math.Max(area.Top, Math.Min(requested.Y, area.Bottom - height)), width, height);
                if (saved.Maximized) WindowState = FormWindowState.Maximized;
            }
            ApplySidebarWidth();
            windowLoaded = true;
            TrackWindowPlacement(this, EventArgs.Empty);
        }
        protected override void SetVisibleCore(bool value)
        {
            if (value && startInTray)
            {
                startInTray = false;
                // Application.Run 仍需有效窗口句柄派发网络回调；首次不显示，托盘恢复时正常加载布局。
                if (!IsHandleCreated) CreateHandle(); value = false;
            }
            base.SetVisibleCore(value);
        }
        private void TrackWindowPlacement(object sender, EventArgs e)
        {
            if (!windowLoaded || !Visible || WindowState == FormWindowState.Minimized) return;
            Rectangle normal = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
            if (normal.Width <= 0 || normal.Height <= 0) return;
            network.Settings.Window = new WindowPlacement { X = normal.X, Y = normal.Y, Width = normal.Width, Height = normal.Height, Maximized = WindowState == FormWindowState.Maximized };
            windowSaveTimer.Stop(); windowSaveTimer.Start();
        }
        private float SidebarScale { get { using(Graphics dc=Graphics.FromHwnd(IsHandleCreated?Handle:IntPtr.Zero))return dc.DpiX / 96F; } }
        private void ApplySidebarWidth()
        {
            float scale = SidebarScale;
            int requested = network.Settings.SidebarWidth > 0 ? network.Settings.SidebarWidth : 336;
            int minimum = (int)Math.Round(200 * scale);
            int maximum = Math.Max(minimum, Math.Min((int)Math.Round(480 * scale), layout.ClientSize.Width - (int)Math.Round(428 * scale)));
            layout.ColumnStyles[1].Width = (int)Math.Round(8 * scale);
            layout.ColumnStyles[0].Width = Math.Max(minimum, Math.Min(maximum, (int)Math.Round(Math.Max(200, Math.Min(480, requested)) * scale)));
        }
        private void SetSidebarWidth(int width)
        {
            int maximum = Math.Max(200, Math.Min(480, (int)(layout.ClientSize.Width / SidebarScale) - 428));
            network.Settings.SidebarWidth = Math.Max(200, Math.Min(maximum, (int)Math.Round(width / SidebarScale)));
            ApplySidebarWidth();
            ModernWindow.RedrawLayout(layout);
            windowSaveTimer.Stop(); windowSaveTimer.Start();
        }
        private void SaveWindowPlacement()
        {
            if (!windowLoaded) return;
            try { store.SaveSettings(network.Settings); }
            catch (Exception e) { status.Text = "窗口状态保存失败：" + e.Message; }
        }
        internal void Restore() { Show(); if (WindowState == FormWindowState.Minimized) WindowState = network.Settings.Window != null && network.Settings.Window.Maximized ? FormWindowState.Maximized : FormWindowState.Normal; Activate(); }
        public void ExitApplication() { exiting = true; Close(); }
        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            TrackWindowPlacement(this, EventArgs.Empty); windowSaveTimer.Stop(); SaveWindowPlacement();
            if (!exiting && e.CloseReason == CloseReason.UserClosing && network.Settings.CloseToTray) { e.Cancel = true; Hide(); return; }
            exiting = true; base.OnFormClosing(e);
        }
        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed)
            {
                network.NetworkReset-=OnNetworkReset;foreach(ToolsGateway gateway in gateways)gateway.Dispose();gateways.Clear();
                network.ConnectionInterrupted -= OnConnectionInterrupted;
                network.OfferFileCanceled -= OnOfferFileCanceled;
                shareTimer.Stop();shareTimer.Dispose();
                autoRetryTimer.Stop();autoRetryTimer.Dispose();
                clipboardSync.Dispose();
                homeTips.Dispose();
                if (toolsWindow != null) toolsWindow.Dispose();
                if (transferWindow != null) transferWindow.Dispose();
                if (guestWindow != null) guestWindow.Dispose();
                windowSaveTimer.Stop(); SaveWindowPlacement(); windowSaveTimer.Dispose();
                foreach(ChatForm chat in chats.Values)if(!chat.IsDisposed)chat.PrepareForShutdown();
                diagnostics.Record(DiagnosticEvent.Stopped);network.Dispose();
                try { store.CompletePending(); } catch (IOException e) { status.Text = "记录保存失败：" + e.Message; }
                catch (UnauthorizedAccessException e) { status.Text = "记录保存失败：" + e.Message; }
            }
            if (disposing) { Microsoft.Win32.SystemEvents.UserPreferenceChanged -= SystemThemeChanged; Theme.Changed -= ApplyWallpaper; network.PeersChanged -= OnPeersChanged; network.MessageReceived -= OnMessage; network.OfferCanceled -= OnOfferCanceled; network.DeliveryChanged -= OnDelivery; network.Error -= OnError; network.TransferChanged -= OnTransfer; if (mainMenu != null) mainMenu.Dispose(); if(conversationMenu!=null)conversationMenu.Dispose(); if (tray != null) { tray.Visible = false; if (tray.ContextMenuStrip != null) tray.ContextMenuStrip.Dispose(); tray.Dispose(); } foreach (ChatForm chat in chats.Values) chat.Dispose(); }
            base.Dispose(disposing);
        }
    }
}
