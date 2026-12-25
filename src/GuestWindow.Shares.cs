using System;
using System.Drawing;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class GuestWindow
    {
        private readonly Button sharesButton;
        private readonly Button pendingButton;
        private GuestListWindow shareList;

        private void LayoutShareButton(float scale)
        {
            int outer = (int)Math.Round(18 * scale);
            int gap = (int)Math.Round(8 * scale);
            int height = (int)Math.Round(32 * scale);
            int top = (headerStrip.Height - height) / 2;
            var shares = main.GuestShares;
            int activeCount = shares.Active().Length;
            sharesButton.Text = activeCount == 0 ? I18n.T("分享列表") : I18n.T("分享列表") + " · " + activeCount;
            int sharesW = MeasureButtonWidth(sharesButton, scale, 24, 112);
            sharesButton.SetBounds(headerStrip.Width - outer - sharesW, top, sharesW, height);

            int pendingCount = shares.Suspended().Length;
            bool showPending = pendingCount > 0 || shares.DirectoryError != null || shares.IsRestoring;
            pendingButton.Visible = showPending;
            if (showPending)
            {
                pendingButton.Text = shares.IsRestoring && pendingCount == 0 && shares.DirectoryError == null
                    ? I18n.T("恢复中…")
                    : pendingCount > 0 ? I18n.T("待恢复") + " · " + pendingCount : I18n.T("待恢复");
                int pendingW = MeasureButtonWidth(pendingButton, scale, 24, 96);
                pendingButton.SetBounds(sharesButton.Left - gap - pendingW, top, pendingW, height);
            }
        }

        private void SharesChanged()
        {
            if (IsDisposed || Disposing) return;
            if (session != null && !session.Active)
            {
                if (session.EndReason == GuestTransfer.StopReason.Network || session.CleanupComplete)
                    FinishSession(session);
                else EndSession(session, GuestTransfer.StopReason.Expired);
            }
            if (session == null) ReloadAddresses();
            else if (session.Active) SetState(StateText(), false);
            UpdateActions();
            if (main.GuestShares.CleanupError != null && session == null)
                SetState(main.GuestShares.CleanupError, true);
        }

        private void ShowShares(bool openSuspended = false)
        {
            if (shareList == null || shareList.IsDisposed) shareList = new GuestListWindow(this, openSuspended);
            else shareList.SetView(openSuspended);
            ShowOrActivate(shareList, this);
        }

        private void ViewShare(GuestLink link)
        {
            if (link != null && !link.Server.Active) return;
            if (session == null && link == null) return;
            if (textWindow != null) textWindow.ClearAndClose();
            textWindow = null;
            if (link == null) CloseQrDialog();
            copyReset.Stop();
            copy.Text = I18n.T("复制链接");
            if (link == null)
            {
                session = null;
                RestoreDraftDefaults(true);
                SetState("", false);
                UpdateActions();
                return;
            }
            bool previousLoading = loadingConfig;
            loadingConfig = true;
            files.BeginUpdate();
            try
            {
                session = link.Server;
                showingShareFiles = true;
                files.Items.Clear();
                upload.Checked = link.Upload;
                allowText.Checked = link.Text;
                SelectLifetimeUnit(link.Unit, false);
                if (!lifetime.ReadOnly)
                {
                    int factor = link.Unit == AppSettings.GuestUnitDays ? 1440
                        : link.Unit == AppSettings.GuestUnitHours ? 60 : 1;
                    lifetime.Text = (link.Minutes / factor).ToString();
                }
                addressPicker.SetItems(new[] { link.Address });
                foreach (var file in link.Files)
                {
                    var entry = ShareEntry.FromPath(file.Path);
                    entry.Relative = file.Relative;
                    entry.Size = file.Size;
                    if (entry.Relative != null) entry.Folder = entry.Relative;
                    files.Items.Add(entry);
                }
                SetState(StateText(), false);
            }
            finally
            {
                files.EndUpdate();
                loadingConfig = previousLoading;
            }
            UpdateActions();
        }

        private sealed class GuestListWindow : ModernWindow
        {
            private readonly GuestWindow owner;
            private readonly Panel rows = new BufferedCanvas { AutoScroll = true, Dock = DockStyle.Fill };
            private readonly Panel errorBanner = new BufferedCanvas { Dock = DockStyle.Top, Visible = false };
            private readonly Label errorLabel = Theme.Label("", Theme.Small, Theme.Danger);
            private readonly Panel bar = new BufferedCanvas { Dock = DockStyle.Top };
            private readonly Button create;
            private readonly Button retry;
            private readonly Button modeToggle;
            private readonly Label summary = Theme.Label("", Theme.Body, Theme.Ink);
            private readonly Timer refresh = new Timer { Interval = 1000 };
            private readonly System.Collections.Generic.Dictionary<Button, Timer> copyResetTimers =
                new System.Collections.Generic.Dictionary<Button, Timer>();
            private bool showingSuspended;
            private string actionError;
            private GuestLink[] visibleLinks;
            private bool themeDirty;
            private string visibleSuspendedSignature;

            internal GuestListWindow(GuestWindow owner, bool openSuspended)
            {
                this.owner = owner;
                showingSuspended = openSuspended;
                Text = I18n.T(openSuspended ? "待恢复分享" : "分享列表");
                ClientSize = new Size(650, 440);
                MinimumSize = new Size(500, 300);
                UseSecondaryChrome();
                create = Theme.Button(I18n.T("新建分享"), delegate { owner.ViewShare(null); Close(); }, true);
                retry = Theme.Button(I18n.T("全部重试"), delegate
                {
                    actionError = null;
                    owner.main.GuestShares.Restore();
                    RenderList(true);
                }, false);
                modeToggle = Theme.Button(I18n.T("待恢复"), delegate
                {
                    SetView(!showingSuspended);
                }, false);
                summary.AutoEllipsis = true;
                summary.TextAlign = ContentAlignment.MiddleLeft;
                bar.Controls.AddRange(new Control[] { create, retry, modeToggle, summary });
                errorLabel.AutoEllipsis = true;
                errorLabel.TextAlign = ContentAlignment.MiddleLeft;
                errorBanner.Controls.Add(errorLabel);
                Surface.Controls.Add(rows);
                Surface.Controls.Add(errorBanner);
                Surface.Controls.Add(bar);
                Surface.SizeChanged += delegate { RenderList(true); };
                refresh.Tick += delegate { RenderList(false); };
                Theme.Changed += OnTheme;
                owner.main.GuestShares.Changed += OnSharesChanged;
                VisibleChanged += delegate
                {
                    if (!Visible) return;
                    RenderList(true);
                    refresh.Start();
                };
            }

            internal void SetView(bool openSuspended)
            {
                if (showingSuspended != openSuspended) ClearActionError();
                showingSuspended = openSuspended;
                visibleLinks = null;
                visibleSuspendedSignature = null;
                RenderList(true);
            }

            internal void ApplyLanguage()
            {
                if (IsDisposed || Disposing) return;
                create.Text = I18n.T("新建分享");
                visibleLinks = null;
                visibleSuspendedSignature = null;
                themeDirty = true;
                RenderList(true);
            }

            private void OnSharesChanged()
            {
                if (IsDisposed || Disposing) return;
                if (InvokeRequired) BeginInvoke((Action)delegate { RenderList(true); });
                else RenderList(true);
            }

            private void OnTheme()
            {
                themeDirty = true;
                RenderList(true);
            }

            private void ShowActionError(string message)
            {
                actionError = message;
                RenderList(true);
            }

            private void ClearActionError()
            {
                if (actionError != null) actionError = null;
            }

            private void RenderList(bool force)
            {
                if (IsDisposed || Disposing || !Visible) return;
                var shares = owner.main.GuestShares;
                var links = shares.Active();
                var pending = shares.Suspended();
                string dirError = shares.DirectoryError;
                bool restoring = shares.IsRestoring;
                long nowTicks = DateTime.UtcNow.Ticks;

                float scale = owner.CurrentDpiScale();
                int pad = (int)(14 * scale), gap = (int)(8 * scale);
                int maxAction = Math.Min((int)(108 * scale),
                    Math.Max((int)(78 * scale), (Surface.Width - 4 * pad - 2 * gap
                        - SystemInformation.VerticalScrollBarWidth) / 3));
                bar.Height = (int)(60 * scale);
                bar.BackColor = rows.BackColor = summary.BackColor = Theme.Canvas;

                Text = showingSuspended
                    ? (pending.Length == 0 ? I18n.T("待恢复分享") : I18n.T("待恢复分享") + " · " + pending.Length)
                    : (links.Length == 0 ? I18n.T("分享列表") : I18n.T("分享列表") + " · " + links.Length);

                int createW = owner.MeasureButtonWidth(create, scale, 22, 92);
                int right = bar.Width - pad;
                create.SetBounds(right - createW, pad, createW, bar.Height - 2 * pad);
                right = create.Left - gap;

                bool showMode = showingSuspended || pending.Length > 0 || dirError != null || restoring;
                modeToggle.Visible = showMode;
                if (showMode)
                {
                    if (showingSuspended)
                    {
                        modeToggle.Text = links.Length == 0 ? I18n.T("返回列表") : I18n.T("开放中") + " · " + links.Length;
                    }
                    else
                    {
                        modeToggle.Text = pending.Length > 0
                            ? I18n.T("待恢复") + " · " + pending.Length
                            : restoring ? I18n.T("恢复中…") : I18n.T("待恢复");
                    }
                    int modeW = owner.MeasureButtonWidth(modeToggle, scale, 20, 88);
                    modeToggle.SetBounds(right - modeW, pad, modeW, create.Height);
                    right = modeToggle.Left - gap;
                }

                bool canBatchRetry = showingSuspended
                    && (dirError != null || pending.Any(item => item.CanRetryAt(nowTicks)));
                retry.Visible = canBatchRetry;
                if (canBatchRetry)
                {
                    retry.Text = I18n.T(restoring ? "恢复中…" : "全部重试");
                    retry.Enabled = !restoring;
                    int retryW = owner.MeasureButtonWidth(retry, scale, 20, 88);
                    retry.SetBounds(right - retryW, pad, retryW, create.Height);
                    right = retry.Left - gap;
                }

                summary.SetBounds(pad, 0, Math.Max(1, right - pad), bar.Height);
                summary.ForeColor = Theme.Ink;
                if (showingSuspended)
                {
                    summary.Text = pending.Length == 0
                        ? I18n.T(dirError != null ? "读取分享记录失败" : restoring ? "正在检查待恢复分享…" : "当前没有待恢复的分享")
                        : "";
                }
                else
                {
                    summary.Text = links.Length == 0 ? I18n.T("当前没有开放的分享") : "";
                }

                StyleActionButton(create, 4, 8);
                StyleActionButton(retry, 0, 8);
                StyleActionButton(modeToggle, showingSuspended ? 0 : 1, 8);
                if (!showingSuspended && (pending.Length > 0 || dirError != null))
                {
                    modeToggle.ForeColor = Theme.Danger;
                }

                string message = actionError ?? shares.CleanupError;
                errorBanner.Visible = !string.IsNullOrEmpty(message);
                if (errorBanner.Visible)
                {
                    errorBanner.Height = (int)(36 * scale);
                    errorBanner.BackColor = Theme.Blend(Theme.Danger, Theme.Canvas, Theme.Dark ? .24F : .10F);
                    errorLabel.BackColor = errorBanner.BackColor;
                    errorLabel.ForeColor = Theme.Danger;
                    errorLabel.Text = I18n.Dynamic(message);
                    errorLabel.SetBounds(pad, 0, Math.Max(1, errorBanner.Width - 2 * pad), errorBanner.Height);
                }

                if (showingSuspended)
                {
                    RenderSuspendedRows(pending, dirError, shares, nowTicks, scale, pad, gap, maxAction, force);
                    return;
                }
                RenderActiveRows(links, scale, pad, gap, maxAction, force);
            }

            private void RenderActiveRows(GuestLink[] links, float scale, int pad, int gap, int action, bool force)
            {
                visibleSuspendedSignature = null;
                if (!force && !themeDirty && visibleLinks != null && links.SequenceEqual(visibleLinks))
                {
                    foreach (Control row in rows.Controls)
                    {
                        var link = row.Tag as GuestLink;
                        if (link != null && row.Controls.Count > 1) row.Controls[1].Text = Status(link);
                    }
                    return;
                }
                bool rebuildAll = themeDirty || visibleLinks == null;
                themeDirty = false;
                visibleLinks = links;
                rows.SuspendLayout();
                try
                {
                    int scroll = -rows.AutoScrollPosition.Y;
                    rows.AutoScrollPosition = Point.Empty;
                    var existing = new System.Collections.Generic.Dictionary<GuestLink, Control>();
                    if (rebuildAll)
                    {
                        while (rows.Controls.Count != 0) rows.Controls[0].Dispose();
                    }
                    else
                    {
                        var keep = new System.Collections.Generic.HashSet<GuestLink>(links);
                        foreach (Control control in rows.Controls.Cast<Control>().ToArray())
                        {
                            var tagged = control.Tag as GuestLink;
                            if (tagged != null && keep.Contains(tagged)) existing[tagged] = control;
                            else control.Dispose();
                        }
                    }
                    int y = 0;
                    int width = Math.Max(220, Surface.Width - 2 * pad - SystemInformation.VerticalScrollBarWidth);
                    foreach (var link in links)
                    {
                        Control reused;
                        if (existing.TryGetValue(link, out reused))
                        {
                            reused.SetBounds(pad, y, width, (int)(99 * scale));
                            var title = reused.Controls[0];
                            var detail = reused.Controls[1];
                            var actions = reused.Controls[2];
                            title.SetBounds(pad, gap, width - 2 * pad, (int)(24 * scale));
                            detail.Text = Status(link);
                            detail.SetBounds(pad, title.Bottom, title.Width, (int)(21 * scale));
                            actions.SetBounds(pad, detail.Bottom + gap / 2, width - 2 * pad, (int)(32 * scale));
                            actions.Controls[0].SetBounds(0, 0, action, actions.Height);
                            actions.Controls[1].SetBounds(actions.Controls[0].Right + gap, 0, action, actions.Height);
                            actions.Controls[2].SetBounds(actions.Width - action, 0, action, actions.Height);
                            y += reused.Height + gap;
                            continue;
                        }
                        var row = new RoundedPanel
                        {
                            Radius = 12, Border = Color.Empty, Fill = Theme.Surface,
                            BackColor = Theme.Canvas, Tag = link
                        };
                        row.SetBounds(pad, y, width, (int)(99 * scale));
                        var titleLabel = Theme.Label(I18n.Dynamic(link.Title), Theme.Section, Theme.Ink);
                        var detailLabel = Theme.Label(Status(link), Theme.Small, Theme.Muted);
                        foreach (Label label in new[] { titleLabel, detailLabel })
                        {
                            label.AutoSize = false;
                            label.AutoEllipsis = true;
                            label.BackColor = Theme.Surface;
                            label.UseMnemonic = false;
                            label.TextAlign = ContentAlignment.MiddleLeft;
                            row.Controls.Add(label);
                        }
                        titleLabel.SetBounds(pad, gap, width - 2 * pad, (int)(24 * scale));
                        detailLabel.SetBounds(pad, titleLabel.Bottom, titleLabel.Width, (int)(21 * scale));
                        var copyLink = Theme.Button(I18n.T("复制链接"), delegate(object sender, EventArgs args)
                        {
                            if (!link.Server.Active) return;
                            var button = (Button)sender;
                            try
                            {
                                Clipboard.SetText(link.Server.Url(link.Address));
                                button.Text = I18n.T("已复制");
                            }
                            catch (ExternalException) { button.Text = I18n.T("请重试"); }
                            ScheduleCopyReset(button);
                        }, false);
                        var view = Theme.Button(I18n.T("查看详情"), delegate
                        {
                            owner.ViewShare(link);
                            Close();
                        }, false);
                        var stop = Theme.Button(I18n.T("结束分享"), delegate
                        {
                            try
                            {
                                owner.main.GuestShares.End(link.Server, GuestTransfer.StopReason.Manual);
                                if (link.Server == owner.session) owner.FinishSession(link.Server);
                                ClearActionError();
                                RenderList(true);
                            }
                            catch (Exception error)
                            {
                                ShowActionError(RevokeError(error, false));
                            }
                        }, false);
                        StyleActionButton(copyLink, 2, 8);
                        StyleActionButton(view, 1, 8);
                        StyleActionButton(stop, 1, 8);
                        stop.ForeColor = Theme.Danger;
                        var actionsPanel = new BufferedCanvas { BackColor = Theme.Surface };
                        actionsPanel.SetBounds(pad, detailLabel.Bottom + gap / 2, width - 2 * pad, (int)(32 * scale));
                        copyLink.SetBounds(0, 0, action, actionsPanel.Height);
                        view.SetBounds(copyLink.Right + gap, 0, action, actionsPanel.Height);
                        stop.SetBounds(actionsPanel.Width - action, 0, action, actionsPanel.Height);
                        actionsPanel.Controls.AddRange(new Control[] { copyLink, view, stop });
                        row.Controls.Add(actionsPanel);
                        rows.Controls.Add(row);
                        y += row.Height + gap;
                    }
                    rows.AutoScrollPosition = new Point(0, scroll);
                }
                finally { rows.ResumeLayout(true); }
            }

            private void RenderSuspendedRows(SuspendedGuestShare[] pending, string dirError, GuestShares shares,
                long nowTicks, float scale, int pad, int gap, int action, bool force)
            {
                visibleLinks = null;
                string signature = (dirError ?? "") + "|" + shares.IsBatchRestoring + "|"
                    + string.Join(";", pending.Select(item =>
                        item.StoragePath + "|" + item.Reason + "|" + item.Expired + "|"
                        + item.Corrupted + "|" + shares.IsRetrying(item.StoragePath)));
                if (!force && signature == visibleSuspendedSignature) return;
                visibleSuspendedSignature = signature;

                rows.SuspendLayout();
                try
                {
                    int scroll = -rows.AutoScrollPosition.Y;
                    rows.AutoScrollPosition = Point.Empty;
                    while (rows.Controls.Count != 0) rows.Controls[0].Dispose();
                    int y = 0;
                    int width = Math.Max(220, Surface.Width - 2 * pad - SystemInformation.VerticalScrollBarWidth);
                    if (dirError != null)
                    {
                        var noticeCard = new RoundedPanel
                        {
                            Radius = 12, Border = Color.Empty, Fill = Theme.Surface, BackColor = Theme.Canvas
                        };
                        noticeCard.SetBounds(pad, y, width, (int)(54 * scale));
                        var msg = Theme.Label(I18n.Dynamic(dirError), Theme.Small, Theme.Danger);
                        msg.AutoSize = false;
                        msg.AutoEllipsis = true;
                        msg.BackColor = Theme.Surface;
                        msg.UseMnemonic = false;
                        msg.TextAlign = ContentAlignment.MiddleLeft;
                        msg.SetBounds(pad, 0, width - 2 * pad, noticeCard.Height);
                        noticeCard.Controls.Add(msg);
                        rows.Controls.Add(noticeCard);
                        y += noticeCard.Height + gap;
                    }
                    foreach (var item in pending)
                    {
                        SuspendedGuestShare current = item;
                        bool canRetry = current.CanRetryAt(nowTicks);
                        bool busy = shares.IsRetrying(current.StoragePath);
                        var row = new RoundedPanel
                        {
                            Radius = 12, Border = Color.Empty, Fill = Theme.Surface,
                            BackColor = Theme.Canvas, Tag = current
                        };
                        row.SetBounds(pad, y, width, (int)(99 * scale));
                        var title = Theme.Label(I18n.Dynamic(current.DisplayName), Theme.Section, Theme.Ink);
                        var detail = Theme.Label(I18n.Dynamic(current.Reason), Theme.Small, Theme.Danger);
                        foreach (Label label in new[] { title, detail })
                        {
                            label.AutoSize = false;
                            label.AutoEllipsis = true;
                            label.BackColor = Theme.Surface;
                            label.UseMnemonic = false;
                            label.TextAlign = ContentAlignment.MiddleLeft;
                            row.Controls.Add(label);
                        }
                        title.SetBounds(pad, gap, width - 2 * pad, (int)(24 * scale));
                        detail.SetBounds(pad, title.Bottom, title.Width, (int)(21 * scale));

                        var actions = new BufferedCanvas { BackColor = Theme.Surface };
                        actions.SetBounds(pad, detail.Bottom + gap / 2, width - 2 * pad, (int)(32 * scale));
                        if (canRetry)
                        {
                            var retryOne = Theme.Button(I18n.T(busy ? "恢复中…" : "重试恢复"), delegate
                            {
                                ClearActionError();
                                owner.main.GuestShares.Retry(current.StoragePath);
                                RenderList(true);
                            }, false);
                            retryOne.Enabled = !busy;
                            StyleActionButton(retryOne, 2, 8);
                            retryOne.SetBounds(0, 0, action, actions.Height);
                            actions.Controls.Add(retryOne);
                        }
                        string removeCaption = I18n.T(canRetry ? "结束分享" : "清理记录");
                        var removeOne = Theme.Button(removeCaption, delegate
                        {
                            try
                            {
                                owner.main.GuestShares.EndSuspended(current.StoragePath);
                                ClearActionError();
                                RenderList(true);
                            }
                            catch (Exception error)
                            {
                                ShowActionError(RevokeError(error, !canRetry));
                            }
                        }, false);
                        StyleActionButton(removeOne, 1, 8);
                        removeOne.ForeColor = Theme.Danger;
                        removeOne.SetBounds(actions.Width - action, 0, action, actions.Height);
                        actions.Controls.Add(removeOne);
                        row.Controls.Add(actions);
                        rows.Controls.Add(row);
                        y += row.Height + gap;
                    }
                    rows.AutoScrollPosition = new Point(0, scroll);
                }
                finally { rows.ResumeLayout(true); }
            }

            private static string Status(GuestLink link)
            {
                string time = link.Server.NeverExpires
                    ? I18n.T("不过期")
                    : I18n.Dynamic(GuestTransfer.FormatRemaining(link.Server.RemainingMilliseconds, true));
                return I18n.T("开放中") + "  ·  " + time + "  ·  " + link.Address + ":" + link.Port
                    + (link.Upload && link.Files.Length > 0 ? "  ·  " + I18n.T("可上传") : "");
            }

            private void ScheduleCopyReset(Button button)
            {
                if (IsDisposed || button == null || button.IsDisposed) return;
                Timer resetTimer;
                if (!copyResetTimers.TryGetValue(button, out resetTimer))
                {
                    resetTimer = new Timer { Interval = 1800 };
                    resetTimer.Tick += delegate
                    {
                        resetTimer.Stop();
                        if (!IsDisposed && !button.IsDisposed) button.Text = I18n.T("复制链接");
                    };
                    button.Disposed += delegate
                    {
                        Timer existing;
                        if (copyResetTimers.TryGetValue(button, out existing))
                        {
                            copyResetTimers.Remove(button);
                            existing.Stop();
                            existing.Dispose();
                        }
                    };
                    copyResetTimers[button] = resetTimer;
                }
                resetTimer.Stop();
                resetTimer.Start();
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing)
                {
                    owner.main.GuestShares.Changed -= OnSharesChanged;
                    Theme.Changed -= OnTheme;
                    refresh.Stop();
                    refresh.Dispose();
                    foreach (Timer resetTimer in copyResetTimers.Values.ToArray())
                    {
                        resetTimer.Stop();
                        resetTimer.Dispose();
                    }
                    copyResetTimers.Clear();
                }
                base.Dispose(disposing);
            }
        }
    }
}
