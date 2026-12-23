using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

namespace FeiqLight
{
    internal static class StorageProbe
    {
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetDiskFreeSpaceEx(
            string directory, out ulong available, out ulong total, out ulong free);

        internal static long AvailableSpace(string directory)
        {
            ulong available, total, free;
            // 使用实际目录，兼容 UNC 共享、用户配额和卷挂载点。
            if (!GetDiskFreeSpaceEx(directory, out available, out total, out free))
                throw new IOException("无法读取接收目录剩余空间：" + new Win32Exception(Marshal.GetLastWin32Error()).Message);
            return available > Int64.MaxValue ? Int64.MaxValue : (long)available;
        }

        // 只有卷/共享仍可访问且路径没有穿过链接时，缺失才允许提交为永久删除。
        internal static bool FileMissing(string path)
        {
            try
            {
                File.GetAttributes(path);
                return false;
            }
            catch (IOException error)
            {
                if (!(error is FileNotFoundException || error is DirectoryNotFoundException)) throw;
                string root = Path.GetPathRoot(path);
                if (!Directory.Exists(root))
                    throw new IOException("文件保存位置暂时不可用，已保留记录，请恢复存储连接后重试。", error);
                for (string parent = Path.GetDirectoryName(path); parent != null; parent = Path.GetDirectoryName(parent))
                {
                    FileAttributes attributes;
                    try { attributes = File.GetAttributes(parent); }
                    catch (FileNotFoundException) { continue; }
                    catch (DirectoryNotFoundException) { continue; }
                    if ((attributes & FileAttributes.Directory) == 0 || (attributes & FileAttributes.ReparsePoint) != 0)
                        throw new IOException("保存路径已变更或包含链接，已保留记录。");
                }
                return true;
            }
        }
    }
}
