using System;
using System.Collections.Generic;
using System.IO;
using System.Globalization;
using System.Linq;
using System.Threading;

namespace FeiqLight
{
    internal sealed partial class ToolsService
    {
        private enum RemoteLifecycle { Disabled, Ready, PendingConfirmation, Suspended, Closed }
        private bool IsClosed { get { return remoteState == RemoteLifecycle.Closed; } }
        private bool IsRemoteEnabled
        {
            get { return remoteState == RemoteLifecycle.Ready || remoteState == RemoteLifecycle.PendingConfirmation; }
        }
        private bool IsRemotePending { get { return remoteState == RemoteLifecycle.PendingConfirmation; } }

        private void OnTrustRevoked(string fingerprint)
        {
            lock (gate)
            {
                bool remote = sessions.Any(session => session.Mode == "remote" && session.Fingerprint == fingerprint);
                CancelArchives(archive => archive.Session.Fingerprint == fingerprint);
                sessions.RemoveAll(session => session.Fingerprint == fingerprint);
                // 只撤销该证书正在等待确认的登录，不改变其他设备的登录代次。
                if (IsRemotePending && pendingRemoteFingerprint == fingerprint)
                {
                    remoteEpoch++;
                    remoteState = RemoteLifecycle.Ready;
                    pendingRemoteFingerprint = null;
                }
                Monitor.PulseAll(gate);
                if (remote && ReleaseInput != null) ReleaseInput();
                if (terminalSession != null && terminalSession.Fingerprint == fingerprint)
                {
                    RetireTerminal(terminalSession);
                }
                pairings.ForgetFingerprint(fingerprint);
            }
        }

        internal void NetworkReset()
        {
            lock (gate)
            {
                long now = clock.ElapsedMilliseconds;
                CancelArchives(archive => true);
                sessions.Clear();
                Monitor.PulseAll(gate);
                remoteEpoch++;
                shareEpoch++;
                if (IsRemotePending) remoteState = RemoteLifecycle.Ready;
                pendingRemoteFingerprint = null;
                if (folders.Length > 0 && now < shareUntil && shareCode.Length == 6)
                {
                    shareCode = ConnectionCode();
                    shareUntil = now + 600000;
                }
                if (IsRemoteEnabled && now < remoteUntil && remoteCode.Length == 6)
                {
                    remoteCode = ConnectionCode();
                    remoteUntil = now + 600000;
                }
                http.DisconnectClients();
                if (ReleaseInput != null) ReleaseInput();
                RetireTerminal(terminalSession);
            }
        }

        internal void AllowRemote() { StartRemote(true); }

        private void StartRemote(bool save)
        {
            lock (gate)
            {
                if (IsClosed) throw new ObjectDisposedException("ToolsService");
                if (save) preferences.SaveFolders(preferences.Value.Folders, preferences.Value.ShareEnabled, true);
                EndRemote();
                remoteState = RemoteLifecycle.Ready;
                remoteCode = ConnectionCode();
                remoteUntil = clock.ElapsedMilliseconds + 600000;
            }
        }

        internal void StopRemote()
        {
            lock (gate)
            {
                EndRemote();
                preferences.SaveFolders(preferences.Value.Folders, preferences.Value.ShareEnabled, false);
            }
        }

        // 锁屏、注销和显示器切换只结束当前会话，不能把用户保存的开机恢复意愿改成关闭。
        internal void SuspendRemote()
        {
            lock (gate)
            {
                if (!IsRemoteEnabled) return;
                EndRemote();
                remoteState = RemoteLifecycle.Suspended;
            }
        }

        internal void ResumeRemote()
        {
            lock (gate)
            {
                if (remoteState == RemoteLifecycle.Suspended && preferences.Value.RemoteEnabled) StartRemote(false);
            }
        }

        private void EndRemote()
        {
            remoteEpoch++;
            if (!IsClosed) remoteState = RemoteLifecycle.Disabled;
            pendingRemoteFingerprint = null;
            remoteCode = "";
            remoteUntil = 0;
            sessions.RemoveAll(s => s.Mode == "remote");
            http.DisconnectRemoteClients();
            Monitor.PulseAll(gate);
            if (ReleaseInput != null) ReleaseInput();
            RetireTerminal(terminalSession);
        }

