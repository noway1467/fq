using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class GuestWindow
    {
        private sealed class BufferedCanvas : Panel
        {
            internal BufferedCanvas()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
            }
        }

        private sealed class StatusChip : Control
        {
            private string caption = "";
            private Color fill = Theme.Surface;
            private Color fore = Theme.Muted;
            private Color dotColor = Theme.Muted;

            internal StatusChip()
            {
                DoubleBuffered = true;
                ResizeRedraw = true;
                Height = 24;
                BackColor = Theme.Canvas;
            }

            internal void Set(string text, bool active)
            {
                string nextCaption = text ?? "";
                Color nextFill = active
                    ? Theme.Blend(Theme.Online, Theme.Surface, Theme.Dark ? .26F : .14F)
                    : Theme.Surface;
                Color nextFore = active
                    ? (Theme.Dark
                        ? Theme.Blend(Color.White, Theme.Online, .32F)
                        : Theme.Blend(Theme.Ink, Theme.Online, .62F))
                    : Theme.Muted;
                Color nextDot = active ? Theme.Online : Theme.Muted;
                if (caption == nextCaption &&
                    fill.ToArgb() == nextFill.ToArgb() &&
                    fore.ToArgb() == nextFore.ToArgb() &&
                    dotColor.ToArgb() == nextDot.ToArgb())
                {
                    return;
                }
                caption = nextCaption;
                AccessibleName = caption;
                fill = nextFill;
                fore = nextFore;
                dotColor = nextDot;
                UpdateExtent();
                Invalidate();
            }

            internal void UpdateExtent()
            {
                using (Graphics g = CreateGraphics())
                {
                    float scale = g.DpiX / 96F;
                    TextFormatFlags flags = TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix;
                    int textW = TextRenderer.MeasureText(g, caption, Theme.Small, Size.Empty, flags).Width;
                    Height = Math.Max(22, (int)Math.Round(24 * scale));
                    Width = Math.Max((int)Math.Round(64 * scale), textW + (int)Math.Round(26 * scale));
                }
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.Clear(Parent == null ? Theme.Canvas : Parent.BackColor);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                float scale = g.DpiX / 96F;
                var chip = new RectangleF(.5F, .5F, Width - 1F, Height - 1F);
                using (GraphicsPath path = Theme.RoundedF(chip, 6F * scale))
                using (var brush = new SolidBrush(fill))
                {
                    g.FillPath(brush, path);
                }
                float dot = 6F * scale;
                using (var brush = new SolidBrush(dotColor))
                {
                    g.FillEllipse(brush, chip.Left + 8F * scale, chip.Top + (chip.Height - dot) / 2F, dot, dot);
                }
                var textRect = new Rectangle(
                    (int)(chip.Left + 18F * scale),
                    (int)chip.Top,
                    Math.Max(1, (int)(chip.Width - 24F * scale)),
                    (int)chip.Height);
                TextRenderer.DrawText(
                    g,
                    caption,
                    Theme.Small,
                    textRect,
                    fore,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                    TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding);
            }
        }

        // 自绘局域网地址选择器：替代原生 ComboBox（避免固定行高裁切 IP 底边文字）。
        private sealed class AddressPicker : Control
        {
            private readonly List<string> items = new List<string>();
            private readonly ContextMenuStrip menu = Theme.Menu();
            private readonly Font font;
            private int selectedIndex = -1;
            private bool hovered;

            internal event EventHandler SelectedIndexChanged;

            internal string SelectedItem
            {
                get { return selectedIndex >= 0 && selectedIndex < items.Count ? items[selectedIndex] : null; }
            }

            internal AddressPicker(Font monoFont)
            {
                font = monoFont;
                DoubleBuffered = true;
                ResizeRedraw = true;
                TabStop = true;
                Cursor = Cursors.Hand;
                AccessibleName = I18n.T("临时传输网络地址");
                AccessibleRole = AccessibleRole.ComboBox;
            }

            internal void SetItems(string[] next) { SetItemsWithPreferred(next, null); }

            internal void SetItemsWithPreferred(string[] next, string preferred)
            {
                string previous = SelectedItem;
                items.Clear();
                if (next != null) items.AddRange(next);
                selectedIndex = previous != null ? items.IndexOf(previous) : -1;
                if (selectedIndex < 0 && !string.IsNullOrEmpty(preferred)) selectedIndex = items.IndexOf(preferred);
                if (selectedIndex < 0 && items.Count > 0) selectedIndex = 0;
                Text = SelectedItem ?? "";
                Invalidate();
            }

            internal void RestoreItem(string value)
            {
                int index = string.IsNullOrEmpty(value) ? (items.Count > 0 ? 0 : -1) : items.IndexOf(value);
                if (index < 0 && items.Count > 0) index = 0;
                selectedIndex = index;
                Text = SelectedItem ?? "";
                Invalidate();
            }

            private void SelectIndex(int index)
            {
                if (index < 0 || index >= items.Count || index == selectedIndex) return;
                selectedIndex = index;
                Text = SelectedItem ?? "";
                Invalidate();
                EventHandler handler = SelectedIndexChanged;
                if (handler != null) handler(this, EventArgs.Empty);
            }

            internal void OpenMenu()
            {
                if (!Enabled || items.Count == 0) return;
                foreach (ToolStripItem old in menu.Items.Cast<ToolStripItem>().ToArray()) old.Dispose();
                menu.Items.Clear();
                for (int i = 0; i < items.Count; i++)
                {
                    int index = i;
                    var item = new ToolStripMenuItem(items[i]) { Checked = i == selectedIndex };
                    item.Click += delegate { SelectIndex(index); };
                    menu.Items.Add(item);
                }
                menu.MinimumSize = new Size(Math.Max(140, Width), 0);
                Theme.StyleMenu(menu);
                menu.PerformLayout();
                menu.Show(this, new Point(0, Height + 2));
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

            protected override void OnGotFocus(EventArgs e)
            {
                Invalidate();
                base.OnGotFocus(e);
            }

            protected override void OnLostFocus(EventArgs e)
            {
                Invalidate();
                base.OnLostFocus(e);
            }

            protected override void OnEnabledChanged(EventArgs e)
            {
                Cursor = Enabled ? Cursors.Hand : Cursors.Default;
                Invalidate();
                base.OnEnabledChanged(e);
            }

            protected override void OnClick(EventArgs e)
            {
                Focus();
                OpenMenu();
                base.OnClick(e);
            }

            protected override void OnKeyDown(KeyEventArgs e)
            {
                if (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter || e.KeyCode == Keys.Down)
                {
                    e.Handled = true;
                    OpenMenu();
                }
                base.OnKeyDown(e);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g = e.Graphics;
                g.Clear(Parent == null ? Theme.Canvas : Parent.BackColor);
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                float scale = g.DpiX / 96F;
                float stroke = Focused ? Math.Max(1.5F, 1.5F * scale) : 0F;
                float inset = Focused ? stroke / 2F : 0.5F;
                var box = new RectangleF(inset, inset, Math.Max(4F, Width - inset * 2F), Math.Max(4F, Height - inset * 2F));
                Color fill = Enabled
                    ? (hovered ? Theme.Blend(Theme.Ink, Theme.Surface, .03F) : Theme.Surface)
                    : Theme.SurfaceContainerLow;
                using (GraphicsPath path = Theme.RoundedF(box, 8F * scale))
                {
                    using (var brush = new SolidBrush(fill)) g.FillPath(brush, path);
                    if (Focused)
                    {
                        using (var pen = new Pen(Theme.Blue, stroke)) g.DrawPath(pen, path);
                    }
                }
                int chevronW = (int)Math.Round(28 * scale);
                int padLeft = (int)Math.Round(12 * scale);
                string label = SelectedItem ?? I18n.T("暂无可用局域网地址");
                Color ink = SelectedItem == null || !Enabled ? Theme.Muted : Theme.Ink;
                var textRect = new Rectangle(padLeft, 0, Math.Max(1, Width - padLeft - chevronW), Height);
                TextRenderer.DrawText(
                    g,
                    label,
                    font,
                    textRect,
                    ink,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
                float cx = Width - 14F * scale;
                float cy = Height / 2F;
                using (var arrow = new Pen(Theme.Muted, 1.5F * scale)
                {
                    StartCap = LineCap.Round,
                    EndCap = LineCap.Round,
                    LineJoin = LineJoin.Round
                })
                {
                    g.DrawLines(arrow, new[]
                    {
                        new PointF(cx - 4F * scale, cy - 1.5F * scale),
                        new PointF(cx, cy + 2.5F * scale),
                        new PointF(cx + 4F * scale, cy - 1.5F * scale)
                    });
                }
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing) menu.Dispose();
                base.Dispose(disposing);
            }
        }

        private sealed class ShareEntry
        {
            internal string FullPath;
            internal string Name;
            internal string Folder;
            internal string Extension;
            internal string Kind;
            internal string Relative;
            internal long Size;

            internal static ShareEntry FromPath(string path)
            {
                var info = new FileInfo(path);
                string ext = (info.Extension ?? "").TrimStart('.').ToUpperInvariant();
                return new ShareEntry
                {
                    FullPath = info.FullName,
                    Name = info.Name,
                    Folder = info.DirectoryName ?? "",
                    Extension = ext.Length == 0 ? "FILE" : ext.Length > 4 ? ext.Substring(0, 4) : ext,
                    Kind = Classify(ext),
                    Size = info.Exists ? info.Length : 0
                };
            }

            private static string Classify(string ext)
            {
                switch (ext)
                {
                    case "PNG":
                    case "JPG":
                    case "JPEG":
                    case "GIF":
                    case "WEBP":
                    case "BMP":
                    case "SVG":
                    case "HEIC":
                        return "image";
                    case "MP4":
                    case "MKV":
                    case "WEBM":
                    case "MOV":
                    case "AVI":
                    case "FLV":
                    case "WMV":
                        return "video";
                    case "MP3":
                    case "WAV":
                    case "FLAC":
                    case "AAC":
                    case "OGG":
                    case "M4A":
                        return "audio";
                    case "ZIP":
                    case "RAR":
                    case "7Z":
                    case "TAR":
                    case "GZ":
                    case "XZ":
                        return "archive";
                    case "PDF":
                    case "DOC":
                    case "DOCX":
                    case "XLS":
                    case "XLSX":
                    case "PPT":
                    case "PPTX":
                    case "TXT":
                    case "MD":
                        return "doc";
                    case "APK":
                    case "EXE":
                    case "MSI":
                        return "app";
                    default:
                        return "other";
                }
            }

            public override string ToString()
            {
                return FullPath;
            }
        }

        internal string EmptyFilesCaption()
        {
            GuestTransfer current = session;
            if (current != null && current.Active)
            {
                if (current.AllowUpload) return I18n.T(current.AllowText ? "接收文件与文本互传" : "接收文件");
                return I18n.T("文本互传");
            }
            return I18n.T("点击添加或拖入文件");
        }

        private void PaintEmptyFiles(object sender, PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.Clear(Theme.Surface);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float scale = g.DpiX / 96F;
            int w = emptyPanel.Width;
            int h = emptyPanel.Height;
            if (w < 24 || h < 24) return;

            GuestTransfer current = session;
            if (current != null && current.Active)
            {
                string content = EmptyFilesCaption();
                TextRenderer.DrawText(g, content, Theme.Section, emptyPanel.ClientRectangle, Theme.Muted,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter);
                return;
            }
            int textWidth = Math.Max(40, w - (int)(48 * scale));
            string prompt = EmptyFilesCaption();
            int titleH = TextRenderer.MeasureText(g, prompt, Theme.Body, new Size(textWidth, 0), TextFormatFlags.NoPrefix).Height;
            bool showIcon = h >= titleH + (int)(74 * scale);
            float chipSize = showIcon ? 44F * scale : 0F;
            float gapAfterChip = showIcon ? 12F * scale : 0F;
            float totalH = chipSize + gapAfterChip + titleH;
            float startY = Math.Max(6F * scale, (h - totalH) / 2F);

            if (showIcon)
            {
                float cx = w / 2F;
                var chip = new RectangleF(cx - chipSize / 2F, startY, chipSize, chipSize);
                using (GraphicsPath path = Theme.RoundedF(chip, 10F * scale))
                using (var brush = new SolidBrush(Theme.Ice))
                {
                    g.FillPath(brush, path);
                }
                float inset = 10F * scale;
                var glyphRect = new RectangleF(
                    chip.Left + inset,
                    chip.Top + inset,
                    chip.Width - inset * 2F,
                    chip.Height - inset * 2F);
                Theme.Glyph(g, "file", glyphRect, Theme.Blue);
                startY = chip.Bottom + gapAfterChip;
            }

            var titleRect = new Rectangle((int)(24 * scale), (int)startY, textWidth, titleH + 2);
            TextRenderer.DrawText(
                g,
                prompt,
                Theme.Body,
                titleRect,
                Theme.Muted,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.Top | TextFormatFlags.NoPrefix);
        }

        private void DrawFileItem(object sender, DrawItemEventArgs e)
        {
            if (e.Index < 0 || e.Index >= files.Items.Count) return;
            var entry = (ShareEntry)files.Items[e.Index];
            float scale = e.Graphics.DpiX / 96F;
            bool selected = (e.State & DrawItemState.Selected) != 0;
            e.Graphics.SmoothingMode = SmoothingMode.Default;
            using (var back = new SolidBrush(Theme.Surface)) e.Graphics.FillRectangle(back, e.Bounds);
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;

            if (selected)
            {
                var highlight = new RectangleF(
                    e.Bounds.Left,
                    e.Bounds.Top + 2F * scale,
                    Math.Max(4F, e.Bounds.Width - 10F * scale),
                    Math.Max(4F, e.Bounds.Height - 4F * scale));
                using (GraphicsPath path = Theme.RoundedF(highlight, 8F * scale))
                using (var fill = new SolidBrush(Theme.Sky))
                {
                    e.Graphics.FillPath(fill, path);
                }
            }

            int badgeSize = (int)Math.Round(36 * scale);
            var badge = new Rectangle(
                e.Bounds.Left + (int)Math.Round(8 * scale),
                e.Bounds.Top + (e.Bounds.Height - badgeSize) / 2,
                badgeSize,
                badgeSize);
            Theme.DrawFileBadge(e.Graphics, badge, entry.Name);

            int sizeWidth = (int)(74 * scale);
            int textLeft = (int)(badge.Right + 12F * scale);
            int textWidth = Math.Max(1, e.Bounds.Right - textLeft - sizeWidth - (int)(20 * scale));
            var titleRect = new Rectangle(textLeft, e.Bounds.Top + (int)(8 * scale), textWidth, (int)(21 * scale));
            TextRenderer.DrawText(
                e.Graphics,
                entry.Name,
                Theme.Section,
                titleRect,
                selected ? Theme.OnPrimaryContainer : Theme.Ink,
                TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
            var pathRect = new Rectangle(textLeft, titleRect.Bottom + (int)(2 * scale), textWidth, (int)(17 * scale));
            TextRenderer.DrawText(
                e.Graphics,
                entry.Folder,
                Theme.Small,
                pathRect,
                Theme.Muted,
                TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.PathEllipsis);
            var sizeRect = new Rectangle(
                e.Bounds.Right - sizeWidth - (int)(14 * scale),
                e.Bounds.Top,
                sizeWidth,
                e.Bounds.Height);
            TextRenderer.DrawText(
                e.Graphics,
                Theme.SizeText(entry.Size),
                Theme.Small,
                sizeRect,
                selected ? Theme.OnPrimaryContainer : Theme.Muted,
                TextFormatFlags.Right | TextFormatFlags.VerticalCenter |
                TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix);

            if (!selected && e.Index < files.Items.Count - 1)
            {
                e.Graphics.SmoothingMode = SmoothingMode.Default;
                using (var sep = new Pen(Theme.Line))
                {
                    e.Graphics.DrawLine(
                        sep,
                        textLeft,
                        e.Bounds.Bottom - 1,
                        e.Bounds.Right - (int)(14 * scale),
                        e.Bounds.Bottom - 1);
                }
            }
        }

        private void ConfigureLifetimeUnit()
        {
            lifetimeUnitButton = (RoundedButton)Theme.Button("", null, false);
            lifetimeUnitButton.AccessibleName = I18n.T("链接有效期单位");
            lifetimeUnitButton.Glyph = "chevron-down";
            lifetimeUnitButton.ShowLabel = true;
            lifetimeUnitButton.Font = Theme.Small;
            lifetimeUnitButton.PlainHover = true;
            lifetimeUnitButton.Radius = 0;
            lifetimeField.Controls.Add(lifetimeUnitButton);
            lifetimeUnitMenu = Theme.Menu(108);
            string[] units =
            {
                AppSettings.GuestUnitMinutes,
                AppSettings.GuestUnitHours,
                AppSettings.GuestUnitDays,
                AppSettings.GuestUnitNever
            };
            foreach (string unit in units)
            {
                string currentUnit = unit;
                var item = new ToolStripMenuItem(I18n.T(GuestTransfer.UnitLabel(unit))) { Tag = currentUnit };
                item.Click += delegate
                {
                    SelectLifetimeUnit(currentUnit, true);
                };
                lifetimeUnitMenu.Items.Add(item);
            }
            lifetimeUnitButton.Click += delegate
            {
                if (!lifetimeUnitButton.Enabled) return;
                lifetimeUnitMenu.Show(
                    lifetimeUnitButton,
                    new Point(lifetimeUnitButton.Width, lifetimeUnitButton.Height),
                    ToolStripDropDownDirection.BelowLeft);
            };
            SelectLifetimeUnit(network.Settings.GuestLifetimeUnit, false);
        }

        private void SelectLifetimeUnit(string unit, bool userAction)
        {
            string normalized = AppSettings.NormalizeGuestLifetimeUnit(unit);
            if (normalized.Length == 0) normalized = AppSettings.GuestUnitMinutes;
            bool wasNever = lifetimeUnit == AppSettings.GuestUnitNever;
            bool isNever = normalized == AppSettings.GuestUnitNever;
            string unlimitedText = I18n.T("不限时长");
            if (!wasNever && isNever)
            {
                string current = (lifetime.Text ?? "").Trim();
                if (current.Length > 0 && current != "不限时长" && current != unlimitedText) lastFiniteLifetimeText = current;
            }
            lifetimeUnit = normalized;
            foreach (ToolStripMenuItem item in lifetimeUnitMenu.Items.OfType<ToolStripMenuItem>())
            {
                item.Checked = (item.Tag as string) == normalized;
            }
            lifetimeUnitButton.Text = I18n.T(GuestTransfer.UnitLabel(normalized));
            lifetime.ReadOnly = isNever;
            lifetime.TabStop = !isNever;
            if (isNever)
            {
                lifetime.Text = unlimitedText;
            }
            else if (wasNever || lifetime.Text == "不限时长" || lifetime.Text == unlimitedText)
            {
                lifetime.Text = !string.IsNullOrEmpty(lastFiniteLifetimeText)
                    ? lastFiniteLifetimeText
                    : normalized == AppSettings.GuestUnitMinutes ? "60" : "1";
                if (userAction)
                {
                    lifetime.Focus();
                    lifetime.SelectAll();
                }
            }
            ApplyLifetimeColors();
            LayoutLifetimeUnitButton(CurrentDpiScale());
            if (userAction) TryAutoSaveLifetime(false);
        }

        private int MeasureLifetimeUnitWidth(float scale)
        {
            int textW = Math.Max(
                TextRenderer.MeasureText(I18n.T("不过期"), Theme.Small, Size.Empty, TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width,
                TextRenderer.MeasureText(I18n.T("分钟"), Theme.Small, Size.Empty, TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix).Width);
            return Math.Max((int)Math.Round(90 * scale), textW + (int)Math.Round(48 * scale));
        }

        private void LayoutLifetimeUnitButton(float scale)
        {
            if (lifetimeUnitButton == null || lifetimeField.Width <= 0 || lifetimeField.Height <= 0) return;
            int unitW = Math.Min(MeasureLifetimeUnitWidth(scale), Math.Max(48, lifetimeField.Width - (int)Math.Round(52 * scale)));
            int insetY = Math.Max(3, (int)Math.Round(3 * scale));
            int insetR = Math.Max(4, (int)Math.Round(4 * scale));
            lifetimeUnitButton.SetBounds(
                lifetimeField.Width - insetR - unitW,
                insetY,
                unitW,
                Math.Max(18, lifetimeField.Height - insetY * 2));
            lifetimeField.Padding = new Padding(
                (int)Math.Round(10 * scale), 0, unitW + insetR + (int)Math.Round(4 * scale), 0);
            lifetimeField.PerformLayout();
        }

        private void ApplyLifetimeColors()
        {
            bool active = session != null && session.Active;
            bool mutedText = active || lifetimeUnit == AppSettings.GuestUnitNever;
            lifetimeField.BackColor = Theme.Canvas;
            lifetime.BackColor = Theme.Ice;
            lifetime.ForeColor = mutedText ? Theme.Muted : Theme.Ink;
            if (lifetimeUnitButton != null)
            {
                lifetimeUnitButton.BackColor = Theme.Ice;
                lifetimeUnitButton.ForeColor = active ? Theme.Muted : Theme.Ink;
                lifetimeUnitButton.HoverFore = Theme.Blue;
                lifetimeUnitButton.Invalidate();
            }
            lifetimeField.Invalidate();
        }

        internal void ApplyLanguage()
        {
            if (IsDisposed || Disposing) return;
            Text = I18n.T("临时浏览器传输");
            linkCaption.Text = I18n.T("分享链接");
            linkBox.AccessibleName = I18n.T("临时传输链接");
            upload.Text = I18n.T("允许上传");
            upload.AccessibleName = I18n.T("允许浏览器上传");
            allowText.Text = I18n.T("文本互传");
            allowText.AccessibleName = I18n.T("允许文本互传");
            netTitle.Text = I18n.T("局域网地址");
            addressPicker.AccessibleName = I18n.T("临时传输网络地址");
            addressPicker.Invalidate();
            lifetimeTitle.Text = I18n.T("链接有效期");
            lifetime.AccessibleName = I18n.T("链接有效期");
            saveLifetime.Text = I18n.T("保存");
            saveLifetime.AccessibleName = I18n.T("保存有效期");
            files.AccessibleName = I18n.T("临时分享文件");
            choose.AccessibleName = I18n.T("添加文件");
            chooseFolder.AccessibleName = I18n.T("添加文件夹");
            removeBtn.AccessibleName = I18n.T("移除所选");
            clearBtn.AccessibleName = I18n.T("清空列表");
            refreshIp.AccessibleName = I18n.T("刷新局域网地址");
            copy.Text = I18n.T(copyReset.Enabled ? "已复制" : "复制链接");
            qr.Text = I18n.T("二维码");
            openTasks.Text = I18n.T("查看已接收");
            textTransfer.Text = I18n.T("文本互传");
            tips.SetToolTip(upload, I18n.T("每次最多接收 1000 个文件，共 100 GiB"));
            tips.SetToolTip(lifetime, I18n.T("从开启时起计算，退出期间也计时。重启后在原网络恢复有效分享。"));
            tips.SetToolTip(choose, I18n.T("添加待分享文件"));
            tips.SetToolTip(chooseFolder, I18n.T("添加文件夹（包含子目录文件，不发送空文件夹）"));
            tips.SetToolTip(removeBtn, I18n.T("移除选中文件"));
            tips.SetToolTip(clearBtn, I18n.T("清空待分享列表"));
            tips.SetToolTip(refreshIp, I18n.T("重新扫描本机局域网地址"));
            tips.SetToolTip(allowText, I18n.T("仅本次会话开放；文本不进聊天历史，会话结束自动清空。"));
            if (lifetimeUnitButton != null)
            {
                lifetimeUnitButton.AccessibleName = I18n.T("链接有效期单位");
            }
            if (lifetimeUnitMenu != null)
            {
                foreach (ToolStripMenuItem item in lifetimeUnitMenu.Items.OfType<ToolStripMenuItem>())
                {
                    string unit = item.Tag as string;
                    if (unit != null) item.Text = I18n.T(GuestTransfer.UnitLabel(unit));
                }
            }
            SelectLifetimeUnit(lifetimeUnit, false);
            ApplyQrLanguage();
            if (session != null && session.Active) SetState(StateText(), false);
            UpdateActions();
            Relayout();
            if (shareList != null && !shareList.IsDisposed) shareList.ApplyLanguage();
            if (textWindow != null && !textWindow.IsDisposed) textWindow.ApplyLanguage();
        }
    }
}
