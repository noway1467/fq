using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class UpdateDialog
    {
        internal sealed class NotesScrollView : SmoothScrollView
        {
            private const TextFormatFlags WrapFlags = TextFormatFlags.Left | TextFormatFlags.Top
                | TextFormatFlags.WordBreak | TextFormatFlags.NoPrefix | TextFormatFlags.TextBoxControl;
            private readonly List<NoteEntry> entries;
            private readonly string rawNotes;
            private readonly ContextMenuStrip copyMenu;
            private NotesLayout layout;

            private sealed class PositionedNote
            {
                internal NoteEntry Entry;
                internal Rectangle Title, Body;
                internal int Top;
                internal Font BodyFont;
                internal bool Heading;
            }

            private sealed class NotesLayout
            {
                internal readonly List<PositionedNote> Items = new List<PositionedNote>();
                internal int Height, Width, Dpi;
            }

            internal NotesScrollView(List<NoteEntry> entries, string rawNotes)
            {
                this.entries = entries;
                this.rawNotes = rawNotes;
                copyMenu = Theme.Menu(140);
                copyMenu.Items.Add(I18n.T("复制更新日志"), null, delegate { CopyNotes(); });
                ContextMenuStrip = copyMenu;
            }

            private void CopyNotes()
            {
                try { Clipboard.SetText(rawNotes); }
                catch (ExternalException)
                {
                    using (var notice = new NoticeDialog("复制未完成", "剪贴板正被其他程序占用，请稍后重试。"))
                        notice.ShowDialog(FindForm());
                }
            }

            internal void RevealScrollbar()
            {
                UpdateContentSize();
                ShowScrollbar();
            }

            internal static int MeasureContentHeight(List<NoteEntry> entries, int textWidth)
            {
                return Arrange(entries, textWidth, 96).Height;
            }

            // 滚动范围与绘制使用同一组实际像素坐标，避免高 DPI 下末尾内容落在范围之外。
            private static NotesLayout Arrange(List<NoteEntry> entries, int textWidth, int dpi)
            {
                float scale = dpi / 96F;
                int indent = (int)Math.Round(16 * scale);
                int titleGap = (int)Math.Round(3 * scale);
                int itemGap = (int)Math.Round(12 * scale);
                int y = (int)Math.Round(2 * scale);
                var result = new NotesLayout { Width = textWidth, Dpi = dpi };
                for (int index = 0; index < entries.Count; index++)
                {
                    NoteEntry entry = entries[index];
                    int left = entry.IsBullet ? indent : 0;
                    int width = Math.Max(1, textWidth - left);
                    var item = new PositionedNote { Entry = entry, Top = y };
                    if (entry.Title.Length > 0)
                    {
                        int height = MeasureBlock(entry.Title, Theme.Section, width);
                        item.Title = new Rectangle(left, y, width, height);
                        y += height;
                        if (entry.Body.Length > 0) y += titleGap;
                    }
                    item.Heading = !entry.IsBullet && entry.Body.Length <= 24;
                    item.BodyFont = item.Heading ? Theme.Section : Theme.Body;
                    if (entry.Body.Length > 0)
                    {
                        int height = MeasureBlock(entry.Body, item.BodyFont, width);
                        item.Body = new Rectangle(left, y, width, height);
                        y += height;
                    }
                    result.Items.Add(item);
                    if (index + 1 < entries.Count) y += itemGap;
                }
                result.Height = y + (int)Math.Round(4 * scale);
                return result;
            }

            private static int MeasureBlock(string text, Font font, int width)
            {
                return TextRenderer.MeasureText(text, font, new Size(width, Int32.MaxValue), WrapFlags).Height;
            }

            private void UpdateContentSize()
            {
                layout = Arrange(entries, Math.Max(1, ClientSize.Width - Dp(16)), DeviceDpi);
                AutoScrollMinSize = new Size(0, layout.Height);
            }

            protected override void OnHandleCreated(EventArgs e)
            {
                base.OnHandleCreated(e);
                UpdateContentSize();
            }

            protected override void OnResize(EventArgs e)
            {
                base.OnResize(e);
                UpdateContentSize();
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                if (layout == null || layout.Dpi != DeviceDpi
                    || layout.Width != Math.Max(1, ClientSize.Width - Dp(16))) UpdateContentSize();
                Graphics graphics = e.Graphics;
                graphics.Clear(BackColor);
                Color bodyColor = Theme.Blend(Theme.Ink, Theme.Muted, .84F);
                Color dotColor = Theme.Blend(Theme.Blue, Theme.Ink, .85F);
                int dotSize = Dp(5);
                int lineHeight = TextRenderer.MeasureText("测", Theme.Section).Height;
                foreach (PositionedNote item in layout.Items)
                {
                    Rectangle title = item.Title;
                    title.Offset(0, -ScrollOffset);
                    if (!item.Title.IsEmpty && title.IntersectsWith(ClientRectangle))
                        TextRenderer.DrawText(graphics, item.Entry.Title, Theme.Section, title, Theme.Ink, WrapFlags);
                    Rectangle body = item.Body;
                    body.Offset(0, -ScrollOffset);
                    if (!item.Body.IsEmpty && body.IntersectsWith(ClientRectangle))
                        TextRenderer.DrawText(graphics, item.Entry.Body, item.BodyFont, body,
                            item.Heading ? Theme.Ink : bodyColor, WrapFlags);
                    int top = item.Top - ScrollOffset;
                    if (item.Entry.IsBullet && top + lineHeight >= 0 && top <= ClientSize.Height)
                    {
                        int dotY = top + Math.Max(0, (lineHeight - dotSize) / 2);
                        SmoothingMode previous = graphics.SmoothingMode;
                        graphics.SmoothingMode = SmoothingMode.AntiAlias;
                        using (var brush = new SolidBrush(dotColor))
                            graphics.FillEllipse(brush, Dp(2), dotY, dotSize, dotSize);
                        graphics.SmoothingMode = previous;
                    }
                }
                DrawScrollbar(graphics);
            }

            protected override void OnMouseDown(MouseEventArgs e)
            {
                base.OnMouseDown(e);
                if (ScrollbarMouseDown(e)) return;
                Focus();
            }

            protected override void OnMouseMove(MouseEventArgs e)
            {
                base.OnMouseMove(e);
                ScrollbarMouseMove(e);
            }

            protected override void OnMouseUp(MouseEventArgs e)
            {
                base.OnMouseUp(e);
                ScrollbarMouseUp(e);
            }

            protected override void OnKeyDown(KeyEventArgs e)
            {
                base.OnKeyDown(e);
                if (e.Control && e.KeyCode == Keys.C)
                {
                    CopyNotes();
                    e.Handled = true;
                    e.SuppressKeyPress = true;
                    return;
                }
                if (MaxScroll <= 0) return;
                if (e.KeyCode == Keys.Down) SmoothBy(Dp(48));
                else if (e.KeyCode == Keys.Up) SmoothBy(-Dp(48));
                else if (e.KeyCode == Keys.PageDown) SmoothBy(ClientSize.Height * .85);
                else if (e.KeyCode == Keys.PageUp) SmoothBy(-ClientSize.Height * .85);
                else if (e.KeyCode == Keys.Home) SmoothTo(0);
                else if (e.KeyCode == Keys.End) SmoothTo(MaxScroll);
                else return;
                e.Handled = true;
                e.SuppressKeyPress = true;
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing) copyMenu.Dispose();
                base.Dispose(disposing);
            }
        }
    }
}
