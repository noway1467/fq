using System;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class MainForm
    {
        internal bool CanCancelTransfer(ChatRecord record, int fileId)
        {
            return record.Outgoing && network.CanCancelOutgoingFile(record.PeerId, record.Packet, fileId);
        }

        internal async void CancelTransfer(ChatRecord record, int fileId)
        {
            using (var confirm = new ConfirmDialog(
                "取消发送此文件？", "同批其他文件不受影响，本机原文件保留。", "取消此文件", true))
            {
                if (confirm.ShowDialog(this) == DialogResult.OK)
                {
                    FileReceiveStatus("正在取消发送…");
                    try
                    {
                        bool canceled = await Task.Run(() => network.CancelOutgoingFile(
                            record.PeerId, record.Packet, fileId, record.State, true));
                        if (!IsDisposed && !Disposing) FileReceiveStatus(canceled
                            ? "已取消发送此文件，同批其他文件保留。"
                            : "此文件已完成或已取消。");
                    }
                    catch (Exception error)
                    {
                        if (!IsDisposed && !Disposing)
                        {
                            FileReceiveStatus("取消发送未完成：" + error.Message);
                            using (var notice = new NoticeDialog("取消发送未完成", error.Message)) notice.ShowDialog(this);
                        }
                    }
                }
            }
        }
    }
}
