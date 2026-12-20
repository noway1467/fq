using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class BubbleHistory
    {
        internal const int PreviewLimit = 4;
        private readonly List<Tuple<Rectangle, string>> preparationTips = new List<Tuple<Rectangle, string>>();

        private int PreparationHeight(Preparation entry, int width)
        {
            int height = Dp(18) + Theme.Small.Height;
            if (!String.IsNullOrWhiteSpace(entry.Body)) height += Font.Height + Dp(5);
            if (entry.Paths == null || entry.Paths.Length == 0) return height + Dp(52);
            foreach (string path in entry.Paths.Take(PreviewLimit))
                height += PreparationFileHeight(path, width, entry.Paths.Length > 1);
            if (entry.Paths.Length > PreviewLimit) height += Dp(30);
            return height;
        }

        private int PreparationFileHeight(string path, int width, bool compact)
        {
            if (compact) return Dp(60);
            if (!MediaPreview.Supported(path)) return Dp(56);
            return MediaSize(path, width - Dp(20), true).Height + Theme.Small.Height + Dp(10);
        }

        private void DrawPreparations(Graphics graphics, int offset)
        {
            Rectangle card = firstPreparation;
            card.Offset(0, offset);
            foreach (Preparation entry in preparations)
            {
                if (card.Top > ClientSize.Height) break;
                card.Height = PreparationHeight(entry, card.Width);
                if (card.Bottom > 0) DrawPreparation(graphics, card, entry);
                card.Offset(0, card.Height + Dp(8));
            }
        }

        private void DrawPreparation(Graphics g, Rectangle card, Preparation entry)
        {
            if (peerIdentity != null) DrawPortrait(g, card, true);
            using (var path = BubblePath(card, Dp(Theme.BubbleRadius), Dp(7), true))
            using (var fill = new SolidBrush(Theme.Outgoing)) g.FillPath(fill, path);
            int width = card.Width - Dp(20);
            int left = card.X + Dp(10);
            int top = card.Y + Dp(7);
            if (!String.IsNullOrWhiteSpace(entry.Body))
            {
                string caption = Protocol.Prefix(entry.Body, 160).Replace('\n', ' ').Replace('\r', ' ');
                DrawPreparationLabel(g, caption, Font, Theme.Ink, new Rectangle(left, top, width, Font.Height));
                top += Font.Height + Dp(5);
            }
            int count = entry.Paths == null ? 0 : entry.Paths.Length;
            for (int i = 0; i < Math.Max(1, Math.Min(count, PreviewLimit)); i++)
            {
                string path = count == 0 ? null : entry.Paths[i];
                int height = path == null ? Dp(52) : PreparationFileHeight(path, card.Width, count > 1);
                if (top < ClientSize.Height && top + height > 0)
                {
                    string detail = entry.Details == null || i >= entry.Details.Length ? "" : entry.Details[i];
                    DrawPreparationFile(g, new Rectangle(left, top, width, height), path, entry.Name, detail, count > 1);
                }
                top += height;
            }
            if (count > PreviewLimit)
            {
                var area = new Rectangle(left, top, width, Dp(30));
                string title = "查看全部 " + count + " 项";
                DrawPreparationLabel(g, title, Theme.Small, Theme.OnPrimaryContainer, area);
                preparationCancelHits.Add(Tuple.Create<Rectangle, Action>(area, () =>
                {
                    using (var dialog = new MessageTextDialog(String.Join("\n", entry.Paths)) { Text = title })
                        dialog.ShowDialog(FindForm());
                }));
                top += area.Height;
            }
            var status = new Rectangle(left, top, width, Theme.Small.Height + Dp(3));
            DrawPreparationLabel(g, entry.Status, Theme.Small, Theme.OutgoingMeta, status);
            preparationTips.Add(Tuple.Create(status, entry.Status));
            var action = new Rectangle(card.Left - Dp(40), card.Bottom - Dp(36), Dp(34), Dp(34));
            if (entry.Submit != null)
                DrawPreparationAction(g, action, "refresh", entry.ActionText, Theme.OnPrimaryContainer, entry.Submit);
            if (entry.Cancel != null)
            {
                if (entry.Submit != null) action.Offset(0, -Dp(38));
                DrawPreparationAction(g, action, "close", entry.CancelText ?? "取消发送", Theme.DangerInk, entry.Cancel);
            }
        }

        private void DrawPreparationFile(
            Graphics g, Rectangle area, string path, string fallback, string detail, bool compact)
        {
            string name = path == null ? fallback : Path.GetFileName(path.TrimEnd('\\', '/'));
            if (String.IsNullOrEmpty(name)) name = path ?? "文件";
            bool media = path != null && MediaPreview.Supported(path);
            if (media && !compact)
            {
                var preview = new Rectangle(area.Location, MediaSize(path, area.Width, true));
                DrawPreview(g, preview, path, null, null, true, false);
                preparationCancelHits.Add(Tuple.Create<Rectangle, Action>(preview,
                    () => MediaPreview.OpenFileAndCheckMissing(this, path, false)));
                var caption = new Rectangle(area.Left, preview.Bottom + Dp(3), area.Width, Theme.Small.Height + Dp(2));
                string size = String.IsNullOrEmpty(detail) ? "" : "  " + detail;
                int sizeWidth = Math.Min(area.Width / 2, TextRenderer.MeasureText(size, Theme.Small, Size.Empty, Tight).Width);
                DrawPreparationLabel(g, size, Theme.Small, Theme.OutgoingMeta,
                    new Rectangle(caption.Right - sizeWidth, caption.Top, sizeWidth, caption.Height));
                caption.Width -= sizeWidth;
                DrawPreparationLabel(g, name, Theme.Small, Theme.Ink, caption);
            }
            else
            {
                int edge = Dp(compact ? 52 : 44);
                var badge = new Rectangle(area.Left, area.Top + Dp(4), edge, edge);
                if (media)
                {
                    DrawPreview(g, badge, path, null, null, true, false, true);
                    preparationCancelHits.Add(Tuple.Create<Rectangle, Action>(badge,
                        () => MediaPreview.OpenFileAndCheckMissing(this, path, false)));
                }
                else Theme.DrawFilePage(g, badge, name, false, -1, null);
                int left = badge.Right + Dp(9);
                int width = Math.Max(1, area.Right - left);
                DrawPreparationLabel(g, name, Theme.Section, Theme.Ink,
                    new Rectangle(left, area.Top + Dp(5), width, Dp(22)));
                DrawPreparationLabel(g, detail, Theme.Small, Theme.OutgoingMeta,
                    new Rectangle(left, area.Top + Dp(28), width, Dp(19)));
            }
            preparationTips.Add(Tuple.Create(area, path ?? name));
        }

        private static void DrawPreparationLabel(Graphics g, string text, Font font, Color color, Rectangle area)
        {
            TextRenderer.DrawText(g, text, font, area, color, Tight | TextFormatFlags.EndEllipsis | TextFormatFlags.VerticalCenter);
        }

        private void DrawPreparationAction(Graphics g, Rectangle area, string glyph, string label, Color color, Action action)
        {
            using (var fill = new SolidBrush(Theme.Surface)) g.FillEllipse(fill, area);
            Theme.Glyph(g, glyph, Rectangle.Inflate(area, -Dp(6), -Dp(6)), color);
            preparationCancelHits.Add(Tuple.Create(area, action));
            preparationTips.Add(Tuple.Create(area, label));
        }
    }
}
