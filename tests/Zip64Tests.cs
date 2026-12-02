using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace FeiqLight.Tests
{
    // 稀疏夹具仍完整走生产 CRC 两遍读取；仅将确定为零的正文写成磁盘空洞。
    internal static class Zip64Tests
    {
        [DllImport("kernel32.dll",SetLastError=true)] private static extern bool DeviceIoControl(SafeFileHandle file,uint code,IntPtr input,int inputLength,IntPtr output,int outputLength,out int returned,IntPtr overlapped);
        [DllImport("kernel32.dll",CharSet=CharSet.Unicode,SetLastError=true)] private static extern uint GetCompressedFileSize(string file,out uint high);
        private static void Check(bool value,string reason){if(!value)throw new Exception(reason);}
        private sealed class ZeroStream : Stream
        {
            private readonly long size;private long position;
            internal ZeroStream(long size){this.size=size;}
            public override int Read(byte[] bytes,int offset,int count){int read=(int)Math.Min(size-position,count);Array.Clear(bytes,offset,read);position+=read;return read;}
            public override int ReadByte(){if(position==size)return -1;position++;return 0;}
            public override bool CanRead{get{return true;}}public override bool CanSeek{get{return true;}}public override bool CanWrite{get{return false;}}
            public override long Length{get{return size;}}public override long Position{get{return position;}set{position=value;}}
            public override long Seek(long offset,SeekOrigin origin){position=origin==SeekOrigin.Begin?offset:origin==SeekOrigin.Current?position+offset:size+offset;return position;}
            public override void Flush(){}public override void SetLength(long length){throw new NotSupportedException();}public override void Write(byte[] bytes,int offset,int count){throw new NotSupportedException();}
        }
        private sealed class SparseSink : IDisposable
        {
            internal readonly FileStream File;
            internal long Written,BodyRemaining;
            internal SparseSink(string path)
            {
                File=new FileStream(path,FileMode.CreateNew,FileAccess.ReadWrite,FileShare.None,262144);int returned;
                if(!DeviceIoControl(File.SafeFileHandle,0x900C4,IntPtr.Zero,0,IntPtr.Zero,0,out returned,IntPtr.Zero)){File.Dispose();throw new IOException("文件系统不能创建稀疏 ZIP 夹具，拒绝写入数 GiB 普通文件。Win32="+Marshal.GetLastWin32Error());}
            }
            internal void Write(byte[] bytes,int count)
            {
                Written+=count;
                if(BodyRemaining>0)
                {
                    Check(count<=BodyRemaining,"正文超过局部头声明长度");BodyRemaining-=count;File.Seek(count,SeekOrigin.Current);return;
                }
                File.Write(bytes,0,count);
                if(count>=30&&BitConverter.ToUInt32(bytes,0)==0x04034b50)
                {
                    BodyRemaining=BitConverter.ToUInt32(bytes,22);
                    if(BodyRemaining==StoreZipStream.Zip32Sentinel){int name=BitConverter.ToUInt16(bytes,26);Check(BitConverter.ToUInt16(bytes,30+name)==1,"缺少 ZIP64 局部头扩展");BodyRemaining=BitConverter.ToInt64(bytes,34+name);}
                }
            }
            public void Dispose(){File.SetLength(Written);File.Flush(true);File.Dispose();}
        }
        private static StoreZipStream.Entry Zero(string name,long size,Action<Stream> validate)
        {
            return new StoreZipStream.Entry(name,size,new DateTime(2026,11,28,8,9,10,DateTimeKind.Utc),()=>new ZeroStream(size),validate);
        }
        private static long Allocated(string path){uint high;uint low=GetCompressedFileSize(path,out high);if(low==UInt32.MaxValue&&Marshal.GetLastWin32Error()!=0)throw new IOException("无法核对稀疏夹具实际占用");return ((long)high<<32)|low;}
        private static string Hash(Stream input){using(var sha=new SHA256Cng())return BitConverter.ToString(sha.ComputeHash(input)).Replace("-","").ToLowerInvariant();}
        private static byte[] ReadAt(FileStream input,long position,int count){input.Position=position;byte[] bytes=new byte[count];int offset=0;while(offset<count){int read=input.Read(bytes,offset,count-offset);if(read==0)throw new EndOfStreamException();offset+=read;}return bytes;}
        private static void Layout(string path,long[] sizes)
        {
            using(var input=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read))
            {
                byte[] end=ReadAt(input,input.Length-98,98);Check(BitConverter.ToUInt32(end,0)==0x06064b50&&BitConverter.ToInt64(end,4)==44,"ZIP64 EOCD 记录错误");Check(BitConverter.ToUInt32(end,56)==0x07064b50&&BitConverter.ToUInt32(end,76)==0x06054b50,"ZIP64 Locator 或 EOCD 缺失");
                Check(BitConverter.ToUInt16(end,12)==45&&BitConverter.ToUInt16(end,14)==45,"ZIP64 解压版本不是 4.5");Check(BitConverter.ToInt64(end,24)==sizes.Length&&BitConverter.ToInt64(end,32)==sizes.Length,"ZIP64 条目数错误");
                long centralOffset=BitConverter.ToInt64(end,48),centralSize=BitConverter.ToInt64(end,40);Check(centralOffset+centralSize==input.Length-98&&BitConverter.ToInt64(end,64)==input.Length-98,"中央目录或 Locator 偏移错误");Check(BitConverter.ToUInt32(end,92)==UInt32.MaxValue,"标准 EOCD 未填偏移哨兵");
                long local=0,central=centralOffset;
                for(int index=0;index<sizes.Length;index++)
                {
                    byte[] head=ReadAt(input,local,30);Check(BitConverter.ToUInt32(head,0)==0x04034b50,"局部头签名错误");int name=BitConverter.ToUInt16(head,26),extra=BitConverter.ToUInt16(head,28);bool large=sizes[index]>=StoreZipStream.Zip32Sentinel;
                    Check(extra==(large?20:0)&&BitConverter.ToUInt16(head,4)==(large?45:20),"局部头无条件加入 ZIP64");if(large){byte[] values=ReadAt(input,local+30+name,extra);Check(BitConverter.ToUInt16(values,0)==1&&BitConverter.ToUInt16(values,2)==16&&BitConverter.ToInt64(values,4)==sizes[index]&&BitConverter.ToInt64(values,12)==sizes[index],"ZIP64 局部头长度错误");}
                    byte[] directory=ReadAt(input,central,46);int centralName=BitConverter.ToUInt16(directory,28),centralExtra=BitConverter.ToUInt16(directory,30);bool offset=local>=StoreZipStream.Zip32Sentinel;
                    Check(BitConverter.ToUInt32(directory,0)==0x02014b50&&centralExtra==(large||offset?4+(large?16:0)+(offset?8:0):0),"中央目录未按哨兵选择扩展");Check(BitConverter.ToUInt16(directory,6)==(large||offset?45:20),"中央目录解压版本错误");Check(BitConverter.ToUInt32(directory,16)==BitConverter.ToUInt32(head,14),"局部头与中央目录 CRC 不同");
                    if(centralExtra>0){byte[] values=ReadAt(input,central+46+centralName,centralExtra);int cursor=4;Check(BitConverter.ToUInt16(values,0)==1&&BitConverter.ToUInt16(values,2)==centralExtra-4,"中央目录 ZIP64 Extra 长度错误");if(large){Check(BitConverter.ToInt64(values,cursor)==sizes[index]&&BitConverter.ToInt64(values,cursor+8)==sizes[index],"中央目录 ZIP64 大小错误");cursor+=16;}if(offset)Check(BitConverter.ToInt64(values,cursor)==local,"中央目录 ZIP64 偏移错误");}
                    else Check(BitConverter.ToUInt32(directory,42)==local,"ZIP32 偏移错误");
                    local+=30+name+extra+sizes[index];central+=46+centralName+centralExtra;
                }
                Check(local==centralOffset&&central==input.Length-98,"元数据总长度错误");
            }
        }
        internal static void Verify(string path,string manifest)
        {
            string[][] expected=File.ReadAllLines(manifest,Encoding.UTF8).Select(line=>line.Split('\t')).ToArray();
            using(var input=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read,262144))using(var zip=new ZipArchive(input,ZipArchiveMode.Read,false,Encoding.UTF8))
            {
                Check(zip.Entries.Count==expected.Length,".NET ZIP64 条目数错误");
                for(int index=0;index<expected.Length;index++)
                {
                    ZipArchiveEntry entry=zip.Entries[index];Check(entry.FullName==expected[index][0]&&entry.Length==Int64.Parse(expected[index][1],System.Globalization.CultureInfo.InvariantCulture),".NET ZIP64 64 位大小或名称错误");
                    using(Stream contents=entry.Open())Check(Hash(contents)==expected[index][2],".NET ZIP64 SHA-256 错误");
                }
            }
            Layout(path,expected.Select(row=>Int64.Parse(row[1],System.Globalization.CultureInfo.InvariantCulture)).ToArray());
            Check(Allocated(path)<4L*1024*1024,"ZIP64 夹具没有保持稀疏");Console.WriteLine("PASS .NET ZIP64 "+Path.GetFileName(path)+" bytes="+new FileInfo(path).Length+" allocated="+Allocated(path));
        }
        private static void Generate(string directory)
        {
            Directory.CreateDirectory(directory);
            long gib=1L<<30;
            long[][] cases={new[]{41*gib/10},new[]{5*gib/2,5*gib/2},new[]{5*gib/2,5*gib/2,1L}};
            for(int scenario=0;scenario<cases.Length;scenario++)
            {
                long[] sizes=cases[scenario];bool invalid=false;string reason="";
                var entries=sizes.Select((size,index)=>Zero("零数据-"+index+".bin",size,input=>{if(invalid&&reason=="changed")throw new IOException("来源已变化");})).ToArray();var writer=new StoreZipStream(entries);var clock=Stopwatch.StartNew();
                Console.WriteLine("BEGIN ZIP64 scenario="+scenario+" data="+sizes.Sum());writer.Prepare(()=>{});
                if(scenario==0)foreach(string trigger in new[]{"changed","revoke","cancel"})
                {
                    invalid=false;reason=trigger;using(var bytes=new MemoryStream())
                    {
                        bool failed=false;try{writer.Write((data,count)=>{bytes.Write(data,0,count);invalid=true;},()=>{if(invalid&&reason!="changed")throw new IOException("已停止");});}catch(IOException){failed=true;}
                        byte[] prefix=bytes.ToArray();Check(failed&&prefix.Length>30&&BitConverter.ToUInt32(prefix,0)==0x04034b50,"ZIP64 中断未发生在写头之后");Check(!Enumerable.Range(0,Math.Max(0,prefix.Length-3)).Any(offset=>BitConverter.ToUInt32(prefix,offset)==0x06064b50||BitConverter.ToUInt32(prefix,offset)==0x06054b50),"ZIP64 中断仍写尾记录");
                    }
                    Console.WriteLine("PASS ZIP64 interruption "+trigger);
                }
                invalid=false;string path=Path.Combine(directory,"windows-zip64-"+scenario+".zip");
                using(var output=new SparseSink(path)){writer.Write(output.Write,()=>{});Check(output.Written==writer.ContentLength&&output.BodyRemaining==0,"ZIP64 Content-Length 与实际写出字节不符");}
                var manifest=new List<string>();for(int index=0;index<sizes.Length;index++)using(var zeros=new ZeroStream(sizes[index]))manifest.Add(writer.Paths[index]+"\t"+sizes[index].ToString(System.Globalization.CultureInfo.InvariantCulture)+"\t"+Hash(zeros));
                File.WriteAllLines(path+".tsv",manifest,new UTF8Encoding(false));Verify(path,path+".tsv");Console.WriteLine("METRIC ZIP64 scenario="+scenario+" seconds="+clock.Elapsed.TotalSeconds.ToString("F1",System.Globalization.CultureInfo.InvariantCulture));
            }
        }
        private static int Main(string[] args)
        {
            try{if(args[0]=="generate")Generate(Path.GetFullPath(args[1]));else if(args[0]=="verify")Verify(Path.GetFullPath(args[1]),Path.GetFullPath(args[2]));else if(args[0]=="sparse"){Check((File.GetAttributes(args[1])&FileAttributes.SparseFile)!=0,"JDK 没有将夹具文件标记为稀疏，拒绝继续生成");}else throw new ArgumentException("未知 ZIP64 模式");return 0;}catch(Exception error){Console.WriteLine("FAIL ZIP64 "+error);return 1;}
        }
    }
}
