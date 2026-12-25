using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class AttachmentQueueStrip
    {
        private struct DecodeOutcome
        {
            internal Bitmap Bitmap;
            internal bool Skipped;
        }

        internal void ClearThumbnails()
        {
            Interlocked.Increment(ref thumbnailGeneration);
            foreach (Bitmap bitmap in thumbnails.Values) bitmap.Dispose();
            thumbnails.Clear();
            thumbnailOrder.Clear();
            thumbnailNodes.Clear();
            failedThumbnails.Clear();
            decoding.Clear();
        }

        private void PruneThumbnails(HashSet<string> keep)
        {
            var stale = new List<string>();
            foreach (string key in thumbnails.Keys)
            {
                if (!keep.Contains(key)) stale.Add(key);
            }
            for (int i = 0; i < stale.Count; i++)
            {
                RemoveCachedThumbnail(stale[i]);
            }
            failedThumbnails.RemoveWhere(key => !keep.Contains(key));
            var staleDecoding = new List<string>();
            foreach (string key in decoding.Keys)
            {
                if (!keep.Contains(key)) staleDecoding.Add(key);
            }
            for (int i = 0; i < staleDecoding.Count; i++)
            {
                decoding.Remove(staleDecoding[i]);
            }
        }

        private void RemoveCachedThumbnail(string path)
        {
            Bitmap bitmap;
            if (thumbnails.TryGetValue(path, out bitmap))
            {
                bitmap.Dispose();
                thumbnails.Remove(path);
            }
            LinkedListNode<string> node;
            if (thumbnailNodes.TryGetValue(path, out node))
            {
                thumbnailOrder.Remove(node);
                thumbnailNodes.Remove(path);
            }
        }

        private void TouchThumbnail(string path)
        {
            LinkedListNode<string> node;
            if (!thumbnailNodes.TryGetValue(path, out node)) return;
            if (!ReferenceEquals(node, thumbnailOrder.Last))
            {
                thumbnailOrder.Remove(node);
                thumbnailOrder.AddLast(node);
            }
        }

        private bool IsPathVisible(string path)
        {
            if (ClientSize.Width <= 0 || chipBounds.Length != items.Count) return false;
            for (int i = 0; i < items.Count; i++)
            {
                Rectangle card = GetChipBounds(i);
                if (card.Right < 0) continue;
                if (card.Left >= ClientSize.Width) break;
                Chip chip = items[i];
                if (!chip.IsLongText && String.Equals(chip.Path, path, StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }
            return false;
        }

        private void StoreThumbnail(string path, Bitmap bitmap)
        {
            if (thumbnails.ContainsKey(path)) RemoveCachedThumbnail(path);
            while (thumbnails.Count >= MaxCachedThumbnails && thumbnailOrder.First != null)
            {
                string evict = null;
                for (LinkedListNode<string> node = thumbnailOrder.First; node != null; node = node.Next)
                {
                    if (!IsPathVisible(node.Value))
                    {
                        evict = node.Value;
                        break;
                    }
                }
                if (evict == null) evict = thumbnailOrder.First.Value;
                RemoveCachedThumbnail(evict);
            }
            thumbnails[path] = bitmap;
            thumbnailNodes[path] = thumbnailOrder.AddLast(path);
        }

        private bool NeedsThumbnail(Chip chip)
        {
            if (chip.IsLongText || chip.IsDirectory || String.IsNullOrEmpty(chip.Path)) return false;
            return activeImagePaths.Contains(chip.Path) &&
                !thumbnails.ContainsKey(chip.Path) &&
                !failedThumbnails.Contains(chip.Path) &&
                !decoding.ContainsKey(chip.Path);
        }

        private string NextPathToDecode()
        {
            if (ClientSize.Width > 0 && chipBounds.Length == items.Count)
            {
                for (int i = 0; i < items.Count; i++)
                {
                    Rectangle card = GetChipBounds(i);
                    if (card.Right < 0) continue;
                    if (card.Left >= ClientSize.Width) break;
                    if (NeedsThumbnail(items[i])) return items[i].Path;
                }
            }
            if (thumbnails.Count + decoding.Count >= MaxCachedThumbnails) return null;
            for (int i = 0; i < items.Count; i++)
            {
                if (NeedsThumbnail(items[i])) return items[i].Path;
            }
            return null;
        }

        private void ScheduleThumbnails()
        {
            if (IsDisposed || Disposing || activeImagePaths.Count == 0) return;
            int targetSize = thumbnailPixelSize > 0 ? thumbnailPixelSize : ThumbnailPixelSize();
            thumbnailPixelSize = targetSize;
            while (inFlightDecodes < MaxConcurrentDecodes)
            {
                string nextPath = NextPathToDecode();
                if (nextPath == null) break;
                int requestId = ++decodeSequence;
                int generation = Volatile.Read(ref thumbnailGeneration);
                decoding[nextPath] = requestId;
                inFlightDecodes++;
                DecodeThumbnail(nextPath, targetSize, generation, requestId);
            }
        }

        private async void DecodeThumbnail(string path, int pixelSize, int generation, int requestId)
        {
            if (!(SynchronizationContext.Current is WindowsFormsSynchronizationContext))
            {
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            }
            DecodeOutcome outcome = default(DecodeOutcome);
            try
            {
                outcome = await Task.Run(() =>
                {
                    if (Volatile.Read(ref disposed) != 0 ||
                        Volatile.Read(ref thumbnailGeneration) != generation)
                    {
                        return new DecodeOutcome { Skipped = true };
                    }
                    Bitmap loaded = LoadThumbnail(path, pixelSize);
                    if (Volatile.Read(ref disposed) != 0 ||
                        Volatile.Read(ref thumbnailGeneration) != generation)
                    {
                        if (loaded != null) loaded.Dispose();
                        return new DecodeOutcome { Skipped = true };
                    }
                    return new DecodeOutcome { Bitmap = loaded, Skipped = false };
                });
            }
            catch (Exception)
            {
                outcome = new DecodeOutcome { Bitmap = null, Skipped = false };
            }
            finally
            {
                inFlightDecodes = Math.Max(0, inFlightDecodes - 1);
                Bitmap bitmap = outcome.Bitmap;
                int activeRequestId;
                bool stillExpected = !IsDisposed && !Disposing &&
                    generation == Volatile.Read(ref thumbnailGeneration) &&
                    decoding.TryGetValue(path, out activeRequestId) &&
                    activeRequestId == requestId;
                if (stillExpected)
                {
                    decoding.Remove(path);
                    if (!outcome.Skipped && activeImagePaths.Contains(path) && !thumbnails.ContainsKey(path))
                    {
                        if (bitmap != null)
                        {
                            StoreThumbnail(path, bitmap);
                            bitmap = null;
                            Invalidate();
                        }
                        else
                        {
                            failedThumbnails.Add(path);
                        }
                    }
                }
                if (bitmap != null) bitmap.Dispose();
                if (!IsDisposed && !Disposing) ScheduleThumbnails();
            }
        }

        private static Bitmap LoadThumbnail(string path, int pixelSize)
        {
            if (String.IsNullOrEmpty(path) || Directory.Exists(path) || !File.Exists(path)) return null;
            if (!MediaPreview.Supported(path) || MediaPreview.Video(path)) return null;
            int target = Math.Max(28, Math.Min(96, pixelSize));
            Bitmap shellThumb = MediaPreview.Thumbnail(path, target, target, true);
            if (shellThumb != null) return CropSquare(shellThumb, target, true);
            try
            {
                var info = new FileInfo(path);
                if (!info.Exists || info.Length <= 0 || info.Length > 16L * 1024 * 1024) return null;
                byte[] bytes = File.ReadAllBytes(path);
                using (var stream = new MemoryStream(bytes))
                using (Image raw = Image.FromStream(stream, false, false))
                {
                    return CropSquare(raw, target, false);
                }
            }
            catch (Exception)
            {
                return null;
            }
        }

        private static Bitmap CropSquare(Image source, int size, bool disposeSource)
        {
            Bitmap result = null;
            try
            {
                if (source == null || source.Width <= 0 || source.Height <= 0) return null;
                result = new Bitmap(size, size);
                int side = Math.Min(source.Width, source.Height);
                int srcX = (source.Width - side) / 2;
                int srcY = (source.Height - side) / 2;
                using (Graphics g = Graphics.FromImage(result))
                {
                    g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                    g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                    g.DrawImage(
                        source,
                        new Rectangle(0, 0, size, size),
                        new Rectangle(srcX, srcY, side, side),
                        GraphicsUnit.Pixel);
                }
                Bitmap completed = result;
                result = null;
                return completed;
            }
            catch (Exception)
            {
                if (result != null) result.Dispose();
                return null;
            }
            finally
            {
                if (disposeSource && source != null) source.Dispose();
            }
        }
    }
}
