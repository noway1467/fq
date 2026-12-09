using System;
using System.IO;
using System.Threading.Tasks;

namespace FeiqLight
{
    /// <summary>统一「先持久化提交，再发布内存/界面/清理动作」流程，防止写失败提前发布或在 finally 破坏状态。</summary>
    internal static class CommitPublish
    {
        internal static void Run(
            Action commit,
            Action publish,
            Action<Exception> onCommitFailure = null,
            string failureMessage = null)
        {
            Run(() =>
            {
                commit();
                return true;
            }, _ =>
            {
                if (publish != null) publish();
            }, null, onCommitFailure, failureMessage);
        }

        internal static T Run<T>(
            Func<T> commit,
            Action<T> publish,
            Func<T, bool> shouldPublish = null,
            Action<Exception> onCommitFailure = null,
            string failureMessage = null)
        {
            T result;
            try
            {
                result = commit();
            }
            catch (Exception error)
            {
                if (!(error is IOException || error is UnauthorizedAccessException)) throw;
                if (onCommitFailure != null) onCommitFailure(error);
                if (failureMessage != null) throw new IOException(failureMessage, error);
                throw;
            }
            if (publish != null && (shouldPublish == null || shouldPublish(result))) publish(result);
            return result;
        }

        internal static async Task RunAsync<T>(
            Func<T> commit,
            Action<T> publishOnUi,
            Action<Exception> onFailureOnUi,
            Action<Action> dispatch)
        {
            T committed;
            try
            {
                committed = await Task.Run(commit);
            }
            catch (Exception error)
            {
                if (!(error is IOException || error is UnauthorizedAccessException) || onFailureOnUi == null) throw;
                dispatch(() => onFailureOnUi(error));
                return;
            }
            if (publishOnUi != null) dispatch(() => publishOnUi(committed));
        }
    }
}
