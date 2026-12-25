using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class AttachmentQueueStrip : Control, IWheelScrollTarget
    {
        private const int MaxConcurrentDecodes = 2;
        private const int MaxCachedThumbnails = 48;

        internal sealed class Chip
        {
            internal string Path;
            internal string Name;
            internal bool IsLongText;
            internal bool IsDirectory;
            internal bool CanRemove;
        }

        private readonly List<Chip> items = new List<Chip>();
        private readonly Dictionary<string, Bitmap> thumbnails =
            new Dictionary<string, Bitmap>(StringComparer.OrdinalIgnoreCase);
        private readonly LinkedList<string> thumbnailOrder = new LinkedList<string>();
        private readonly Dictionary<string, LinkedListNode<string>> thumbnailNodes =
            new Dictionary<string, LinkedListNode<string>>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<string> failedThumbnails =
            new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly Dictionary<string, int> decoding =
            new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<string> activeImagePaths =
            new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly ToolTip tips = new ToolTip();
        private Rectangle[] chipBounds = new Rectangle[0];
        private Rectangle[] removeBounds = new Rectangle[0];
        private int contentWidth;
        private int offset;
        private int hoverChip = -1;
        private int hoverRemove = -1;
        private int pressChip = -1;
        private int pressRemove = -1;
        private int pressX;
        private int pressOffset;
        private bool pressed;
        private bool dragging;
        private float scale = 1F;
        private int thumbnailPixelSize;
        private int thumbnailGeneration;
        private int decodeSequence;
        private int inFlightDecodes;
        private int disposed;

        internal event Action<string> RemoveRequested;
        internal event Action<string> PreviewRequested;

        internal int ItemCount { get { return items.Count; } }
        internal int CachedThumbnailCount { get { return thumbnails.Count; } }
        internal int FailedThumbnailCount { get { return failedThumbnails.Count; } }
        internal int PendingThumbnailCount { get { return decoding.Count; } }
        internal IList<Chip> Items { get { return items.AsReadOnly(); } }
        private int MaximumOffset { get { return Math.Max(0, contentWidth - ClientSize.Width); } }
        bool IWheelScrollTarget.CanWheelScroll { get { return MaximumOffset > 0; } }

        internal AttachmentQueueStrip()
        {
            SetStyle(
                ControlStyles.UserPaint |
                ControlStyles.AllPaintingInWmPaint |
                ControlStyles.OptimizedDoubleBuffer |
                ControlStyles.ResizeRedraw,
                true);
            AllowDrop = true;
            BackColor = Theme.SurfaceContainerLow;
            AccessibleName = I18n.T("待发送附件列表");
            AccessibleRole = AccessibleRole.List;
            thumbnailPixelSize = ThumbnailPixelSize();
            Theme.Changed += ApplyColors;
        }

        private int Dp(int value)
        {
            return (int)Math.Round(value * scale);
        }

        private int ThumbnailPixelSize()
        {
            return Math.Max(28, Math.Min(96, Dp(40)));
        }

        private static bool IsThumbnailCandidate(string path)
        {
            return !String.IsNullOrEmpty(path) && MediaPreview.Supported(path) && !MediaPreview.Video(path);
        }

        private bool MatchesCurrentItems(IList<string> paths, bool longText)
        {
            int index = 0;
            if (longText)
            {
                if (items.Count == 0 || !items[0].IsLongText) return false;
                index = 1;
            }
            else if (items.Count > 0 && items[0].IsLongText)
            {
                return false;
            }

            if (paths != null)
            {
                for (int i = 0; i < paths.Count; i++)
                {
                    string path = paths[i];
                    if (String.IsNullOrEmpty(path)) continue;
                    if (index >= items.Count) return false;
                    Chip existing = items[index];
                    if (existing.IsLongText || !String.Equals(existing.Path, path, StringComparison.Ordinal))
                    {
                        return false;
                    }
                    index++;
                }
            }
            return index == items.Count;
        }

        internal void ApplyLanguage()
        {
            AccessibleName = I18n.T("待发送附件列表");
            for (int i = 0; i < items.Count; i++)
            {
                if (items[i].IsLongText) items[i].Name = I18n.T("长文本.txt");
            }
            RebuildLayout();
            ScheduleThumbnails();
            Invalidate();
        }

        internal void SetItems(IList<string> paths, bool longText)
        {
            if (MatchesCurrentItems(paths, longText)) return;

            var existingMeta = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
            for (int i = 0; i < items.Count; i++)
            {
                Chip existing = items[i];
                if (!existing.IsLongText && !String.IsNullOrEmpty(existing.Path) &&
                    !existingMeta.ContainsKey(existing.Path))
                {
                    existingMeta[existing.Path] = existing.IsDirectory;
                }
            }

            items.Clear();
            activeImagePaths.Clear();
            if (longText)
            {
                items.Add(new Chip
                {
                    Path = null,
                    Name = I18n.T("长文本.txt"),
                    IsLongText = true,
                    IsDirectory = false,
                    CanRemove = false
                });
            }
            if (paths != null)
            {
                for (int i = 0; i < paths.Count; i++)
                {
                    string path = paths[i];
                    if (String.IsNullOrEmpty(path)) continue;
                    string trimmed = path.TrimEnd('\\', '/');
                    string name = Path.GetFileName(trimmed);
                    bool dir;
                    if (!existingMeta.TryGetValue(path, out dir))
                    {
                        dir = Directory.Exists(path);
                        existingMeta[path] = dir;
                    }
                    items.Add(new Chip
                    {
                        Path = path,
                        Name = String.IsNullOrEmpty(name) ? path : name,
                        IsLongText = false,
                        IsDirectory = dir,
                        CanRemove = true
                    });
                    if (!dir && IsThumbnailCandidate(path))
                    {
                        activeImagePaths.Add(path);
                    }
                }
            }
            PruneThumbnails(activeImagePaths);
            hoverChip = -1;
            hoverRemove = -1;
            pressChip = -1;
            pressRemove = -1;
            tips.SetToolTip(this, null);
            RebuildLayout();
            ScheduleThumbnails();
            Invalidate();
        }

        internal Rectangle GetChipBounds(int index)
        {
            if (index < 0 || index >= chipBounds.Length) return Rectangle.Empty;
            Rectangle rect = chipBounds[index];
            rect.Offset(-offset, 0);
            return rect;
        }

        internal Rectangle GetRemoveBounds(int index)
        {
            if (index < 0 || index >= removeBounds.Length) return Rectangle.Empty;
            Rectangle rect = removeBounds[index];
            if (rect.IsEmpty) return Rectangle.Empty;
            rect.Offset(-offset, 0);
            return rect;
        }

        private void RebuildLayout()
        {
            chipBounds = new Rectangle[items.Count];
            removeBounds = new Rectangle[items.Count];
            int maxChipH = Math.Max(1, ClientSize.Height - Dp(4));
            int chipHeight = Math.Min(Dp(32), maxChipH);
            int top = Math.Max(0, (ClientSize.Height - chipHeight) / 2);
            int x = Dp(2);
            int gap = Dp(8);
            int padLeft = Dp(6);
            int iconSize = Math.Min(Dp(22), Math.Max(12, chipHeight - Dp(8)));
            int textGap = Dp(8);
            int removeSize = Dp(20);
            int padRight = Dp(6);
            int minWidth = Dp(112);
            int maxWidth = Dp(208);

            using (Graphics g = CreateGraphics())
            {
                for (int i = 0; i < items.Count; i++)
                {
                    Chip chip = items[i];
                    Size measured = TextRenderer.MeasureText(
                        g, chip.Name, Theme.Small, Size.Empty,
                        TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine | TextFormatFlags.NoPadding);
                    int removeReserve = chip.CanRemove ? removeSize + Dp(4) : 0;
                    int rawWidth = padLeft + iconSize + textGap + measured.Width + Dp(6) + removeReserve + padRight;
                    int width = Math.Max(minWidth, Math.Min(maxWidth, rawWidth));
                    chipBounds[i] = new Rectangle(x, top, width, chipHeight);
                    removeBounds[i] = chip.CanRemove
                        ? new Rectangle(x + width - padRight - removeSize, top + (chipHeight - removeSize) / 2,
                            removeSize, removeSize)
                        : Rectangle.Empty;
                    x += width + gap;
                }
            }
            contentWidth = items.Count == 0 ? 0 : Math.Max(0, x - gap + Dp(2));
            ScrollTo(offset);
        }

        private void ScrollTo(int value)
        {
            int next = Math.Max(0, Math.Min(MaximumOffset, value));
            if (next == offset) return;
            offset = next;
            hoverChip = -1;
            hoverRemove = -1;
            tips.SetToolTip(this, null);
            ScheduleThumbnails();
            Invalidate();
        }

        private int ChipAt(Point point)
        {
            int scrolledX = point.X + offset;
            for (int i = 0; i < chipBounds.Length; i++)
            {
                if (chipBounds[i].Contains(scrolledX, point.Y)) return i;
            }
            return -1;
        }

        private int RemoveAt(Point point)
        {
            int scrolledX = point.X + offset;
            for (int i = 0; i < removeBounds.Length; i++)
            {
                if (!removeBounds[i].IsEmpty && removeBounds[i].Contains(scrolledX, point.Y)) return i;
            }
            return -1;
        }

        private void UpdateScale()
        {
            using (Graphics g = CreateGraphics()) scale = Math.Max(DeviceDpi, g.DpiX) / 96F;
            int nextPixelSize = ThumbnailPixelSize();
            if (nextPixelSize != thumbnailPixelSize)
            {
                thumbnailPixelSize = nextPixelSize;
                ClearThumbnails();
            }
            RebuildLayout();
            ScheduleThumbnails();
            Invalidate();
        }

        private void ApplyColors()
        {
            BackColor = Theme.SurfaceContainerLow;
            Invalidate();
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            UpdateScale();
        }

        protected override void OnDpiChangedAfterParent(EventArgs e)
        {
            base.OnDpiChangedAfterParent(e);
            UpdateScale();
        }

        protected override void OnSizeChanged(EventArgs e)
        {
            base.OnSizeChanged(e);
            RebuildLayout();
            ScheduleThumbnails();
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            if (e.Button != MouseButtons.Left) return;
            pressed = true;
            dragging = false;
            pressRemove = RemoveAt(e.Location);
            pressChip = ChipAt(e.Location);
            pressX = e.X;
            pressOffset = offset;
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            if (e.Button != MouseButtons.Left || !pressed) return;
            bool click = !dragging;
            int clickedRemove = pressRemove;
            int clickedChip = pressChip;
            pressed = false;
            dragging = false;
            pressRemove = -1;
            pressChip = -1;
            if (!click) return;
            if (clickedRemove >= 0 && RemoveAt(e.Location) == clickedRemove && clickedRemove < items.Count)
            {
                Chip chip = items[clickedRemove];
                if (chip.CanRemove && RemoveRequested != null) RemoveRequested(chip.Path);
                return;
            }
            if (clickedChip >= 0 && ChipAt(e.Location) == clickedChip && clickedChip < items.Count)
            {
                Chip chip = items[clickedChip];
                if (!chip.IsLongText && PreviewRequested != null) PreviewRequested(chip.Path);
            }
        }

        protected override void OnMouseCaptureChanged(EventArgs e)
        {
            base.OnMouseCaptureChanged(e);
            if (!Capture)
            {
                pressed = false;
                dragging = false;
            }
        }

        protected override void OnMouseWheel(MouseEventArgs e)
        {
            base.OnMouseWheel(e);
            if (MaximumOffset <= 0) return;
            ScrollTo(offset - e.Delta * Dp(96) / 120);
            var handled = e as HandledMouseEventArgs;
            if (handled != null) handled.Handled = true;
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            base.OnMouseMove(e);
            if (pressed && (e.Button & MouseButtons.Left) != 0 && MaximumOffset > 0 && pressRemove < 0)
            {
                if (!dragging && Math.Abs(e.X - pressX) >= SystemInformation.DragSize.Width) dragging = true;
                if (dragging)
                {
                    ScrollTo(pressOffset - (e.X - pressX));
                    return;
                }
            }
            int nextRemove = RemoveAt(e.Location);
            int nextChip = ChipAt(e.Location);
            Cursor = nextRemove >= 0 || (nextChip >= 0 && !items[nextChip].IsLongText)
                ? Cursors.Hand
                : Cursors.Default;
            string hint = null;
            if (nextRemove >= 0 && nextRemove < items.Count)
            {
                hint = I18n.T("移除此附件");
            }
            else if (nextChip >= 0 && nextChip < items.Count)
            {
                Chip chip = items[nextChip];
                hint = chip.IsLongText ? I18n.T("长文本将作为 TXT 附件发送") : chip.Path;
            }
            if (tips.GetToolTip(this) != hint) tips.SetToolTip(this, hint);
            if (hoverChip == nextChip && hoverRemove == nextRemove) return;
            hoverChip = nextChip;
            hoverRemove = nextRemove;
            Invalidate();
        }

        protected override void OnMouseLeave(EventArgs e)
        {
            base.OnMouseLeave(e);
            if (hoverChip < 0 && hoverRemove < 0) return;
            hoverChip = -1;
            hoverRemove = -1;
            Cursor = Cursors.Default;
            Invalidate();
        }

        protected override void OnPaintBackground(PaintEventArgs e) { }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.Clear(BackColor);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            int radius = Dp(9);
            int iconSize = Dp(22);
            int padLeft = Dp(6);
            int textGap = Dp(8);
            int padRight = Dp(6);
            const TextFormatFlags nameFlags =
                TextFormatFlags.NoPrefix |
                TextFormatFlags.SingleLine |
                TextFormatFlags.EndEllipsis |
                TextFormatFlags.VerticalCenter |
                TextFormatFlags.NoPadding;

            for (int i = 0; i < items.Count; i++)
            {
                Rectangle card = GetChipBounds(i);
                if (card.Right < 0) continue;
                if (card.Left >= ClientSize.Width) break;
                Chip chip = items[i];
                bool hovered = i == hoverChip;
                Color fill = hovered && !chip.IsLongText ? Theme.Hover : Theme.Surface;
                Color border = hovered && !chip.IsLongText
                    ? Theme.Blend(Theme.Blue, Theme.OutlineVariant, 0.55F)
                    : Theme.OutlineVariant;

                using (GraphicsPath path = Theme.Rounded(card, radius))
                {
                    using (var brush = new SolidBrush(fill)) g.FillPath(brush, path);
                    using (var pen = new Pen(border, 1F)) g.DrawPath(pen, path);
                }

                var iconRect = new Rectangle(card.Left + padLeft, card.Top + (card.Height - iconSize) / 2,
                    iconSize, iconSize);
                Bitmap thumb;
                if (!chip.IsLongText &&
                    !String.IsNullOrEmpty(chip.Path) &&
                    thumbnails.TryGetValue(chip.Path, out thumb))
                {
                    TouchThumbnail(chip.Path);
                    GraphicsState clipState = g.Save();
                    using (GraphicsPath clipPath = Theme.Rounded(iconRect, Dp(6)))
                    {
                        g.SetClip(clipPath, CombineMode.Intersect);
                        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                        g.DrawImage(thumb, iconRect);
                    }
                    g.Restore(clipState);
                }
                else if (chip.IsDirectory)
                {
                    using (GraphicsPath folderPath = Theme.Rounded(iconRect, Dp(6)))
                    using (var folderBrush = new SolidBrush(Theme.Ice))
                    {
                        g.FillPath(folderBrush, folderPath);
                    }
                    Theme.Glyph(g, "folder", Rectangle.Inflate(iconRect, -Dp(5), -Dp(5)), Theme.Blue);
                }
                else
                {
                    Theme.DrawFileBadge(g, iconRect, chip.Name);
                }

                Rectangle removeRect = GetRemoveBounds(i);
                int textRight = chip.CanRemove ? removeRect.Left - Dp(4) : card.Right - padRight;
                var textRect = new Rectangle(
                    iconRect.Right + textGap, card.Top, Math.Max(1, textRight - iconRect.Right - textGap), card.Height);
                TextRenderer.DrawText(g, chip.Name, Theme.Small, textRect, Theme.Ink, nameFlags);

                if (chip.CanRemove && !removeRect.IsEmpty)
                {
                    bool removeHovered = i == hoverRemove;
                    if (removeHovered)
                    {
                        using (var hoverBrush = new SolidBrush(Theme.Blend(Theme.Danger, Theme.Surface, 0.14F)))
                        {
                            g.FillEllipse(hoverBrush, removeRect);
                        }
                    }
                    Theme.Glyph(
                        g, "close", Rectangle.Inflate(removeRect, -Dp(4), -Dp(4)),
                        removeHovered ? Theme.Danger : Theme.Muted);
                }
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                Volatile.Write(ref disposed, 1);
                Theme.Changed -= ApplyColors;
                ClearThumbnails();
                activeImagePaths.Clear();
                tips.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
