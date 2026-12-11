using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;
using FILETIME = System.Runtime.InteropServices.ComTypes.FILETIME;

namespace FeiqLight
{
    [StructLayout(LayoutKind.Sequential)]
    internal struct FileStamp
    {
        internal uint Attributes;
        internal FILETIME Created, Accessed, Written;
        internal uint Volume, SizeHigh, SizeLow, Links, IndexHigh, IndexLow;

        internal bool SameFile(FileStamp other)
        {
            return Volume == other.Volume && IndexHigh == other.IndexHigh && IndexLow == other.IndexLow;
        }
        internal bool Same(FileStamp other)
        {
            return SameFile(other) && SizeHigh == other.SizeHigh && SizeLow == other.SizeLow &&
                Written.dwHighDateTime == other.Written.dwHighDateTime && Written.dwLowDateTime == other.Written.dwLowDateTime;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct Times { internal long Created, Accessed, Written, Changed; internal uint Attributes; }
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandle(SafeFileHandle file, out FileStamp info);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandleEx(SafeFileHandle file, int kind, out Times info, uint bytes);

        internal static bool Read(FileStream stream, out FileStamp stamp, out long changeTime)
        {
            changeTime = 0;
            if (!GetFileInformationByHandle(stream.SafeFileHandle, out stamp)) return false;
            Times times;
            if (GetFileInformationByHandleEx(stream.SafeFileHandle, 0, out times, (uint)Marshal.SizeOf(typeof(Times))))
                changeTime = times.Changed;
            return true;
        }
    }
}
