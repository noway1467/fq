using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {

        internal void GuestReceived(string path, string name)
        {
            SetLocalFileMissing(path, false);
            var file = new FileTransferState
            {
                Id = 0,
                Name = name,
                Size = new FileInfo(path).Length,
                Percent = 100,
                Status = "已保存",
                LocalPath = path
            };
            TrySave(new ChatRecord
            {
                Packet = ++guestPacket,
                PeerId = "browser-guests",
                Sender = "浏览器访客",
                Time = DateTime.Now,
                Text = "[文件] " + name,
                State = "已保存",
                HasAttachments = true,
                AttachmentNames = new[] { name },
                LocalFiles = new[] { path },
                Transfers = new[] { file }
            });
        }

        internal void OpenGuest()
        {
            try
            {
                if (guestWindow == null || guestWindow.IsDisposed) guestWindow = new GuestWindow(this, network);
                else guestWindow.ReloadAddresses();
                ShowOrActivate(guestWindow, null, guestWindow.RestoreMaximized
                    ? FormWindowState.Maximized : FormWindowState.Normal);
            }
            catch (Exception e)
            {
                OnError("临时传输未开启：" + e.Message);
            }
        }

        internal WindowPlacement TransferWindowPlacement { get { return network.Settings.TransferWindow; } }

        internal void SaveTransferWindowPlacement(WindowPlacement placement)
        {
            network.Settings.TransferWindow = placement;
            try { store.SaveSettings(network.Settings); }
            catch (Exception error) { status.Text = I18n.Dynamic("传输窗口状态保存失败：" + error.Message); }
        }

        internal WindowPlacement GuestWindowPlacement { get { return network.Settings.GuestWindow; } }
        private WindowPlacement pendingHistoryWindow;
        internal WindowPlacement HistoryWindowPlacement { get { return pendingHistoryWindow ?? network.Settings.HistoryWindow; } }

        private readonly Dictionary<string, HistoryDialog> historyWindows = new Dictionary<string, HistoryDialog>();

        internal void OpenHistory(Peer peer, string query = null)
        {
            string id = peer.Id;
            HistoryDialog window;
            if (!historyWindows.TryGetValue(id, out window))
            {
                window = new HistoryDialog(store, peer, this, query ?? "");
                historyWindows.Add(id, window);
                window.Disposed += delegate { historyWindows.Remove(id); };
                window.RecordLocated += target => LocateHistoryRecord(peer, id, target);
            }
            else if (query != null) window.RefreshHistory(query);
            ShowOrActivate(window, null, window.RestoreMaximized ? FormWindowState.Maximized : FormWindowState.Normal);
        }

        private void RefreshHistoryWindow(string peerId)
        {
            HistoryDialog window;
            if (historyWindows.TryGetValue(peerId, out window)) window.RefreshHistory();
        }

        internal void TrackHistoryWindow(WindowPlacement placement)
        {
            // 不同联系人可同时打开，最后一次实际移动或缩放决定下一次的位置。
            pendingHistoryWindow = placement;
            windowSaveTimer.Stop();
            windowSaveTimer.Start();
        }

        internal void FlushHistoryWindow(WindowPlacement placement)
        {
            if (placement == null || pendingHistoryWindow != placement) return;
            windowSaveTimer.Stop();
            SaveWindowPlacement();
        }

        internal void SaveGuestLifetime(int minutes, string unit = AppSettings.GuestUnitMinutes)
        {
            SaveGuestConfig(
                minutes,
                unit,
                network.Settings.GuestAllowUpload,
                network.Settings.GuestAllowText,
                network.Settings.GuestPreferredAddress);
        }

        internal void SaveGuestConfig(
            int minutes, string unit, bool allowUpload, bool allowText, string preferredAddress)
        {
            string normalizedUnit = AppSettings.NormalizeGuestLifetimeUnit(unit);
            if (normalizedUnit.Length == 0) throw new ArgumentException("请选择有效的链接有效期单位。");
            if (normalizedUnit == AppSettings.GuestUnitNever)
            {
                minutes = 0;
            }
            else if (minutes < 1 || minutes > AppSettings.MaxGuestLifetimeMinutes)
            {
                throw new ArgumentException("请输入 1–" + AppSettings.MaxGuestLifetimeMinutes + " 的整数分钟数。");
            }
            int prevMinutes = network.Settings.GuestLifetimeMinutes;
            string prevUnit = network.Settings.GuestLifetimeUnit;
            bool prevUpload = network.Settings.GuestAllowUpload;
            bool prevText = network.Settings.GuestAllowText;
            string prevAddress = network.Settings.GuestPreferredAddress;
            network.Settings.GuestLifetimeUnit = normalizedUnit;
            if (normalizedUnit != AppSettings.GuestUnitNever) network.Settings.GuestLifetimeMinutes = minutes;
            network.Settings.GuestAllowUpload = allowUpload;
            network.Settings.GuestAllowText = allowText;
            network.Settings.GuestPreferredAddress = preferredAddress ?? "";
            try { store.SaveSettings(network.Settings); }
            catch
            {
                network.Settings.GuestLifetimeUnit = prevUnit;
                if (prevUnit != AppSettings.GuestUnitNever) network.Settings.GuestLifetimeMinutes = prevMinutes;
                network.Settings.GuestAllowUpload = prevUpload;
                network.Settings.GuestAllowText = prevText;
                network.Settings.GuestPreferredAddress = prevAddress;
                throw;
            }
        }

        internal void SaveGuestWindowPlacement(WindowPlacement placement)
        {
            network.Settings.GuestWindow = placement;
            try { store.SaveSettings(network.Settings); }
            catch (Exception error) { status.Text = I18n.Dynamic("临时传输窗口状态保存失败：" + error.Message); }
        }

        internal void ShowConversationMenu(Peer peer)
        {
            ShowConversationMenu(peer, false);
        }

        internal void ShowConversationMenu(Peer peer, bool managementOnly)
        {
            if (conversationMenu == null) conversationMenu = Theme.Menu();
            foreach (ToolStripItem item in conversationMenu.Items.Cast<ToolStripItem>().ToArray()) item.Dispose();
            conversationMenu.Items.Clear();
            conversationMenu.Items.Add(I18n.T("设置备注"), null, delegate { EditConversation(peer); });
            conversationMenu.Items.Add(I18n.T(peer.Pinned ? "取消置顶" : "置顶会话"), null, delegate { ToggleConversationPin(peer); });
            if (!managementOnly)
            {
                conversationMenu.Items.Add(new ToolStripSeparator());
                conversationMenu.Items.Add(I18n.T("关联旧会话"), null, delegate { AssociateConversation(peer); });
                conversationMenu.Items.Add(I18n.T("浏览共享文件"), null, delegate { OpenShared(peer); });
                conversationMenu.Items.Add(I18n.T("控制 Android 手机"), null, delegate { OpenPhone(peer); });
                if (network.Security != null && peer.Fingerprint != null)
                {
                    conversationMenu.Items.Add(I18n.T("撤销设备信任"), null, delegate
                    {
                        using (var confirm = new ConfirmDialog(
                            "撤销设备信任？",
                            "下次连接将重新核对配对码，并撤销该设备未完成的文件邀请。",
                            "撤销",
                            true))
                        {
                            if (confirm.ShowDialog(this) == DialogResult.OK)
                            {
                                try { RevokeDeviceTrust(peer); }
                                catch (Exception error) { OnError(error.Message); }
                            }
                        }
                    });
                }
                conversationMenu.Items.Add(new ToolStripSeparator());
            }
            conversationMenu.Items.Add(I18n.T("清空聊天记录"), null, delegate { DeleteConversation(peer, true); });
            conversationMenu.Items.Add(I18n.T("删除联系人"), null, delegate { DeleteConversation(peer, false); });
            Theme.StyleMenu(conversationMenu);
            conversationMenu.PerformLayout();
            conversationMenu.Show(Cursor.Position);
        }

        internal void ToggleConversationPin(Peer peer)
        {
            bool old = peer.Pinned;
            peer.Pinned = !old;
            if (!RememberPeerAddresses()) peer.Pinned = old;
            fingerprint = null;
            RefreshPeers();
        }

        internal void EditConversation(Peer peer)
        {
            using (var dialog = new ConversationDialog(peer, false))
            {
                if (dialog.ShowDialog(this) == DialogResult.OK) SaveConversationNote(peer, dialog.Note);
            }
        }

        private async void AssociateConversation(Peer target)
        {
            if (network.Security == null || !network.Security.IsTrusted(target.DeviceId, target.Fingerprint))
            {
                using (var notice = new NoticeDialog(
                    "请先重新配对", "先向当前设备发送一条消息并在两端核对身份，再关联旧会话。"))
                {
                    notice.ShowDialog(this);
                }
                return;
            }
            Peer[] previous = network.Peers.Where(peer => peer.Id != target.Id && !peer.Online).ToArray();
            if (previous.Length == 0)
            {
                using (var notice = new NoticeDialog("关联旧会话", "没有可关联的离线会话。")) notice.ShowDialog(this);
                return;
            }
            using (var choose = new ForwardDialog(previous, 0, "选择旧会话", "选择此会话"))
            {
                if (choose.ShowDialog(this) != DialogResult.OK) return;
                Peer source = choose.Target;
                string confirmText = "将「" + source.DisplayName + "」的历史合并到「" + target.DisplayName +
                    "」。旧会话保留，附件文件仍从旧会话打开；旧信任和传输任务不会迁移。";
                using (var confirm = new ConfirmDialog("关联旧会话", confirmText, "关联并合并", false))
                {
                    if (confirm.ShowDialog(this) != DialogResult.OK) return;
                }
                try
                {
                    string device = target.DeviceId;
                    string pin = target.Fingerprint;
                    int added = await Task.Run(() =>
                    {
                        if (source.Online || !network.Security.IsTrusted(device, pin))
                        {
                            throw new IOException("设备状态已变化，请重新选择并核对身份。");
                        }
                        return store.AssociateHistory(source, target);
                    });
                    if (IsDisposed) return;
                    RefreshImportedHistory();
                    OpenChat(target);
                    string resultText = added == 0 ? "旧会话已关联，没有新增记录。" : "已合并 " + added + " 条记录。";
                    using (var notice = new NoticeDialog("关联旧会话", resultText)) notice.ShowDialog(this);
                }
                catch (Exception error)
                {
                    if (!IsDisposed)
                    {
                        using (var notice = new NoticeDialog("关联未完成", error.Message)) notice.ShowDialog(this);
                    }
                }
            }
        }

        internal void ShowContactProfile(Peer peer)
        {
            using (var dialog = new ContactProfileDialog(peer, note => SaveConversationNote(peer, note)))
            {
                dialog.ShowDialog(this);
            }
        }

        private bool SaveConversationNote(Peer peer, string note)
        {
            string old = peer.Note;
            peer.Note = note;
            bool saved = RememberPeerAddresses();
            if (!saved) peer.Note = old;
            foreach (ChatForm chat in chats.Values) chat.RefreshPeer();
            fingerprint = null;
            RefreshPeers();
            NotifyTransfersChanged();
            return saved;
        }

        internal void DeleteConversation(Peer peer, bool clearOnly)
        {
            using (var dialog = new ConversationDialog(peer, true, clearOnly))
            {
                if (dialog.ShowDialog(this) != DialogResult.OK) return;
                ChatForm chat;
                chats.TryGetValue(peer.Id, out chat);
                bool hasBusyTasks = dialog.DeleteHistory &&
                    ((chat != null && (chat.PendingFileCount > 0 || chat.HasPreparingSends)) ||
                        network.HasActiveOutgoingTransfer(peer.Id));
                if (hasBusyTasks)
                {
                    using (var notice = new NoticeDialog(
                        "请先处理文件", "此会话还有待接收、准备发送或传输中的任务。请先完成或处理这些任务，再清空记录。"))
                    {
                        notice.ShowDialog(this);
                    }
                    return;
                }
                try
                {
                    if (dialog.DeleteHistory)
                    {
                        var incoming = store.IncomingAttachments(peer.Id);
                        if (incoming.Any(record => record.HasWaitingInvitation()))
                        {
                            using (var notice = new NoticeDialog("请先处理文件", "此会话还有待接收文件，请先接收或拒绝。"))
                            {
                                notice.ShowDialog(this);
                            }
                            return;
                        }
                        foreach (ChatRecord snapshot in retrySnapshots.Values.Where(value => value.PeerId == peer.Id).ToArray())
                        {
                            InvalidateRetry(snapshot);
                        }
                        network.CancelUndeliveredOutgoingForPeer(peer.Id);
                        store.ClearHistory(peer.Id);
                        RefreshHistoryWindow(peer.Id);
                        CleanDeletedHistoryPartials(peer, incoming);
                        string[] peerTransferKeys = transferRecords
                            .Where(item => item.Value.PeerId == peer.Id)
                            .Select(item => item.Key)
                            .ToArray();
                        foreach (string key in peerTransferKeys) transferRecords.Remove(key);
                        transferArchiveRevision++;
                        NotifyTransfersChanged();
                        if (chat != null) chat.ClearHistory();
                        previews.Remove(peer.Id);
                        times.Remove(peer.Id);
                        recent.Remove(peer.Id);
                    }
                    if (!clearOnly && network.ClipboardSyncEnabled(peer)) clipboardSync.SetEnabled(peer, false);
                    bool hidden = peer.Hidden;
                    peer.Hidden = !clearOnly;
                    unread.Remove(peer.Id);
                    if (!RememberPeerAddresses())
                    {
                        peer.Hidden = hidden;
                        fingerprint = null;
                        RefreshPeers();
                        return;
                    }
                    if (!clearOnly)
                    {
                        HistoryDialog window;
                        if (historyWindows.TryGetValue(peer.Id, out window)) window.Close();
                        if (chat != null) CloseChat(chat);
                    }
                    fingerprint = null;
                    RefreshPeers();
                }
                catch (Exception e)
                {
                    using (var notice = new NoticeDialog("操作未完成", e.Message)) notice.ShowDialog(this);
                }
            }
        }

        private void RefreshNetwork() { RunRefresh(RefreshSource.Manual); }

        private async void RunRefresh(RefreshSource source)
        {
            if (!started || exiting || !refresh.Enabled) return;
            RefreshTiming timing = diagnostics.BeginRefresh(source);
            // 网卡扫描和探测可能等待系统网络；所有入口共用一次后台操作，连点不排队。
            refresh.Enabled = false;
            status.Text = I18n.T("正在刷新");
            try
            {
                if (timing != null) timing.Step(RefreshPhase.Queue);
                await Task.Run(() =>
                {
                    network.RevalidateWithTiming(timing);
                    if (timing != null) timing.Step(RefreshPhase.UiWait);
                });
                if (IsDisposed || Disposing || exiting) return;
                if (timing != null) timing.Step(RefreshPhase.RefreshPeers);
                RefreshPeers();
                if (timing != null) timing.Step(RefreshPhase.Status);
                // 联系人快照未变时也结束刷新提示，但保留期间出现的实际错误。
                if (status.Text == I18n.T("正在刷新"))
                {
                    int onlineCount = OnlineVisiblePeers().Length;
                    status.Text = startupFailure ?? mainHotkeyFailure ??
                        I18n.Tf("{0} 人在线 · {1} 个会话", onlineCount, contacts.Items.Count);
                }
            }
            catch (Exception e)
            {
                if (timing != null) timing.Error(e);
                if (!IsDisposed && !Disposing && !exiting) status.Text = I18n.Dynamic("刷新失败：" + e.Message);
            }
            finally
            {
                if (!IsDisposed && !Disposing) refresh.Enabled = true;
                if (timing != null) timing.Finish();
            }
        }

        private ConnectionCodeDialog connectionCodeWindow;

        private void WatchConnectionCode(ConnectionCodeDialog window)
        {
            connectionCodeWindow = window;
            network.ScannedPairingCompleted = () => Ui(() =>
            {
                if (connectionCodeWindow == window) window.DialogResult = DialogResult.OK;
            });
            window.FormClosed += delegate
            {
                if (connectionCodeWindow != window) return;
                network.ScannedPairingCompleted = null;
                connectionCodeWindow = null;
            };
        }

        private async void AddPeer()
        {
            if (!started) return;
            using (var dialog = new AddressDialog(network.Port, network.ConnectionCode))
            {
                dialog.ConnectionCodeShown = WatchConnectionCode;
                if (dialog.ShowDialog(this) != DialogResult.OK) return;
                try
                {
                    if (dialog.ConnectionString == null)
                    {
                        network.Probe(dialog.Endpoint);
                        status.Text = I18n.T("正在查找");
                        return;
                    }
                    PairingCode code = PairingCode.Parse(dialog.ConnectionString);
                    status.Text = I18n.T("正在验证连接码，请在对方设备允许连接…");
                    Peer peer = await Task.Run(() => network.PairFromCode(code));
                    if (!IsDisposed)
                    {
                        status.Text = I18n.T("已完成设备配对");
                        if (peer != null) OpenChat(peer);
                    }
                }
                catch (Exception error)
                {
                    if (!IsDisposed) status.Text = I18n.Dynamic(error.GetBaseException().Message);
                }
            }
        }


        internal void SetChatFontSize(int size)
        {
            int old = network.Settings.ChatFontSize;
            network.Settings.ChatFontSize = Math.Max(9, Math.Min(18, size));
            try
            {
                store.SaveSettings(network.Settings);
                foreach (ChatForm chat in chats.Values) chat.ApplyAppearance();
            }
            catch (Exception e)
            {
                network.Settings.ChatFontSize = old;
                status.Text = I18n.Dynamic("字号保存失败：" + e.Message);
            }
        }

        internal void OpenSettings(SettingsPage page = SettingsPage.General)
        {
            bool enabled = network.Settings.StartWithWindows;
            bool startupAvailable = startup != null;
            try { enabled = enabled || (startup != null && startup.IsEnabled); }
            catch (Exception e)
            {
                startupAvailable = false;
                status.Text = I18n.Dynamic("启动项读取失败，其他设置仍可保存：" + e.Message);
            }
            bool restoreFront = Visible && WindowState != FormWindowState.Minimized;
            AppSettings previous = network.Settings;
            AppSettings next = null;
            // 编辑时释放本窗快捷键，使用户能重新录入同一组合；取消或保存失败恢复原设置。
            string hotkeyError = SetMainWindowHotkey(Keys.None);
            if (hotkeyError != null)
            {
                status.Text = I18n.Dynamic(hotkeyError);
                return;
            }
            using (var dialog = new SettingsDialog(
                previous,
                store.Root,
                network.Port,
                startupAvailable,
                enabled,
                page,
                CleanReceivedFiles,
                SetMainWindowHotkey,
                () => Task.Run(() => store.CompactHistories()),
                owner =>
                {
                    using (var manager = new HistoryStorageDialog(store, network, RefreshImportedHistory))
                    {
                        manager.ShowDialog(owner);
                    }
                },
                ConnectionDetailsText,
                owner =>
                {
                    using (var cleanup = new HistoryCleanupDialog(store, network, this)) cleanup.ShowDialog(owner);
                }, diagnostics))
            {
                if (dialog.ShowDialog(this) != DialogResult.OK)
                {
                    hotkeyError = SetMainWindowHotkey((Keys)previous.MainWindowHotkey);
                    mainHotkeyFailure = hotkeyError;
                    if (hotkeyError != null) status.Text = I18n.Dynamic(hotkeyError);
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
            next.GuestLifetimeUnit = previous.GuestLifetimeUnit;
            if (previous.GuestLifetimeUnit != AppSettings.GuestUnitNever)
            {
                next.GuestLifetimeMinutes = previous.GuestLifetimeMinutes;
            }
            next.GuestAllowUpload = previous.GuestAllowUpload;
            next.GuestAllowText = previous.GuestAllowText;
            next.GuestPreferredAddress = previous.GuestPreferredAddress;
            next.SidebarWidth = previous.SidebarWidth;
            next.KnownPeers = previous.KnownPeers;
            next.Conversations = previous.Conversations;
            next.DeviceId = previous.DeviceId;
            try
            {
                if (startupAvailable)
                {
                    startup.SaveSettings(store, previous, next);
                    startupFailure = null;
                }
                else
                {
                    store.SaveSettings(next);
                }
                network.Settings = next;
                ScheduleUpdateCheck();
                bool languageChanged = !String.Equals(
                    AppSettings.NormalizeLanguage(previous.Language),
                    AppSettings.NormalizeLanguage(next.Language),
                    StringComparison.Ordinal);
                if (languageChanged) I18n.Configure(next.Language);
                bool nextDark = next.FollowSystemTheme ? Theme.SystemDark : next.DarkMode;
                string nextAccent = Theme.NormalizeAccent(next.Accent);
                bool themeChanged = nextDark != Theme.Dark || nextAccent != Theme.AccentKey;
                bool appearanceChanged = themeChanged ||
                    previous.ChatFontSize != next.ChatFontSize ||
                    !String.Equals(
                        previous.ChatBackground ?? "orbits", next.ChatBackground ?? "orbits", StringComparison.Ordinal) ||
                    !String.Equals(
                        previous.BackgroundImage ?? "", next.BackgroundImage ?? "", StringComparison.OrdinalIgnoreCase);
                bool avatarChanged = !String.Equals(previous.Avatar ?? "", next.Avatar ?? "", StringComparison.Ordinal);
                bool profileChanged = avatarChanged
                    || !String.Equals(previous.Nickname, next.Nickname, StringComparison.Ordinal)
                    || !String.Equals(previous.Group, next.Group, StringComparison.Ordinal);
                if (themeChanged) Theme.Change(nextDark, nextAccent);
                if (appearanceChanged) ApplyWallpaper();
                if (appearanceChanged || avatarChanged) foreach (ChatForm chat in chats.Values) chat.ApplyAppearance();
                if (languageChanged) ApplyLanguage();
                RefreshFilters();
                if (profileChanged) RunRefresh(RefreshSource.Profile);
                ReceiveAutomatically();
                if (next.AutoRetryTransfers && !previous.AutoRetryTransfers)
                {
                    // 上次关闭开关后立即退出时，补齐尚未写回的停止状态再扫描。
                    StopWaitingTexts(network.Peers.Select(p => p.Id).Concat(chats.Keys), ChatRecord.StoppedText);
                    networkRecoveryEpoch++;
                    TriggerAutoRetry();
                }
                else if (previous.AutoRetryTransfers && !next.AutoRetryTransfers)
                {
                    autoRetryTimer.Stop();
                    autoRetryAgain = false;
                    networkRecoveryEpoch++;
                    StopWaitingTexts(network.Peers.Select(p => p.Id).Concat(chats.Keys), ChatRecord.StoppedText);
                    foreach (ChatForm chat in chats.Values.ToArray()) chat.ResumeSendPreparations();
                }
                else if (next.AutoRetryTransfers && next.AutoReceiveFiles && !previous.AutoReceiveFiles)
                {
                    TriggerAutoRetry();
                }
            }
            catch (Exception e)
            {
                hotkeyError = SetMainWindowHotkey((Keys)network.Settings.MainWindowHotkey);
                mainHotkeyFailure = hotkeyError;
                status.Text = I18n.Dynamic("设置保存失败：" + e.Message + (hotkeyError == null ? "" : "；" + hotkeyError));
            }
        }

        private void RefreshImportedHistory()
        {
            network.RestoreHistoryContacts(store.ImportedConversations());
            foreach (Peer peer in network.Peers)
            {
                ChatRecord last = store.History(peer.Id, 1).LastOrDefault();
                if (last != null) Remember(peer, last);
            }
            // 导入只新增历史；在途记录由原任务持有，不能清空任务表导致当前进度消失。
            transferArchiveRevision++;
            NotifyTransfersChanged();
            foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.RefreshHistory();
            foreach (HistoryDialog window in historyWindows.Values) window.RefreshHistory();
            fingerprint = null;
            RefreshPeers();
        }

        internal void OpenShared(Peer peer)
        {
            OpenSecureTool(peer, ToolsHttp.PortFor(peer.Endpoint.Port), "share");
        }

        internal void OpenPhone(Peer peer)
        {
            int port = peer.Endpoint.Port >= 65534 ? peer.Endpoint.Port - 2 : peer.Endpoint.Port + 2;
            OpenSecureTool(peer, port, "remote");
        }

        private async void OpenSecureTool(Peer peer, int port, string mode)
        {
            int epoch = network.TransportEpoch;
            try
            {
                await Task.Run(() => network.VerifyPeer(peer));
                if (IsDisposed || epoch != network.TransportEpoch) return;
                ToolsGateway gateway = GetToolGateway(peer, port);
                Process.Start(new ProcessStartInfo(gateway.Url + "#" + mode) { UseShellExecute = true });
            }
            catch (Exception e)
            {
                if (!IsDisposed)
                {
                    using (var notice = new NoticeDialog("连接未完成", e.GetBaseException().Message))
                    {
                        notice.ShowDialog(this);
                    }
                }
            }
        }

        internal void RevokeDeviceTrust(Peer peer)
        {
            StopWaitingTexts(new[] { peer.Id }, "设备信任已撤销，已停止发送");
            string revoked = network.ForgetSecurity(peer);
            if (revoked != null && (toolsWindow == null || toolsWindow.IsDisposed))
            {
                new ToolsPairings(store.Root).ForgetFingerprint(revoked);
            }
            gateways.RemoveAll(gateway => gateway.IsClosed);
        }

        internal ToolsGateway GetToolGateway(Peer peer, int port)
        {
            gateways.RemoveAll(value => value.IsClosed);
            ToolsGateway gateway = gateways.FirstOrDefault(value => value.Matches(peer, port));
            if (gateway != null) return gateway;
            if (gateways.Count >= 8) throw new IOException("已打开 8 个设备工具入口，请等待空闲入口回收后重试。");
            gateway = new ToolsGateway(network.Security, peer, port, network.LoopbackOnly, network);
            gateways.Add(gateway);
            return gateway;
        }

        private void OpenTools()
        {
            try
            {
                if (toolsWindow == null || toolsWindow.IsDisposed)
                {
                    toolsWindow = new ToolsWindow(
                        network.Port, network.LoopbackOnly, store.Root, PlainToolsForTests ? null : network.Security);
                }
                ShowOrActivate(toolsWindow);
            }
            catch (Exception e)
            {
                using (var notice = new NoticeDialog("共享与远控未开启", "请检查额外 TCP 端口是否被占用。\n" + e.Message))
                {
                    notice.ShowDialog(this);
                }
            }
        }

        private void ShowMenu(object sender, EventArgs args)
        {
            // Closed 发生时菜单点击派发可能仍在执行；模态窗口还会开启嵌套消息循环。
            // 菜单跟随主窗口复用和释放，不能在 Closed（包括延迟回调）里销毁它。
            if (mainMenu == null)
            {
                mainMenu = Theme.Menu();
                mainMenu.MinimumSize = new Size((int)(236 * DeviceDpi / 96F), 0);
                profileItem = new ProfileMenuItem
                {
                    Text = network.Settings.Nickname,
                    Detail = I18n.Tf("本机 · 端口 {0}", network.Port),
                    Identity = "device:" + network.Settings.DeviceId,
                    Avatar = network.Settings.Avatar
                };
                profileItem.Click += delegate { OpenSettings(); };
                mainMenu.Items.Add(profileItem);
                mainMenu.Items.Add(new ToolStripSeparator());
                mainMenu.Items.Add(I18n.T("添加联系人"), null, delegate { AddPeer(); });
                mainMenu.Items.Add(I18n.T("刷新"), null, delegate { RefreshNetwork(); });
                var themeModes = new ThemeModeMenu(homeTips, SetThemeMode);
                mainMenu.Items.Add(themeModes);
                mainMenu.Items.Add(I18n.T("共享与远控"), null, delegate { OpenTools(); });
                mainMenu.Items.Add(I18n.T("传输任务"), null, delegate { OpenTransfers(); });
                mainMenu.Items.Add(I18n.T("添加到 Windows 发送到菜单"), null, delegate
                {
                    try
                    {
                        WindowsShare.Install(
                            Environment.GetFolderPath(Environment.SpecialFolder.SendTo),
                            Application.ExecutablePath,
                            store.Root,
                            network.Port);
                        using (var notice = new NoticeDialog(
                            "已添加", "资源管理器右键文件 → 发送到 → 飞Q。选择联系人后再确认发送。"))
                        {
                            notice.ShowDialog(this);
                        }
                    }
                    catch (Exception e)
                    {
                        OnError(e.Message);
                    }
                });
                mainMenu.Items.Add(I18n.T("已移除的联系人"), null, delegate
                {
                    using (var dialog = new ForwardDialog(network.Peers.Where(p => p.Hidden).ToArray(), -1))
                    {
                        if (dialog.ShowDialog(this) == DialogResult.OK) OpenChat(dialog.Target);
                    }
                });
                mainMenu.Items.Add(I18n.T("设置"), null, delegate { OpenSettings(); });
                mainMenu.Items.Add(I18n.T("关于"), null, delegate { OpenSettings(SettingsPage.About); });
                mainMenu.Items.Add(new ToolStripSeparator());
                // 退出会销毁窗口与菜单，先让当前菜单事件返回再执行。
                mainMenu.Items.Add(I18n.T("退出"), null, delegate { Ui(ExitApplication); });
                mainMenu.Opening += delegate
                {
                    profileItem.Text = network.Settings.Nickname;
                    profileItem.Detail = I18n.Tf("本机 · 端口 {0}", network.Port);
                    profileItem.Avatar = network.Settings.Avatar;
                    themeModes.UpdateMode(network.Settings);
                };
            }
            Theme.StyleMenu(mainMenu);
            mainMenu.PerformLayout();
            mainMenu.Show((Control)sender, new Point(0, ((Control)sender).Height));
        }

        private void SetThemeMode(ThemeMode mode)
        {
            bool previous = network.Settings.DarkMode;
            bool follow = network.Settings.FollowSystemTheme;
            bool automatic = mode == ThemeMode.Automatic;
            bool dark = automatic ? Theme.SystemDark : mode == ThemeMode.Night;
            if (follow == automatic && dark == Theme.Dark) return;
            network.Settings.DarkMode = dark;
            network.Settings.FollowSystemTheme = automatic;
            try
            {
                store.SaveSettings(network.Settings);
            }
            catch (Exception e)
            {
                network.Settings.DarkMode = previous;
                network.Settings.FollowSystemTheme = follow;
                status.Text = I18n.Dynamic("主题保存失败：" + e.Message);
                return;
            }
            if (Theme.Dark != dark) ApplyThemeMode(dark);
            else mainMenu.Items.OfType<ThemeModeMenu>().Single().UpdateMode(network.Settings);
        }
    }
}
