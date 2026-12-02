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

        internal MessageActionPopup(IList<ActionItem> actions, float scale)
        {
            this.scale = scale;
            AutoSize=false; LayoutStyle=ToolStripLayoutStyle.Table;
            Padding=new Padding(Dp(8),Dp(16),Dp(8),Dp(8));
            BackColor=Theme.SurfaceContainerHigh; ForeColor=Theme.Ink; Font=Theme.Body;
            AccessibleName="消息悬浮菜单"; AccessibleRole=AccessibleRole.MenuPopup;
            DropShadowEnabled=true; Renderer=new PopupRenderer(this);
            int columns=actions.Count>6?4:3, rows=(actions.Count+columns-1)/columns;
            int cellWidth=Dp(82), cellHeight=Dp(72);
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
                    Theme.Glyph(graphics,action.Glyph,new Rectangle(Point.Empty,image.Size),action.Enabled?action.Danger?Theme.Danger:Theme.Ink:Theme.Muted);
                var button=new ToolStripButton(action.Text) {
                    AutoSize=false, Size=new Size(cellWidth,cellHeight), Margin=Padding.Empty,
                    Padding=new Padding(Dp(4),Dp(8),Dp(4),Dp(6)), Image=image,
                    ImageScaling=ToolStripItemImageScaling.None, TextImageRelation=TextImageRelation.ImageAboveText,
                    ImageAlign=ContentAlignment.MiddleCenter, TextAlign=ContentAlignment.MiddleCenter,
                    AccessibleName=action.Text, Enabled=action.Enabled,
                    ForeColor=action.Danger?Theme.Danger:Theme.Ink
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
            int gap=Dp(20), inset=Dp(8);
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
        protected override bool ProcessCmdKey(ref Message message, Keys keyData)
        {
            if(keyData==(Keys.Control|Keys.C)) {
                foreach(ToolStripItem item in Items)if(item.Text=="复制"&&item.Enabled){item.PerformClick();return true;}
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
                using(GraphicsPath path=popup.SurfacePath())using(SolidBrush brush=new SolidBrush(Theme.SurfaceContainerHigh))args.Graphics.FillPath(brush,path);
            }
            protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs args)
            {
                using(GraphicsPath path=popup.SurfacePath())using(Pen pen=new Pen(Theme.OutlineVariant))args.Graphics.DrawPath(pen,path);
            }
            protected override void OnRenderButtonBackground(ToolStripItemRenderEventArgs args)
            {
                if(!args.Item.Selected&&!args.Item.Pressed)return;
                var bounds=new Rectangle(Point.Empty,args.Item.Size);bounds.Inflate(-popup.Dp(3),-popup.Dp(3));
                using(GraphicsPath path=Theme.Rounded(bounds,popup.Dp(8)))using(SolidBrush brush=new SolidBrush(Theme.Hover))args.Graphics.FillPath(brush,path);
            }
            protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs args)
            {
                args.TextColor=args.Item.Enabled?args.Item.ForeColor:Theme.Muted;
                base.OnRenderItemText(args);
            }
        }
    }
}
