using System;
using System.Net.Sockets;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight
{
    public sealed partial class ChatForm
    {
        private System.Windows.Forms.Timer preparationRetryTimer;
        private DateTime preparationRetryDeadline;

        private void EnsureChatContext()
        {
            if (!InvokeRequired && !(SynchronizationContext.Current is WindowsFormsSynchronizationContext))
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
        }

        private bool CanRecoverPreparation(QueuedSend request)
        {
            return request.Retry == null && (request.Submitted == 0 || request.Submitted < request.Total) && request.WasTrusted &&
                (request.Paths.Length != 0 || MessageText.AsFile(request.Text)) &&
                !request.Cancellation.IsCancellationRequested && !request.Abandoned &&
                network.Settings.AutoRetryTransfers && network.Security != null &&
                network.Security.IsTrusted(request.Target.DeviceId, request.Target.Fingerprint);
        }

        private bool PreparationReady(QueuedSend request)
        {
            if (request.AwaitingContinue) return false;
            if (!CanRecoverPreparation(request)) return true;
            int epoch = network.TransportEpoch;
            bool online = network.RefreshSendTarget(request.Target, epoch);
            string token = main.PreparationRecoveryToken(request.Target.Id);
            if (request.AttemptToken != token)
            {
                request.AttemptToken = token;
                request.Attempts = 0;
                request.NextAttempt = DateTime.MinValue;
            }
            if (!online || request.Attempts >= 4 ||
                DateTime.UtcNow < request.NextAttempt)
            {
                request.Waiting = true;
                request.PreparationStatus = request.Attempts >= 4
                    ? "等待再次上线重试"
                    : "等待上线自动发送";
                if (online && request.Attempts < 4)
                    SchedulePreparationRetry(request.NextAttempt);
                return false;
            }
            request.Epoch = epoch;
            request.PreparationStatus = "等待设备身份验证";
            return true;
        }

        private void ContinueRemaining(QueuedSend request)
        {
            if (!request.AwaitingContinue || !sendQueue.Contains(request)) return;
            if (!network.Security.IsTrusted(request.Target.DeviceId, request.Target.Fingerprint))
            {
                main.FileReceiveStatus("原设备的配对已失效，请取消剩余文件。");
                CancelPreparingSend(request);
                return;
            }
            request.AwaitingContinue = false;
            request.Epoch = network.TransportEpoch;
            request.WasTrusted = true;
            request.NextAttempt = DateTime.MinValue;
            request.Attempts = 0;
            request.PreparationStatus = "正在继续剩余文件";
            UpdatePreparations(false);
            StartNextSend();
        }

        private bool DeferPreparation(QueuedSend request, Exception error)
        {
            if (!(error is LanService.TransportUnavailableException || error is SocketException ||
                error is System.Security.Authentication.AuthenticationException) || !CanRecoverPreparation(request))
                return false;
            request.Waiting = true;
            request.NextAttempt = DateTime.UtcNow.AddSeconds(request.Attempts <= 1 ? 2 : request.Attempts == 2 ? 5 : 15);
            request.PreparationStatus = "等待上线自动发送";
            return true;
        }

        internal void ResumeSendPreparations()
        {
            if (!network.Settings.AutoRetryTransfers && preparationRetryTimer != null)
                preparationRetryTimer.Stop();
            if (!IsDisposed && !Disposing) StartNextSend();
        }

        private void SchedulePreparationRetry(DateTime nextAttempt)
        {
            if (preparationRetryTimer == null)
            {
                preparationRetryTimer = new System.Windows.Forms.Timer();
                preparationRetryTimer.Tick += delegate
                {
                    preparationRetryTimer.Stop();
                    ResumeSendPreparations();
                };
            }
            if (preparationRetryTimer.Enabled && preparationRetryDeadline <= nextAttempt) return;
            preparationRetryDeadline = nextAttempt;
            preparationRetryTimer.Interval = (int)Math.Max(1,
                Math.Min(Int32.MaxValue, Math.Ceiling((nextAttempt - DateTime.UtcNow).TotalMilliseconds)));
            preparationRetryTimer.Start();
        }
    }
}
