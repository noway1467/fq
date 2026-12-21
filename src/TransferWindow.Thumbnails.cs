using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class TransferWindow
    {
        private readonly Dictionary<string, Bitmap> thumbnails =
            new Dictionary<string, Bitmap>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<string> decoding = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private int thumbnailGeneration, thumbnailEdge;
        private bool thumbnailUpdatePosted;

        private static string PreviewPath(Item item)
        {
            if (item.LocalMissing || MainForm.NormalizeLocalPath(item.File.LocalPath) == null) return null;
            if (!item.Record.Outgoing && (!IncomingBatchState.WasStored(item.State)
                || item.State == IncomingBatchState.Deleted)) return null;
            return MediaPreview.Supported(item.File.LocalPath) ? item.File.LocalPath : null;
        }

        private void DrawTaskIcon(Graphics g, Rectangle row, Item item, float scale, bool selected)
        {
            int edge = (int)(48 * scale);
            var bounds = new Rectangle(row.Left + (int)(12 * scale), row.Top + (row.Height - edge) / 2, edge, edge);
            string path = PreviewPath(item);
            Bitmap picture = null;
            if (path != null) thumbnails.TryGetValue(path, out picture);
            if (path != null || thumbnails.Count != 0) ScheduleThumbnails(edge);
            if (picture == null)
            {
                Rectangle badge = Rectangle.Inflate(bounds, -(int)(4 * scale), -(int)(4 * scale));
                Theme.DrawFileBadge(g, badge, item.File.Name, item.Ended && !item.Complete, item.Active, item.DisplayPercent);
            }
            else
            {
                int side = Math.Min(picture.Width, picture.Height);
                var crop = new Rectangle((picture.Width - side) / 2, (picture.Height - side) / 2, side, side);
                GraphicsState saved = g.Save();
                using (var clip = Theme.Rounded(bounds, (int)(8 * scale)))
                {
                    g.SetClip(clip, CombineMode.Intersect);
                    g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                    g.DrawImage(picture, bounds, crop, GraphicsUnit.Pixel);
                    if (MediaPreview.Video(path))
                    {
                        var play = Rectangle.Inflate(bounds, -edge / 4, -edge / 4);
                        using (var shade = new SolidBrush(Color.FromArgb(128, Color.Black))) g.FillEllipse(shade, play);
                        Theme.Glyph(g, "play", play, Color.White);
                    }
                }
                g.Restore(saved);
            }
            if (marked.Count == 0) return;
            int diameter = (int)(22 * scale);
            var check = new Rectangle(bounds.Right - diameter + (int)(4 * scale),
                bounds.Bottom - diameter + (int)(4 * scale), diameter, diameter);
            using (var fill = new SolidBrush(selected ? Theme.Blue : Theme.Surface)) g.FillEllipse(fill, check);
            using (var rim = new Pen(selected ? Theme.Surface : Theme.Muted, 1.5f * scale)) g.DrawEllipse(rim, check);
            if (selected) Theme.Glyph(g, "check", check, Color.White);
        }

        private void ResetThumbnails()
        {
            thumbnailGeneration++;
            foreach (Bitmap bitmap in thumbnails.Values) if (bitmap != null) bitmap.Dispose();
            thumbnails.Clear();
            if (!Disposing && !IsDisposed) list.Invalidate();
        }

        private void ScheduleThumbnails(int edge)
        {
            if (thumbnailUpdatePosted || !IsHandleCreated || Disposing || IsDisposed) return;
            thumbnailUpdatePosted = true;
            BeginInvoke((Action)delegate
            {
                thumbnailUpdatePosted = false;
                if (Disposing || IsDisposed || !list.Visible) return;
                if (thumbnailEdge != edge)
                {
                    thumbnailEdge = edge;
                    ResetThumbnails();
                }
                LoadVisibleThumbnails();
            });
        }

        private IEnumerable<int> VisibleRows()
        {
            int start = Math.Max(0, list.TopIndex);
            for (int i = start; i < list.Items.Count && list.GetItemRectangle(i).Top < list.ClientSize.Height; i++)
                yield return i;
        }

        private void LoadVisibleThumbnails()
        {
            // 每次空出一个位置都重新读取可见行，快速翻动不会积压整段历史的请求。
            var visible = new HashSet<string>(VisibleRows().Select(i => PreviewPath((Item)list.Items[i])),
                StringComparer.OrdinalIgnoreCase);
            foreach (string old in thumbnails.Keys.Where(path => !visible.Contains(path)).ToArray())
            {
                Bitmap picture = thumbnails[old];
                if (picture != null) picture.Dispose();
                thumbnails.Remove(old);
            }
            foreach (string path in visible)
            {
                if (decoding.Count >= 2) break;
                if (path == null || thumbnails.ContainsKey(path) || !decoding.Add(path)) continue;
                DecodeThumbnail(path, thumbnailEdge, thumbnailGeneration);
            }
        }

        private async void DecodeThumbnail(string path, int edge, int generation)
        {
            // 调度从窗口线程发起，解码完成后列表、缓存和关闭清理也必须在这个线程串行处理。
            if (!(SynchronizationContext.Current is WindowsFormsSynchronizationContext))
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            Bitmap bitmap = await Task.Run(() => MediaPreview.Thumbnail(path, edge, edge, true));
            decoding.Remove(path);
            if (!IsDisposed && !Disposing && list.Visible)
            {
                if (generation == thumbnailGeneration)
                {
                    foreach (int index in VisibleRows())
                    {
                        string current = PreviewPath((Item)list.Items[index]);
                        if (!String.Equals(current, path, StringComparison.OrdinalIgnoreCase)) continue;
                        thumbnails[path] = bitmap;
                        list.Invalidate(list.GetItemRectangle(index));
                    }
                    if (thumbnails.ContainsKey(path)) bitmap = null;
                }
                ScheduleThumbnails(thumbnailEdge);
            }
            if (bitmap != null) bitmap.Dispose();
        }
    }
}
