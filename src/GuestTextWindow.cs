using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class GuestTextWindow : ModernWindow
    {
        internal sealed class Item
        {
            internal GuestTransfer.TextEntry Entry;
            internal bool Published;
        }

        internal sealed class TextHistory : SmoothScrollView
        {
            internal readonly List<Item> Items=new List<Item>();
            private readonly List<Rectangle> rows=new List<Rectangle>();
            private int selectedIndex=-1;
            internal event Action SelectionChanged;
            internal event Action CopyRequested;
            internal Item SelectedItem { get { return selectedIndex<0?null:Items[selectedIndex]; } }
            internal int SelectedIndex
            {
                get { return selectedIndex; }
                set {
                    int next=Math.Max(-1,Math.Min(value,Items.Count-1));
                    if(next==selectedIndex)return;
                    selectedIndex=next;Invalidate();if(SelectionChanged!=null)SelectionChanged();
                }
            }
            internal TextHistory()
            {
                AccessibleName = I18n.T("会话文本列表");
                AccessibleRole = AccessibleRole.List;
                TabStop = true;
            }
            private const TextFormatFlags BodyFlags=TextFormatFlags.WordBreak|TextFormatFlags.TextBoxControl|TextFormatFlags.NoPrefix|TextFormatFlags.NoPadding;
            private readonly List<Rectangle> stamps=new List<Rectangle>();
            private readonly List<bool> firsts=new List<bool>(),lasts=new List<bool>();
            private static string DisplayText(Item item)
            {
                return MessageText.NormalizeLineBreaks(item.Entry.Text).Replace("\0","␀");
            }
            // 同一方 3 分钟内的连续文本归为一组：组首标出发送方与时间，组尾画出尾角，与主聊天气泡同一轮廓。
            private static bool Joined(Item previous,Item next)
            {
                return previous!=null&&previous.Published==next.Published&&Math.Abs((next.Entry.Time-previous.Entry.Time).TotalMinutes)<3;
            }
            private static string Stamp(Item item) { return I18n.T(item.Published?"我":"访客")+" · "+item.Entry.Time.ToString("HH:mm"); }
            internal bool AtLatest { get { return -AutoScrollPosition.Y>=MaxScroll-Dp(24); } }
            internal void ScrollToLatest() { SmoothTo(MaxScroll); }
            // 双方队列各自编号；按会话内先后合并成一条对话。偶发跨队列迟到的条目插回原位，选中项不变；
            // 原本停在最新处才跟随新文本，正在翻看旧文本时不抢位置。
            internal void Merge(IEnumerable<Item> added)
            {
                Item selected=SelectedItem;bool follow=AtLatest;
                List<Item> ordered=Items.Concat(added).OrderBy(item=>item.Entry.Order).ToList();
                Items.Clear();Items.AddRange(ordered);
                if(selected!=null)selectedIndex=Items.IndexOf(selected);
                Rebuild();
                if(follow)ScrollToLatest();
            }
            internal void Rebuild()
            {
                if(!IsHandleCreated||ClientSize.Width<40)return;
                rows.Clear();stamps.Clear();firsts.Clear();lasts.Clear();
                using(Graphics g=CreateGraphics()) {
                    float scale=g.DpiX/96F;
                    Func<double,int> dp=value=>(int)Math.Round(value*scale);
                    // 右侧留出覆盖滚动条的位置；气泡最宽占可用宽度约 78%，对侧留白区分双方。
                    int tail=dp(7),padX=dp(12),padY=dp(8),edge=dp(4),gutter=dp(12);
                    int lane=Math.Max(dp(80),ClientSize.Width-edge-gutter);
                    int textMax=Math.Max(dp(24),(int)Math.Round(lane*.78)-tail-padX*2);
                    int top=dp(6);
                    for(int index=0;index<Items.Count;index++) {
                        Item item=Items[index];
                        bool first=!Joined(index>0?Items[index-1]:null,item),last=index==Items.Count-1||!Joined(item,Items[index+1]);
                        if(index>0)top+=first?dp(14):dp(3);
                        Rectangle stamp=Rectangle.Empty;
                        if(first){stamp=new Rectangle(edge+tail+dp(4),top,Math.Max(dp(20),lane-tail*2-dp(8)),Theme.Small.Height);top+=Theme.Small.Height+dp(4);}
                        Size text=TextRenderer.MeasureText(g,DisplayText(item),Theme.Body,new Size(textMax,100000),BodyFlags);
                        int width=Math.Max(dp(40),Math.Min(textMax,text.Width)+padX*2),height=Math.Max(Theme.Body.Height,text.Height)+padY*2;
                        rows.Add(new Rectangle(item.Published?edge+lane-tail-width:edge+tail,top,width,height));
                        stamps.Add(stamp);firsts.Add(first);lasts.Add(last);top+=height;
                    }
                    AutoScrollMinSize=new Size(ClientSize.Width,Items.Count==0?0:top+dp(8));
                }
                Invalidate();
            }
            internal void Clear()
            {
                Items.Clear();rows.Clear();stamps.Clear();firsts.Clear();lasts.Clear();SelectedIndex=-1;AutoScrollMinSize=Size.Empty;AutoScrollPosition=Point.Empty;Invalidate();
            }
            internal void ShowSelection()
            {
                if(selectedIndex<0||selectedIndex>=rows.Count)return;
                Rectangle row=rows[selectedIndex];if(!stamps[selectedIndex].IsEmpty)row=Rectangle.Union(row,stamps[selectedIndex]);
                int top=-AutoScrollPosition.Y;
                if(row.Top<top)AutoScrollPosition=new Point(0,row.Top);
                else if(row.Bottom>top+Height)AutoScrollPosition=new Point(0,Math.Max(row.Top,row.Bottom-Height));
            }
            protected override void OnHandleCreated(EventArgs e) { base.OnHandleCreated(e);Rebuild(); }
            protected override void OnResize(EventArgs e) { base.OnResize(e);Rebuild(); }
            protected override void OnPaint(PaintEventArgs e)
            {
                Graphics g=e.Graphics;g.Clear(BackColor);g.SmoothingMode=SmoothingMode.AntiAlias;
                if(Items.Count==0) {
                    TextRenderer.DrawText(g,I18n.T("还没有文本\n访客发来的显示在左侧，你发布的显示在右侧"),Theme.Body,Rectangle.Inflate(ClientRectangle,-Dp(16),0),Theme.Muted,TextFormatFlags.HorizontalCenter|TextFormatFlags.VerticalCenter|TextFormatFlags.WordBreak|TextFormatFlags.NoPrefix);
                    return;
                }
                float scale=g.DpiX/96F,big=Theme.BubbleRadius*scale,small=6*scale,tail=7*scale;
                int padX=(int)Math.Round(12*scale),padY=(int)Math.Round(8*scale);
                for(int index=0;index<rows.Count;index++) {
                    Rectangle body=rows[index];body.Offset(0,-ScrollOffset);
                    Rectangle stamp=stamps[index];if(!stamp.IsEmpty)stamp.Offset(0,-ScrollOffset);
                    if(body.Bottom<0||(stamp.IsEmpty?body.Top:stamp.Top)>Height)continue;
                    Item item=Items[index];bool mine=item.Published;
                    if(!stamp.IsEmpty)TextRenderer.DrawText(g,Stamp(item),Theme.Small,stamp,Theme.Muted,TextFormatFlags.NoPrefix|TextFormatFlags.NoPadding|TextFormatFlags.SingleLine|TextFormatFlags.EndEllipsis|(mine?TextFormatFlags.Right:TextFormatFlags.Left));
                    // 访客在左、本机发布在右；配色沿用主聊天的发出气泡，收到的一侧用浅灰面与白底区分。
                    using(GraphicsPath path=BubbleHistory.BubbleShape(body,big,firsts[index]?big:small,small,lasts[index]?tail:0,mine)) {
                        using(var brush=new SolidBrush(mine?Theme.Outgoing:Theme.SurfaceContainerHigh))g.FillPath(brush,path);
                        if(index==selectedIndex)using(var pen=new Pen(Theme.Blue,Math.Max(1.5F,1.5F*scale)))g.DrawPath(pen,path);
                    }
                    Rectangle text=Rectangle.FromLTRB(body.Left+padX,body.Top+padY,body.Right-padX,body.Bottom-padY);
                    TextRenderer.DrawText(g,DisplayText(item),Theme.Body,text,Theme.Ink,BodyFlags);
                }
                DrawScrollbar(g);
            }
            protected override void OnMouseDown(MouseEventArgs e)
            {
                if(ScrollbarMouseDown(e))return;
                Focus();Point point=new Point(e.X,e.Y+ScrollOffset);
                for(int index=0;index<rows.Count;index++)if(rows[index].Contains(point)){SelectedIndex=index;break;}
                base.OnMouseDown(e);
            }
            protected override void OnMouseMove(MouseEventArgs e) { ScrollbarMouseMove(e);base.OnMouseMove(e); }
            protected override void OnMouseUp(MouseEventArgs e) { ScrollbarMouseUp(e);base.OnMouseUp(e); }
            protected override void OnKeyDown(KeyEventArgs e)
            {
                if(e.Control&&e.KeyCode==Keys.C){if(CopyRequested!=null)CopyRequested();e.Handled=true;}
                else if(e.KeyCode==Keys.Up){SelectedIndex=Math.Max(0,selectedIndex-1);ShowSelection();e.Handled=true;}
                else if(e.KeyCode==Keys.Down){SelectedIndex=Math.Min(Items.Count-1,selectedIndex+1);ShowSelection();e.Handled=true;}
                else if(e.KeyCode==Keys.Home){SelectedIndex=Items.Count==0?-1:0;ShowSelection();e.Handled=true;}
                else if(e.KeyCode==Keys.End){SelectedIndex=Items.Count-1;ShowSelection();e.Handled=true;}
                base.OnKeyDown(e);
            }
        }

        private readonly GuestTransfer session;
        private readonly Func<bool> current;
        private readonly Panel body=new Panel{Dock=DockStyle.Fill};
        private readonly Label summary=Theme.Label(I18n.Tf("收到 {0} / 64 条 · 已发布 {1} / 64 条", 0, 0),Theme.Section,Theme.Ink);
        private readonly Label privacy=Theme.Label(I18n.T("仅本次会话 · 结束自动清空"),Theme.Small,Theme.Muted);
        private readonly RoundedPanel historyShell=new RoundedPanel{Radius=12,Border=Color.Empty};
        private readonly TextHistory history=new TextHistory();
        private readonly RoundedPanel composer=new RoundedPanel{Radius=12,Border=Color.Empty};
        private readonly Label draftLabel=Theme.Label(I18n.T("发布给访客"),Theme.Section,Theme.Ink);
        private readonly Label textSize=Theme.Label(I18n.Tf("{0} / 4096 UTF-8 字节", 0),Theme.Small,Theme.Muted);
        private readonly RoundedPanel inputShell=new RoundedPanel{Radius=8,Border=Color.Empty};
        private readonly ChatEditor draft=new ChatEditor{BorderStyle=BorderStyle.None,ScrollBars=RichTextBoxScrollBars.None,DetectUrls=false,MaxLength=4096,Placeholder=I18n.T("输入或手动粘贴文本…"),AccessibleName=I18n.T("发送给访客的纯文本")};
        private readonly Label status = Theme.Label("", Theme.Small, Theme.Muted);
        private string statusMessage = "点击气泡选中后可复制";
        private readonly Button send,copy;
        private readonly Timer timer=new Timer{Interval=250};
        private readonly ToolTip tips=new ToolTip();
        private int receivedCount,publishedCount;
        private bool statusError;

        internal GuestTextWindow(GuestTransfer session,Func<bool> current)
        {
            this.session=session;this.current=current;
            ClientSize = new Size(560, 620);
            MinimumSize = new Size(440, 480);
            UseSecondaryChrome();
            privacy.AutoEllipsis=true;status.AutoEllipsis=true;status.TextAlign=ContentAlignment.MiddleLeft;textSize.TextAlign=ContentAlignment.MiddleRight;
            historyShell.Controls.Add(history);composer.Controls.Add(draftLabel);composer.Controls.Add(textSize);composer.Controls.Add(inputShell);
            draft.Dock=DockStyle.Fill;draft.Font=Theme.Body;inputShell.Controls.Add(draft);
            inputShell.MouseDown+=delegate{draft.Focus();};inputShell.MouseWheel+=(sender,e)=>draft.ScrollByWheel(e.Delta);
            Theme.AttachEditMenu(draft);
            draft.Enter+=delegate{inputShell.Border=Theme.Blue;inputShell.Invalidate();};
            draft.Leave+=delegate{inputShell.Border=Color.Empty;inputShell.Invalidate();};
            draft.TextChanged += delegate { UpdateTextSize(); };
            draft.KeyDown += delegate(object sender, KeyEventArgs e)
            {
                if (draft.IsComposing) return;
                if (e.KeyCode == Keys.Enter)
                {
                    e.SuppressKeyPress = true;
                    if (e.Shift && !e.Control)
                    {
                        if (!draft.ReadOnly) draft.SelectedText = "\n";
                    }
                    else
                    {
                        Publish();
                    }
                }
            };
            send=Theme.Button(I18n.T("发布给访客"),delegate{Publish();},true);
            copy=Theme.Button(I18n.T("复制文本"),delegate{Copy();},false);copy.Enabled=false;
            ((RoundedButton)copy).Glyph="copy";((RoundedButton)copy).ShowLabel=true;
            history.SelectionChanged+=delegate{copy.Enabled=history.SelectedItem!=null;};history.CopyRequested+=Copy;
            body.Controls.Add(summary);body.Controls.Add(privacy);body.Controls.Add(historyShell);body.Controls.Add(composer);body.Controls.Add(status);body.Controls.Add(copy);body.Controls.Add(send);Surface.Controls.Add(body);
            body.SizeChanged+=delegate{Relayout();};DpiChangedAfterParent+=delegate{Relayout();};
            Theme.Changed+=ApplyColors;session.TextEnded+=SessionEnded;
            timer.Tick += delegate { RefreshTexts(); };
            timer.Start();
            Load += delegate
            {
                Relayout();
                RefreshTexts();
            };
            ApplyColors();
            ApplyLanguage();
        }

        private void UpdateTextSize()
        {
            textSize.Text = I18n.Tf("{0} / 4096 UTF-8 字节", Encoding.UTF8.GetByteCount(draft.Text));
        }

        internal void ApplyLanguage()
        {
            Text = I18n.T("文本互传");
            privacy.Text = I18n.T("仅本次会话 · 结束自动清空");
            history.AccessibleName = I18n.T("会话文本列表");
            draftLabel.Text = send.Text = I18n.T("发布给访客");
            draft.AccessibleName = I18n.T("发送给访客的纯文本");
            draft.Placeholder = I18n.T("输入或手动粘贴文本…");
            draft.Invalidate();
            copy.Text = I18n.T("复制文本");
            tips.SetToolTip(send, I18n.T("Enter 发送，Shift+Enter 换行"));
            summary.Text = I18n.Tf("收到 {0} / 64 条 · 已发布 {1} / 64 条", receivedCount, publishedCount);
            UpdateTextSize();
            SetStatus(statusMessage, statusError);
            Relayout();
        }

        private void SetStatus(string message, bool error)
        {
            statusMessage = message;
            statusError = error;
            status.Text = I18n.Dynamic(message);
            status.ForeColor = error ? Theme.Danger : Theme.Muted;
            tips.SetToolTip(status, status.Text);
        }
        private void Relayout()
        {
            if(IsDisposed||body.ClientSize.Width<100||body.ClientSize.Height<100)return;
            float scale;using(Graphics g=CreateGraphics())scale=g.DpiX/96F;
            int pad=(int)Math.Round(16*scale),gap=(int)Math.Round(10*scale),width=body.Width-pad*2;
            int heading=(int)Math.Round(22*scale),privacyHeight=(int)Math.Round(20*scale);
            summary.Bounds=new Rectangle(pad,pad,width,heading);privacy.Bounds=new Rectangle(pad,summary.Bottom,width,privacyHeight);
            int buttonHeight=(int)Math.Round(36*scale),buttonGap=(int)Math.Round(10*scale);
            using(Graphics g=CreateGraphics()) {
                int sendWidth=Math.Max((int)Math.Round(116*scale),TextRenderer.MeasureText(g,send.Text,send.Font,Size.Empty,TextFormatFlags.NoPadding|TextFormatFlags.NoPrefix).Width+(int)Math.Round(28*scale));
                int copyWidth=Math.Max((int)Math.Round(116*scale),TextRenderer.MeasureText(g,copy.Text,copy.Font,Size.Empty,TextFormatFlags.NoPadding|TextFormatFlags.NoPrefix).Width+(int)Math.Round(48*scale));
                send.Bounds=new Rectangle(body.Width-pad-sendWidth,body.Height-pad-buttonHeight,sendWidth,buttonHeight);
                copy.Bounds=new Rectangle(send.Left-buttonGap-copyWidth,send.Top,copyWidth,buttonHeight);
            }
            // 状态提示与按钮同排单行显示，省出的高度留给对话区；过长时省略，完整内容见悬停提示。
            int statusHeight=Theme.Small.Height+(int)Math.Round(4*scale);
            status.Bounds=new Rectangle(pad,send.Top+(buttonHeight-statusHeight)/2,Math.Max(40,copy.Left-buttonGap-pad),statusHeight);
            int composerHeight=Math.Max((int)Math.Round(100*scale),Math.Min((int)Math.Round(140*scale),(int)Math.Round(body.Height*.26)));
            composer.Bounds=new Rectangle(pad,send.Top-gap-composerHeight,width,composerHeight);
            historyShell.Bounds=new Rectangle(pad,privacy.Bottom+gap,width,Math.Max(60,composer.Top-gap-privacy.Bottom-gap));
            int inner=(int)Math.Round(12*scale),rim=(int)Math.Round(6*scale);
            history.Bounds=new Rectangle(rim,rim,Math.Max(20,historyShell.Width-rim*2),Math.Max(20,historyShell.Height-rim*2));
            draftLabel.Bounds=new Rectangle(inner,inner,Math.Max(80,composer.Width/2-inner),heading);
            textSize.Bounds=new Rectangle(composer.Width/2,inner,Math.Max(80,composer.Width/2-inner),heading);
            inputShell.Padding=new Padding(inner,(int)Math.Round(8*scale),inner,(int)Math.Round(8*scale));
            inputShell.Bounds=new Rectangle(inner,draftLabel.Bottom+(int)Math.Round(6*scale),composer.Width-inner*2,Math.Max(34,composer.Height-draftLabel.Bottom-(int)Math.Round(6*scale)-inner));
            history.Rebuild();
        }
        private void RefreshTexts()
        {
            if(IsDisposed)return;
            if(!current()){ClearAndClose();return;}
            GuestTransfer.TextEntry[] received=session.Texts(false),published=session.Texts(true);
            if(received.Length!=receivedCount||published.Length!=publishedCount) {
                var added=new List<Item>();
                foreach(var entry in received.Skip(receivedCount))added.Add(new Item{Entry=entry});
                foreach(var entry in published.Skip(publishedCount))added.Add(new Item{Entry=entry,Published=true});
                history.Merge(added);receivedCount=received.Length;publishedCount=published.Length;
                if(history.SelectedIndex<0&&history.Items.Count>0)history.SelectedIndex=0;
            }
            summary.Text=I18n.Tf("收到 {0} / 64 条 · 已发布 {1} / 64 条", receivedCount, publishedCount);
        }
        private void Publish()
        {
            if(!current()){ClearAndClose();return;}
            if(draft.IsComposing)return;
            try
            {
                session.PublishText(draft.Text);
                draft.Clear();
                SetStatus("已发布给本次会话的访客", false);
                RefreshTexts();
                history.SelectedIndex = history.Items.FindLastIndex(item => item.Published);
                history.ScrollToLatest();
                draft.Focus();
            }
            catch (ToolsHttp.HttpError error) { SetStatus(error.Message, true); }
        }
        private void Copy()
        {
            if(!current()){ClearAndClose();return;}
            Item item=history.SelectedItem;if(item==null)return;
            try
            {
                Clipboard.SetText(item.Entry.Text);
                SetStatus("已复制选中文本", false);
            }
            catch (ExternalException) { SetStatus("剪贴板正被占用，请稍后重试复制", true); }
        }
        private void SessionEnded()
        {
            if(IsDisposed||Disposing)return;
            if(InvokeRequired){if(IsHandleCreated)try{BeginInvoke((Action)ClearAndClose);}catch(InvalidOperationException){if(!IsDisposed&&!Disposing)throw;}return;}
            ClearAndClose();
        }
        internal void ClearAndClose()
        {
            if(IsDisposed)return;
            timer.Stop();history.Clear();draft.Clear();summary.Text=I18n.T("会话已结束");status.Text="";Close();
        }
        private void ApplyColors()
        {
            if(IsDisposed)return;
            body.BackColor=Surface.BackColor=summary.BackColor=privacy.BackColor=status.BackColor=Theme.Canvas;
            summary.ForeColor=Theme.Ink;privacy.ForeColor=Theme.Muted;status.ForeColor=statusError?Theme.Danger:Theme.Muted;
            historyShell.BackColor=composer.BackColor=Theme.Canvas;historyShell.Fill=composer.Fill=Theme.Surface;history.BackColor=Theme.Surface;
            draftLabel.BackColor=textSize.BackColor=inputShell.BackColor=Theme.Surface;draftLabel.ForeColor=Theme.Ink;textSize.ForeColor=Theme.Muted;
            inputShell.Fill=draft.BackColor=Theme.Ice;draft.ForeColor=Theme.Ink;
            send.BackColor=Theme.Blue;send.ForeColor=Color.White;copy.BackColor=Theme.Surface;copy.ForeColor=Theme.Ink;
            ((RoundedButton)send).Radius=((RoundedButton)copy).Radius=8;
            ((RoundedButton)copy).Border=Color.Empty;((RoundedButton)copy).HoverBack=Theme.Hover;((RoundedButton)copy).HoverFore=Theme.Ink;
            history.Invalidate();historyShell.Invalidate();composer.Invalidate();inputShell.Invalidate();
        }
        protected override void Dispose(bool disposing)
        {
            if(disposing&&!IsDisposed){session.TextEnded-=SessionEnded;Theme.Changed-=ApplyColors;timer.Stop();timer.Dispose();tips.Dispose();history.Clear();draft.Clear();}
            base.Dispose(disposing);
        }
    }
}
