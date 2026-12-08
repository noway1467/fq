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
                if (confirm.ShowDialog(this) != DialogResult.OK) return;
            }
            // 模态窗在 UI 线程立即释放；保存授权的异步等待不持有窗体，收尾统一回到宿主线程。
            FileReceiveStatus("正在取消发送…");
            try
            {
                bool canceled = await Task.Run(() => network.CancelOutgoingFile(
                    record.PeerId, record.Packet, fileId, record.State, true));
                Ui(() => FileReceiveStatus(canceled
                    ? "已取消发送此文件，同批其他文件保留。"
                    : "此文件已完成或已取消。"));
            }
            catch (Exception error)
            {
                Ui(() =>
                {
                    FileReceiveStatus("取消发送未完成：" + error.Message);
                    using (var notice = new NoticeDialog("取消发送未完成", error.Message)) notice.ShowDialog(this);
                });
            }
        }
    }
}