        // 应用退出或覆盖更新只结束会话；只有用户主动停止才修改保存的开关。
        public void Dispose()
        {
            if (security != null) security.TrustRevoked -= OnTrustRevoked;
            lock (gate)
            {
                if (IsClosed) return;
                remoteState = RemoteLifecycle.Closed;
                EndRemote();
                EndSharing();
            }
            http.Dispose();
        }
        // Login 持有 gate。颁发新令牌后，旧页面迟到的注销不能结束本次重连。
        private void OpenShareSession(ToolsHttp.Request request, ToolsHttp.Response response, string remembered, string scope)
        {
            if (security != null && !security.IsTrustedFingerprint(request.Fingerprint))
                throw new ToolsHttp.HttpError(403, "设备信任已撤销");
            Session previous = pairings.Contains(remembered, scope) ? sessions.FirstOrDefault(s =>
                s.Mode == "share" && s.Pairing == remembered && s.Fingerprint == request.Fingerprint) : null;
            if (previous == null && sessions.Count >= 8) throw new ToolsHttp.HttpError(409, "连接人数已满");
            remembered = pairings.Remember(remembered, scope);
            if (previous != null)
            {
                sessions.Remove(previous);
                CancelArchives(archive => archive.Session == previous);
            }
            IssueSession(request, response, "share", remembered);
        }

        private void IssueSession(ToolsHttp.Request request, ToolsHttp.Response response, string mode, string pairing)
        {
            var session = new Session
            {
                Mode = mode, Address = request.Address, Fingerprint = request.Fingerprint,
                Pairing = pairing, Token = RandomToken(32), Last = clock.ElapsedMilliseconds
            };
            sessions.Add(session);
            string flags = "; Path=/; HttpOnly; SameSite=Strict";
            response.Json(new { token = session.Token, mode = mode },
                "Set-Cookie: fq_" + mode + "=" + session.Token + flags + "\r\nSet-Cookie: " +
                PairCookie(mode) + "=" + pairing + flags + "; Max-Age=7776000\r\n");
        }

