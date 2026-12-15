using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private int historyLoadVersion;
        private CancellationTokenSource historyLoadCancel;
        private bool initialHistoryLoaded;
        private bool initialHistoryLoading;

        internal bool IsLoadingHistory { get { return initialHistoryLoading; } }
        internal bool InitialHistoryLoaded { get { return initialHistoryLoaded; } }

        private void InitializeHistory()
        {
            try
            {
                editor.Text = store.LoadDraft(peer.Id);
                if (store.ShouldLoadHistoryAsync(peer.Id, 150))
                {
                    initialHistoryLoaded = false;
                    history.SetLoadingHint("正在加载聊天记录…");
                }
                else
                {
                    ApplyLoadedHistory(store.History(peer.Id, 150), true);
                    initialHistoryLoaded = true;
                }
                RestorePreparationDrafts();
            }
            catch (Exception error)
            {
                Error("本地记录", error.Message);
            }
        }

        internal void OnChatActivated()
        {
            if (IsDisposed || Disposing || showingArchive) return;
            if (!initialHistoryLoaded && !initialHistoryLoading) BeginHistoryLoad(false);
        }

        internal void OnChatDeactivated()
        {
            locationVersion++;
            if (initialHistoryLoading) CancelPendingHistoryLoad();
        }

        private void CancelPendingHistoryLoad()
        {
            historyLoadVersion++;
            initialHistoryLoading = false;
            CancellationTokenSource previous = historyLoadCancel;
            historyLoadCancel = null;
            if (previous != null)
            {
                try { previous.Cancel(); }
                catch (ObjectDisposedException) { }
            }
        }

        private ChatRecord ProjectRecord(ChatRecord record)
        {
            ChatRecord outgoing = record.Outgoing ? network.OutgoingRecord(peer.Id, record.Packet) : null;
            if (outgoing != null && record.State == "已送达") outgoing.State = record.State;
            ChatRecord shown = outgoing ?? record;
            store.FilterDeletedAttachments(shown);
            return shown;
        }

        private void ApplyLoadedHistory(IEnumerable<ChatRecord> loaded, bool restorePendingReceived)
        {
            var projected = new List<ChatRecord>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (ChatRecord raw in loaded)
            {
                ChatRecord shown = ProjectRecord(raw);
                string key = (shown.Outgoing ? "1:" : "0:") + shown.Packet;
                if (seen.Add(key)) projected.Add(shown);
            }
            history.SetLoadingHint(null);
            history.SetRecords(projected);
            if (restorePendingReceived) RestorePendingReceivedFiles(projected);
        }

        private void RestorePendingReceivedFiles(IEnumerable<ChatRecord> records)
        {
            foreach (ChatRecord record in records.Where(r => !r.Outgoing))
            {
                foreach (FileTransferState file in record.Transfers ?? new FileTransferState[0])
                {
                    if (files.Items.Count >= network.Settings.PendingFileLimit) break;
                    if (FindReceived(record.Packet, file.Id) != null) continue;
                    if (file.Status == "已拒绝" || file.Status == "对方已取消发送" ||
                        file.Status == "本机文件已删除" || file.Status == "已保存" ||
                        !String.IsNullOrEmpty(file.LocalPath) ||
                        !SecureIdentity.ValidFingerprint(file.Sha256))
                    {
                        continue;
                    }
                    if (file.RetryPolicy == ReceiveRetry.Active)
                    {
                        file.SetReceiveStatus("已恢复 · 点击续传", ReceiveRetry.Interrupted);
                    }
                    else if (file.RetryPolicy == ReceiveRetry.Invitation &&
                        FileTransferState.ActiveStage(file.Status))
                    {
                        file.SetReceiveStatus("待接收 · 点击接收", ReceiveRetry.Invitation);
                    }
                    file.MarkCurrent();
                    AddReceived(new ReceivedFile
                    {
                        Packet = record.Packet,
                        Record = record,
                        File = new Attachment
                        {
                            Id = file.Id,
                            Name = file.Name,
                            Size = file.Size,
                            Modified = file.Modified,
                            Sha256 = file.Sha256,
                            RelativePath = file.RelativePath
                        },
                        AutomaticPending = false,
                        Status = file.Status
                    });
                }
            }
            if (files.Items.Count > 0 && files.SelectedIndex < 0) files.SelectedIndex = 0;
        }

        private async void BeginHistoryLoad(bool preserveExistingLive)
        {
            if (IsDisposed || Disposing || main.IsDisposed || main.Disposing) return;
            CancelPendingHistoryLoad();
            int request = historyLoadVersion;
            var cts = new CancellationTokenSource();
            historyLoadCancel = cts;
            initialHistoryLoading = true;
            if (!preserveExistingLive && history.Records.Length == 0)
            {
                history.SetLoadingHint("正在加载聊天记录…");
            }
            EnsureChatContext();
            try
            {
                List<ChatRecord> loaded = await Task.Run(
                    () => store.History(peer.Id, 150, cts.Token),
                    cts.Token);
                if (IsDisposed || Disposing || main.IsDisposed || main.Disposing ||
                    request != historyLoadVersion ||
                    showingArchive || (main.ActiveChat != null && main.ActiveChat != this))
                {
                    return;
                }
                initialHistoryLoading = false;
                initialHistoryLoaded = true;
                ChatRecord[] existingLive = preserveExistingLive ? history.Records : new ChatRecord[0];
                var merged = new List<ChatRecord>(loaded);
                if (existingLive.Length > 0)
                {
                    var keys = new HashSet<string>(
                        loaded.Select(r => (r.Outgoing ? "1:" : "0:") + r.Packet),
                        StringComparer.Ordinal);
                    foreach (ChatRecord live in existingLive)
                    {
                        string key = (live.Outgoing ? "1:" : "0:") + live.Packet;
                        if (keys.Add(key)) merged.Add(live);
                    }
                }
                ApplyLoadedHistory(merged, true);
                UpdatePreparations(false);
                RefreshLocalFilesAsync();
            }
            catch (OperationCanceledException) { }
            catch (Exception error)
            {
                if (IsDisposed || Disposing || main.IsDisposed || main.Disposing ||
                    request != historyLoadVersion ||
                    (main.ActiveChat != null && main.ActiveChat != this))
                {
                    return;
                }
                initialHistoryLoading = false;
                history.SetLoadingHint(null);
                Error("本地记录", error.Message);
            }
            finally
            {
                if (ReferenceEquals(historyLoadCancel, cts))
                {
                    historyLoadCancel = null;
                    initialHistoryLoading = false;
                }
                cts.Dispose();
            }
        }

        private async void ShowHistory(object sender, EventArgs e)
        {
            using (var dialog = new HistoryDialog(store, peer, main))
            {
                if (dialog.ShowDialog(main) != DialogResult.OK || dialog.LocatedRecord == null) return;
                main.OpenChat(peer);
                await LocateMessageAsync(dialog.LocatedRecord);
            }
        }
        internal async Task LocateMessageAsync(ChatRecord target)
        {
            if (target.PeerId != peer.Id) return;
            CancelPendingHistoryLoad();
            int request = ++locationVersion;
            EnsureChatContext();
            try
            {
                bool found;
                if (store.LargeHistory(peer.Id))
                {
                    var context = await Task.Run(
                        () => store.ReadArchive(peer.Id, "", 0, target, CancellationToken.None));
                    if (IsDisposed || main.IsDisposed || main.ActiveChat != this || request != locationVersion) return;
                    found = ShowLocation(target, context.Records, context.HasNewer);
                }
                else found = LocateMessage(target);
                if (!found) Error("无法定位", "这条消息已删除。");
            }
            catch (IOException error)
            {
                if (!IsDisposed && !main.IsDisposed && main.ActiveChat == this && request == locationVersion)
                    Error("读取聊天记录失败", error.Message);
            }
            catch (UnauthorizedAccessException error)
            {
                if (!IsDisposed && !main.IsDisposed && main.ActiveChat == this && request == locationVersion)
                    Error("读取聊天记录失败", error.Message);
            }
            finally
            {
                if (request == locationVersion && main.ActiveChat == this) OnChatActivated();
            }
        }
        internal bool LocateMessage(ChatRecord target)
        {
            if (target.PeerId != peer.Id) return false;
            CancelPendingHistoryLoad();
            var records = store.History(peer.Id, 500);
            bool older = !records.Any(record => record.Packet == target.Packet && record.Outgoing == target.Outgoing);
            if (older) records = store.ReadArchive(peer.Id, "", 0, target, CancellationToken.None).Records;
            return ShowLocation(target, records, older);
        }
        private bool ShowLocation(ChatRecord target, List<ChatRecord> records, bool older)
        {
            if (!records.Any(record => record.Packet == target.Packet && record.Outgoing == target.Outgoing))
                return false;
            showingArchive = older;
            initialHistoryLoaded = true;
            SetReturnToLatestVisible(older);
            UpdatePreparations(false);
            history.SetLoadingHint(null);
            history.RecordLimit = 500;
            history.CharacterLimit = Int32.MaxValue;
            history.SetRecords(records.Select(ProjectRecord));
            RefreshLocalFilesAsync();
            return history.RevealRecord(target);
        }
    }
}
