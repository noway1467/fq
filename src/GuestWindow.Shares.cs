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
        private GuestListWindow shareList;

        private void LayoutShareButton(float scale)
        {
            int height = (int)Math.Round(32 * scale);
            int width = (int)Math.Round(122 * scale);
            int count = main.GuestShares.Active().Length;
            sharesButton.Text = count == 0 ? "分享列表" : "分享列表 · " + count;
            sharesButton.SetBounds(headerStrip.Width - width - (int)(18 * scale),
                (headerStrip.Height - height) / 2, width, height);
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
            if (main.GuestShares.Notice != null) SetState(main.GuestShares.Notice, true);
            UpdateActions();
        }

        private void ShowShares()
        {
            if (shareList == null || shareList.IsDisposed) shareList = new GuestListWindow(this);
            ShowOrActivate(shareList, this);
        }

        private void ViewShare(GuestLink link)
        {
            if (link != null && !link.Server.Active) return;
            if (session == null && link == null) return;
            if (textWindow != null) textWindow.ClearAndClose();
            textWindow = null;
            copyReset.Stop();
            copy.Text = "复制链接";
            loadingConfig = true;
            files.BeginUpdate();
            try
            {
                session = link == null ? null : link.Server;
                files.Items.Clear();
                var settings = network.Settings;
                upload.Checked = link == null ? settings.GuestAllowUpload : link.Upload;
                allowText.Checked = link == null ? settings.GuestAllowText : link.Text;
                string unit = link == null ? settings.GuestLifetimeUnit : link.Unit;
                int minutes = link == null ? settings.GuestLifetimeMinutes : link.Minutes;
                SelectLifetimeUnit(unit, false);
                if (!lifetime.ReadOnly)
                {
                    int factor = unit == AppSettings.GuestUnitDays ? 1440 : unit == AppSettings.GuestUnitHours ? 60 : 1;
                    lifetime.Text = (minutes / factor).ToString();
                }
                if (link == null)
                {
                    ReloadAddresses();
                    addressPicker.RestoreItem(settings.GuestPreferredAddress);
                    SetState("", false);
                }
                else
                {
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
            }
            finally
            {
                files.EndUpdate();
                loadingConfig = false;
            }
            UpdateActions();
        }

        private sealed class GuestListWindow : ModernWindow
        {
            private readonly GuestWindow owner;
            private readonly Panel rows = new BufferedCanvas { AutoScroll = true, Dock = DockStyle.Fill };
            private readonly Panel bar = new BufferedCanvas { Dock = DockStyle.Top };
            private readonly Button create;
            private readonly Button retry;
            private readonly Label summary = Theme.Label("", Theme.Body, Theme.Ink);
            private readonly Timer refresh = new Timer { Interval = 1000 };
            private GuestLink[] visibleLinks;

            internal GuestListWindow(GuestWindow owner)
            {
                this.owner = owner;
                Text = "分享列表";
                ClientSize = new Size(630, 420);
                MinimumSize = new Size(490, 285);
                UseSecondaryChrome();
                create = Theme.Button("新建分享", delegate { owner.ViewShare(null); Close(); }, true);
                retry = Theme.Button("重试恢复", delegate { owner.main.GuestShares.Restore(); }, false);
                summary.AutoEllipsis = true;
                summary.TextAlign = ContentAlignment.MiddleLeft;
                bar.Controls.AddRange(new Control[] { create, retry, summary });
                Surface.Controls.Add(rows);
                Surface.Controls.Add(bar);
                Surface.SizeChanged += delegate { RenderList(true); };
                refresh.Tick += delegate { RenderList(false); };
                Theme.Changed += OnTheme;
                Shown += delegate { RenderList(true); refresh.Start(); };
            }

            private void OnTheme() { RenderList(true); }

            private void RenderList(bool force)
            {
                if (IsDisposed || Disposing || !Visible) return;
                var shares = owner.main.GuestShares;
                var links = shares.Active();
                float scale = owner.CurrentDpiScale();
                int pad = (int)(14 * scale), gap = (int)(8 * scale);
                int action = Math.Min((int)(102 * scale), (Surface.Width - 4 * pad - 2 * gap
                    - SystemInformation.VerticalScrollBarWidth) / 3);
                bar.Height = (int)(60 * scale);
                bar.BackColor = rows.BackColor = summary.BackColor = Theme.Canvas;
                create.SetBounds(bar.Width - pad - action, pad, action, bar.Height - 2 * pad);
                retry.Visible = shares.Notice != null;
                retry.SetBounds(create.Left - action - gap, pad, action, create.Height);
                summary.SetBounds(pad, 0, Math.Max(1, (retry.Visible ? retry.Left : create.Left) - 2 * pad), bar.Height);
                summary.ForeColor = shares.Notice == null ? Theme.Ink : Theme.Danger;
                summary.Text = shares.Notice ?? (links.Length == 0 ? "当前没有开放的分享" : "正在分享 · " + links.Length);
                StyleActionButton(create, 4, 8);
                StyleActionButton(retry, 0, 8);
                if (!force && visibleLinks != null && links.SequenceEqual(visibleLinks))
                {
                    foreach (Control row in rows.Controls) row.Controls[1].Text = Status((GuestLink)row.Tag);
                    return;
                }
                visibleLinks = links;
                rows.SuspendLayout();
                try
                {
                    int scroll = -rows.AutoScrollPosition.Y;
                    rows.AutoScrollPosition = Point.Empty;
                    while (rows.Controls.Count != 0) rows.Controls[0].Dispose();
                    int y = 0;
                    foreach (var link in links)
                    {
                        var row = new RoundedPanel { Radius = 12, Border = Color.Empty, Fill = Theme.Surface,
                            BackColor = Theme.Canvas, Tag = link };
                        int width = Surface.Width - 2 * pad - SystemInformation.VerticalScrollBarWidth;
                        row.SetBounds(pad, y, width, (int)(99 * scale));
                        var title = Theme.Label(link.Title, Theme.Section, Theme.Ink);
                        var detail = Theme.Label(Status(link), Theme.Small, Theme.Muted);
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
                        var copyLink = Theme.Button("复制链接", delegate(object sender, EventArgs args)
                        {
                            if (!link.Server.Active) return;
                            try
                            {
                                Clipboard.SetText(link.Server.Url(link.Address));
                                ((Button)sender).Text = "已复制";
                            }
                            catch (ExternalException) { ((Button)sender).Text = "请重试"; }
                        }, false);
                        var view = Theme.Button("查看详情", delegate
                        {
                            owner.ViewShare(link);
                            Close();
                        }, false);
                        var stop = Theme.Button("结束分享", delegate
                        {
                            owner.EndSession(link.Server, GuestTransfer.StopReason.Manual);
                            RenderList(true);
                        }, false);
                        StyleActionButton(copyLink, 2, 8);
                        StyleActionButton(view, 1, 8);
                        StyleActionButton(stop, 1, 8);
                        stop.ForeColor = Theme.Danger;
                        var actions = new BufferedCanvas { BackColor = Theme.Surface };
                        actions.SetBounds(pad, detail.Bottom + gap / 2, width - 2 * pad, (int)(32 * scale));
                        copyLink.SetBounds(0, 0, action, actions.Height);
                        view.SetBounds(copyLink.Right + gap, 0, action, actions.Height);
                        stop.SetBounds(actions.Width - action, 0, action, actions.Height);
                        actions.Controls.AddRange(new Control[] { copyLink, view, stop });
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
                string time = link.Server.NeverExpires ? "不过期" : GuestTransfer.FormatRemaining(link.Server.RemainingMilliseconds, true);
                return "开放中  ·  " + time + "  ·  " + link.Address + ":" + link.Port
                    + (link.Upload && link.Files.Length > 0 ? "  ·  可上传" : "");
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing)
                {
                    Theme.Changed -= OnTheme;
                    refresh.Dispose();
                }
                base.Dispose(disposing);
            }
        }
    }
}
