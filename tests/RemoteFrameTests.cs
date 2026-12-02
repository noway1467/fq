using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;

namespace FeiqLight.Tests
{
    internal static class RemoteFrameTests
    {
        [DllImport("user32.dll")] private static extern uint GetGuiResources(IntPtr process, uint flags);
        private static void Check(bool value,string message){if(!value)throw new Exception(message);}
        private static uint Sequence(byte[] bytes){return ((uint)bytes[8]<<24)|((uint)bytes[9]<<16)|((uint)bytes[10]<<8)|bytes[11];}
        private static object Field(object target,string name){return target.GetType().GetField(name,BindingFlags.Instance|BindingFlags.NonPublic).GetValue(target);}
        private static Bitmap White(int width,int height){var bitmap=new Bitmap(width,height,PixelFormat.Format32bppRgb);using(Graphics graphics=Graphics.FromImage(bitmap))graphics.Clear(Color.White);return bitmap;}
        private static void Fill(Bitmap bitmap,Rectangle rectangle,Color color){using(Graphics graphics=Graphics.FromImage(bitmap))using(var brush=new SolidBrush(color))graphics.FillRectangle(brush,rectangle);}
        private static void Contract(string directory)
        {
            using(var desktop=new RemoteDesktop())
            using(var bitmap=White(400,300))
            {
                byte[] first=desktop.EncodeFrame(bitmap,0,0);uint seq=Sequence(first);Check(first[4]==1&&seq==1,"首帧无效");
                byte[] idle=desktop.EncodeFrame(bitmap,0,seq);Check(idle.Length==18&&idle[4]==0&&Sequence(idle)==seq,"静止帧推进序号或传了像素");
                object pixels=Field(desktop,"currentPixels");Check(pixels is int[],"像素未使用整型步进");desktop.EncodeFrame(bitmap,0,seq);Check(Object.ReferenceEquals(pixels,Field(desktop,"currentPixels")),"静止帧重建数组");
                Fill(bitmap,new Rectangle(128,128,128,128),Color.Black);byte[] tile=desktop.EncodeFrame(bitmap,0,seq);Check(tile[4]==2&&tile[17]==1&&tile[19]==128&&tile[21]==128&&tile[23]==128&&tile[25]==128,"128 瓦片坐标错误");
                using(var input=new MemoryStream(tile,30,tile.Length-30))using(var image=new Bitmap(input)){Check(image.Width==128&&image.Height==128&&image.GetPixel(64,64).ToArgb()==Color.Black.ToArgb(),"瓦片像素错误");image.Save(Path.Combine(directory,"windows-delta-tile.png"),ImageFormat.Png);}
                IDictionary cache=(IDictionary)Field(desktop,"tileBitmaps");object buffer=cache.Values.Cast<object>().Single();seq=Sequence(tile);
                Fill(bitmap,new Rectangle(128,128,128,128),Color.White);desktop.EncodeFrame(bitmap,0,seq);Check(Object.ReferenceEquals(buffer,cache.Values.Cast<object>().Single()),"脏块位图未复用");
                File.WriteAllBytes(Path.Combine(directory,"windows-frame-full.fqf"),first);File.WriteAllBytes(Path.Combine(directory,"windows-frame-tile.fqf"),tile);
                Fill(bitmap,new Rectangle(128,128,128,128),Color.Black);seq=Sequence(desktop.EncodeFrame(bitmap,0,Sequence(tile)+1));File.WriteAllBytes(Path.Combine(directory,"windows-frame-latest-full.fqf"),desktop.EncodeFrame(bitmap,0,0));
            }
            foreach(int count in new[]{11,12})using(var desktop=new RemoteDesktop())using(var bitmap=White(1280,256))
            {
                uint seq=Sequence(desktop.EncodeFrame(bitmap,0,0));for(int index=0;index<count;index++)Fill(bitmap,new Rectangle(index%10*128,index/10*128,128,128),Color.Black);
                byte[] changed=desktop.EncodeFrame(bitmap,0,seq);Check(changed[4]==(count==11?2:1),"55% 临界值改变");Check(changed[17]==(count==11?11:1),"脏块数量错误");
            }
            using(var desktop=new RemoteDesktop())using(var bitmap=White(255,255))
            {
                uint seq=Sequence(desktop.EncodeFrame(bitmap,0,0));Fill(bitmap,new Rectangle(128,128,127,127),Color.Black);byte[] edge=desktop.EncodeFrame(bitmap,0,seq);Check(edge[4]==2&&edge[23]==127&&edge[25]==127,"边缘裁块错误");
                seq=Sequence(edge);byte[] lost=desktop.EncodeFrame(bitmap,0,seq-1);Check(lost[4]==1,"错序未恢复全图");byte[] switched=desktop.EncodeFrame(bitmap,1,Sequence(lost));Check(switched[4]==1,"切屏未重建基线");
                using(var resized=White(300,200)){Check(desktop.EncodeFrame(resized,1,Sequence(switched))[4]==1,"尺寸变化未重建基线");}
            }
        }
        private static void Handles()
        {
            uint before=GetGuiResources(Process.GetCurrentProcess().Handle,0);var desktop=new RemoteDesktop();Bitmap[] cached;
            using(var bitmap=White(255,255))
            {
                uint seq=Sequence(desktop.EncodeFrame(bitmap,0,0));
                for(int index=0;index<200;index++)
                {
                    Fill(bitmap,new Rectangle(128,128,127,127),index%2==0?Color.Black:Color.White);seq=Sequence(desktop.EncodeFrame(bitmap,0,seq));
                }
                IDictionary tiles=(IDictionary)Field(desktop,"tileBitmaps");Check(tiles.Count==1,"固定尺寸缓存不断增长");cached=tiles.Values.Cast<Bitmap>().ToArray();
            }
            desktop.Dispose();GC.Collect();GC.WaitForPendingFinalizers();uint after=GetGuiResources(Process.GetCurrentProcess().Handle,0);
            foreach(Bitmap tile in cached){try{tile.GetPixel(0,0);throw new Exception("缓存 Bitmap 未释放");}catch(ArgumentException){}catch(ObjectDisposedException){}}
            Check(after<=before+2,"GDI 句柄持续增长："+before+" -> "+after);Console.WriteLine("METRIC GDI before="+before+" after="+after);
        }
#if LEGACY_BENCH
        private static void EquivalentToBaseline()
        {
            using(var current=new RemoteDesktop())using(var old=new LegacyRemoteDesktop())using(var bitmap=White(400,300))
            {
                uint seq=0;
                for(int index=0;index<10;index++)
                {
                    if(index==2)Fill(bitmap,new Rectangle(128,128,128,128),Color.Black);
                    if(index==4)Fill(bitmap,new Rectangle(384,256,16,44),Color.Blue);
                    if(index==6)Fill(bitmap,new Rectangle(0,0,400,300),Color.DarkGreen);
                    int display=index>=8?1:0;uint since=index==7?seq-1:seq;
                    byte[] expected=old.EncodeFrame(bitmap,display,since),actual=current.EncodeFrame(bitmap,display,since);Check(expected.SequenceEqual(actual),"原实现与新实现 FQF1 字节不同，步骤 "+index);seq=Sequence(actual);
                }
            }
        }
        private static double Measure(Func<byte[]> frame,Action<int> mutate,int count)
        {
            var timing=Stopwatch.StartNew();for(int index=0;index<count;index++){mutate(index);frame();}return timing.Elapsed.TotalMilliseconds/count;
        }
        private static double Median(List<double> values){values.Sort();return values[values.Count/2];}
        private static void Benchmark()
        {
            foreach(bool moving in new[]{false,true})using(var current=new RemoteDesktop())using(var old=new LegacyRemoteDesktop())using(var bitmap=White(1600,900))
            {
                uint seqCurrent=Sequence(current.EncodeFrame(bitmap,0,0)),seqOld=Sequence(old.EncodeFrame(bitmap,0,0));
                Func<byte[]> newFrame=()=>{byte[] bytes=current.EncodeFrame(bitmap,0,seqCurrent);seqCurrent=Sequence(bytes);return bytes;};
                Func<byte[]> oldFrame=()=>{byte[] bytes=old.EncodeFrame(bitmap,0,seqOld);seqOld=Sequence(bytes);return bytes;};
                Action<int> mutate=index=>{if(moving)Fill(bitmap,new Rectangle(0,0,64,64),index%2==0?Color.Black:Color.White);};
                Measure(newFrame,mutate,12);Measure(oldFrame,mutate,12);var newer=new List<double>();var baseline=new List<double>();
                for(int round=0;round<5;round++)
                {
                    if(round%2==0){baseline.Add(Measure(oldFrame,mutate,40));newer.Add(Measure(newFrame,mutate,40));}
                    else{newer.Add(Measure(newFrame,mutate,40));baseline.Add(Measure(oldFrame,mutate,40));}
                }
                double oldMs=Median(baseline),newMs=Median(newer);Console.WriteLine("METRIC "+(moving?"local":"idle")+" baseline_ms="+oldMs.ToString("F3",System.Globalization.CultureInfo.InvariantCulture)+" current_ms="+newMs.ToString("F3",System.Globalization.CultureInfo.InvariantCulture)+" speedup="+(oldMs/newMs).ToString("F2",System.Globalization.CultureInfo.InvariantCulture));
                Check(newMs<oldMs,"1600×900 "+(moving?"局部变化":"静止")+" 编码未测到提速");
            }
        }
#endif
        [STAThread] private static int Main(string[] args)
        {
            string directory=Path.GetFullPath(args[0]);Directory.CreateDirectory(directory);int passed=0,failed=0;
            Action<string,Action> run=(name,test)=>{try{test();passed++;Console.WriteLine("PASS "+name);}catch(Exception error){failed++;Console.WriteLine("FAIL "+name+" "+error);}};
            run("FQF1 首帧、静止、脏块、55% 边界和切屏",()=>Contract(directory));run("复用瓦片和 GDI 句柄回收",Handles);
#if LEGACY_BENCH
            run("与 M0 基线逐字节完全一致",EquivalentToBaseline);run("1600×900 静止和局部变化基准",Benchmark);
#endif
            Console.WriteLine("RESULT remote frames passed="+passed+" failed="+failed);return failed==0?0:1;
        }
    }
}
