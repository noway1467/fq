using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool RegisterHotKey(IntPtr window, int id, uint modifiers, uint key);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool UnregisterHotKey(IntPtr window, int id);

        internal static bool ValidMainWindowHotkey(Keys keys)
        {
            if (keys == Keys.None) return true;
            Keys key = keys & Keys.KeyCode;
            return (keys & ~(Keys.KeyCode | Keys.Control | Keys.Alt | Keys.Shift)) == 0 &&
                (keys & (Keys.Control | Keys.Alt)) != 0 &&
                Enum.IsDefined(typeof(Keys), key) &&
                key >= Keys.Back && (int)key <= 254 &&
                key != Keys.ShiftKey && key != Keys.ControlKey && key != Keys.Menu &&
                key != Keys.LShiftKey && key != Keys.RShiftKey &&
                key != Keys.LControlKey && key != Keys.RControlKey &&
                key != Keys.LMenu && key != Keys.RMenu &&
                key != Keys.LWin && key != Keys.RWin &&
                key != Keys.F12 && key != Keys.ProcessKey && key != Keys.Packet &&
                !(key == Keys.Delete && (keys & (Keys.Control | Keys.Alt)) == (Keys.Control | Keys.Alt));
        }

        internal string SetMainWindowHotkey(Keys keys)
        {
            if (!ValidMainWindowHotkey(keys)) return "快捷键须包含 Ctrl 或 Alt；不可使用 F12 或 Ctrl+Alt+Delete";
            if (keys == registeredMainHotkey)
            {
                mainHotkeyFailure = null;
                return null;
            }
            int nextId = mainHotkeyId == 942 ? 943 : 942;
            uint modifiers = 0x4000;
            if ((keys & Keys.Alt) != 0) modifiers |= 1;
            if ((keys & Keys.Control) != 0) modifiers |= 2;
            if ((keys & Keys.Shift) != 0) modifiers |= 4;
            if (keys != Keys.None && !RegisterHotKey(Handle, nextId, modifiers, (uint)(keys & Keys.KeyCode)))
            {
                int error = Marshal.GetLastWin32Error();
                return error == 1409
                    ? "快捷键已被其他程序占用，请更换组合键"
                    : "快捷键注册失败（Windows 错误 " + error + "）";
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
                if (mainHotkeyFailure != null) status.Text = I18n.Dynamic(mainHotkeyFailure);
            }
        }

        protected override void OnHandleDestroyed(EventArgs e)
        {
            if (registeredMainHotkey != Keys.None) UnregisterHotKey(Handle, mainHotkeyId);
            registeredMainHotkey = Keys.None;
            base.OnHandleDestroyed(e);
        }

        protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
        {
            if (Enabled && Visible && !IsDisposed && !Disposing &&
                (ActiveControl == null || ActiveControl.GetType().Name != "HotkeyBox"))
            {
                if (keyData == (Keys.Control | Keys.F))
                {
                    search.Focus();
                    search.SelectAll();
                    return true;
                }
                if (keyData == (Keys.Control | Keys.Shift | Keys.F))
                {
                    if (ActiveChat != null && !ActiveChat.IsDisposed && ActiveChat.Visible)
                    {
                        OpenHistory(ActiveChat.Peer);
                        return true;
                    }
                }
                if (keyData == Keys.Escape)
                {
                    if ((search.Focused || searchBox.ContainsFocus) && search.TextLength > 0)
                    {
                        search.Clear();
                        return true;
                    }
                    if (ActiveChat != null && !ActiveChat.IsDisposed && ActiveChat.Visible &&
                        ActiveChat.HandleEscape())
                    {
                        return true;
                    }
                    if (search.TextLength > 0)
                    {
                        search.Clear();
                        return true;
                    }
                }
                if (keyData == (Keys.Alt | Keys.Up) || keyData == (Keys.Alt | Keys.Down))
                {
                    if (contacts.SelectAdjacent(keyData == (Keys.Alt | Keys.Down) ? 1 : -1))
                    {
                        return true;
                    }
                }
            }
            return base.ProcessCmdKey(ref msg, keyData);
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


        private void SystemThemeChanged(object sender, Microsoft.Win32.UserPreferenceChangedEventArgs e)
        {
            Ui(ApplySystemTheme);
        }

        private void ApplySystemTheme()
        {
            if (!network.Settings.FollowSystemTheme) return;
            bool dark = Theme.SystemDark;
            if (Theme.Dark != dark) ApplyThemeMode(dark);
        }

        private void ApplyThemeMode(bool dark)
        {
            Theme.Change(dark, network.Settings.Accent);
            foreach (ChatForm chat in chats.Values) chat.ApplyAppearance();
            RefreshFilters();
            if (mainMenu != null && mainMenu.Visible)
            {
                mainMenu.BackColor = Theme.Surface;
                mainMenu.ForeColor = Theme.Ink;
                mainMenu.Items.OfType<ThemeModeMenu>().Single().UpdateMode(network.Settings);
                mainMenu.Invalidate(true);
            }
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
            try
            {
                BeginInvoke((MethodInvoker)delegate
                {
                    if (!IsDisposed && !Disposing) action();
                });
            }
            catch (InvalidOperationException) { }
        }

        public void NetworkStarted()
        {
            bool firstStart = !started;
            if (firstStart) networkRecoveryEpoch++;
            if (!started) RestoreCompletedOutgoingHistory();
            if (!started) diagnostics.Record(DiagnosticEvent.Started);
            started = true;
            if (firstStart) GuestShares.Restore();
            Interlocked.Exchange(ref peersRefreshQueued, 0);
            RefreshPeers();
            if (store.Warning != null) status.Text = I18n.Dynamic(store.Warning);
            if (!toolsRestored)
            {
                toolsRestored = true;
                try
                {
                    ToolsPreferences.State saved = new ToolsPreferences(store.Root).Value;
                    if (saved.ShareEnabled || saved.RemoteEnabled)
                    {
                        toolsWindow = new ToolsWindow(
                            network.Port, network.LoopbackOnly, store.Root, PlainToolsForTests ? null : network.Security);
                        toolsWindow.PrepareRestoredWindow();
                    }
                }
                catch (Exception e)
                {
                    status.Text = I18n.Dynamic("共享与远控未恢复：" + e.Message);
                }
            }
            UpdateAutoRetryPresence();
            // 启动前已处理过在线通知时，在线集合不会再变化，仍须补扫已保存的失败任务。
            if (firstStart) TriggerAutoRetry();
        }

        internal void PrepareNetworkCallbacks()
        {
            if (!IsHandleCreated) CreateHandle();
            network.NetworkReset += OnNetworkReset;
        }

        internal readonly TransferFailureFeedback.Tracker FailureTracker =
            new TransferFailureFeedback.Tracker();

        internal string ConnectionDetailsText()
        {
            string net = network.NetworkAvailable
                ? I18n.Dynamic(network.NetworkStatus)
                : I18n.T("等待 Wi-Fi、热点或以太网恢复");
            return I18n.Tf("当前网络：{0}", net)
                + "\n" + I18n.Tf("监听端口：UDP / TCP {0}", network.Port)
                + "\n" + I18n.Tf("最近失败：{0}", I18n.Dynamic(FailureTracker.SummaryText));
        }

        internal string RecordAndFormatFailure(Exception error, string rawMessage = null)
        {
            FailureTracker.Record(error, rawMessage, false);
            return TransferFailureFeedback.FormatUserMessage(error, rawMessage);
        }

        // 网关自己在网络回调中同步关闭；延后的 UI 清理只能移除旧实例，不能误关新网关。
        private void OnNetworkReset()
        {
            FailureTracker.Clear();
            ToolsWindow current = toolsWindow;
            if (current != null && !current.IsDisposed) current.NetworkReset();
            Ui(() =>
            {
                autoRetryTimer.Stop();
                autoRetryAgain = false;
                networkRecoveryEpoch++;
                lastOnlinePeers.Clear();
                foreach (ChatForm chat in chats.Values.ToArray()) if (!chat.IsDisposed) chat.NetworkInterrupted();
                gateways.RemoveAll(gateway => gateway.IsClosed);
                bool anyChanged = false;
                foreach (ChatRecord record in transferRecords.Values)
                {
                    bool changed = false;
                    foreach (FileTransferState file in record.Transfers ?? new FileTransferState[0])
                    {
                        changed = file.ClearReplay() || changed;
                    }
                    anyChanged = anyChanged || changed;
                    ChatForm chat;
                    if (changed && chats.TryGetValue(record.PeerId, out chat) && !chat.IsDisposed) chat.Delivery(record);
                }
                if (anyChanged) NotifyTransfersChanged();
            });
        }

        private bool RememberPeerAddresses()
        {
            List<Peer> peers = network.Peers;
            Peer.UpdateConversationNames(peers);
            string[] previous = network.Settings.KnownPeers ?? new string[0];
            string[] next = AppSettings.NormalizeKnownPeers(peers.Select(p => p.Endpoint.ToString()).Concat(previous));
            SavedConversation[] old = SavedConversation.Normalize(network.Settings.Conversations);
            SavedConversation[] current = SavedConversation.Normalize(peers.Select(p => new SavedConversation
            {
                Endpoint = p.Endpoint.ToString(),
                Login = p.Login,
                Host = p.Host,
                Nickname = p.Nickname,
                Group = p.Group,
                Note = p.Note,
                Pinned = p.Pinned,
                Hidden = p.Hidden,
                ConversationNumber = p.ConversationNumber,
                DeviceId = p.DeviceId,
                Avatar = p.Avatar,
                Fingerprint = p.Fingerprint,
                ConversationId = p.Id,
                Preview = previews.ContainsKey(p.Id) ? previews[p.Id] : "",
                Unread = unread.ContainsKey(p.Id) ? unread[p.Id] : 0,
                MessageUtcTicks = times.ContainsKey(p.Id) && times[p.Id] != default(DateTime)
                    ? times[p.Id].ToUniversalTime().Ticks
                    : 0
            }));
            bool same = new HashSet<string>(previous).SetEquals(next) &&
                old.Length == current.Length &&
                old.Zip(current, (a, b) => a.SameAs(b)).All(equal => equal);
            if (same) return true;
            network.Settings.KnownPeers = next;
            network.Settings.Conversations = current;
            try
            {
                store.SaveSettings(network.Settings);
                return true;
            }
            catch (Exception e)
            {
                network.Settings.KnownPeers = previous;
                network.Settings.Conversations = old;
                status.Text = I18n.Dynamic("会话资料保存失败：" + e.Message);
                return false;
            }
        }

        private void OnPeersChanged()
        {
            if (!IsHandleCreated || IsDisposed || Disposing || Interlocked.Exchange(ref peersRefreshQueued, 1) != 0)
            {
                return;
            }
            // 广播应答可能成批到达，只排一个刷新，避免联系人快照与配置写入占满 UI 队列。
            Ui(() =>
            {
                Interlocked.Exchange(ref peersRefreshQueued, 0);
                RefreshPeers();
                foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.RefreshPeer();
                UpdateAutoRetryPresence();
                ScheduleReceives();
            });
        }

        private void OnError(string text)
        {
            diagnostics.Record(DiagnosticEvent.NetworkError);
            FailureTracker.Record(null, text, true);
            Ui(() => status.Text = I18n.Dynamic(text));
        }

        private void OnConnectionInterrupted()
        {
            diagnostics.Record(DiagnosticEvent.ConnectionInterrupted);
        }

        internal bool ConfirmSecurity(string name, string code)
        {
            bool scanned = code.StartsWith("QR\n", StringComparison.Ordinal);
            if (scanned) code = code.Substring(3);
            if (IsDisposed || Disposing || !IsHandleCreated) return false;
            Func<bool> confirm = () =>
            {
                if (IsDisposed || Disposing) return false;
                using (var dialog = ConfirmDialog.Pairing(name, code, scanned))
                using (var timeout = new System.Windows.Forms.Timer { Interval = 30000 })
                {
                    timeout.Tick += delegate { dialog.DialogResult = DialogResult.Cancel; };
                    timeout.Start();
                    Form owner = scanned ? connectionCodeWindow : null;
                    return dialog.ShowDialog(owner ?? this) == DialogResult.OK;
                }
            };
            try { return InvokeRequired ? (bool)Invoke(confirm) : confirm(); }
            catch (InvalidOperationException) { return false; }
        }

        private void Remember(Peer peer, ChatRecord record)
        {
            recent.Remove(peer.Id);
            recent.Insert(0, peer.Id);
            if (recent.Count > 1000) recent.RemoveAt(1000);
            previews[peer.Id] = (record.Outgoing ? "你：" : "") + record.Text;
            times[peer.Id] = record.Time;
        }

        internal void CommitRecord(ChatRecord record)
        {
            store.Append(record);
            ForgetFinishedAttempts(record);
        }

        internal void TrySave(ChatRecord record)
        {
            // 切网或撤销信任可改变失败原因，仍属于同一次原件检查。删除和取消另有显式失效入口。
            if (record.Deleted || !record.CanRetryManually || !record.HasAttachments) InvalidateRetry(record);
            TrackTransfer(record);
            try
            {
                CommitRecord(record);
            }
            catch (Exception e) { status.Text = I18n.Dynamic("记录保存失败：" + e.Message); }
        }

        private static string DraftPreview(string text)
        {
            if (String.IsNullOrWhiteSpace(text)) return null;
            // 与会话预览使用同一长度，完整草稿仍由编辑器和本地存储持有。
            string prefix = Protocol.Prefix(text.TrimStart(), 160);
            return MessageText.NormalizeLineBreaks(prefix).Replace('\n', ' ').TrimEnd();
        }

        private string LoadDraftPreview(string peerId)
        {
            string preview;
            if (draftPreviews.TryGetValue(peerId, out preview)) return preview;
            try
            {
                preview = DraftPreview(store.LoadDraft(peerId));
                draftPreviews[peerId] = preview;
                return preview;
            }
            // 预览读取失败不缓存空值；打开会话时由编辑器报告原始读取错误。
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
        }

        internal void SaveDraft(string peerId, string text)
        {
            try
            {
                store.SaveDraft(peerId, text);
            }
            catch (Exception e)
            {
                status.Text = I18n.Dynamic("草稿保存失败：" + e.Message);
                return;
            }
            // 文本提交期间发送线程持有网络锁，草稿保存无需重新取联系人和传输快照。
            string preview = DraftPreview(text);
            draftPreviews[peerId] = preview;
            if (!exiting && !IsDisposed && !Disposing) contacts.UpdateDraft(peerId, preview);
        }

        internal void Sent(Peer peer, ChatRecord record)
        {
            if (record.State == ChatRecord.WaitingText) store.Append(record);
            else TrackTransfer(record);
            Remember(peer, record);
            RefreshPeers();
            if (record.State == ChatRecord.WaitingText) TriggerAutoRetry();
        }

        private ChatForm GetOrCreateChat(Peer peer)
        {
            ChatForm chat;
            if (!chats.TryGetValue(peer.Id, out chat) || chat.IsDisposed)
            {
                chat = new ChatForm(peer, network, store, this)
                {
                    TopLevel = false,
                    FormBorderStyle = FormBorderStyle.None,
                    Dock = DockStyle.Fill
                };
                chats[peer.Id] = chat;
                chatHost.Controls.Add(chat);
                chat.Enter += delegate
                {
                    if (unread.Remove(peer.Id)) RefreshPeers();
                };
            }
            return chat;
        }

        public void OpenChat(Peer peer)
        {
            bool unhid = peer.Hidden;
            peer.Hidden = false;
            ChatForm chat = GetOrCreateChat(peer);
            bool sameActive = ActiveChat == chat && !chat.IsDisposed && chat.Visible;
            ChatForm previous = sameActive ? null : ActiveChat;
            if (!sameActive)
            {
                FreezeRedraw(chatHost, delegate
                {
                    if (previous != null && previous != chat)
                    {
                        previous.OnChatDeactivated();
                        previous.Hide();
                    }
                    ActiveChat = chat;
                    homeHeader.Hide();
                    chat.RefreshPeer();
                    chat.Show();
                    chat.OnChatActivated();
                    chat.BringToFront();
                }, chat.FocusEditor);
            }
            bool clearedUnread = unread.Remove(peer.Id);
            contacts.SelectedId = peer.Id;
            if (sameActive) chat.FocusEditor();
            if (previous != null && previous != chat && !previous.IsDisposed) previous.SaveDraft();
            if (!sameActive || clearedUnread || unhid) RefreshPeers();
            contacts.Invalidate();
            if (!sameActive) chat.RefreshLocalFilesAsync();
        }

        internal void FileReceiveStatus(string text)
        {
            diagnostics.Record(DiagnosticEvent.FileStatus);
            if (!IsDisposed) status.Text = I18n.Dynamic(text);
        }

        internal void CloseChat(ChatForm chat)
        {
            chat.OnChatDeactivated();
            chat.SaveDraft();
            chat.Hide();
            if (ActiveChat == chat)
            {
                ActiveChat = null;
                homeHeader.Show();
                contacts.SelectedId = null;
                chatHost.Invalidate();
                contacts.Invalidate();
            }
        }

        private void RefreshFilters()
        {
            tabs.Active = filter;
            for (int i = 0; i < filters.Count; i++)
            {
                filters[i].Active = i == filter;
                filters[i].Invalidate();
            }
        }

        internal Peer[] OnlineVisiblePeers()
        {
            return SendTargets(false);
        }

        private Peer[] SendTargets(bool shortText)
        {
            return network.Peers.Where(p => !p.Hidden && (p.Online || shortText && network.CanQueueText(p))).ToArray();
        }

        private void RefreshPeers()
        {
            bool persisted = RememberPeerAddresses();
            List<Peer> all = network.Peers.Where(p => !p.Hidden).ToList();
            int totalUnread = all.Sum(p => unread.ContainsKey(p.Id) ? unread[p.Id] : 0);
            if (filters.Count > 1 && filters[1].Badge != totalUnread)
            {
                filters[1].Badge = totalUnread;
                tabs.Relayout();
                filters[1].Invalidate();
            }
            string query = search.Text.Trim();
            string next = filter + "|" + query + "|" + started + "|" +
                String.Join("|", all.Select(
                    p => p.Id + p.DisplayName + p.Pinned + p.Online + p.Group + p.Endpoint + p.Host + p.Avatar)) +
                "|" + String.Join("|", recent) +
                "|" + String.Join("|", unread.Select(p => p.Key + p.Value)) +
                "|" + String.Join("|", previews.Values);
            if (next == fingerprint) return;
            fingerprint = next;
            if (globalSearch != null) globalSearch.UpdateQuery(query, all);
            var rows = all
                .Where(p => filter != 2 || p.Online)
                .Where(p => filter != 1 || (unread.ContainsKey(p.Id) && unread[p.Id] > 0))
                .Where(p => (p.DisplayName + " " + p.Nickname + " " + p.Group + " " + p.Host + " " + p.Endpoint +
                    " " + (previews.ContainsKey(p.Id) ? previews[p.Id] : ""))
                    .IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0)
                // 手动置顶优先，其余在线优先；同组保留最近消息顺序，不把上线当成新消息。
                .OrderBy(p => p.Pinned ? 0 : p.Online ? 1 : 2)
                .ThenBy(p => recent.Contains(p.Id) ? recent.IndexOf(p.Id) : Int32.MaxValue)
                .ThenBy(p => p.DisplayName, StringComparer.OrdinalIgnoreCase)
                .ThenBy(p => p.Id, StringComparer.Ordinal)
                .Select(p => new ConversationList.Item
                {
                    Peer = p,
                    Preview = previews.ContainsKey(p.Id) ? previews[p.Id] : I18n.T(p.Online ? "在线" : "离线"),
                    Draft = LoadDraftPreview(p.Id),
                    Unread = unread.ContainsKey(p.Id) ? unread[p.Id] : 0,
                    Time = times.ContainsKey(p.Id) ? times[p.Id] : default(DateTime)
                });
            bool searching = query.Length > 0;
            contacts.EmptyText = I18n.T(searching
                ? "没有找到联系人"
                : filter == 1 ? "没有未读消息" : filter == 2 ? "当前没有在线联系人" : "暂无会话");
            contacts.EmptyHint = I18n.T(searching
                ? "换个昵称、备注或消息关键词试试"
                : "同一局域网内启动飞Q的设备会自动出现");
            contacts.SetItems(rows);
            foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.RefreshPeer();
            NotifyTransfersChanged();
            if (started && persisted && refresh.Enabled)
            {
                string failure = startupFailure ?? mainHotkeyFailure;
                status.Text = failure != null
                    ? I18n.Dynamic(failure)
                    : I18n.Tf("{0} 人在线 · {1} 个会话", all.Count(p => p.Online), contacts.Items.Count);
            }
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            WindowPlacement saved = network.Settings.Window;
            if (saved != null && saved.Width > 0 && saved.Height > 0)
            {
                // 拔掉显示器或改变分辨率后，至少把整个窗口约束回可见工作区。
                var requested = new Rectangle(
                    Math.Max(-100000, Math.Min(100000, saved.X)),
                    Math.Max(-100000, Math.Min(100000, saved.Y)),
                    Math.Min(100000, saved.Width),
                    Math.Min(100000, saved.Height));
                Rectangle area = Screen.FromRectangle(requested).WorkingArea;
                MinimumSize = new Size(
                    Math.Min(MinimumWindowWidth, area.Width),
                    Math.Min(MinimumWindowHeight, area.Height));
                int width = Math.Min(area.Width, Math.Max(MinimumSize.Width, requested.Width));
                int height = Math.Min(area.Height, Math.Max(MinimumSize.Height, requested.Height));
                StartPosition = FormStartPosition.Manual;
                Bounds = new Rectangle(
                    Math.Max(area.Left, Math.Min(requested.X, area.Right - width)),
                    Math.Max(area.Top, Math.Min(requested.Y, area.Bottom - height)),
                    width,
                    height);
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
                if (!IsHandleCreated) CreateHandle();
                value = false;
            }
            base.SetVisibleCore(value);
        }

        private void TrackWindowPlacement(object sender, EventArgs e)
        {
            if (!windowLoaded || !Visible || WindowState == FormWindowState.Minimized) return;
            Rectangle normal = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
            if (normal.Width <= 0 || normal.Height <= 0) return;
            network.Settings.Window = new WindowPlacement
            {
                X = normal.X,
                Y = normal.Y,
                Width = normal.Width,
                Height = normal.Height,
                Maximized = WindowState == FormWindowState.Maximized
            };
            windowSaveTimer.Stop();
            windowSaveTimer.Start();
        }

        private void ApplySidebarWidth()
        {
            if (WindowState == FormWindowState.Minimized || layout.ClientSize.Width <= 0) return;
            float scale = WindowScale;
            int requested = network.Settings.SidebarWidth > 0
                ? network.Settings.SidebarWidth
                : AppSettings.DefaultSidebarWidth;
            int minimum = (int)Math.Round(200 * scale);
            int maximum = Math.Max(
                minimum,
                Math.Min((int)Math.Round(480 * scale), layout.ClientSize.Width - (int)Math.Round(428 * scale)));
            layout.ColumnStyles[1].Width = (int)Math.Round(8 * scale);
            layout.ColumnStyles[0].Width = Math.Max(
                minimum, Math.Min(maximum, (int)Math.Round(Math.Max(200, Math.Min(480, requested)) * scale)));
        }

        private void SetSidebarWidth(int width)
        {
            int maximum = Math.Max(200, Math.Min(480, (int)(layout.ClientSize.Width / WindowScale) - 428));
            network.Settings.SidebarWidth = Math.Max(200, Math.Min(maximum, (int)Math.Round(width / WindowScale)));
            ApplySidebarWidth();
            ModernWindow.RedrawLayout(layout);
            windowSaveTimer.Stop();
            windowSaveTimer.Start();
        }

        private void SaveWindowPlacement()
        {
            if (!windowLoaded && pendingHistoryWindow == null) return;
            try
            {
                AppSettings settings = network.Settings;
                if (pendingHistoryWindow == null) store.SaveSettings(settings);
                else
                {
                    store.SaveSettings(settings.WithHistoryWindow(pendingHistoryWindow));
                    settings.HistoryWindow = pendingHistoryWindow;
                    pendingHistoryWindow = null;
                }
            }
            catch (Exception e) { status.Text = I18n.Dynamic("窗口状态保存失败：" + e.Message); }
        }

        internal void Restore()
        {
            Action apply = delegate
            {
                if (!Visible) Show();
                if (WindowState == FormWindowState.Minimized)
                {
                    WindowState = network.Settings.Window != null && network.Settings.Window.Maximized
                        ? FormWindowState.Maximized
                        : FormWindowState.Normal;
                }
            };
            if (Visible && WindowState == FormWindowState.Minimized) RunWithFrameGuard(apply);
            else apply();
            Activate();
        }

        public void ExitApplication()
        {
            exiting = true;
            Close();
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            TrackWindowPlacement(this, EventArgs.Empty);
            windowSaveTimer.Stop();
            SaveWindowPlacement();
            if (!exiting && e.CloseReason == CloseReason.UserClosing && network.Settings.CloseToTray)
            {
                e.Cancel = true;
                Hide();
                return;
            }
            exiting = true;
            base.OnFormClosing(e);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed)
            {
                StopUpdateCheck();
                updateTimer.Dispose();
                network.NetworkReset -= OnNetworkReset;
                foreach (ToolsGateway gateway in gateways) gateway.Dispose();
                gateways.Clear();
                network.ConnectionInterrupted -= OnConnectionInterrupted;
                network.OfferFileCanceled -= OnOfferFileCanceled;
                shareTimer.Stop();
                shareTimer.Dispose();
                autoRetryTimer.Stop();
                autoRetryTimer.Dispose();
                clipboardSync.Dispose();
                homeTips.Dispose();
                if (toolsWindow != null) toolsWindow.Dispose();
                if (transferWindow != null) transferWindow.Dispose();
                foreach (HistoryDialog window in historyWindows.Values.ToArray()) window.Dispose();
                if (guestWindow != null) guestWindow.Dispose();
                GuestShares.Dispose();
                windowSaveTimer.Stop();
                SaveWindowPlacement();
                windowSaveTimer.Dispose();
                foreach (ChatForm chat in chats.Values) if (!chat.IsDisposed) chat.PrepareForShutdown();
                diagnostics.Record(DiagnosticEvent.Stopped);
                network.Dispose();
                try { store.CompletePending(); }
                catch (IOException e) { status.Text = I18n.Dynamic("记录保存失败：" + e.Message); }
                catch (UnauthorizedAccessException e) { status.Text = I18n.Dynamic("记录保存失败：" + e.Message); }
            }
            if (disposing)
            {
                Microsoft.Win32.SystemEvents.UserPreferenceChanged -= SystemThemeChanged;
                Theme.Changed -= ApplyWallpaper;
                network.PeersChanged -= OnPeersChanged;
                network.MessageReceived -= OnMessage;
                network.OfferCanceled -= OnOfferCanceled;
                network.DeliveryChanged -= OnDelivery;
                network.Error -= OnError;
                network.TransferChanged -= OnTransfer;
                if (mainMenu != null) mainMenu.Dispose();
                if (conversationMenu != null) conversationMenu.Dispose();
                if (tray != null)
                {
                    tray.Visible = false;
                    if (tray.ContextMenuStrip != null) tray.ContextMenuStrip.Dispose();
                    tray.Dispose();
                }
                foreach (ChatForm chat in chats.Values) chat.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
