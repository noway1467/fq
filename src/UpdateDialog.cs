using System;
using System.Collections.Generic;
using System.Drawing;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed partial class UpdateDialog : ModernWindow
    {
        private static readonly Font HeadingFont = Theme.UiFont(8.5F, FontStyle.Bold);
        internal readonly string NotesText;
        internal readonly NotesScrollView NotesView;

        internal UpdateDialog(string title, string summary, string notes, string confirmText, bool withCancel)
        {
            NotesText = UpdateChecker.NormalizeNotes(notes);
            bool hasNotes = NotesText.Length > 0;
            int width = hasNotes ? 520 : 420;
            Text = title;
            ResizeWindow = false;
            StartPosition = FormStartPosition.CenterParent;

            List<NoteEntry> entries = hasNotes ? ParseEntries(NotesText) : null;
            int notesHeight = 0;
            if (hasNotes)
            {
                // 用初始卡片宽度估算窗口高度；实际滚动范围由日志控件统一测量。
                int measured = NotesScrollView.MeasureContentHeight(entries, width - 44 - 24 - 16);
                notesHeight = Math.Max(72, Math.Min(316, measured + 4));
            }
            int cardHeight = hasNotes ? notesHeight + 48 : 0;
            int summaryHeight = 28;
            int clientHeight = hasNotes
                ? Math.Min(520, 128 + summaryHeight + 10 + cardHeight)
                : 158;
            ClientSize = new Size(width, clientHeight);
            MinimumSize = new Size(340, 150);

            Panel body = DialogLayout.Body(this);
            Label subtitle = Theme.Label(summary, Theme.Body, hasNotes && withCancel ? Theme.Muted : Theme.Ink);
            subtitle.UseMnemonic = false;
            subtitle.AccessibleName = I18n.T("当前版本信息");
            subtitle.Dock = DockStyle.Top;
            subtitle.Height = summaryHeight;
            subtitle.TextAlign = ContentAlignment.MiddleLeft;

            if (hasNotes)
            {
                var card = new RoundedPanel
                {
                    Dock = DockStyle.Fill,
                    Fill = Theme.Ice,
                    Border = Theme.OutlineVariant,
                    Radius = 12,
                    Padding = new Padding(16, 12, 6, 12)
                };
                Label heading = Theme.Label(I18n.T("更新日志"), HeadingFont, Theme.Muted);
                heading.Dock = DockStyle.Top;
                heading.Height = 24;
                heading.TextAlign = ContentAlignment.TopLeft;

                NotesView = new NotesScrollView(entries, NotesText)
                {
                    Dock = DockStyle.Fill,
                    BackColor = Theme.Ice,
                    AccessibleName = I18n.T("更新日志内容")
                };
                card.Controls.Add(NotesView);
                card.Controls.Add(heading);

                var spacer = new Panel { Dock = DockStyle.Top, Height = 8, BackColor = Theme.Surface };
                body.Controls.Add(card);
                body.Controls.Add(spacer);
                body.Controls.Add(subtitle);
            }
            else
            {
                subtitle.Dock = DockStyle.Fill;
                subtitle.TextAlign = ContentAlignment.MiddleLeft;
                body.Controls.Add(subtitle);
            }

            Button done = Theme.Button(confirmText, delegate { DialogResult = DialogResult.OK; }, true);
            Button cancel = withCancel
                ? Theme.Button(I18n.T("取消"), delegate { DialogResult = DialogResult.Cancel; }, false)
                : null;
            DialogLayout.Actions(this, done, cancel);
            Shown += delegate
            {
                if (NotesView != null) NotesView.RevealScrollbar();
                (cancel ?? done).Focus();
            };
        }

        internal sealed class NoteEntry
        {
            internal bool IsBullet;
            internal string Title;
            internal string Body;
        }

        internal static List<NoteEntry> ParseEntries(string notes)
        {
            var result = new List<NoteEntry>();
            foreach (string raw in (notes ?? "").Split('\n'))
            {
                string line = raw.Trim();
                if (line.Length == 0) continue;
                if (line.StartsWith("• ", StringComparison.Ordinal))
                {
                    string content = line.Substring(2).Trim();
                    int colon = FindTitleSeparator(content);
                    if (colon > 0)
                    {
                        result.Add(new NoteEntry
                        {
                            IsBullet = true,
                            Title = content.Substring(0, colon).Trim(),
                            Body = content.Substring(colon + 1).Trim()
                        });
                    }
                    else
                    {
                        result.Add(new NoteEntry { IsBullet = true, Title = "", Body = content });
                    }
                }
                else
                {
                    result.Add(new NoteEntry { IsBullet = false, Title = "", Body = line });
                }
            }
            return result;
        }

        private static int FindTitleSeparator(string text)
        {
            int limit = Math.Min(text.Length - 1, 28);
            for (int index = 1; index < limit; index++)
            {
                char ch = text[index];
                if (ch == '：') return index;
                if (ch == ':' && index + 1 < text.Length && text[index + 1] == ' ') return index;
            }
            return -1;
        }

    }
}
