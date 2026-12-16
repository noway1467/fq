using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Linq;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class BubbleHistory
    {
        internal static GraphicsPath BubblePath(Rectangle body, int radius, int tail, bool outgoing)
        {
            return BubbleShape(body, radius, radius, radius, tail, outgoing);
        }

        // 远离尾角一侧固定大圆角；尾角一侧按组内位置使用小圆角，组尾画出向外弯的尾巴。
        internal static GraphicsPath BubbleShape(
            RectangleF body, float radius, float joinTop, float joinBottom, float tail, bool outgoing)
        {
            float w = body.Width;
            float h = body.Height;
            var path = new GraphicsPath();
            Corner(path, 0, 0, Math.Min(radius, h / 2), 180);
            Corner(path, w, 0, Math.Min(joinTop, h / 2), 270);
            if (tail > 0)
            {
                float rise = Math.Min(h - Math.Min(joinTop, h / 2), tail * 2.4F);
                path.AddLine(w, Math.Min(joinTop, h / 2), w, h - rise);
                path.AddBezier(
                    w, h - rise, w, h - rise * .32F, w + tail * .42F, h - tail * .06F, w + tail, h);
                path.AddLine(w + tail, h, w - 1, h);
            }
            else
            {
                Corner(path, w, h, Math.Min(joinBottom, h / 2), 0);
            }
            Corner(path, 0, h, Math.Min(radius, h / 2), 90);
            path.CloseFigure();
            using (Matrix transform = outgoing
                ? new Matrix(1, 0, 0, 1, body.X, body.Y)
                : new Matrix(-1, 0, 0, 1, body.Right, body.Y))
            {
                path.Transform(transform);
            }
            return path;
        }

        private static void Corner(GraphicsPath path, float x, float y, float r, float start)
        {
            if (r < .5F)
            {
                path.AddLine(x, y, x, y);
                return;
            }
            float d = r * 2;
            float left = start == 180 || start == 90 ? x : x - d;
            float top = start == 180 || start == 270 ? y : y - d;
            path.AddArc(left, top, d, d, start, 90);
        }

        private GraphicsPath Shape(int index, Rectangle body)
        {
            Item item = index < items.Count ? items[index] : null;
            float big = Dp(Theme.BubbleRadius);
            float small = Dp(6);
            if (item == null) return BubblePath(body, Dp(Theme.BubbleRadius), Dp(7), records[index].Outgoing);
            return BubbleShape(
                body,
                big,
                item.First ? big : small,
                small,
                item.Last ? Dp(7) : 0,
                records[index].Outgoing);
        }

        protected override void OnPaintBackground(PaintEventArgs e) { }

        protected override void OnPaint(PaintEventArgs e)
        {
            Graphics g = e.Graphics;
            ChatWallpaper.Draw(
                g, ClientRectangle, wallpaperPattern, wallpaperImage, DpiScale, ModernWindow.IsResizing(this));
            mediaHits.Clear();
            linkHits.Clear();
            fileHits.Clear();
            stampHits.Clear();
            retryHits.Clear();
            avatarHits.Clear();
            preparationCancelHits.Clear();
            replyHits.Clear();
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;
            int dy = -ScrollOffset + Shift;
            int first = FirstVisible(-dy - Math.Max(Dp(48), AvatarSize));
            for (int i = first; i < records.Count && i < bounds.Count; i++)
            {
                Item item = items[i];
                if (item.DateLabel != null)
                {
                    Rectangle date = item.DateBounds;
                    date.Offset(0, dy);
                    if (date.Top > ClientSize.Height) break;
                    if (date.Bottom >= 0) DrawPill(g, date, item.DateLabel, 255);
                }
                Rectangle r = bounds[i];
                r.Offset(0, dy);
                if (Math.Min(r.Top, peerIdentity == null ? r.Top : r.Bottom - AvatarSize) > ClientSize.Height) break;
                if (r.Bottom < -Dp(4)) continue;
                DrawMessage(g, i, r, item);
                if (peerIdentity != null) DrawPortrait(g, r, records[i].Outgoing);
            }
            if (preparations.Length > 0 && firstPreparation.Width > 0) DrawPreparations(g, dy);
            if (records.Count == 0 && preparations.Length == 0 && !String.IsNullOrEmpty(loadingHint))
            {
                Size size = PillSize(loadingHint, Theme.Small);
                var pill = new Rectangle(
                    (ClientSize.Width - size.Width) / 2,
                    Math.Max(Dp(18), (ClientSize.Height - size.Height) / 2),
                    size.Width,
                    size.Height);
                DrawPill(g, pill, loadingHint, 255);
            }
            DrawFloatingDate(g, dy);
            DrawTextHandles(g);
            DrawJump(g);
            DrawScrollbar(g);
        }

        private void DrawPortrait(Graphics graphics, Rectangle bubble, bool outgoing)
        {
            int size = AvatarSize;
            int halo = Theme.AvatarHalo(size);
            int left = outgoing ? ClientSize.Width - Dp(14) - size : Dp(14);
            Bitmap portrait = Theme.CachedAvatar(
                size, outgoing ? ownIdentity : peerIdentity, false, outgoing ? ownAvatar : peerAvatar);
            graphics.DrawImageUnscaled(portrait, left - halo, bubble.Bottom - size - halo);
            avatarHits.Add(Tuple.Create(new Rectangle(left, bubble.Bottom - size, size, size), outgoing));
        }

        private void DrawPreparations(Graphics graphics, int offset)
        {
            Rectangle card = firstPreparation;
            card.Offset(0, offset);
            foreach (Preparation entry in preparations)
            {
                if (card.Top > ClientSize.Height) break;
                if (card.Bottom > 0)
                {
                    if (peerIdentity != null) DrawPortrait(graphics, card, true);
                    using (GraphicsPath path = BubblePath(card, Dp(Theme.BubbleRadius), Dp(7), true))
                    using (var fill = new SolidBrush(Theme.Outgoing))
                    {
                        graphics.FillPath(fill, path);
                    }
                    int size = Dp(38);
                    var badge = new Rectangle(card.Left + Dp(12), card.Top + (card.Height - size) / 2, size, size);
                    Theme.DrawFileBadge(graphics, badge, entry.Name);
                    int left = badge.Right + Dp(10);
                    int width = Math.Max(1, card.Right - left - Dp(entry.Cancel == null ? 10 : 82));
                    if (entry.Cancel != null)
                    {
                        var area = new Rectangle(card.Right - Dp(78), card.Top, Dp(68), card.Height);
                        Color color = Theme.OnPrimaryContainer;
                        if (entry.Submit != null)
                        {
                            area.Height = Dp(26);
                            area.Y = card.Top + card.Height / 2 - area.Height;
                            var face = Rectangle.Inflate(area, -Dp(3), -Dp(1));
                            using (var path = Theme.RoundedF(face, Dp(8)))
                            using (var fill = new SolidBrush(Theme.Blend(Theme.Blue, Theme.Outgoing, .12F)))
                                graphics.FillPath(fill, path);
                            DrawPreparationAction(graphics, area, entry.ActionText, color, entry.Submit);
                            area.Y = area.Bottom;
                            color = Theme.DangerInk;
                        }
                        DrawPreparationAction(graphics, area, entry.CancelText ?? "取消发送", color, entry.Cancel);
                    }
                    TextFormatFlags flags = Tight | TextFormatFlags.EndEllipsis | TextFormatFlags.VerticalCenter;
                    int textTop = card.Top + (card.Height - Font.Height - Theme.Small.Height - Dp(4)) / 2;
                    TextRenderer.DrawText(
                        graphics, entry.Title, Font, new Rectangle(left, textTop, width, Font.Height), Theme.Ink, flags);
                    TextRenderer.DrawText(
                        graphics,
                        entry.Status,
                        Theme.Small,
                        new Rectangle(left, textTop + Font.Height + Dp(4), width, Theme.Small.Height),
                        Theme.OutgoingMeta,
                        flags);
                }
                card.Offset(0, card.Height + Dp(8));
            }
        }

        private void DrawPreparationAction(Graphics graphics, Rectangle area, string text, Color color, Action action)
        {
            TextRenderer.DrawText(graphics, text, Theme.Small, area, color,
                Tight | TextFormatFlags.VerticalCenter | TextFormatFlags.HorizontalCenter);
            preparationCancelHits.Add(Tuple.Create(area, action));
        }

        private int FirstVisible(int top)
        {
            int low = 0;
            int high = bounds.Count - 1;
            int answer = bounds.Count;
            while (low <= high)
            {
                int middle = (low + high) / 2;
                if (bounds[middle].Bottom >= top)
                {
                    answer = middle;
                    high = middle - 1;
                }
                else
                {
                    low = middle + 1;
                }
            }
            // 日期胶囊位于气泡上方，向前多取一条以免顶部胶囊被跳过。
            return Math.Max(0, answer - 1);
        }

        private void DrawPill(Graphics g, Rectangle pillBounds, string text, int alpha)
        {
            Color fill = Theme.ServiceFill;
            using (GraphicsPath path = Theme.RoundedF(pillBounds, pillBounds.Height / 2F))
            using (var b = new SolidBrush(Color.FromArgb(fill.A * alpha / 255, fill)))
            {
                g.FillPath(b, path);
            }
            if (alpha >= 255)
            {
                TextRenderer.DrawText(
                    g,
                    text,
                    Theme.Small,
                    pillBounds,
                    Color.White,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | Tight);
            }
            else
            {
                using (var ink = new SolidBrush(Color.FromArgb(alpha, Color.White)))
                using (var format = new StringFormat
                {
                    Alignment = StringAlignment.Center,
                    LineAlignment = StringAlignment.Center
                })
                {
                    g.DrawString(text, Theme.Small, ink, pillBounds, format);
                }
            }
        }

        // 滚动时顶部浮出当前日期，停下约一秒后淡出。
        private void DrawFloatingDate(Graphics g, int dy)
        {
            double idle = Motion.Now - scrolledAt;
            if (idle > 1300 || MaxScroll <= 0 || bounds.Count == 0) return;
            int index = FirstVisible(Dp(8) - dy);
            if (index < bounds.Count - 1 && bounds[index].Bottom + dy < Dp(8)) index++;
            if (index >= records.Count) return;
            string label = DateLabel(records[index].Time);
            for (int i = Math.Max(0, index - 1); i <= Math.Min(items.Count - 1, index + 1); i++)
            {
                if (items[i].DateLabel == label)
                {
                    Rectangle own = items[i].DateBounds;
                    own.Offset(0, dy);
                    if (own.Top > -own.Height && own.Top < Dp(40)) return;
                }
            }
            Size size = PillSize(label, Theme.Small);
            var pill = new Rectangle((ClientSize.Width - size.Width) / 2, Dp(8), size.Width, size.Height);
            int alpha = idle < 1000 ? 255 : (int)(255 * (1 - (idle - 1000) / 300));
            if (alpha <= 0) return;
            DrawPill(g, pill, label, alpha);
        }

        private void DrawMessage(Graphics g, int i, Rectangle r, Item item)
        {
            ChatRecord record = records[i];
            Measure m = item.M;
            bool outgoing = record.Outgoing;
            bool checkedMessage = marked.Contains(record);
            bool textSelectedHere = !multiSelectMode && HasTextSelection && textSelectionRecord == record;
            if ((!multiSelectMode && i == selected && Focused && !textSelectedHere) || checkedMessage)
            {
                using (var band = new SolidBrush(Color.FromArgb(Theme.Dark ? 58 : 38, Theme.Blue)))
                {
                    int height = peerIdentity == null ? r.Height : Math.Max(r.Height, AvatarSize);
                    g.FillRectangle(band, 0, r.Bottom - height - Dp(2), ClientSize.Width, height + Dp(4));
                }
            }
            using (GraphicsPath path = Shape(i, r))
            {
                using (var shadow = (GraphicsPath)path.Clone())
                using (var down = new Matrix(1, 0, 0, 1, 0, Math.Max(1, Dp(1))))
                {
                    shadow.Transform(down);
                    Color shadowBase = Theme.Dark ? Color.Black : Theme.Blend(Color.Black, Theme.Blue, .7F);
                    using (var b = new SolidBrush(Color.FromArgb(Theme.Dark ? 70 : 26, shadowBase)))
                    {
                        g.FillPath(b, shadow);
                    }
                }
                using (var b = new SolidBrush(outgoing ? Theme.Outgoing : Theme.Surface)) g.FillPath(b, path);
                if (checkedMessage)
                {
                    using (var border = new Pen(Theme.Blue, Dp(2))) g.DrawPath(border, path);
                }
            }
            var origin = new Point(r.X + (m.Solo ? Dp(3) : PadX), r.Y + (m.Solo ? Dp(3) : PadTop));
            if (m.ReplyHeight > 0)
            {
                var reply = new Rectangle(origin.X, origin.Y, m.ContentWidth, m.ReplyHeight - Dp(6));
                Color replyBack = Theme.Blend(Theme.Blue, outgoing ? Theme.Outgoing : Theme.Surface, .08F);
                using (var replyBrush = new SolidBrush(replyBack)) g.FillRectangle(replyBrush, reply);
                using (var line = new SolidBrush(Theme.Blue))
                {
                    g.FillRectangle(line, new Rectangle(reply.X, reply.Y, Dp(3), reply.Height));
                }
                TextFormatFlags flags = Tight | TextFormatFlags.EndEllipsis | TextFormatFlags.SingleLine;
                int replyTextW = Math.Max(1, reply.Width - Dp(14));
                TextRenderer.DrawText(
                    g,
                    record.ReplySender ?? "引用消息",
                    Theme.Small,
                    new Rectangle(reply.X + Dp(9), reply.Y + Dp(3), replyTextW, Theme.Small.Height),
                    Theme.Ink,
                    flags);
                TextRenderer.DrawText(
                    g,
                    record.ReplyPreview ?? "原消息未在本机历史中",
                    Theme.Small,
                    new Rectangle(reply.X + Dp(9), reply.Y + Theme.Small.Height + Dp(4), replyTextW, Theme.Small.Height),
                    Theme.Ink,
                    flags);
                replyHits.Add(Tuple.Create(reply, record));
                origin.Y += m.ReplyHeight;
            }
            if (m.Layout != null)
            {
                m.Layout.Draw(
                    g,
                    origin,
                    Font,
                    linkHits,
                    textSelectedHere ? textSelectionAnchor : -1,
                    textSelectedHere ? textSelectionActive : -1);
            }
            int y = origin.Y + m.TextSize.Height + (m.Solo ? 0 : m.TextSize.Height > 0 ? Dp(6) : Dp(1));
            Color meta = outgoing ? Theme.OutgoingMeta : Theme.Muted;
            Color back = outgoing ? Theme.Outgoing : Theme.Surface;
            if (record.Transfers != null && record.Transfers.Length > 1)
            {
                string summaryText = BatchSummary(record);
                TextRenderer.DrawText(
                    g,
                    summaryText,
                    Theme.Small,
                    new Rectangle(origin.X, y, m.ContentWidth, Dp(20)),
                    meta,
                    Tight | TextFormatFlags.EndEllipsis);
                y += Dp(20);
            }
            if (record.Transfers != null && record.Transfers.Length > 0)
            {
                for (int fileIndex = 0; fileIndex < record.Transfers.Length; fileIndex++)
                {
                    FileTransferState file = record.Transfers[fileIndex];
                    Size size = m.Media[fileIndex];
                    var area = new Rectangle(
                        origin.X,
                        y,
                        size.IsEmpty ? m.ContentWidth : size.Width,
                        size.IsEmpty ? FileRow : size.Height + (m.Solo ? 0 : Caption + Dp(4)));
                    if (CardMedia(record, file)) DrawMediaCard(g, area, record, file, meta, m.Solo, item);
                    else DrawFileCard(g, area, record, file, meta, back);
                    fileHits.Add(Tuple.Create(area, record, file.Id));
                    y = area.Bottom + Dp(4);
                }
            }
            else
            {
                string[] media = record.GetLocalFiles()
                    .Where(path => !IsMissing(path) && MediaPreview.Supported(path))
                    .ToArray();
                for (int mediaIndex = 0; mediaIndex < media.Length; mediaIndex++)
                {
                    var preview = new Rectangle(new Point(origin.X, y), m.Media[mediaIndex]);
                    DrawPreview(g, preview, media[mediaIndex], null, m.Solo ? item : null, outgoing);
                    y = preview.Bottom + Dp(6);
                }
            }
            int stampWidth = Math.Min(StampWidth(record), m.ContentWidth);
            int currentStampHeight = StampHeight;
            var stamp = new Rectangle(
                r.Right - PadX - stampWidth,
                r.Bottom - PadBottom - currentStampHeight,
                stampWidth,
                currentStampHeight);
            if (m.Solo)
            {
                stampWidth = Math.Min(stampWidth, m.ContentWidth - Dp(26));
                stamp = new Rectangle(
                    r.Right - Dp(16) - stampWidth,
                    r.Bottom - Dp(11) - currentStampHeight,
                    stampWidth,
                    currentStampHeight);
                using (GraphicsPath pill = Theme.RoundedF(Rectangle.Inflate(stamp, Dp(7), Dp(2)), Dp(10)))
                using (var shade = new SolidBrush(Color.FromArgb(115, Color.Black)))
                {
                    g.FillPath(shade, pill);
                }
            }
            DrawStamp(g, stamp, record, m.Solo ? Color.White : meta, m.Solo);
            stampHits.Add(Tuple.Create(stamp, record));
            if (outgoing && Failed(record))
            {
                int size = Dp(20);
                var badge = new Rectangle(r.X - Dp(10) - size, r.Bottom - size - Dp(2), size, size);
                Theme.Glyph(g, "error", badge, Theme.Danger);
                retryHits.Add(Tuple.Create(Rectangle.Inflate(badge, Dp(3), Dp(3)), i));
            }
        }

        private void DrawStamp(Graphics g, Rectangle stamp, ChatRecord record, Color meta, bool onScrim = false)
        {
            string glyph = StatusGlyph(record);
            string time = StampTime(record);
            Color dangerColor = onScrim ? Color.FromArgb(255, 110, 110) : Theme.Danger;
            string label = StatusLabel(record);
            if (label.Length > 0)
            {
                Color labelColor = record.State == ChatRecord.WaitingText ? meta : dangerColor;
                int labelWidth = TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight).Width;
                int timeWidth = time.Length > 0
                    ? TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width
                    : 0;
                int timeGap = timeWidth > 0 ? Dp(7) : 0;
                // 极窄的历史窗口先保留取消状态；所有文字和红点限制在底部状态区内。
                int prefixWidth = timeWidth > 0 && timeWidth + timeGap + Dp(10) + labelWidth <= stamp.Width
                    ? timeWidth + timeGap
                    : 0;
                GraphicsState clip = g.Save();
                g.SetClip(stamp, CombineMode.Intersect);
                try
                {
                    if (prefixWidth > 0)
                    {
                        TextRenderer.DrawText(
                            g,
                            time,
                            Theme.Small,
                            new Rectangle(stamp.X, stamp.Y, timeWidth, stamp.Height),
                            meta,
                            Tight | TextFormatFlags.VerticalCenter);
                    }
                    int dot = Dp(6);
                    int left = stamp.X + prefixWidth;
                    using (var danger = new SolidBrush(labelColor))
                    {
                        g.FillEllipse(danger, left, stamp.Y + (stamp.Height - dot) / 2, dot, dot);
                    }
                    TextRenderer.DrawText(
                        g,
                        label,
                        Theme.Small,
                        new Rectangle(left + Dp(10), stamp.Y, Math.Max(0, stamp.Right - left - Dp(10)), stamp.Height),
                        labelColor,
                        Tight | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis);
                }
                finally
                {
                    g.Restore(clip);
                }
                return;
            }
            int iconSize = Dp(15);
            int textWidth = stamp.Width - (glyph.Length > 0 ? Dp(19) : 0);
            TextRenderer.DrawText(
                g,
                time,
                Theme.Small,
                new Rectangle(stamp.X, stamp.Y, textWidth, stamp.Height),
                meta,
                Tight | TextFormatFlags.VerticalCenter);
            if (glyph.Length == 0) return;
            var icon = new Rectangle(stamp.Right - iconSize, stamp.Y + (stamp.Height - iconSize) / 2, iconSize, iconSize);
            if (glyph == "error")
            {
                Theme.Glyph(g, "error", icon, dangerColor);
            }
            else
            {
                Color iconColor = glyph == "check" && !onScrim
                    ? (Theme.Dark ? Theme.Blend(Color.White, Theme.Blue, .40F) : Theme.Blue)
                    : meta;
                Theme.Glyph(g, glyph, icon, iconColor);
            }
        }

        internal static string FileProgressLabel(FileTransferState file)
        {
            return FileProgressLabel(file, file.DisplayStatus() ?? "等待接收", file.DisplayPercent);
        }

        internal string FileProgressLabel(ChatRecord record, FileTransferState file)
        {
            return FileProgressLabel(file, EffectiveStatus(record, file), EffectivePercent(record, file));
        }

        private static string FileProgressLabel(FileTransferState file, string state, int percent)
        {
            string prefix = FileTransferState.ShowsPercent(state, percent) ? percent + "% · " : "";
            if (FileTransferState.MovingBytes(state) && file.BytesPerSecond > 0)
            {
                return prefix + Theme.SizeText((long)file.BytesPerSecond) + "/s · " + state;
            }
            return prefix + file.ProgressStage(state) + " · " + Theme.SizeText(file.Size);
        }

        private static bool Receivable(ChatRecord record, FileTransferState file)
        {
            string status = file.DisplayStatus() ?? "";
            return !record.Outgoing &&
                String.IsNullOrEmpty(file.LocalPath) &&
                (status.StartsWith("待接收") ||
                    status.Contains("重试") ||
                    status.Contains("续传") ||
                    status.Contains("点击接收"));
        }

        private void DrawFileCard(
            Graphics g, Rectangle area, ChatRecord record, FileTransferState file, Color meta, Color back)
        {
            int circle = Dp(44);
            var icon = new Rectangle(area.X, area.Y + (area.Height - circle) / 2, circle, circle);
            string status = EffectiveStatus(record, file);
            bool active = FileTransferState.ActiveStage(status);
            bool ended = status == "本机文件已删除" ||
                (record.Outgoing && status == "文件已删除或不可用") ||
                (!active && !Receivable(record, file) && !HasAvailableLocalFile(record, file) && !record.Outgoing);
            string glyph = active
                ? (record.Outgoing ? "arrow-up" : "close")
                : Receivable(record, file) ? "download" : null;
            Theme.DrawFilePage(g, icon, file.Name, ended, active ? file.DisplayPercent : -1, glyph);
            int left = icon.Right + Dp(10);
            int width = Math.Max(Dp(20), area.Right - left);
            var name = new Rectangle(left, area.Y + Dp(7), width, Dp(20));
            if (highlightText.Length > 0)
            {
                GraphicsState clip = g.Save();
                g.SetClip(name, CombineMode.Intersect);
                FileHighlight cached = fileHighlights.GetValue(file, key => new FileHighlight());
                if (cached.Layout == null ||
                    cached.Name != file.Name ||
                    cached.Query != highlightText ||
                    cached.Font != Theme.Section ||
                    cached.Dpi != g.DpiX)
                {
                    cached.Name = file.Name;
                    cached.Query = highlightText;
                    cached.Font = Theme.Section;
                    cached.Dpi = g.DpiX;
                    cached.Layout = new MessageLayout(file.Name, Theme.Section, Int32.MaxValue / 2, highlightText);
                }
                fileLabelLinks.Clear();
                cached.Layout.Draw(g, name.Location, Theme.Section, fileLabelLinks);
                g.Restore(clip);
            }
            else
            {
                TextRenderer.DrawText(
                    g,
                    file.Name,
                    Theme.Section,
                    name,
                    Theme.Ink,
                    TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
            }
            string label = FileProgressLabel(record, file);
            TextRenderer.DrawText(
                g,
                label,
                Theme.Small,
                new Rectangle(left, area.Y + Dp(28), width, Dp(18)),
                meta,
                TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
        }

        private void DrawMediaCard(
            Graphics g, Rectangle area, ChatRecord record, FileTransferState file, Color meta, bool solo, Item item)
        {
            var preview = new Rectangle(area.X, area.Y, area.Width, area.Height - (solo ? 0 : Caption + Dp(4)));
            DrawPreview(
                g,
                preview,
                file.LocalPath,
                FileTransferState.ActiveStage(file.DisplayStatus()) ? file : null,
                solo ? item : null,
                record.Outgoing);
            string label = FileProgressLabel(record, file);
            Size labelSize = TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight);
            var pill = new Rectangle(
                preview.X + Dp(6),
                preview.Y + Dp(6),
                Math.Min(labelSize.Width + Dp(14), preview.Width - Dp(12)),
                labelSize.Height + Dp(4));
            using (GraphicsPath shape = Theme.RoundedF(pill, Dp(10)))
            using (var shade = new SolidBrush(Color.FromArgb(115, Color.Black)))
            {
                g.FillPath(shade, shape);
            }
            TextRenderer.DrawText(
                g,
                label,
                Theme.Small,
                Rectangle.Inflate(pill, -Dp(7), 0),
                Color.White,
                TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
            if (!solo)
            {
                TextRenderer.DrawText(
                    g,
                    file.Name,
                    Theme.Small,
                    new Rectangle(area.X, preview.Bottom + Dp(4), area.Width, Caption),
                    meta,
                    TextFormatFlags.EndEllipsis | Tight | TextFormatFlags.VerticalCenter);
            }
        }

        // 预览按“铺满裁切”显示并圆角；系统缩略图异步生成，未就绪时显示占位而不阻塞绘制。
        private void DrawPreview(
            Graphics g, Rectangle preview, string path, FileTransferState progress, Item solo, bool outgoing)
        {
            LoadPreview(path);
            using (GraphicsPath shape = solo == null
                ? Theme.RoundedF(preview, Dp(10))
                : BubbleShape(preview, Dp(12), Dp(solo.First ? 12 : 4), Dp(4), 0, outgoing))
            {
                Color placeholder = Theme.Blend(Theme.Ink, Theme.Surface, Theme.Dark ? .12F : .06F);
                using (var background = new SolidBrush(placeholder)) g.FillPath(background, shape);
                Bitmap bitmap;
                if (previews.TryGetValue(path, out bitmap) && bitmap != null)
                {
                    double ratio = Math.Max(
                        (double)preview.Width / bitmap.Width, (double)preview.Height / bitmap.Height);
                    int w = (int)Math.Ceiling(bitmap.Width * ratio);
                    int h = (int)Math.Ceiling(bitmap.Height * ratio);
                    GraphicsState state = g.Save();
                    g.SetClip(shape, CombineMode.Intersect);
                    g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                    g.DrawImage(
                        bitmap,
                        new Rectangle(preview.X + (preview.Width - w) / 2, preview.Y + (preview.Height - h) / 2, w, h));
                    g.Restore(state);
                }
                else
                {
                    int icon = Dp(34);
                    Theme.Glyph(
                        g,
                        MediaPreview.Video(path) ? "play" : "image",
                        new Rectangle(
                            preview.X + (preview.Width - icon) / 2,
                            preview.Y + (preview.Height - icon) / 2 - Dp(8),
                            icon,
                            icon),
                        Theme.Muted);
                    TextRenderer.DrawText(
                        g,
                        previews.ContainsKey(path) ? "预览不可用" : "正在生成预览",
                        Theme.Small,
                        new Rectangle(preview.X, preview.Y + preview.Height / 2 + Dp(16), preview.Width, Dp(18)),
                        Theme.Muted,
                        TextFormatFlags.HorizontalCenter | Tight);
                }
                Color rimColor = Color.FromArgb(Theme.Dark ? 36 : 20, Theme.Dark ? Color.White : Color.Black);
                using (var rim = new Pen(rimColor, Math.Max(1, DpiScale))) g.DrawPath(rim, shape);
            }
            int button = Dp(46);
            var center = new Rectangle(
                preview.X + (preview.Width - button) / 2,
                preview.Y + (preview.Height - button) / 2,
                button,
                button);
            if (progress != null)
            {
                using (var shade = new SolidBrush(Color.FromArgb(120, 0, 0, 0))) g.FillEllipse(shade, center);
                RectangleF ring = RectangleF.Inflate(center, -Dp(5), -Dp(5));
                using (var track = new Pen(Color.FromArgb(80, Color.White), 2.4F * DpiScale)) g.DrawEllipse(track, ring);
                using (var done = new Pen(Color.White, 2.4F * DpiScale)
                {
                    StartCap = LineCap.Round,
                    EndCap = LineCap.Round
                })
                {
                    g.DrawArc(done, ring, -90, 360F * Math.Max(2, progress.DisplayPercent) / 100F);
                }
            }
            else if (MediaPreview.Video(path) && previews.ContainsKey(path) && previews[path] != null)
            {
                using (var shade = new SolidBrush(Color.FromArgb(120, 0, 0, 0))) g.FillEllipse(shade, center);
                Theme.Glyph(g, "play", Rectangle.Inflate(center, -Dp(13), -Dp(13)), Color.White);
            }
            mediaHits.Add(Tuple.Create(preview, path));
        }

        private Rectangle JumpBounds()
        {
            int size = Dp(42);
            return new Rectangle(ClientSize.Width - size - Dp(18), ClientSize.Height - size - Dp(14), size, size);
        }

        private void UpdateJump()
        {
            jump.Set(MaxScroll - ScrollOffset > Math.Max(Dp(120), ClientSize.Height / 2) ? 1 : 0);
        }

        private void DrawJump(Graphics g)
        {
            double v = jump.Value;
            if (v <= .01) return;
            Rectangle jumpRect = JumpBounds();
            float grow = (float)(.75 + .25 * v);
            var circle = new RectangleF(
                jumpRect.X + jumpRect.Width * (1 - grow) / 2,
                jumpRect.Y + jumpRect.Height * (1 - grow) / 2 + (float)((1 - v) * Dp(10)),
                jumpRect.Width * grow,
                jumpRect.Height * grow);
            int alpha = (int)(255 * v);
            using (var shadow = new SolidBrush(Color.FromArgb(alpha * 40 / 255, Color.Black)))
            {
                g.FillEllipse(shadow, circle.X, circle.Y + Dp(1.5), circle.Width, circle.Height);
            }
            using (var fill = new SolidBrush(Color.FromArgb(alpha, Theme.Surface))) g.FillEllipse(fill, circle);
            Theme.Glyph(
                g,
                "arrow-down",
                RectangleF.Inflate(circle, -circle.Width * .26F, -circle.Height * .26F),
                Color.FromArgb(alpha, Theme.Muted));
            if (unseen > 0)
            {
                string count = unseen > 99 ? "99+" : unseen.ToString();
                SizeF text = g.MeasureString(count, Theme.Small);
                float width = Math.Max(Dp(20), text.Width + Dp(6));
                var badge = new RectangleF(circle.X + (circle.Width - width) / 2, circle.Y - Dp(10), width, Dp(20));
                using (GraphicsPath pill = Theme.RoundedF(badge, badge.Height / 2))
                using (var b = new SolidBrush(Color.FromArgb(alpha, Theme.Blue)))
                {
                    g.FillPath(b, pill);
                }
                using (var ink = new SolidBrush(Color.FromArgb(alpha, Color.White)))
                using (var format = new StringFormat
                {
                    Alignment = StringAlignment.Center,
                    LineAlignment = StringAlignment.Center
                })
                {
                    g.DrawString(count, Theme.Small, ink, badge, format);
                }
            }
        }

        private bool JumpVisible { get { return jump.Target > 0; } }

        protected override void OnScrollChanged()
        {
            CancelLongPress();
            CloseMessagePopup();
            scrolledAt = Motion.Now;
            if (MaxScroll - ScrollOffset < Dp(24)) unseen = 0;
            UpdateJump();
            Invalidate();
        }

        private void DrawTextHandles(Graphics graphics)
        {
            if (!floatingTextSelection || !HasTextSelection) return;
            using (var brush = new SolidBrush(Theme.Blue))
            {
                foreach (int end in new[] { 0, 1 })
                {
                    Rectangle caret = TextHandleCaret(end);
                    Rectangle handle = TextHandleBounds(end);
                    if (caret.IsEmpty || !ClientRectangle.IntersectsWith(handle)) continue;
                    graphics.FillRectangle(brush, new Rectangle(caret.Left, caret.Top, Dp(2), caret.Height + Dp(7)));
                    graphics.FillEllipse(brush, handle);
                }
            }
        }
    }
}
