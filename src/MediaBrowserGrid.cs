using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    internal sealed class MediaBrowserGrid : FlowLayoutPanel
    {
        private readonly Dictionary<PictureBox,string> sources=new Dictionary<PictureBox,string>();
        private readonly HashSet<PictureBox> completed=new HashSet<PictureBox>(),loading=new HashSet<PictureBox>();
        private readonly Timer refresh=new Timer{Interval=80};
        internal MediaBrowserGrid()
        {
            Dock=DockStyle.Fill;AutoScroll=true;WrapContents=true;
            refresh.Tick+=delegate{refresh.Stop();RefreshVisible();};
            Scroll+=delegate{Schedule();};SizeChanged+=delegate{Schedule();};VisibleChanged+=delegate{Schedule();};
        }
        internal void Register(PictureBox picture,string path)
        {
            picture.Tag=String.IsNullOrEmpty(path)?"尚未保存 · 点击定位":"预览加载中…";
            picture.Paint+=delegate(object sender,PaintEventArgs e){if(picture.Image==null)TextRenderer.DrawText(e.Graphics,picture.Tag as string,Theme.Small,picture.ClientRectangle,Theme.Muted,TextFormatFlags.HorizontalCenter|TextFormatFlags.VerticalCenter|TextFormatFlags.WordBreak);};
            if(!String.IsNullOrEmpty(path))sources[picture]=path;
            picture.SizeChanged += delegate
            {
                completed.Remove(picture);
                Image previous = picture.Image;
                picture.Image = null;
                if (previous != null) previous.Dispose();
                Schedule();
            };
            picture.Disposed+=delegate{sources.Remove(picture);completed.Remove(picture);loading.Remove(picture);};Schedule();
        }
        private void Schedule(){if(!IsDisposed){refresh.Stop();refresh.Start();}}
        private bool InViewport(PictureBox picture){return !picture.IsDisposed&&picture.Parent!=null&&Visible&&ClientRectangle.IntersectsWith(picture.Parent.Bounds);}
        private void RefreshVisible()
        {
            foreach(PictureBox picture in completed.Where(p=>!InViewport(p)).ToArray()) {
                completed.Remove(picture);Image previous=picture.Image;picture.Image=null;if(previous!=null)previous.Dispose();
            }
            foreach(var entry in sources.ToArray()) {
                if(loading.Count>=2||loading.Count+completed.Count>=24)break;
                if(!InViewport(entry.Key)||completed.Contains(entry.Key)||loading.Contains(entry.Key))continue;
                loading.Add(entry.Key);Load(entry.Key,entry.Value);
            }
        }
        private async void Load(PictureBox picture,string path)
        {
            Size size = picture.ClientSize;
            Bitmap bitmap = await Task.Run(() => MediaPreview.Thumbnail(path, size.Width, size.Height));
            loading.Remove(picture);
            if (IsDisposed || !InViewport(picture) || !sources.ContainsKey(picture) || picture.ClientSize != size)
            {
                if (bitmap != null) bitmap.Dispose();
            }
            else
            {
                picture.Image = bitmap;
                picture.Tag = bitmap == null ? "预览不可用 · 点击定位" : "";
                completed.Add(picture);
                picture.Invalidate();
            }
            if (!IsDisposed) Schedule();
        }
        protected override void Dispose(bool disposing){if(disposing)refresh.Dispose();base.Dispose(disposing);}
    }
}
