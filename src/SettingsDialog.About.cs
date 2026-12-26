using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class SettingsDialog
    {
        internal Func<UpdateChecker> FetchUpdate;
        private ToggleSwitch autoCheckUpdates;

        private sealed class RepositoryCard : Button
        {
            private bool hovered;

            internal RepositoryCard()
            {
                Text = I18n.T("GitHub 仓库");
                AccessibleName = I18n.T("GitHub 仓库：github.com/noway1467/fq");
                AccessibleRole = AccessibleRole.Link;
                Font = Theme.Body;
                Height = 64;
                BackColor = Theme.Ice;
                ForeColor = Theme.Blue;
                Cursor = Cursors.Hand;
                FlatStyle = FlatStyle.Flat;
                FlatAppearance.BorderSize = 0;
                SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint
                    | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            }

            protected override void OnMouseEnter(EventArgs e)
            {
                hovered = true;
                Invalidate();
                base.OnMouseEnter(e);
            }

            protected override void OnMouseLeave(EventArgs e)
            {
                hovered = false;
                Invalidate();
                base.OnMouseLeave(e);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.Clear(Theme.Surface);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                float scale = g.DpiX / 96F;
                Color fill = hovered ? Theme.Blend(Theme.Blue, Theme.Ice, .08F) : Theme.Ice;
                bool showFocus = Focused && ShowFocusCues;
                float stroke = showFocus ? 2F * scale : Math.Max(1F, scale);
                float inset = stroke / 2F;
                using (GraphicsPath shape = Theme.RoundedF(
                    new RectangleF(inset, inset, Math.Max(2F, Width - stroke), Math.Max(2F, Height - stroke)),
                    Theme.ControlRadius * scale))
                {
                    using (var brush = new SolidBrush(fill)) g.FillPath(brush, shape);
                    using (var border = new Pen(showFocus ? Theme.Blue : Theme.OutlineVariant, stroke))
                    {
                        g.DrawPath(border, shape);
                    }
                }
                Theme.Glyph(g, "code", new RectangleF(14 * scale, (Height - 24 * scale) / 2, 24 * scale, 24 * scale),
                    Enabled ? Theme.Blue : Theme.Muted);
                int left = (int)Math.Round(52 * scale);
                int width = Math.Max(1, Width - left - (int)Math.Round(12 * scale));
                int titleHeight = TextRenderer.MeasureText(g, Text, Theme.Body).Height;
                TextFormatFlags addressFlags = TextFormatFlags.Left | TextFormatFlags.NoPrefix | TextFormatFlags.WordBreak;
                int addressHeight = TextRenderer.MeasureText(g, "github.com/noway1467/fq", Theme.Small,
                    new Size(width, Int32.MaxValue), addressFlags).Height;
                int top = Math.Max(0, (Height - titleHeight - addressHeight - (int)(2 * scale)) / 2);
                TextFormatFlags flags = TextFormatFlags.Left | TextFormatFlags.NoPrefix
                    | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis;
                TextRenderer.DrawText(g, Text, Theme.Body, new Rectangle(left, top, width, titleHeight),
                    Enabled ? Theme.Blue : Theme.Muted, flags);
                TextRenderer.DrawText(g, "github.com/noway1467/fq", Theme.Small,
                    new Rectangle(left, top + titleHeight + (int)(2 * scale), width, addressHeight),
                    Theme.Muted, addressFlags);
            }
        }

        private void BuildAboutPage(bool automatic)
        {
            var page = (SettingsCardPage)pages[(int)SettingsPage.About];
            var brand = new Panel { Height = 80, BackColor = Theme.Surface };
            var logo = new PictureBox
            {
                Dock = DockStyle.Left, Width = 64, Image = Theme.AppLogo(128),
                SizeMode = PictureBoxSizeMode.Zoom, AccessibleName = I18n.T("飞Q图标")
            };
            logo.Disposed += delegate { logo.Image.Dispose(); };
            var identity = new Panel { Dock = DockStyle.Fill, Padding = new Padding(14, 8, 0, 0) };
            Label version = Theme.Label(
                "Windows  " + typeof(SettingsDialog).Assembly.GetName().Version.ToString(3), Theme.Body, Theme.Muted);
            version.AccessibleName = I18n.T("关于版本");
            version.Dock = DockStyle.Top;
            version.Height = 28;
            Label title = Theme.Label(I18n.T("飞Q"), Theme.Section, Theme.Ink);
            title.Dock = DockStyle.Top;
            title.Height = 32;
            identity.Controls.Add(version);
            identity.Controls.Add(title);
            brand.Controls.Add(identity);
            brand.Controls.Add(logo);
            Label intro = Theme.Label(I18n.T("局域网聊天、文件传输与远程控制"), Theme.Body, Theme.Muted);
            intro.Height = 44;
            Button repository = new RepositoryCard();
            repository.Click += delegate { MessageLinks.Open(this, AboutDialog.RepositoryUrl); };
            Button update = Theme.Button(I18n.T("检查更新"), null, false);
            update.AccessibleName = I18n.T("关于：检查更新");
            Label updateStatus = Theme.Label("", Theme.Small, Theme.Muted);
            updateStatus.AccessibleName = I18n.T("最近更新检查状态");
            updateStatus.Height = 44;
            Action refreshUpdateStatus = () =>
            {
                if (IsDisposed || Disposing) return;
                string text = I18n.Dynamic(UpdatePrompt.Session(this).StatusSummary(UpdatePrompt.CurrentVersion));
                updateStatus.Text = text;
                Size measured = TextRenderer.MeasureText(
                    text, Theme.Small, new Size(440, 0), TextFormatFlags.WordBreak);
                updateStatus.Height = Math.Max(26, measured.Height + 8);
            };
            update.Click += async delegate
            {
                await UpdatePrompt.Check(this, update, FetchUpdate);
                refreshUpdateStatus();
            };
            Load += delegate
            {
                refreshUpdateStatus();
                UpdateChecks checks = UpdatePrompt.Session(this);
                Action onChanged = () =>
                {
                    if (IsDisposed || Disposing || !IsHandleCreated) return;
                    try { BeginInvoke(refreshUpdateStatus); }
                    catch (InvalidOperationException) { }
                };
                checks.Changed += onChanged;
                Disposed += delegate { checks.Changed -= onChanged; };
            };
            autoCheckUpdates = new ToggleSwitch
            {
                Text = I18n.T("自动检查更新"), Checked = automatic, Height = 40,
                AccessibleName = I18n.T("自动检查更新"), BackColor = Theme.Surface
            };
            Label license = Theme.Label(
                I18n.T("内置表情与头像：Twemoji · CC BY 4.0\n© Twitter, Inc. 及贡献者"), Theme.Small, Theme.Muted);
            license.Height = 64;
            StyleAction(update);
            var updateHolder = new Panel { Height = 40, BackColor = Theme.Surface };
            update.Dock = DockStyle.Fill;
            update.Margin = Padding.Empty;
            updateHolder.Controls.Add(update);
            var fields = new List<Control> { brand, intro, repository, autoCheckUpdates, updateHolder, updateStatus, license };
            for (int i = 0; i < fields.Count; i++)
            {
                Control field = fields[i];
                field.Margin = new Padding(18, i == 0 ? 16 : 8, 18, i == fields.Count - 1 ? 16 : 4);
                page.Controls.Add(field);
            }
            page.Cards.Add(fields);
        }
    }
}
