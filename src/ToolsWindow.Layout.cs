using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class ToolsWindow
    {
        // 圆角状态胶囊：带柔和底色与小状态点，随共享/远控状态及高 DPI 缩放更新。
        private sealed class StatusPill : Control
        {
            private string caption = "";
            private Color tone = Theme.Muted;
            private float layoutScale = 1F;

            internal StatusPill()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
                Height = 26;
                BackColor = Theme.Ice;
            }

            internal void ApplyDpiScale(float scale)
            {
                layoutScale = Math.Max(1F, scale);
                UpdateExtent();
            }

            internal void Set(string text, Color accent)
            {
                string next = text ?? "";
                if (caption == next && tone.ToArgb() == accent.ToArgb()) return;
                caption = next;
                tone = accent;
                UpdateExtent();
            }

            private void UpdateExtent()
            {
                using (Graphics g = CreateGraphics())
                {
                    float scale = Math.Max(layoutScale, g.DpiX / 96F);
                    Height = Math.Max(26, Dp(26, scale));
                    int textW = TextRenderer.MeasureText(
                        g, caption, Theme.Small, Size.Empty,
                        TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width;
                    Width = Math.Max(Dp(64, scale), textW + Dp(28, scale));
                }
                Invalidate();
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.Clear(Parent == null ? BackColor : Parent.BackColor);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                float scale = Math.Max(layoutScale, g.DpiX / 96F);
                float pillH = Math.Max(1F, Math.Min(Height - 2F, 22F * scale));
                RectangleF pill = new RectangleF(.5F, (Height - pillH) / 2F, Width - 1F, pillH);
                Color fill = Theme.Blend(tone, Theme.Surface, Theme.Dark ? .26F : .14F);
                using (GraphicsPath path = Theme.RoundedF(pill, pill.Height / 2F))
                using (SolidBrush brush = new SolidBrush(fill))
                {
                    g.FillPath(brush, path);
                }
                float dot = Math.Min(pill.Height * 0.4F, 6F * scale);
                Color labelTone = Theme.Dark ? Theme.Blend(Color.White, tone, .18F) : tone;
                using (SolidBrush brush = new SolidBrush(labelTone))
                {
                    g.FillEllipse(brush, pill.Left + 8F * scale, pill.Top + (pill.Height - dot) / 2F, dot, dot);
                }
                Rectangle text = new Rectangle(
                    (int)(pill.Left + 18F * scale),
                    (int)pill.Top,
                    Math.Max(1, (int)(pill.Width - 24F * scale)),
                    (int)pill.Height);
                TextRenderer.DrawText(
                    g, caption, Theme.Small, text, labelTone,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                    TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding);
            }
        }

        private static int Dp(int value, float scale)
        {
            return (int)Math.Round(value * Math.Max(1F, scale));
        }

        private static int MeasureTextWidth(Graphics graphics, Font font, string text)
        {
            return TextRenderer.MeasureText(
                graphics, text ?? "", font, Size.Empty,
                TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix).Width;
        }

        private static void SizeActionButton(
            Button button, int baseWidth, int height, int rightGap, float scale,
            Graphics graphics, string primaryText, string alternateText = null)
        {
            int textWidth = MeasureTextWidth(graphics, button.Font, primaryText);
            if (!String.IsNullOrEmpty(alternateText))
            {
                textWidth = Math.Max(textWidth, MeasureTextWidth(graphics, button.Font, alternateText));
            }
            button.MinimumSize = new Size(Dp(32, scale), Math.Min(30, height));
            button.Size = new Size(Math.Max(Dp(baseWidth, scale), textWidth + Dp(24, scale)), height);
            button.Margin = new Padding(0, 0, rightGap, 0);
        }

        private void UpdateForgetWidth(float scale, Graphics graphics)
        {
            int textW = MeasureTextWidth(graphics, forget.Font, forget.Text);
            forget.Width = Math.Max(Dp(148, scale), textW + Dp(26, scale));
        }

        private int MeasureRemoteCode(float scale, Graphics graphics)
        {
            int width = MeasureTextWidth(graphics, codeFont, "000000");
            remoteCode.MinimumSize = new Size(width + (int)Math.Ceiling(8 * scale), 0);
            int copyTextWidth = MeasureTextWidth(graphics, copyRemoteCode.Font, I18n.T("复制连接码"));
            int targetHeight = Dp(28, scale);
            int targetWidth = Math.Max(Dp(96, scale), copyTextWidth + Dp(20, scale));
            copyRemoteCode.MinimumSize = new Size(Dp(32, scale), targetHeight);
            copyRemoteCode.Size = new Size(targetWidth, targetHeight);
            return targetHeight;
        }

        internal void ApplyDpiLayout(float dpiScale, bool resizeWindow)
        {
            if (IsDisposed || body == null || scrollHost == null || scrollHost.IsDisposed) return;
            float s = Math.Max(1F, dpiScale);
            layoutDpiScale = s;
            int btnH = Dp(36, s);
            int btnGap = Dp(8, s);
            body.SuspendLayout();
            summary.SuspendLayout();
            summaryRow.SuspendLayout();
            codeRow.SuspendLayout();
            toolbar.SuspendLayout();
            remoteCard.SuspendLayout();
            remoteBody.SuspendLayout();
            try
            {
                using (Graphics g = CreateGraphics())
                {
                    body.Padding = new Padding(Dp(24, s), Dp(16, s), Dp(24, s), Dp(14, s));

                    summary.Radius = Dp(12, s);
                    summary.Padding = new Padding(Dp(16, s), Dp(10, s), Dp(14, s), Dp(10, s));
                    summary.Margin = new Padding(0, 0, 0, Dp(10, s));
                    shareMeta.Margin = new Padding(0, 0, Dp(12, s), 0);
                    shareTitle.Margin = new Padding(0, Dp(4, s), Dp(10, s), 0);
                    sharePill.ApplyDpiScale(s);

                    codeBox.Radius = Dp(Theme.ControlRadius, s);
                    codeBox.Padding = new Padding(Dp(12, s), Dp(6, s), Dp(8, s), Dp(6, s));
                    copyCode.Margin = new Padding(Dp(6, s), Dp(5, s), 0, Dp(5, s));
                    int shareCopyTextW = MeasureTextWidth(g, copyCode.Font, I18n.T("复制连接码"));
                    int copyColW = Math.Max(Dp(114, s), shareCopyTextW + Dp(26, s));
                    codeRow.ColumnStyles[1].Width = copyColW;
                    int shareCodeW = Math.Max(
                        MeasureTextWidth(g, codeFont, "000000"),
                        MeasureTextWidth(g, Theme.Small, I18n.T("开启后生成连接码")));
                    summaryRow.ColumnStyles[1].Width = Math.Max(
                        Dp(270, s), shareCodeW + copyColW + codeBox.Padding.Horizontal + Dp(12, s));
                    int minCodeInner = codeCaption.PreferredHeight + codeFont.Height + Dp(4, s);
                    body.RowStyles[0].Height = Math.Max(
                        Dp(98, s),
                        summary.Margin.Vertical + summary.Padding.Vertical + codeBox.Padding.Vertical + minCodeInner);

                    int toolbarPadY = Dp(2, s);
                    int toolbarMarginBottom = Dp(8, s);
                    toolbar.Margin = new Padding(0, 0, 0, toolbarMarginBottom);
                    shareActions.Padding = new Padding(0, toolbarPadY, 0, toolbarPadY);
                    SizeActionButton(addFolder, 112, btnH, btnGap, s, g, I18n.T("添加文件夹"));
                    SizeActionButton(startShare, 116, btnH, btnGap, s, g, I18n.T("开启共享"), I18n.T("更新连接码"));
                    SizeActionButton(stopShare, 116, btnH, btnGap, s, g, I18n.T("停止共享"));
                    removeFolder.Margin = new Padding(Dp(4, s), toolbarPadY, 0, toolbarPadY);
                    int removeTextW = MeasureTextWidth(g, removeFolder.Font, I18n.T("移除所选"));
                    toolbar.ColumnStyles[1].Width = Math.Max(
                        Dp(104, s), removeTextW + Dp(24, s) + removeFolder.Margin.Horizontal);
                    body.RowStyles[1].Height = btnH + toolbarPadY * 2 + toolbarMarginBottom;

                    listFrame.Radius = Dp(12, s);
                    listFrame.Padding = new Padding(Dp(8, s));
                    listFrame.Margin = new Padding(0, 0, 0, Dp(12, s));
                    folders.ItemHeight = Math.Max(48, Dp(62, s));

                    remoteCard.Radius = Dp(12, s);
                    remoteCard.Padding = new Padding(Dp(16, s), Dp(12, s), Dp(16, s), Dp(12, s));
                    remoteCard.Margin = new Padding(0, 0, 0, Dp(10, s));
                    remoteTitle.Margin = new Padding(0, Dp(4, s), Dp(10, s), 0);
                    remotePill.Margin = new Padding(0, Dp(2, s), Dp(8, s), 0);
                    remotePill.ApplyDpiScale(s);
                    Padding remoteCopyMargin = new Padding(Dp(8, s), Dp(3, s), 0, Dp(3, s));
                    int remoteHeaderH = Math.Max(
                        Dp(34, s),
                        Math.Max(Dp(28, s) + remoteCopyMargin.Vertical, codeFont.Height + Dp(4, s)));
                    remoteBody.RowStyles[0].Height = remoteHeaderH;
                    copyRemoteCode.Margin = remoteCopyMargin;
                    MeasureRemoteCode(s, g);

                    int remoteActionsTop = Dp(10, s);
                    remoteActions.Padding = new Padding(0, remoteActionsTop, 0, 0);
                    SizeActionButton(allowRemote, 120, btnH, btnGap, s, g, I18n.T("生成连接码"));
                    SizeActionButton(stopControl, 114, btnH, btnGap, s, g, I18n.T("停止远控"));
                    int remoteActionsH = remoteActionsTop + btnH;
                    remoteBody.RowStyles[1].Height = remoteActionsH;
                    body.RowStyles[3].Height = Math.Max(
                        Dp(150, s),
                        remoteCard.Margin.Vertical + remoteCard.Padding.Vertical +
                        remoteHeaderH + remoteActionsH + Dp(36, s));

                    int footerPadTop = Dp(12, s);
                    int footerPadBottom = Dp(2, s);
                    footer.Padding = new Padding(0, footerPadTop, 0, footerPadBottom);
                    connection.Padding = new Padding(0, 0, Dp(12, s), 0);
                    UpdateForgetWidth(s, g);
                    body.RowStyles[4].Height = Math.Max(Dp(52, s), footerPadTop + footerPadBottom + btnH);
                }
            }
            finally
            {
                remoteBody.ResumeLayout(true);
                remoteCard.ResumeLayout(true);
                toolbar.ResumeLayout(true);
                codeRow.ResumeLayout(true);
                summaryRow.ResumeLayout(true);
                summary.ResumeLayout(true);
                body.ResumeLayout(true);
            }

            if (resizeWindow)
            {
                Rectangle area = Screen.FromControl(this).WorkingArea;
                int maxW = Math.Max(320, area.Width - 16);
                int maxH = Math.Max(240, area.Height - 16);
                int toolbarNeedW = shareActions.Controls.Cast<Control>().Sum(c => c.Width + c.Margin.Horizontal) +
                    (int)Math.Ceiling(toolbar.ColumnStyles[1].Width) +
                    body.Padding.Horizontal + Padding.Horizontal + Dp(8, s);
                MinimumSize = new Size(
                    Math.Min(maxW, Math.Max(Dp(640, s), toolbarNeedW)),
                    Math.Min(maxH, Dp(560, s)));
                if (WindowState == FormWindowState.Normal)
                {
                    ClientSize = new Size(
                        Math.Max(MinimumSize.Width, Math.Min(maxW, Dp(820, s))),
                        Math.Max(MinimumSize.Height, Math.Min(maxH, Dp(720, s))));
                    int x = !Visible && StartPosition == FormStartPosition.CenterScreen
                        ? area.Left + Math.Max(0, (area.Width - Width) / 2)
                        : Math.Max(area.Left, Math.Min(Left, area.Right - Width));
                    int y = !Visible && StartPosition == FormStartPosition.CenterScreen
                        ? area.Top + Math.Max(0, (area.Height - Height) / 2)
                        : Math.Max(area.Top, Math.Min(Top, area.Bottom - Height));
                    if (!Visible && StartPosition == FormStartPosition.CenterScreen)
                    {
                        StartPosition = FormStartPosition.Manual;
                    }
                    Location = new Point(x, y);
                }
            }
            LayoutBody();
        }

        internal static int MinimumBodyHeightForDpi(float dpiScale, int fixedRowsAndPaddingHeight)
        {
            float safeScale = Math.Max(1F, dpiScale);
            int scaledFloor = (int)Math.Round(510F * safeScale);
            int minListHeight = (int)Math.Round(132F * safeScale);
            return Math.Max(scaledFloor, Math.Max(0, fixedRowsAndPaddingHeight) + minListHeight);
        }

        internal int MeasureFixedBodyHeight()
        {
            float fixedRows = 0F;
            for (int i = 0; i < body.RowStyles.Count; i++)
            {
                RowStyle style = body.RowStyles[i];
                if (style.SizeType == SizeType.Absolute) fixedRows += style.Height;
            }
            return (int)Math.Ceiling(fixedRows) + body.Padding.Vertical;
        }

        internal float CurrentVerticalDpiScale()
        {
            if (IsDisposed || scrollHost == null || scrollHost.IsDisposed) return 1F;
            using (Graphics graphics = scrollHost.CreateGraphics())
            {
                return Math.Max(1F, graphics.DpiY / 96F);
            }
        }

        private void LayoutBody()
        {
            if (scrollHost == null || body == null || scrollHost.IsDisposed) return;
            int minHeight = MinimumBodyHeightForDpi(layoutDpiScale, MeasureFixedBodyHeight());
            Size target = new Size(0, minHeight);
            if (scrollHost.AutoScrollMinSize != target)
            {
                scrollHost.AutoScrollMinSize = target;
            }
            scrollHost.PerformLayout();
        }

        private void ApplyLanguage()
        {
            Text = I18n.T("共享与远控");
            shareTitle.Text = I18n.T("共享文件夹");
            shareCode.AccessibleName = I18n.T("共享连接码");
            folders.AccessibleName = I18n.T("共享文件夹列表");
            addFolder.Text = I18n.T("添加文件夹");
            stopShare.Text = I18n.T("停止共享");
            removeFolder.Text = I18n.T("移除所选");
            remoteTitle.Text = I18n.T("远程控制");
            remoteCode.AccessibleName = I18n.T("远控连接码");
            copyCode.Text = I18n.T(shareCopyTimer.Enabled ? "已复制" : "复制连接码");
            copyRemoteCode.Text = I18n.T(remoteCopyTimer.Enabled ? "已复制" : "复制连接码");
            copyRemoteCode.AccessibleName = I18n.T("复制远控连接码");
            allowRemote.Text = I18n.T("生成连接码");
            stopControl.Text = I18n.T("停止远控");
            clipboardRead.Text = I18n.T("允许读取剪贴板");
            clipboardRead.AccessibleName = I18n.T("允许远控读取本机剪贴板");
            tips.SetToolTip(shareTitle, I18n.T("只读共享 · 最多 20 个文件夹 · 双击目录项打开本地位置"));
            tips.SetToolTip(addFolder, I18n.T("支持多选；已连接设备会自动刷新目录。"));
            tips.SetToolTip(removeFolder, I18n.T("取消所选目录的共享，保留文件和其他目录的连接。"));
            tips.SetToolTip(startShare, I18n.T("连接码有效 10 分钟；更新连接码不影响已连接设备。"));
            tips.SetToolTip(shareCode, I18n.T("共享连接码 · 有效 10 分钟"));
            tips.SetToolTip(remotePill, I18n.T("连接需本机确认，已信任的设备除外。Ctrl+Alt+F12 停止。"));
            tips.SetToolTip(stopControl, I18n.T("停止远控（Ctrl+Alt+F12）"));
            tips.SetToolTip(clipboardRead, I18n.T("仅允许控制端点击后读取一次纯文本，不自动同步，不读取文件或图片。"));
            UpdateState();
            ApplyDpiLayout(CurrentVerticalDpiScale(), false);
            Invalidate(true);
        }

        private void ApplyTheme()
        {
            scrollHost.BackColor = Theme.Surface;
            body.BackColor = Theme.Surface;
            StyleCardButton(copyCode, true);
            StyleCardButton(copyRemoteCode, true);
            StyleCardButton(forget, false);
            UpdateState();
            sharePill.Invalidate();
            remotePill.Invalidate();
            stopControl.Invalidate();
            copyCode.Invalidate();
            copyRemoteCode.Invalidate();
            forget.Invalidate();
        }

        private static void StyleCardButton(Button button, bool accentSoft)
        {
            RoundedButton rounded = button as RoundedButton;
            button.BackColor = accentSoft ? Theme.Sky : Theme.Surface;
            button.ForeColor = accentSoft ? Theme.Blue : Theme.Ink;
            if (rounded != null) rounded.Border = accentSoft ? Theme.Blend(Theme.Blue, Theme.Line, .35F) : Theme.Line;
        }

        private static Button AddButton(FlowLayoutPanel row, string text, Action action, bool primary, int width)
        {
            Button button = Theme.Button(text, delegate { action(); }, primary);
            if (!primary) StyleCardButton(button, false);
            button.Size = new Size(width, 36);
            button.Margin = new Padding(0, 0, 8, 0);
            row.Controls.Add(button);
            return button;
        }

        private void DrawFolder(object sender, DrawItemEventArgs e)
        {
            if (e.Index < 0 || e.Index >= folders.Items.Count) return;
            float scale = e.Graphics.DpiX / 96F;
            string path = (string)folders.Items[e.Index];
            bool selected = (e.State & DrawItemState.Selected) != 0;
            e.Graphics.SmoothingMode = SmoothingMode.Default;
            using (Brush back = new SolidBrush(Theme.Surface)) e.Graphics.FillRectangle(back, e.Bounds);
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            RectangleF card = new RectangleF(
                e.Bounds.Left + 2F * scale, e.Bounds.Top + 3F * scale,
                Math.Max(4F, e.Bounds.Width - 12F * scale), Math.Max(4F, e.Bounds.Height - 6F * scale));
            using (GraphicsPath cardPath = Theme.RoundedF(card, 9F * scale))
            {
                using (Brush fill = new SolidBrush(selected ? Theme.Sky : Theme.Ice))
                {
                    e.Graphics.FillPath(fill, cardPath);
                }
                using (Pen border = new Pen(selected ? Theme.Blend(Theme.Blue, Theme.Surface, .48F) : Theme.Line))
                {
                    e.Graphics.DrawPath(border, cardPath);
                }
            }
            RectangleF badge = new RectangleF(
                card.Left + 11F * scale, card.Top + (card.Height - 36F * scale) / 2F, 36F * scale, 36F * scale);
            using (GraphicsPath badgePath = Theme.RoundedF(badge, 9F * scale))
            using (Brush badgeFill = new SolidBrush(selected ? Theme.Surface : Theme.Outgoing))
            {
                e.Graphics.FillPath(badgeFill, badgePath);
            }
            float inset = 8F * scale;
            RectangleF glyphBounds = new RectangleF(
                badge.Left + inset, badge.Top + inset, badge.Width - inset * 2F, badge.Height - inset * 2F);
            Theme.Glyph(e.Graphics, "folder", glyphBounds, Theme.Blue);
            string hint = I18n.T("双击打开");
            int hintWidth = MeasureTextWidth(e.Graphics, Theme.Small, hint) + Dp(14, scale);
            if (e.Bounds.Width < Dp(286, scale) + hintWidth) hintWidth = 0;
            int textLeft = (int)(badge.Right + 12F * scale);
            int textWidth = Math.Max(1, (int)(card.Right - textLeft - 12F * scale - hintWidth));
            Rectangle text = new Rectangle(textLeft, (int)(card.Top + 8F * scale), textWidth, (int)(22 * scale));
            TextRenderer.DrawText(
                e.Graphics, ToolsService.FolderName(path), Theme.Section, text, Theme.Ink,
                TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            text.Y += (int)(21 * scale);
            text.Height = (int)(18 * scale);
            TextRenderer.DrawText(
                e.Graphics, path, Theme.Small, text, Theme.Muted,
                TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.PathEllipsis);
            if (hintWidth > 0)
            {
                RectangleF chip = new RectangleF(
                    card.Right - hintWidth - 10F * scale, card.Top + (card.Height - 24F * scale) / 2F,
                    hintWidth, 24F * scale);
                if (selected)
                {
                    using (GraphicsPath chipPath = Theme.RoundedF(chip, 12F * scale))
                    using (Brush chipFill = new SolidBrush(Theme.Surface))
                    {
                        e.Graphics.FillPath(chipFill, chipPath);
                    }
                }
                TextRenderer.DrawText(
                    e.Graphics, hint, Theme.Small, Rectangle.Round(chip),
                    selected ? Theme.Blue : Theme.Muted,
                    TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine |
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter);
            }
        }
    }
}
