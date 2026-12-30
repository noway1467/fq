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
        private const TextFormatFlags Tight =
            TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine;

        private int PadX { get { return Dp(11); } }
        private int PadTop { get { return Dp(7); } }
        private int PadBottom { get { return Dp(7); } }
        private int AvatarSize { get { return Dp(54); } }
        private const TextFormatFlags FileLabelFlags = TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix
            | TextFormatFlags.WordBreak | TextFormatFlags.TextBoxControl;
        private int FileLabelOffset { get { return Dp(44) + Dp(10); } }
        private int BatchLabelHeight(string label, int width)
        {
            int height = TextRenderer.MeasureText(label, Theme.Small, new Size(width, Int32.MaxValue), FileLabelFlags).Height;
            return Math.Max(Dp(20), height + Dp(2));
        }
        private FileTitle MeasureFileTitle(FileTransferState file, Font font, int width)
        {
            FileTitle title = fileTitles.GetValue(file, key => new FileTitle());
            string name = file.Name ?? "";
            if (title.Name == name && title.Query == highlightText && title.Font == font &&
                title.Width == width && title.Dpi == DeviceDpi) return title;

            title.Name = name;
            title.Query = highlightText;
            title.Font = font;
            title.Width = width;
            title.Dpi = DeviceDpi;
            title.FirstLine = name;
            title.SecondLine = null;
            title.Highlight = null;
            title.LineHeight = Math.Max(Dp(20), TextRenderer.MeasureText("国Ag", font, Size.Empty, Tight).Height + 2);
            if (highlightText.Length == 0 && TextRenderer.MeasureText(name, font, Size.Empty, Tight).Width <= width)
                return title;

            // 文件名常常没有空格。复用正文的字符边界，避免拆开表情或组合字符。
            var layout = new MessageLayout(name, font, width, highlightText);
            if (layout.LineEnds.Count > 2)
            {
                int dots = TextRenderer.MeasureText("…", font, Size.Empty, Tight).Width;
                MessageLayout shortened = layout.Reflow(Math.Max(1, width - dots));
                name = shortened.Slice(0, shortened.LineEnds[1]) + "…";
                layout = new MessageLayout(name, font, width, highlightText);
            }
            title.FirstLine = layout.Slice(0, layout.LineEnds[0]);
            if (layout.LineEnds.Count > 1) title.SecondLine = layout.Slice(layout.LineStarts[1], name.Length);
            if (highlightText.Length > 0)
            {
                title.Highlight = layout;
                title.LineHeight = layout.LineHeight;
            }
            return title;
        }
        private int stampHeight;
        private int stampDpi;
        private readonly Dictionary<string, int> stampWidths = new Dictionary<string, int>();
        private Font stampFont;
        private int stampWidthDpi;

        private int StampHeight
        {
            get
            {
                if (stampDpi != DeviceDpi || stampHeight == 0)
                {
                    stampDpi = DeviceDpi;
                    stampHeight = TextRenderer.MeasureText("08:00", Theme.Small, Size.Empty, Tight).Height;
                }
                return stampHeight;
            }
        }

        private static string StampTime(ChatRecord r)
        {
            return r.FormatLocalTime("HH:mm") ?? "";
        }

        private int StampWidth(ChatRecord r)
        {
            string label = StatusLabel(r);
            string time = StampTime(r);
            bool glyph = StatusGlyph(r).Length > 0;
            // 拖动边框时每帧都要重排全部消息；时间与状态文字只有少数几种，按字体与 DPI 缓存宽度，避免逐条重复测量。
            if (!ReferenceEquals(stampFont, Theme.Small) || stampWidthDpi != DeviceDpi)
            {
                stampWidths.Clear();
                stampFont = Theme.Small;
                stampWidthDpi = DeviceDpi;
            }
            string key = label + "\u0001" + time + (glyph ? "\u0001g" : "");
            int width;
            if (stampWidths.TryGetValue(key, out width)) return width;
            if (label.Length > 0)
            {
                int timeWidth = time.Length > 0
                    ? TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width + Dp(7)
                    : 0;
                int labelWidth = TextRenderer.MeasureText(label, Theme.Small, Size.Empty, Tight).Width;
                width = timeWidth + Dp(10) + labelWidth;
            }
            else
            {
                width = TextRenderer.MeasureText(time, Theme.Small, Size.Empty, Tight).Width + (glyph ? Dp(19) : 0);
            }
            if (stampWidths.Count >= 4096) stampWidths.Clear();
            stampWidths[key] = width;
            return width;
        }

        internal void RefreshLanguage()
        {
            AccessibleName = I18n.T("聊天记录");
            stampWidths.Clear();
            Arrange();
            Invalidate();
        }

        private static string StatusLabel(ChatRecord r)
        {
            if (r.Outgoing && r.State == ChatRecord.WaitingText) return I18n.Dynamic(r.State);
            if (r.Outgoing && r.State == ChatRecord.StoppedText) return I18n.T("已停止自动发送");
            return r.Outgoing && (r.State ?? "").Contains("取消") ? I18n.T("已取消发送") : "";
        }

        private static bool AllAttachmentsCanceledOrRefused(ChatRecord r)
        {
            if (r == null || r.Transfers == null || r.Transfers.Length == 0) return false;
            if (!String.IsNullOrWhiteSpace(r.DisplayText())) return false;
            for (int i = 0; i < r.Transfers.Length; i++)
            {
                string s = r.Transfers[i].DisplayStatus() ?? "";
                if (s != "已取消发送" && s != "对方已拒绝") return false;
            }
            return true;
        }

        // 可重发消息在气泡外已有感叹号入口，时间旁只画其余状态。单勾表示对方程序已收到。
        private static string StatusGlyph(ChatRecord r)
        {
            if (!r.Outgoing) return "";
            string state = r.State ?? "";
            if (state == ChatRecord.WaitingText) return "clock";
            if (StatusLabel(r).Length > 0) return "canceled";
            if (Failed(r)) return "";
            if (state.Contains("失败") || state.Contains("未确认送达")) return "error";
            if (state == "等待确认") return "clock";
            if (state.Contains("送达"))
            {
                if (AllAttachmentsCanceledOrRefused(r)) return "";
                return "check";
            }
            return "";
        }

        private static string StateDescription(ChatRecord r)
        {
            string state = r.State ?? "";
            if (!r.Outgoing) return I18n.Dynamic(state);
            if (state == "等待确认") return I18n.T("等待对方确认");
            if (state.Contains("送达") && !state.Contains("未确认"))
            {
                if (AllAttachmentsCanceledOrRefused(r)) return "";
                return I18n.Dynamic(state) + I18n.T("（对方程序已收到，不代表已读）");
            }
            return I18n.Dynamic(state);
        }

        private static bool Failed(ChatRecord r)
        {
            return r.CanRetryManually && r.State != ChatRecord.WaitingText;
        }

        private bool CardMedia(ChatRecord record, FileTransferState file)
        {
            return HasAvailableLocalFile(record, file) && MediaPreview.Supported(file.LocalPath);
        }

        private static bool Continues(ChatRecord previous, ChatRecord next)
        {
            if (previous.Outgoing != next.Outgoing || (!next.Outgoing && previous.Sender != next.Sender)) return false;
            double minutes = (next.Time - previous.Time).TotalMinutes;
            return minutes > -1 && minutes < 5;
        }

        private static string DateLabel(DateTime time)
        {
            time = ChatRecord.LocalTime(time);
            if (time == DateTime.MinValue) return "";
            DateTime today = DateTime.Today;
            if (time.Date == today) return I18n.T("今天");
            if (time.Date == today.AddDays(-1)) return I18n.T("昨天");
            System.Globalization.CultureInfo culture = I18n.IsEnglish
                ? System.Globalization.CultureInfo.InvariantCulture
                : System.Globalization.CultureInfo.CurrentCulture;
            return time.Year == today.Year
                ? time.ToString(I18n.T("M月d日"), culture)
                : time.ToString(I18n.T("yyyy年M月d日"), culture);
        }

        private Measure MeasureRecord(ChatRecord r, int maxBubble)
        {
            string display = DisplayText(r);
            bool cards = r.Transfers != null && r.Transfers.Length > 0;
            string[] media = cards
                ? new string[0]
                : r.GetLocalFiles().Where(path => !IsMissing(path) && MediaPreview.Supported(path)).ToArray();
            string[] paths = cards
                ? r.Transfers.Select(f => CardMedia(r, f) ? f.LocalPath : null).ToArray()
                : media;
            int stamp = StampWidth(r);
            string mediaKey = String.Join("|", paths.Select(p =>
            {
                Size image;
                return p == null
                    ? "f"
                    : p + (previewSizes.TryGetValue(p, out image) ? image.ToString() : "pending");
            }));
            string contentKey = display + "\u0001" + Font.Name + Font.Size + Font.Style + Font.Unit +
                "\u0001" + highlightText + "\u0001" + r.State + "\u0001" + stamp +
                "\u0001" + mediaKey + "\u0001" + DeviceDpi + "\u0001" + I18n.Language;
            if (cards)
            {
                contentKey += "\u0001" + String.Join(
                    "|", r.Transfers.Select(file => file.Name + ":" + EffectiveStatus(r, file) + ":" + HasAvailableLocalFile(r, file)));
            }
            contentKey += "\u0001" + r.ReplyPacket + "/" + r.ReplyOutgoing + "/" + r.ReplySender + "/" + r.ReplyPreview;
            string key = contentKey + "\u0001" + maxBubble;
            // 停流、速率和百分比都可能改变换行，只让文件卡片的尺寸缓存失效。
            string[] labels = cards ? r.Transfers.Select((file, i) =>
                paths[i] == null ? FileProgressLabel(r, file) : null).ToArray() : null;
            string summary = cards && r.Transfers.Length > 1 ? I18n.Dynamic(BatchSummary(r)) : null;
            if (cards) key += "\u0001" + String.Join("|", labels) + "\u0001" + summary;
            Measure m;
            if (measures.TryGetValue(r, out m) && m.Key == key) return m;
            MessageLayout previous = m != null && m.ContentKey == contentKey ? m.Layout : null;
            m = new Measure { Key = key, ContentKey = contentKey, TextMax = Math.Max(Dp(40), maxBubble - PadX * 2) };
            m.StampWidth = stamp;
            m.RenderSignature = BuildRenderSignature(r);
            m.Solo = r.ReplyPacket == 0 && display.Length == 0 && paths.Length == 1 && paths[0] != null;
            m.ReplyHeight = r.ReplyPacket > 0 ? Theme.Small.Height * 2 + Dp(16) : 0;
            int inset = m.Solo ? Dp(3) : PadX;
            m.MediaPaths = paths;
            m.Media = paths.Select(p => p == null ? Size.Empty : MediaSize(p, maxBubble - inset * 2, m.Solo)).ToArray();
            if (display.Length > 0)
            {
                m.Layout = previous == null
                    ? new MessageLayout(display, Font, m.TextMax, highlightText)
                    : previous.Reflow(m.TextMax);
                m.TextSize = new Size(m.Layout.Width, m.Layout.Height);
            }
            int content = Math.Max(m.TextSize.Width, stamp);
            if (cards && r.Transfers.Any(f => !CardMedia(r, f))) content = Math.Max(content, Dp(240));
            foreach (Size size in m.Media) content = Math.Max(content, size.Width);
            if (m.ReplyHeight > 0) content = Math.Max(content, Dp(220));
            if (m.Solo)
            {
                m.ContentWidth = m.Media[0].Width;
                m.Width = m.ContentWidth + inset * 2;
                m.Height = m.Media[0].Height + inset * 2;
                return m;
            }
            m.ContentWidth = Math.Min(Math.Max(content, Dp(24)), m.TextMax);
            int height = PadTop + m.TextSize.Height + m.ReplyHeight;
            if (cards)
            {
                height += (display.Length > 0 ? Dp(6) : Dp(1)) + Dp(4) * (r.Transfers.Length - 1);
                int labelWidth = Math.Max(Dp(20), m.ContentWidth - FileLabelOffset);
                for (int i = 0; i < m.Media.Length; i++)
                {
                    if (labels[i] == null)
                    {
                        FileTitle caption = MeasureFileTitle(r.Transfers[i], Theme.Small, m.Media[i].Width);
                        height += m.Media[i].Height + caption.Height + Dp(4);
                        continue;
                    }
                    int labelHeight = TextRenderer.MeasureText(labels[i], Theme.Small,
                        new Size(labelWidth, Int32.MaxValue), FileLabelFlags).Height;
                    FileTitle title = MeasureFileTitle(r.Transfers[i], Theme.Section, labelWidth);
                    int rowHeight = Math.Max(Dp(52), Dp(7) + title.Height + Dp(1) + labelHeight + Dp(6));
                    m.Media[i] = new Size(m.ContentWidth, rowHeight);
                    height += rowHeight;
                }
            }
            if (summary != null) height += BatchLabelHeight(summary, m.ContentWidth);
            if (media.Length > 0)
            {
                height += (display.Length > 0 ? Dp(6) : Dp(1)) +
                    m.Media.Sum(size => size.Height) +
                    Dp(6) * (media.Length - 1);
            }
            // 时间独占底部一行，短数字、单行链接也能清楚区分正文与状态。
            height += Dp(4) + StampHeight;
            m.Height = height + PadBottom;
            m.Width = m.ContentWidth + PadX * 2;
            return m;
        }

        private string BuildRenderSignature(ChatRecord r)
        {
            var sb = new System.Text.StringBuilder(128);
            sb.Append(r.State ?? "").Append('\u0001')
                .Append(r.Text ?? "").Append('\u0001')
                .Append(r.HasAttachments ? '1' : '0').Append('\u0001');
            foreach (string path in r.GetLocalFiles()) sb.Append(path).Append('|');
            sb.Append('\u0001');
            foreach (int removed in r.DeletedAttachmentIds ?? new int[0]) sb.Append(removed).Append(',');
            sb.Append('\u0001');
            foreach (FileTransferState f in r.Transfers ?? new FileTransferState[0])
            {
                sb.Append(f.Id).Append(':')
                    .Append(f.Name).Append(':')
                    .Append(f.Percent).Append(':')
                    .Append(f.ProgressStage(EffectiveStatus(r, f))).Append(':')
                    .Append(f.BytesPerSecond > 0 ? Theme.SizeText((long)f.BytesPerSecond) : "").Append(':')
                    .Append(f.LocalPath ?? "").Append(':')
                    .Append(f.Error ?? "").Append(':')
                    .Append(f.SavedBefore ? '1' : '0').Append('|');
            }
            return sb.ToString();
        }

        internal void Deliveries(IEnumerable<ChatRecord> updates)
        {
            bool anyChanged = false;
            bool layoutChanged = false;
            Rectangle dirty = Rectangle.Empty;
            int dy = -ScrollOffset + Shift;
            int viewportHeight = ClientSize.Height;
            int maxBubble = arrangedBubbleWidth > 0 ? arrangedBubbleWidth : Math.Max(Dp(260), ClientSize.Width - Dp(96));
            foreach (ChatRecord record in updates)
            {
                int index = records.FindIndex(
                    r => r.PeerId == record.PeerId && r.Packet == record.Packet && r.Outgoing == record.Outgoing);
                if (index < 0) continue;
                ChatRecord current = records[index];
                if (!ReferenceEquals(current, record))
                {
                    current.SetDelivery(record.State, record.DeliveryPolicy);
                    current.LocalFiles = record.LocalFiles;
                    current.Transfers = record.Transfers;
                    current.Text = record.Text;
                    current.HasAttachments = record.HasAttachments;
                    current.AttachmentNames = record.AttachmentNames;
                    current.DeletedAttachmentIds = record.DeletedAttachmentIds;
                }
                string nextSignature = BuildRenderSignature(current);
                Measure previous;
                measures.TryGetValue(current, out previous);
                if (previous != null && previous.RenderSignature == nextSignature) continue;
                anyChanged = true;
                if (previous == null || index >= bounds.Count || index >= items.Count)
                {
                    layoutChanged = true;
                    continue;
                }
                Measure next = MeasureRecord(current, maxBubble);
                next.RenderSignature = nextSignature;
                measures[current] = next;
                items[index].M = next;
                if (next.Width != previous.Width || next.Height != previous.Height || next.Solo != previous.Solo)
                {
                    layoutChanged = true;
                }
                else
                {
                    Rectangle box = bounds[index];
                    box.Offset(0, dy);
                    if (viewportHeight <= 0 || (box.Bottom >= -Dp(4) && box.Top <= viewportHeight + Dp(4)))
                    {
                        box.Inflate(Dp(12), Dp(4));
                        dirty = dirty.IsEmpty ? box : Rectangle.Union(dirty, box);
                    }
                }
            }
            if (!anyChanged) return;
            if (layoutChanged)
            {
                bool bottom = AtBottom(Dp(55));
                Tuple<ChatRecord, int> anchor = bottom ? null : TopAnchor();
                DeliveryArrangeCount++;
                Arrange();
                if (bottom) JumpTo(AutoScrollMinSize.Height);
                else Restore(anchor);
                DeliveryPaintInvalidations++;
                Invalidate();
                return;
            }
            if (!dirty.IsEmpty)
            {
                DeliveryPaintInvalidations++;
                if (viewportHeight <= 0) Invalidate();
                else Invalidate(Rectangle.Intersect(ClientRectangle, dirty));
            }
        }

        private Size MediaSize(string path, int available, bool solo)
        {
            Size bitmap;
            int width = 1600;
            int height = 900;
            if (!MediaPreview.Video(path) && previewSizes.TryGetValue(path, out bitmap))
            {
                width = bitmap.Width;
                height = bitmap.Height;
            }
            int maxWidth = Math.Min(Dp(solo ? 288 : 260), available);
            int maxHeight = Dp(solo ? 320 : 240);
            double scale = Math.Min(DpiScale, Math.Min((double)maxWidth / width, (double)maxHeight / height));
            return new Size(
                Math.Max(Math.Min(Dp(solo ? 148 : 120), maxWidth), (int)Math.Round(width * scale)),
                Math.Max(Dp(solo ? 100 : 76), (int)Math.Round(height * scale)));
        }

        private Size PillSize(string text, Font font)
        {
            if (String.IsNullOrEmpty(text)) return Size.Empty;
            Size size = TextRenderer.MeasureText(text, font, Size.Empty, Tight);
            return new Size(size.Width + Dp(20), size.Height + Dp(8));
        }

        private const int MinimumLayoutWidth = 50;
        private int layoutWidth = MinimumLayoutWidth;
        private int layoutDpi;

        private void Arrange(bool resizing = false)
        {
            // 跨显示器时，即使气泡宽度相同，也要按新的 DPI 重新测量文字和图片。
            if (layoutDpi != DeviceDpi) resizing = false;
            layoutDpi = DeviceDpi;
            // 最小化时聊天区可能只有 1 像素。沿用上次可用宽度，收信和裁剪后仍逐条更新布局。
            if (ClientSize.Width >= MinimumLayoutWidth) layoutWidth = ClientSize.Width;
            int width = layoutWidth;
            int side = Dp(14);
            int tail = Dp(7);
            int avatarGutter = peerIdentity == null ? 0 : AvatarSize + Dp(8);
            int maxBubble = Math.Max(Dp(120), Math.Min(Dp(540), (int)((width - side * 2 - tail) * .78)));
            if (avatarGutter > 0)
            {
                maxBubble = Math.Min(maxBubble, Math.Max(Dp(40) + PadX * 2, width - side * 2 - tail - avatarGutter));
            }
            bounds.Clear();
            textLayouts.Clear();
            items.Clear();
            var next = new Dictionary<ChatRecord, Measure>();
            int y = Dp(10);
            DateTime day = DateTime.MinValue;
            for (int i = 0; i < records.Count; i++)
            {
                ChatRecord r = records[i];
                var item = new Item();
                DateTime local = ChatRecord.LocalTime(r.Time);
                if (local != DateTime.MinValue && local.Date != day)
                {
                    item.DateLabel = DateLabel(local);
                    day = local.Date;
                    if (i > 0) y += Dp(10);
                    Size pill = PillSize(item.DateLabel, Theme.Small);
                    item.DateBounds = new Rectangle((width - pill.Width) / 2, y, pill.Width, pill.Height);
                    y += pill.Height + Dp(10);
                }
                else
                {
                    y += i > 0 && Continues(records[i - 1], r) ? Dp(3) : Dp(10);
                }
                item.First = i == 0 || item.DateLabel != null || !Continues(records[i - 1], r);
                Measure m;
                if (!resizing || !measures.TryGetValue(r, out m))
                {
                    m = MeasureRecord(r, maxBubble);
                }
                else if (arrangedBubbleWidth != maxBubble)
                {
                    // 仅尺寸变化时，普通消息的正文、时间和引用高度不变。文件与媒体仍需按实际宽度测量。
                    if (m.Layout == null || m.Media.Length != 0) m = MeasureRecord(r, maxBubble);
                    else ResizeText(m, maxBubble);
                }
                next[r] = m;
                item.M = m;
                int rowHeight = Math.Max(m.Height, avatarGutter > 0 ? AvatarSize : 0);
                int bubbleX = r.Outgoing
                    ? width - side - tail - avatarGutter - m.Width
                    : side + tail + avatarGutter;
                bounds.Add(new Rectangle(bubbleX, y + rowHeight - m.Height, m.Width, m.Height));
                textLayouts.Add(m.Layout);
                items.Add(item);
                y += rowHeight;
            }
            for (int i = 0; i < items.Count; i++)
            {
                items[i].Last = i == items.Count - 1 || !items[i + 1].First;
            }
            if (textSelectionRecord != null)
            {
                Measure selectedMeasure;
                if (!next.TryGetValue(textSelectionRecord, out selectedMeasure) ||
                    selectedMeasure.Layout == null ||
                    selectedMeasure.Layout.SourceText.Length == 0)
                {
                    ClearTextSelection();
                }
                else
                {
                    int maxLen = selectedMeasure.Layout.SourceText.Length;
                    textSelectionAnchor = Math.Max(0, Math.Min(maxLen, textSelectionAnchor));
                    textSelectionActive = Math.Max(0, Math.Min(maxLen, textSelectionActive));
                }
            }
            measures = next;
            arrangedBubbleWidth = maxBubble;
            if (preparations.Length > 0)
            {
                int right = width - side - tail - avatarGutter;
                int bubbleWidth = Math.Min(Math.Min(maxBubble, Dp(292)), Math.Max(Dp(84), right - Dp(48)));
                firstPreparation = new Rectangle(right - bubbleWidth, y + Dp(8), bubbleWidth,
                    PreparationHeight(preparations[0], bubbleWidth));
                foreach (Preparation entry in preparations) y += PreparationHeight(entry, bubbleWidth) + Dp(8);
            }
            y += Dp(14);
            // 内容不足一屏时贴底显示，与聊天输入区相邻。
            int pad = Math.Max(0, ClientSize.Height - y);
            if (preparations.Length > 0) firstPreparation.Offset(0, pad);
            if (pad > 0)
            {
                for (int i = 0; i < bounds.Count; i++)
                {
                    Rectangle r = bounds[i];
                    r.Offset(0, pad);
                    bounds[i] = r;
                    if (items[i].DateLabel != null)
                    {
                        Rectangle d = items[i].DateBounds;
                        d.Offset(0, pad);
                        items[i].DateBounds = d;
                    }
                }
            }
            AutoScrollMinSize = new Size(0, y + pad);
            UpdateJump();
        }

        private void ResizeText(Measure m, int maxBubble)
        {
            int textMax = Math.Max(Dp(40), maxBubble - PadX * 2);
            if (textMax == m.TextMax) return;
            if (textMax > m.TextMax || m.Layout.Width > textMax)
            {
                m.Layout = m.Layout.Reflow(textMax);
                m.Height += m.Layout.Height - m.TextSize.Height;
                m.TextSize = new Size(m.Layout.Width, m.Layout.Height);
            }
            m.Key = null;
            m.TextMax = textMax;
            int content = Math.Max(m.TextSize.Width, m.StampWidth);
            if (m.ReplyHeight > 0) content = Math.Max(content, Dp(220));
            m.ContentWidth = Math.Min(Math.Max(content, Dp(24)), textMax);
            m.Width = m.ContentWidth + PadX * 2;
        }

        // 尾角与主体使用同一轮廓，选中描边不会在接缝处穿过气泡。
    }
}
