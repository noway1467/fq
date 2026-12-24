using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class MessageActionPopup : ToolStripDropDown
    {
        internal sealed class ActionItem
        {
            internal string Text, Glyph;
            internal Action Invoke;
            internal bool Enabled = true, Danger = false;
        }
        private readonly float scale;
        private bool arrowAbove = true;
        private int arrowX;
        private static readonly Color MenuSurface=Color.FromArgb(56,58,61), MenuInk=Color.FromArgb(245,245,245), MenuMuted=Color.FromArgb(166,169,174), MenuDanger=Color.FromArgb(255,153,158);

        internal MessageActionPopup(IList<ActionItem> actions, float scale)
        {
            this.scale = scale;
            AutoSize=false; LayoutStyle=ToolStripLayoutStyle.Table;
            Padding=new Padding(Dp(8),Dp(16),Dp(8),Dp(8));
            BackColor=MenuSurface; ForeColor=MenuInk; Font=Theme.Body;
            AccessibleName=I18n.T("消息悬浮菜单"); AccessibleRole=AccessibleRole.MenuPopup;
            DropShadowEnabled=true; Renderer=new PopupRenderer(this);
            int columns=actions.Count>6?4:3, rows=(actions.Count+columns-1)/columns;
            int maxText=0;
            foreach(ActionItem action in actions)
            {
                int w=TextRenderer.MeasureText(action.Text??"",Font,Size.Empty,TextFormatFlags.SingleLine|TextFormatFlags.NoPrefix).Width;
                if(w>maxText)maxText=w;
            }
            int cellWidth=Math.Max(Dp(94),maxText+Dp(20)), cellHeight=Dp(58);
            Size=new Size(columns*cellWidth+Padding.Horizontal,rows*cellHeight+Padding.Vertical);
            var layout=(TableLayoutSettings)LayoutSettings;
            layout.ColumnCount=columns; layout.RowCount=rows;
            for(int index=0;index<columns;index++)layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute,cellWidth));
            for(int index=0;index<rows;index++)layout.RowStyles.Add(new RowStyle(SizeType.Absolute,cellHeight));
            SuspendLayout();
            foreach(ActionItem action in actions)
            {
                var image=new Bitmap(Dp(24),Dp(24));
                using(Graphics graphics=Graphics.FromImage(image))
                    Theme.Glyph(graphics,action.Glyph,new Rectangle(Point.Empty,image.Size),action.Enabled?action.Danger?MenuDanger:MenuInk:MenuMuted);
                var button=new ToolStripButton(action.Text) {
                    AutoSize=false, Size=new Size(cellWidth,cellHeight), Margin=Padding.Empty,
                    Padding=new Padding(Dp(4),Dp(3),Dp(4),Dp(3)), Image=image,
                    ImageScaling=ToolStripItemImageScaling.None, TextImageRelation=TextImageRelation.ImageAboveText,
                    ImageAlign=ContentAlignment.MiddleCenter, TextAlign=ContentAlignment.MiddleCenter,
                    AccessibleName=action.Text, Enabled=action.Enabled, Tag=action.Glyph,
                    ForeColor=action.Danger?MenuDanger:MenuInk
                };
                ActionItem selectedAction=action;
                button.Click+=delegate { Close(ToolStripDropDownCloseReason.ItemClicked); selectedAction.Invoke(); };
                int index=Items.Count;
                Items.Add(button);
                layout.SetColumn(button,index%columns);layout.SetRow(button,index/columns);
            }
            ResumeLayout(false);PerformLayout();
            Theme.PrepareDropDown(this);
        }
        private int Dp(int value) { return (int)Math.Round(value*scale); }
        internal void ShowNear(Control owner, Rectangle anchor)
        {
            Rectangle screen=owner.RectangleToScreen(anchor), area=Screen.FromControl(owner).WorkingArea;
            int gap=Dp(4), inset=Dp(8);
            int below=screen.Bottom+gap, above=screen.Top-Height-gap;
            arrowAbove=below+Height<=area.Bottom-inset || above<area.Top+inset;
            int y=arrowAbove?below:above;
            y=Math.Max(area.Top+inset,Math.Min(area.Bottom-Height-inset,y));
            int x=screen.Left+(screen.Width-Width)/2;
            x=Math.Max(area.Left+inset,Math.Min(area.Right-Width-inset,x));
            arrowX=Math.Max(Dp(22),Math.Min(Width-Dp(22),screen.Left+screen.Width/2-x));
            Padding=arrowAbove?new Padding(Dp(8),Dp(16),Dp(8),Dp(8)):new Padding(Dp(8),Dp(8),Dp(8),Dp(16));
            using(GraphicsPath path=SurfacePath()) {
                Region previous=Region; Region=new Region(path); if(previous!=null)previous.Dispose();
            }
            PerformLayout();
            Show(owner,owner.PointToClient(new Point(x,y)));
        }
        private GraphicsPath SurfacePath()
        {
            int arrow=Dp(8);
            var body=new Rectangle(1,arrowAbove?arrow:1,Width-2,Height-arrow-2);
            GraphicsPath path=Theme.Rounded(body,Dp(12));
            int baseY=arrowAbove?body.Top:body.Bottom;
            path.AddPolygon(new[]{new Point(arrowX-arrow,baseY),new Point(arrowX,arrowAbove?1:Height-1),new Point(arrowX+arrow,baseY)});
            return path;
        }
        internal static string PopupLabel(string zhLabel)
        {
            if (!I18n.IsEnglish || String.IsNullOrEmpty(zhLabel)) return zhLabel;
            switch (zhLabel)
            {
                case "复制": return "Copy";
                case "转发": return "Forward";
                case "引用": return "Reply";
                case "删除消息": return "Delete";
                case "删除记录": return "Del Log";
                case "删除文件": return "Del File";
                case "多选": return "Select";
                case "拒绝这批":
                case "拒绝此文件": return "Decline";
                case "取消发送": return "Cancel";
                case "全文": return "Full";
                case "文件操作": return "Files";
                default: return I18n.T(zhLabel);
            }
        }
        protected override bool ProcessCmdKey(ref Message message, Keys keyData)
        {
            if(keyData==(Keys.Control|Keys.C)) {
                foreach(ToolStripItem item in Items)if((item.Tag as string=="copy"||item.Text=="复制"||item.Text=="Copy")&&item.Enabled){item.PerformClick();return true;}
            }
            return base.ProcessCmdKey(ref message,keyData);
        }
        protected override void Dispose(bool disposing)
        {
            if(disposing)foreach(ToolStripItem item in Items){Image image=item.Image;item.Image=null;if(image!=null)image.Dispose();}
            base.Dispose(disposing);
        }
        private sealed class PopupRenderer : ToolStripProfessionalRenderer
        {
            private readonly MessageActionPopup popup;
            internal PopupRenderer(MessageActionPopup popup) { this.popup=popup; }
            protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs args)
            {
                args.Graphics.SmoothingMode=SmoothingMode.AntiAlias;
                using(GraphicsPath path=popup.SurfacePath())using(SolidBrush brush=new SolidBrush(MenuSurface))args.Graphics.FillPath(brush,path);
            }
            protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs args)
            {
                using(GraphicsPath path=popup.SurfacePath())using(Pen pen=new Pen(Color.FromArgb(80,82,86)))args.Graphics.DrawPath(pen,path);
            }
            protected override void OnRenderButtonBackground(ToolStripItemRenderEventArgs args)
            {
                if(!args.Item.Selected&&!args.Item.Pressed)return;
                var bounds=new Rectangle(Point.Empty,args.Item.Size);bounds.Inflate(-popup.Dp(3),-popup.Dp(3));
                using(GraphicsPath path=Theme.Rounded(bounds,popup.Dp(8)))using(SolidBrush brush=new SolidBrush(Color.FromArgb(80,83,88)))args.Graphics.FillPath(brush,path);
            }
            protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs args)
            {
                args.TextColor=args.Item.Enabled?args.Item.ForeColor:MenuMuted;
                base.OnRenderItemText(args);
            }
        }
    }
}
