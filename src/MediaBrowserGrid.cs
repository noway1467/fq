using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class MediaBrowserGrid : SmoothScrollView
    {
        private sealed class Tile
        {
            internal ChatRecord Record;
            internal string Caption;
            internal string Path;
            internal Bitmap Image;
            internal bool Loaded;
            internal bool Loading;

            internal void Release()
            {
                if (Image != null) Image.Dispose();
                Image = null;
                Loaded = false;
            }
        }

        private Tile[] tiles = new Tile[0];
        private readonly List<Tile> recent = new List<Tile>();
        private int inFlight;
        private int columns = 1;
        private int rowHeight;
        private int columnWidth;
        private Size previewSize;
        private Tile pressed;
        internal Func<string, int, int, bool, Bitmap> DecodeThumbnail = MediaPreview.Thumbnail;
        internal event Action<ChatRecord> RecordActivated;

        internal MediaBrowserGrid()
        {
            Dock = DockStyle.Fill;
            BackColor = Theme.Wallpaper;
            AccessibleRole = AccessibleRole.List;
            TabStop = true;
        }

        private static Tile CreateTile(ChatRecord record)
        {
            var files = (record.Transfers ?? new FileTransferState[0])
                .Where(file => MediaPreview.Supported(file.Name)).ToArray();
            var saved = files.FirstOrDefault(file => !String.IsNullOrEmpty(file.LocalPath));
            string path = saved == null ? null : saved.LocalPath;
            string name;
            int count = files.Length;
            if (count > 0) name = (saved ?? files[0]).Name;
            else
            {
                path = record.GetLocalFiles().FirstOrDefault(MediaPreview.Supported);
                string[] names = record.HistoryAttachmentNames().Where(MediaPreview.Supported).ToArray();
                name = path == null ? names.FirstOrDefault() : Path.GetFileName(path);
                count = names.Length;
            }
            return new Tile
            {
                Record = record,
                Path = path,
                Caption = (name ?? record.ReplySummary()) + (count > 1 ? I18n.Tf("（共 {0} 项）", count) : "")
            };
        }

        internal void SetRecords(IEnumerable<ChatRecord> records)
        {
            ClearImages();
            pressed = null;
            tiles = records.Reverse().Select(CreateTile).ToArray();
            ArrangeGrid(true);
        }

        private void ClearImages()
        {
            foreach (Tile tile in recent) tile.Release();
            recent.Clear();
        }

        internal void NotifyLocalFilesChanged(string[] paths)
        {
            var changed = new HashSet<string>(paths, StringComparer.OrdinalIgnoreCase);
            for (int i = 0; i < tiles.Length; i++)
            {
                Tile tile = tiles[i];
                if (tile.Path == null || !changed.Contains(MainForm.NormalizeLocalPath(tile.Path))) continue;
                recent.Remove(tile);
                tile.Release();
                // 文件变化前发起的解码只能回到原卡片。
                tiles[i] = CreateTile(tile.Record);
                Invalidate(TileBounds(i));
            }
        }

        protected override void OnResize(EventArgs e)
        {
            base.OnResize(e);
            ArrangeGrid(false);
        }

        protected override void OnDpiChangedAfterParent(EventArgs e)
        {
            base.OnDpiChangedAfterParent(e);
            ArrangeGrid(false);
        }

        private void ArrangeGrid(bool reset)
        {
            if (ClientSize.Width <= 0 || ClientSize.Height <= 0)
            {
                if (reset) JumpTo(0);
                return;
            }
            int first = rowHeight == 0 ? 0 : ScrollOffset / rowHeight * columns;
            int withinRow = rowHeight == 0 ? 0 : ScrollOffset % rowHeight;
            int width = Math.Max(1, ClientSize.Width - Dp(14));
            columns = Math.Max(1, width / Dp(176));
            columnWidth = width / columns;
            rowHeight = Dp(190);
            Size size = new Size(Dp(164), Dp(130));
            if (size != previewSize) ClearImages();
            previewSize = size;
            int rows = (tiles.Length + columns - 1) / columns;
            AutoScrollMinSize = new Size(0, rows * rowHeight);
            JumpTo(reset ? 0 : first / columns * rowHeight + withinRow);
        }

        internal Rectangle TileBounds(int index)
        {
            return new Rectangle(index % columns * columnWidth + Dp(6), index / columns * rowHeight - ScrollOffset + Dp(6),
                Math.Max(1, columnWidth - Dp(12)), rowHeight - Dp(12));
        }

        internal Rectangle PreviewBounds(int index)
        {
            Rectangle tile = TileBounds(index);
            return new Rectangle(tile.X + Dp(6), tile.Y + Dp(6), Math.Max(1, tile.Width - Dp(12)), previewSize.Height);
        }

        private bool InView(Tile tile)
        {
            if (!Visible || !IsHandleCreated || ClientSize.IsEmpty) return false;
            int index = Array.IndexOf(tiles, tile);
            return index >= 0 && TileBounds(index).IntersectsWith(ClientRectangle);
        }

        private void ScheduleVisible()
        {
            if (!Visible || !IsHandleCreated || rowHeight == 0 || ClientSize.Width <= 0 || ClientSize.Height <= 0) return;
            int start = ScrollOffset / rowHeight * columns;
            for (int i = start; i < tiles.Length && inFlight < 2; i++)
            {
                Rectangle bounds = TileBounds(i);
                if (bounds.Top >= ClientSize.Height) break;
                Tile tile = tiles[i];
                if (bounds.Bottom <= 0 || tile.Path == null || tile.Loaded || tile.Loading) continue;
                Load(tile, previewSize);
            }
        }

        private async void Load(Tile tile, Size size)
        {
            if (!(SynchronizationContext.Current is WindowsFormsSynchronizationContext))
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            tile.Loading = true;
            inFlight++;
            Bitmap image = null;
            try
            {
                image = await Task.Run(() => DecodeThumbnail(tile.Path, size.Width, size.Height, true));
                if (IsDisposed || Disposing || size != previewSize || !InView(tile)) return;
                tile.Image = image;
                image = null;
                tile.Loaded = true;
                recent.Add(tile);
                Invalidate(PreviewBounds(Array.IndexOf(tiles, tile)));
            }
            catch (Exception error)
            {
                System.Diagnostics.Trace.TraceWarning("历史媒体预览失败：{0}", error.GetType().Name);
                // 可见的坏图保留文件占位，避免空出的名额立刻反复解码同一项。
                if (!tile.Loaded && !IsDisposed && !Disposing && size == previewSize && InView(tile))
                {
                    tile.Loaded = true;
                    recent.Add(tile);
                    Invalidate(PreviewBounds(Array.IndexOf(tiles, tile)));
                }
            }
            finally
            {
                inFlight--;
                tile.Loading = false;
                if (image != null) image.Dispose();
                if (!IsDisposed && !Disposing) ScheduleVisible();
            }
        }

        protected override void OnVisibleChanged(EventArgs e)
        {
            base.OnVisibleChanged(e);
            if (!Visible) ClearImages();
            else Invalidate();
        }

        protected override void OnPaintBackground(PaintEventArgs e) { }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            g.Clear(Theme.Wallpaper);
            if (rowHeight == 0) return;
            ScheduleVisible();
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using (var surface = new SolidBrush(Theme.Surface))
            {
                for (int i = ScrollOffset / rowHeight * columns; i < tiles.Length; i++)
                {
                    Rectangle bounds = TileBounds(i);
                    if (bounds.Top >= ClientSize.Height) break;
                    if (!bounds.IntersectsWith(e.ClipRectangle)) continue;
                    Tile tile = tiles[i];
                    if (tile.Loaded)
                    {
                        recent.Remove(tile);
                        recent.Add(tile);
                    }
                    using (GraphicsPath shape = Theme.Rounded(bounds, Dp(10))) g.FillPath(surface, shape);
                    Rectangle preview = PreviewBounds(i);
                    DrawPreview(g, tile, preview);
                    var caption = Rectangle.FromLTRB(preview.Left, preview.Bottom, preview.Right, bounds.Bottom - Dp(2));
                    TextRenderer.DrawText(g, tile.Caption, Theme.Small, caption, Theme.Ink,
                        TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.WordBreak |
                        TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix | TextFormatFlags.TextBoxControl);
                }
            }
            // 同屏卡片都要能加载，缓存超出目标时只回收最久未用的离屏项。
            while (recent.Count > 24)
            {
                int index = recent.FindIndex(tile => !InView(tile));
                if (index < 0) break;
                recent[index].Release();
                recent.RemoveAt(index);
            }
            DrawScrollbar(g);
        }

        private static void DrawPreview(Graphics graphics, Tile tile, Rectangle bounds)
        {
            Bitmap image = tile.Image;
            if (image == null)
            {
                string hint = tile.Path == null ? "尚未保存 · 点击定位" : tile.Loaded ? "预览不可用 · 点击定位" : "预览加载中…";
                TextRenderer.DrawText(graphics, I18n.T(hint), Theme.Small, bounds, Theme.Muted,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.WordBreak);
                return;
            }
            double scale = Math.Min((double)bounds.Width / image.Width, (double)bounds.Height / image.Height);
            int width = Math.Max(1, (int)Math.Round(image.Width * scale));
            int height = Math.Max(1, (int)Math.Round(image.Height * scale));
            graphics.DrawImage(image, bounds.X + (bounds.Width - width) / 2, bounds.Y + (bounds.Height - height) / 2,
                width, height);
        }

        private int IndexAt(Point point)
        {
            if (!ClientRectangle.Contains(point) || InScrollbar(point) || columnWidth == 0) return -1;
            int index = (point.Y + ScrollOffset) / rowHeight * columns + point.X / columnWidth;
            return index < tiles.Length && TileBounds(index).Contains(point) ? index : -1;
        }

        protected override void OnMouseDown(MouseEventArgs e)
        {
            base.OnMouseDown(e);
            pressed = null;
            if (e.Button != MouseButtons.Left || ScrollbarMouseDown(e)) return;
            int index = IndexAt(e.Location);
            if (index >= 0) pressed = tiles[index];
        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            base.OnMouseMove(e);
            Cursor = !ScrollbarMouseMove(e) && IndexAt(e.Location) >= 0 ? Cursors.Hand : Cursors.Default;
        }

        protected override void OnMouseUp(MouseEventArgs e)
        {
            base.OnMouseUp(e);
            Tile down = pressed;
            pressed = null;
            if (ScrollbarMouseUp(e) || e.Button != MouseButtons.Left || down == null) return;
            int index = IndexAt(e.Location);
            if (index >= 0 && tiles[index] == down) ActivateTile(down);
        }

        private void ActivateTile(Tile tile)
        {
            if (RecordActivated != null) RecordActivated(tile.Record);
        }

        protected override void OnKeyDown(KeyEventArgs e)
        {
            switch (e.KeyCode)
            {
                case Keys.Home: SmoothTo(0); break;
                case Keys.End: SmoothTo(MaxScroll); break;
                case Keys.Up: SmoothBy(-rowHeight); break;
                case Keys.Down: SmoothBy(rowHeight); break;
                default: base.OnKeyDown(e); return;
            }
            e.Handled = true;
            base.OnKeyDown(e);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) ClearImages();
            base.Dispose(disposing);
        }

        protected override AccessibleObject CreateAccessibilityInstance() { return new GridAccessibility(this); }

        private sealed class GridAccessibility : ControlAccessibleObject
        {
            private readonly MediaBrowserGrid grid;
            internal GridAccessibility(MediaBrowserGrid grid) : base(grid) { this.grid = grid; }
            public override int GetChildCount() { return grid.tiles.Length; }
            public override AccessibleObject GetChild(int index)
            {
                if (index < 0 || index >= grid.tiles.Length) return null;
                return new TileAccessibility(grid, grid.tiles[index]);
            }
            public override AccessibleObject HitTest(int x, int y)
            {
                Point point = grid.PointToClient(new Point(x, y));
                return GetChild(grid.IndexAt(point)) ?? (grid.ClientRectangle.Contains(point) ? this : null);
            }
        }

        private sealed class TileAccessibility : AccessibleObject
        {
            private readonly MediaBrowserGrid grid;
            private readonly Tile tile;
            internal TileAccessibility(MediaBrowserGrid grid, Tile tile)
            {
                this.grid = grid;
                this.tile = tile;
            }
            public override AccessibleObject Parent { get { return grid.AccessibilityObject; } }
            public override string Name { get { return tile.Caption; } }
            public override AccessibleRole Role { get { return AccessibleRole.ListItem; } }
            public override string DefaultAction { get { return I18n.T("定位媒体消息"); } }
            public override Rectangle Bounds
            {
                get
                {
                    int index = Array.IndexOf(grid.tiles, tile);
                    return index < 0 ? Rectangle.Empty : grid.RectangleToScreen(grid.TileBounds(index));
                }
            }
            public override void DoDefaultAction()
            {
                if (grid.Visible && grid.tiles.Contains(tile)) grid.ActivateTile(tile);
            }
        }
    }
}