        private void HandleTerminal(ToolsHttp.Request request, ToolsHttp.Response response)
        {
            Session session = Authorize(request, "remote");
            RemoteTerminal terminal = Terminal;
            if (terminal == null) throw new ToolsHttp.HttpError(503, "远程终端不可用");
            object result;
            if (request.Method == "GET")
            {
                long since = 0;
                int clientSession = 0;
                string sinceText = request.Parameter("since"), sessionText = request.Parameter("session");
                if (sinceText.Length > 0 && !Int64.TryParse(sinceText, NumberStyles.None,
                    CultureInfo.InvariantCulture, out since))
                    throw new ToolsHttp.HttpError(400, "终端偏移量无效");
                if (sessionText.Length > 0 && !Int32.TryParse(sessionText, NumberStyles.None,
                    CultureInfo.InvariantCulture, out clientSession))
                    throw new ToolsHttp.HttpError(400, "终端会话编号无效");
                result = terminal.Read(session.Token, since, clientSession, 350, () => { lock (gate) return Valid(session); });
            }
            else
            {
                Dictionary<string, object> data = request.Json();
                string action = Text(data, "action");
                if (action == "input") result = terminal.WriteInput(session.Token, Text(data, "text"),
                    () => { lock (gate) return Valid(session); });
                else lock (terminalActions)
                {
                    Func<bool> authorized = () => { lock (gate) return Valid(session); };
                    lock (gate)
                    {
                        if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止");
                        if (action == "open" || action == "restart") terminalSession = session;
                    }
                    if (action == "open") result = terminal.Open(session.Token, authorized);
                    else if (action == "interrupt") result = terminal.Interrupt(session.Token);
                    else if (action == "clear") result = terminal.Clear(session.Token);
                    else if (action == "restart") result = terminal.Restart(session.Token, authorized);
                    else if (action == "close")
                    {
                        terminal.Close(session.Token);
                        result = new { ok = true, running = false };
                    }
                    else throw new ToolsHttp.HttpError(400, "不支持的终端操作");
                }
            }
            lock (gate) { if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止"); }
            response.Json(result);
        }
        private void WaitForFrame(Session session, int milliseconds)
        {
            long until = clock.ElapsedMilliseconds + milliseconds;
            lock (gate)
            {
                while (true)
                {
                    if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止");
                    int left = (int)(until - clock.ElapsedMilliseconds);
                    if (left <= 0) return;
                    Monitor.Wait(gate, left);
                }
            }
        }
        private void Handle(ToolsHttp.Request request, ToolsHttp.Response response)
        {
            if (request.Method != "GET" && request.Method != "HEAD" && request.Method != "POST")
                throw new ToolsHttp.HttpError(405, "不支持此操作");
            if (request.Method == "GET" && request.Path == "/api/status")
            {
                lock (gate)
                {
                    string sharePair = Cookie(request, PairCookie("share")), remotePair = Cookie(request, PairCookie("remote"));
                    bool sharePaired = !IsClosed && folders.Length > 0 && pairings.Contains(sharePair, request.PairScope(Scope("share")));
                    bool remotePaired = !IsClosed && IsRemoteEnabled && pairings.Contains(remotePair, request.PairScope(Scope("remote")));
                    response.Json(new
                    {
                        remote = IsRemoteEnabled, share = folders.Length > 0, paired = sharePaired,
                        remotePaired = remotePaired,
                        trusted = remotePaired && pairings.AlwaysAllows(remotePair, request.PairScope(Scope("remote"))),
                        platform = "windows", listPaging = true, directoryArchive = true, entryCheck = true,
                        clipboardWrite = true, clipboardRead = preferences.Value.RemoteClipboardRead,
                        terminal = Terminal != null
                    });
                }
                return;
            }
            if (request.Method == "POST" && (request.Path == "/api/login" || request.Path == "/api/reconnect"))
            {
                Login(request, response, request.Path == "/api/reconnect");
                return;
            }
            if (request.Method == "POST" && request.Path == "/api/logout")
            {
                string mode = Text(request.Json(), "mode");
                if (mode != "share" && mode != "remote") throw new ToolsHttp.HttpError(400, "无效类型");
                Session session = Authorize(request, mode);
                lock (gate)
                {
                    if (!Valid(session)) throw new ToolsHttp.HttpError(401, "连接已结束");
                    sessions.Remove(session);
                    CancelArchives(archive => archive.Session == session);
                    if (mode == "remote") http.DisconnectRemoteClients(session.Token);
                    Monitor.PulseAll(gate);
                    if (mode == "remote" && ReleaseInput != null) ReleaseInput();
                    if (mode == "remote") RetireTerminal(session);
                }
                response.Json(new { ok = true });
                return;
            }
            if (request.Path == "/api/terminal" && (request.Method == "GET" || request.Method == "POST"))
            {
                HandleTerminal(request, response);
                return;
            }
            if (request.Path == "/api/input" && request.Method == "POST")
            {
                Session session = Authorize(request, "remote");
                Dictionary<string, object> data = request.Json();
                lock (gate)
                {
                    if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止");
                    if (Input == null) throw new ToolsHttp.HttpError(503, "控制不可用");
                    Input(data);
                }
                response.Json(new { ok = true });
                return;
            }
            if (request.Path == "/api/clipboard" && (request.Method == "GET" || request.Method == "POST"))
            {
                Session session = Authorize(request, "remote");
                bool read = request.Method == "GET";
                if (read && !RemoteClipboardRead) throw new ToolsHttp.HttpError(403, "对方未开启远控读取剪贴板");
                if (ClipboardText == null) throw new ToolsHttp.HttpError(503, "剪贴板不可用");
                string text = read ? null : ValidateClipboardText(Text(request.Json(), "text"));
                // UI Invoke 期间不持有 gate；UI 定时刷新与停止操作也需要该锁。
                string result = ClipboardText(text, () =>
                {
                    lock (gate) return Valid(session) && (!read || preferences.Value.RemoteClipboardRead);
                });
                lock (gate)
                {
                    if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止");
                    if (read && !preferences.Value.RemoteClipboardRead) throw new ToolsHttp.HttpError(403, "对方未开启远控读取剪贴板");
                }
                if (read) response.Json(new { text = result, empty = result.Length == 0 });
                else response.Json(new { ok = true });
                return;
            }
            if (request.Method == "POST") throw new ToolsHttp.HttpError(404, "没有此操作");
            if (request.Path == "/api/displays")
            {
                Authorize(request, "remote");
                if (Displays == null) throw new ToolsHttp.HttpError(503, "屏幕列表不可用");
                response.Json(Displays(RemoteClipboardRead));
                return;
            }
            if (request.Path == "/api/screen")
            {
                Session session = Authorize(request, "remote");
                byte[] frame;
                int display;
                string selected = request.Parameter("display");
                if (selected.Length == 0) display = 0;
                else if (!Int32.TryParse(selected, NumberStyles.None, CultureInfo.InvariantCulture, out display))
                    throw new ToolsHttp.HttpError(400, "屏幕编号无效");
                bool delta = request.Parameter("delta") == "1" && CaptureDelta != null;
                uint since = 0;
                if (delta && !UInt32.TryParse(request.Parameter("since"), NumberStyles.None,
                    CultureInfo.InvariantCulture, out since)) throw new ToolsHttp.HttpError(400, "帧序号无效");
                // JPEG 编码不能占用共享授权锁，否则同时播放的视频每段读取都要等截图。
                lock (captureGate)
                {
                    lock (gate) { if (!Valid(session) || (!delta && Capture == null)) throw new ToolsHttp.HttpError(401, "控制已停止"); }
                    if (delta)
                    {
                        WaitForFrame(session, (int)Math.Max(0, session.NextCapture - clock.ElapsedMilliseconds));
                        session.NextCapture = clock.ElapsedMilliseconds + 50;
                        frame = CaptureDelta(display, since);
                        long unchangedUntil = clock.ElapsedMilliseconds + 300;
                        for (int i = 0; frame[4] == 0 && i < 4 && clock.ElapsedMilliseconds < unchangedUntil; i++)
                        {
                            WaitForFrame(session, (int)Math.Min(75, unchangedUntil - clock.ElapsedMilliseconds));
                            frame = CaptureDelta(display, since);
                        }
                    }
                    else frame = Capture(display);
                }
                lock (gate) { if (!Valid(session)) throw new ToolsHttp.HttpError(401, "控制已停止"); }
                response.Bytes(frame, delta ? "application/octet-stream" : "image/jpeg");
                return;
            }
            if (request.Path == "/api/list" || request.Path == "/api/files")
            {
                ListDirectory(request, response, Authorize(request, "share"));
                return;
            }
            if (request.Path == "/api/share-status")
            {
                Authorize(request, "share");
                lock (gate) response.Json(new { revision = shareRevision, listPaging = true, directoryArchive = true });
                return;
            }
            if (request.Path == "/api/entry")
            {
                Authorize(request, "share");
                lock (gate)
                {
                    Resolve(request.Parameter("id"));
                    response.Json(new { ok = true });
                }
                return;
            }
            if (request.Path == "/file")
            {
                FileResponse(request, response, Authorize(request, "share"));
                return;
            }
            if (request.Path == "/favicon.ico" || request.Path.StartsWith("/native/", StringComparison.Ordinal))
            {
                response.Bytes(new byte[0], "image/x-icon", 204);
                return;
            }
            string asset = request.Path == "/" ? "index.html" : request.Path.TrimStart('/');
            if (asset != "index.html" && asset != "app.js" && asset != "terminal.js" && asset != "remote-input.js" && asset != "app.css")
                throw new ToolsHttp.HttpError(404, "没有此页面");
            using (Stream resource = typeof(ToolsService).Assembly.GetManifestResourceStream("FeiqLight.Tools." + asset))
            {
                if (resource == null) throw new ToolsHttp.HttpError(500, "页面资源缺失");
                using (MemoryStream buffer = new MemoryStream())
                {
                    resource.CopyTo(buffer);
                    string type = asset.EndsWith(".js") ? "application/javascript; charset=utf-8"
                        : asset.EndsWith(".css") ? "text/css; charset=utf-8" : "text/html; charset=utf-8";
                    response.Bytes(buffer.ToArray(), type);
                }
            }
        }
    }
}
