'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const token = location.hash.slice(1).split('&')[0];
  const link = location.origin + '/#' + token;
  let expires = 0, uploading = false, ended = false;
  let uploadLimit = 10 * 1024 ** 3, countLimit = 100;
  let requestIds = false, folders = false;
  const queue = [];
  let downloadFiles = [], downloadDirectories = [], archiveEnabled = false;
  const collapsedDirectories = new Set();
  let textEnabled = false, textSending = false, textAfter = 0, textSentBytes = 0;
  let draftRevision = 0;
  const receivedTexts = [], sentTexts = [];
  let textPollTimer = 0, sessionTimer = 0;
  let textPollAfter = 0, textPollFailures = 0;
  const textControllers = new Set();
  const size = bytes => {
    if (bytes >= 1024 ** 4) return (bytes / 1024 ** 4).toFixed(2) + ' TiB';
    if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(2) + ' GiB';
    if (bytes >= 1024 ** 2) return (bytes / 1024 ** 2).toFixed(1) + ' MiB';
    if (bytes >= 1024) return (bytes / 1024).toFixed(1) + ' KiB';
    return bytes + ' B';
  };
  const message = (text, info = false) => {
    const el = $('message');
    el.textContent = text;
    el.className = info ? 'info' : '';
  };
  const fileKind = name => {
    const ext = (name.includes('.') ? name.split('.').pop() : '').toLowerCase();
    if (/^(png|jpe?g|gif|webp|bmp|svg|ico|heic|avif)$/.test(ext)) return 'image';
    if (/^(mp4|mkv|webm|mov|avi|flv|wmv|m4v)$/.test(ext)) return 'video';
    if (/^(mp3|wav|flac|aac|ogg|m4a|opus)$/.test(ext)) return 'audio';
    if (/^(zip|rar|7z|tar|gz|bz2|xz)$/.test(ext)) return 'archive';
    if (/^(pdf|docx?|xlsx?|pptx?|txt|md|csv|json|xml)$/.test(ext)) return 'doc';
    if (/^(apk|exe|msi|dmg|deb|rpm)$/.test(ext)) return 'app';
    return 'other';
  };
  async function api(path, method = 'GET', body, signal, timeout = 20000) {
    const headers = { 'X-FQ-Guest': token };
    if (body && !(body instanceof Blob)) { headers['Content-Type'] = 'application/json'; body = JSON.stringify(body); }
    const controller = new AbortController();
    const abort = () => controller.abort();
    if (signal) { if (signal.aborted) controller.abort(); else signal.addEventListener('abort', abort, { once: true }); }
    const timer = setTimeout(() => controller.abort(), timeout);
    try {
      const response = await fetch(path, { method, headers, body, signal: controller.signal, cache: 'no-store', redirect: 'error' });
      const data = await response.json();
      if (!response.ok) {
        if (response.status === 410 && data.code !== 'taskCanceled') {
          if (data.code === 'sessionEnded' || path === '/api/guest' || path.startsWith('/api/text')) endSession('本次临时传输已结束');
          else {
            // 旧端的 410 同时表示任务取消与会话结束，用只读状态请求核实归属。
            try { await api('/api/guest'); data.code = 'taskCanceled'; } catch (_) { /* 只有明确的会话终态才清空页面。 */ }
          }
        }
        throw Object.assign(new Error(data.error || '传输失败，请重试'), {status: response.status, code: data.code});
      }
      return data;
    } finally { clearTimeout(timer); if (signal) signal.removeEventListener('abort', abort); }
  }
  function row(name, displayName = name, kindOverride = '') {
    const item = document.createElement('div'); item.className = 'file';
    const icon = document.createElement('span'); icon.className = 'file-icon';
    if (kindOverride === 'dir') {
      icon.dataset.kind = 'dir';
      const glyph = document.createElement('span'); glyph.className = 'folder-glyph';
      icon.append(glyph);
    } else {
      icon.dataset.kind = fileKind(name);
      icon.textContent = (name.includes('.') ? name.split('.').pop() : 'FILE').slice(0, 4).toUpperCase();
    }
    const main = document.createElement('div'); main.className = 'file-main';
    const title = document.createElement('div'); title.className = 'file-name'; title.textContent = displayName;
    if (displayName !== name) title.title = name;
    const meta = document.createElement('div'); meta.className = 'meta'; main.append(title, meta);
    const actions = document.createElement('div'); actions.className = 'file-actions'; item.append(icon, main, actions);
    return { item, main, meta, actions };
  }
  function renderDownloads() {
    if (ended) return;
    const query = $('download-search').value.trim().toLocaleLowerCase();
    const matches = downloadFiles.filter(file => (file.relativePath || file.name).toLocaleLowerCase().includes(query) || file.name.toLocaleLowerCase().includes(query));
    $('count').textContent = query ? matches.length + ' / ' + downloadFiles.length + ' 个文件' : downloadFiles.length ? downloadFiles.length + ' 个文件 · ' + size(downloadFiles.reduce((sum, file) => sum + file.size, 0)) : '0 个文件';
    $('downloads').replaceChildren();
    const directoryHost = $('directory-downloads');
    directoryHost.replaceChildren();
    const roots = new Map(), loose = [];
    for (const file of matches) {
      const parts = (file.relativePath || file.name).split('/');
      if (parts.length === 1) { loose.push(file); continue; }
      let siblings = roots, parent;
      for (let index = 0; index < parts.length - 1; index++) {
        const path = parts.slice(0, index + 1).join('/');
        if (!siblings.has(path)) siblings.set(path, { path, name: parts[index], directories: new Map(), files: [], count: 0, bytes: 0 });
        parent = siblings.get(path); parent.count++; parent.bytes += file.size;
        siblings = parent.directories;
      }
      parent.files.push(file);
    }
    const appendFile = (host, file, inTree = false) => {
      const fullPath = file.relativePath || file.name;
      const view = row(fullPath, inTree ? file.name : fullPath);
      view.item.dataset.file = file.id;
      const dirPart = inTree && query && file.relativePath && file.relativePath.includes('/') ? file.relativePath.slice(0, file.relativePath.lastIndexOf('/')) : '';
      view.meta.textContent = dirPart ? size(file.size) + ' · ' + dirPart : size(file.size);
      const download = document.createElement('a'); download.className = 'download'; download.textContent = '下载';
      download.href = '/file?id=' + encodeURIComponent(file.id) + '&token=' + encodeURIComponent(token); download.download = file.name;
      view.actions.append(download); host.append(view.item);
    };
    const appendDirectory = (host, directory) => {
      const group = document.createElement('div'); group.className = 'directory-group'; group.dataset.path = directory.path;
      const view = row(directory.path, directory.name, 'dir'); view.item.classList.add('directory');
      const toggle = document.createElement('button'); toggle.className = 'tree-toggle'; toggle.type = 'button';
      const chevron = document.createElement('span'); chevron.className = 'tree-chevron'; chevron.setAttribute('aria-hidden', 'true');
      toggle.append(chevron);
      const children = document.createElement('div'); children.className = 'directory-children';
      const expanded = Boolean(query) || !collapsedDirectories.has(directory.path);
      children.hidden = !expanded;
      toggle.setAttribute('aria-label', (expanded ? '折叠 ' : '展开 ') + directory.path); toggle.setAttribute('aria-expanded', String(expanded));
      toggle.disabled = Boolean(query);
      toggle.onclick = () => {
        if (query || ended) return;
        if (collapsedDirectories.has(directory.path)) collapsedDirectories.delete(directory.path); else collapsedDirectories.add(directory.path);
        renderDownloads();
      };
      view.item.prepend(toggle);
      view.meta.textContent = directory.count + ' 个' + (query ? '匹配' : '') + '文件 · ' + size(directory.bytes);
      const authorized = downloadDirectories.find(item => item.relativePath === directory.path);
      if (archiveEnabled && authorized) {
        view.item.dataset.directory = authorized.id;
        const download = document.createElement('a'); download.className = 'download'; download.textContent = '下载目录';
        download.href = '/archive?dir=' + encodeURIComponent(authorized.id) + '&token=' + encodeURIComponent(token); download.download = authorized.name + '.zip';
        view.actions.append(download);
      }
      for (const child of directory.directories.values()) appendDirectory(children, child);
      for (const file of directory.files) appendFile(children, file, true);
      group.append(view.item, children); host.append(group);
    };
    for (const directory of roots.values()) appendDirectory(directoryHost, directory);
    for (const file of loose) appendFile($('downloads'), file, false);
    directoryHost.hidden = roots.size === 0;
    if (!matches.length) {
      const empty = document.createElement('p'); empty.className = 'empty';
      empty.textContent = query ? '未找到匹配的文件' : '对方未分享下载文件'; $('downloads').append(empty);
    }
  }
  $('download-search').oninput = renderDownloads;
  function updateUploadSummary() {
    const active = queue.filter(task => task.state !== 'canceled');
    const total = active.reduce((sum, task) => sum + task.file.size, 0);
    const confirmed = active.reduce((sum, task) => sum + task.offset, 0);
    const saved = active.filter(task => task.state === 'done').length;
    $('upload-summary').hidden = queue.length === 0;
    $('upload-bytes').textContent = '已传字节：' + size(confirmed) + ' / ' + size(total) + (total ? '（' + Math.floor(confirmed * 100 / total) + '%）' : '');
    $('upload-saved').textContent = '已保存件数：' + saved + ' / ' + active.length;
    $('upload-total').max = total || 1; $('upload-total').value = total ? confirmed : 0;
    $('cancel-queued').disabled = ended || !queue.some(task => task.state === 'queued' && !task.started);
  }
  $('cancel-queued').onclick = () => {
    if (ended) return;
    const snapshot = queue.filter(task => task.state === 'queued' && !task.started);
    for (const task of snapshot) {
      task.state = 'canceled'; task.cancel.hidden = task.retry.hidden = true;
      task.view.meta.className = 'meta'; task.view.meta.textContent = '已取消（未开始）';
    }
    updateUploadSummary();
  };
  function endSession(reason) {
    if (ended) return;
    ended = true;
    clearInterval(textPollTimer); clearInterval(sessionTimer);
    for (const controller of textControllers) controller.abort();
    textControllers.clear(); receivedTexts.length = sentTexts.length = 0; textAfter = textSentBytes = 0;
    $('text-draft').value = ''; $('text-thread').replaceChildren();
    $('text-status').textContent = ''; $('text-size').textContent = ''; $('text-transfer').hidden = true; $('text-send').disabled = true;
    $('session').textContent = reason;
    $('picker').disabled = $('folder-picker').disabled = $('choose-folder').disabled = true;
    $('copy').disabled = $('qr-toggle').disabled = true; $('qr-panel').hidden = true;
    $('download-search').disabled = true;
    $('qr-toggle').setAttribute('aria-expanded', 'false'); document.querySelector('.notice').classList.add('ended'); $('drop').hidden = true;
    for (const download of document.querySelectorAll('.download')) { download.removeAttribute('href'); download.setAttribute('aria-disabled', 'true'); download.textContent = '已结束'; }
    for (const task of queue) { task.retry.hidden = task.cancel.hidden = true; if (task.controller) task.controller.abort(); }
    updateUploadSummary(); message('让对方重新开启临时传输，即可使用新链接继续操作。');
  }
  function textStatus(value, success = false) {
    if (ended) return;
    $('text-status').textContent = value; $('text-status').className = success ? 'info' : '';
  }
  async function copyText(value, content) {
    if (ended) return;
    let copied = false;
    if (navigator.clipboard) try { await navigator.clipboard.writeText(value); copied = true; } catch (_) { /* HTTP 下继续使用手动选择或系统复制兜底。 */ }
    if (ended) return;
    if (!copied) {
      const input = document.createElement('textarea'); input.value = value; input.readOnly = true;
      content.parentNode.append(input); input.select();
      try { copied = document.execCommand('copy'); } catch (_) { copied = false; } finally { input.remove(); }
    }
    if (copied) { textStatus('文本已复制', true); return; }
    const range = document.createRange(); range.selectNodeContents(content);
    const selection = window.getSelection(); selection.removeAllRanges(); selection.addRange(range);
    textStatus('浏览器未允许复制，文本已选中，请手动复制');
  }
  // 双方文本按到达先后排成一条对话：对方在左、自己在右；同一方 3 分钟内连续的归为一组，只在组首标出发送方与时间。
  function appendText(text, own) {
    if (ended) return;
    const thread = $('text-thread'), side = own ? 'me' : 'peer', now = new Date();
    const empty = thread.children.length === 1 && thread.children[0].className === 'text-empty';
    if (empty) thread.replaceChildren();
    // 自己发送成功或正停在底部时跟到最新；正在翻看旧文本时，新到条目不抢滚动位置。
    const follow = own || empty || !(thread.scrollHeight - thread.scrollTop - thread.clientHeight > 48);
    const previous = thread.children[thread.children.length - 1];
    const joined = !!previous && previous.dataset.side === side && now.getTime() - Number(previous.dataset.time) < 180000;
    if (joined) previous.classList.add('continued');
    const entry = document.createElement('div'); entry.className = 'text-entry ' + side + (joined ? ' joined' : '');
    entry.dataset.side = side; entry.dataset.time = String(now.getTime());
    if (!joined) {
      const stamp = document.createElement('span'); stamp.className = 'text-stamp';
      stamp.textContent = (own ? '我' : '对方') + ' · ' + String(now.getHours()).padStart(2, '0') + ':' + String(now.getMinutes()).padStart(2, '0');
      entry.append(stamp);
    }
    const bubble = document.createElement('div'); bubble.className = 'text-bubble';
    const content = document.createElement('pre'); content.textContent = text;
    const copy = document.createElement('button'); copy.className = 'text-copy'; copy.type = 'button'; copy.textContent = '复制';
    copy.setAttribute('aria-label', own ? '复制我发送的文本' : '复制对方发来的文本');
    copy.onclick = () => copyText(text, content); bubble.append(content, copy); entry.append(bubble); thread.append(entry);
    if (follow) thread.scrollTop = thread.scrollHeight;
  }
  async function pollTexts() {
    if (!textEnabled || ended || textControllers.size || performance.now() < textPollAfter) return;
    const controller = new AbortController(); textControllers.add(controller);
    try {
      const data = await api('/api/text?after=' + textAfter, 'GET', undefined, controller.signal);
      if (ended) return;
      if (textPollFailures) textStatus('文本连接已恢复', true);
      textPollFailures = 0; textPollAfter = 0;
      for (const item of data.items) {
        if (item.seq <= textAfter) continue;
        receivedTexts.push(item.text); textAfter = item.seq; appendText(item.text, false);
      }
    } catch (error) {
      if (!ended) {
        if (error.status === 403) {
          textEnabled = false; $('text-send').disabled = true;
          textStatus('对方未开放文本互传，草稿已保留');
        } else {
          textPollFailures++;
          textPollAfter = performance.now() + Math.min(30000, 1000 * 2 ** Math.min(textPollFailures, 5));
          textStatus('文本读取暂时失败，正在重试；草稿已保留');
        }
      }
    }
    finally { textControllers.delete(controller); }
  }
  function updateDraftSize() {
    $('text-size').textContent = new TextEncoder().encode($('text-draft').value).length + ' / 4096 UTF-8 字节';
  }
  $('text-draft').oninput = () => {
    draftRevision++;
    updateDraftSize();
  };
  $('text-draft').addEventListener('keydown', event => {
    if (event.isComposing || event.keyCode === 229) return;
    if (event.key === 'Enter' && (!event.shiftKey || event.ctrlKey || event.metaKey)) {
      event.preventDefault();
      if (!event.repeat) $('text-send').click();
    }
  });
  $('text-send').onclick = async () => {
    if (!textEnabled || ended || textSending) return;
    const submittedRevision = draftRevision;
    const text = $('text-draft').value, bytes = new TextEncoder().encode(text).length;
    if (!text.length || /^\0+$/.test(text)) { textStatus('请输入非空的纯文本'); return; }
    if (bytes > 4096) { textStatus('单条文本最多 4096 UTF-8 字节'); return; }
    if (sentTexts.length >= 64 || textSentBytes + bytes > 128 * 1024) { textStatus('本方向已达 64 条或 128 KiB 文本上限，请重新开启会话'); return; }
    textSending = true; $('text-send').disabled = true;
    const controller = new AbortController(); textControllers.add(controller);
    try {
      await api('/api/text', 'POST', { text }, controller.signal);
      if (ended) return;
      sentTexts.push(text); textSentBytes += bytes; appendText(text, true);
      if (draftRevision === submittedRevision && $('text-draft').value === text) $('text-draft').value = '';
      updateDraftSize();
      textStatus('文本已投递给对方', true);
    } catch (error) {
      if (!ended && (!error.status || error.status >= 500)) textStatus('文本投递结果未确认，请先向对方确认是否收到；草稿已保留');
      else textStatus(error.message);
    } finally { textControllers.delete(controller); textSending = false; if (!ended) $('text-send').disabled = !textEnabled; }
  };
  window.addEventListener('pagehide', () => endSession('本次临时传输页面已关闭'));
  window.addEventListener('pageshow', event => {
    if (event.persisted) location.reload();
  });
  function drawQr() {
    const code = qrcodegen.QrCode.encodeText(link, qrcodegen.QrCode.Ecc.MEDIUM);
    const canvas = $('qr'), scale = 5, border = 4; canvas.width = canvas.height = (code.size + border * 2) * scale;
    const ctx = canvas.getContext('2d'); ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, canvas.width, canvas.height); ctx.fillStyle = '#16202a';
    for (let y = 0; y < code.size; y++) for (let x = 0; x < code.size; x++) if (code.getModule(x, y)) ctx.fillRect((x + border) * scale, (y + border) * scale, scale, scale);
    const preview = $('qr-link');
    if (preview) preview.textContent = link;
  }
  $('qr-toggle').onclick = () => {
    const show = $('qr-panel').hidden;
    $('qr-panel').hidden = !show;
    $('qr-toggle').setAttribute('aria-expanded', String(show));
    if (show) drawQr();
  };
  $('copy').onclick = async () => {
    try {
      if (navigator.clipboard && window.isSecureContext) await navigator.clipboard.writeText(link);
      else { const input = document.createElement('textarea'); input.value = link; $('qr-panel').append(input); input.select(); const copied = document.execCommand('copy'); input.remove(); if (!copied) throw new Error(); }
      message('链接已复制到剪贴板', true);
      const btn = $('copy');
      btn.textContent = '已复制';
      setTimeout(() => { if (!ended) btn.textContent = '复制链接'; }, 1800);
    }
    catch { message('浏览器未允许复制，请复制地址栏中的完整链接'); }
  };
  function add(files) {
    if (ended) { message('本次传输已结束'); return; }
    const entries = [...files].map(value => value.file ? value : {file:value, relativePath:value.webkitRelativePath || undefined});
    if (entries.some(entry => entry.relativePath) && !folders) { message('对方版本不支持文件夹，请更新后重开临时传输'); return; }
    if (!entries.length) { message('所选文件夹没有可发送的文件（不发送空文件夹）'); return; }
    const active = queue.filter(t => t.state !== 'canceled');
    if (active.length + entries.length > countLimit || active.reduce((sum, t) => sum + t.file.size, 0) + entries.reduce((sum, entry) => sum + entry.file.size, 0) > uploadLimit) { message(`本次最多接收 ${countLimit} 个文件、合计 ${size(uploadLimit)}，请分批开启`); return; }
    for (const {file, relativePath} of entries) {
      const view = row(relativePath || file.name), bar = document.createElement('progress'); bar.max = file.size || 1; bar.value = 0; view.main.append(bar);
      const retry = document.createElement('button'); retry.textContent = '继续'; retry.className = 'soft'; retry.hidden = true;
      const cancel = document.createElement('button'); cancel.textContent = '取消'; cancel.className = 'danger';
      view.actions.append(retry, cancel); $('uploads').append(view.item);
      const requestId = requestIds ? Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, '0')).join('') : undefined;
      const task = { file, relativePath, requestId, view, bar, retry, cancel, id: null, offset: 0, state: 'queued', controller: null, preparing: null, started:false }; queue.push(task); view.meta.textContent = size(file.size) + ' · 排队中';
      retry.onclick = () => { if (ended) return; if(task.state==='cancel-failed')return cancelTask(task);task.state = 'queued'; retry.hidden = true; cancel.hidden = false; view.meta.className = 'meta'; view.meta.textContent = size(file.size) + ' · 准备续传…'; pump(); };
      cancel.onclick = () => cancelTask(task);
    }
    updateUploadSummary(); pump();
  }
  async function uploadStatus(task, expected, signal) {
    // 保存可能已开始，取消请求或完成响应丢失后都要等服务端确认结果。
    while (!ended && task.state === expected) {
      const status = await api('/api/upload-status?id=' + task.id, 'GET', undefined, signal);
      if (ended || task.state !== expected) return;
      if (status.complete || !status.saving) return status;
      task.view.meta.textContent = '对方正在保存文件…';
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
  }
  function markSaved(task, result) {
    task.state = 'done';
    task.offset = task.file.size;
    task.bar.value = task.file.size || 1;
    task.bar.classList.add('done');
    task.view.meta.className = 'meta done';
    task.view.meta.textContent = size(task.file.size) + ' · 对方已保存' + (result.warning ? ' · ' + result.warning : '');
    task.cancel.hidden = task.retry.hidden = true;
  }
  async function cancelTask(task) {
    if(ended||task.state==='done'||task.state==='canceled'||task.state==='canceling')return;
    task.state='canceling';task.cancel.hidden=task.retry.hidden=true;task.view.meta.className='meta';task.view.meta.textContent='正在取消…';
    updateUploadSummary();
    // 老服务端不支持请求标识时，先取回准备结果再取消，避免丢失服务端任务 ID。
    if(task.controller&&(task.requestId||task.id))task.controller.abort();
    try {
      if(task.started){
        if(!task.requestId&&!task.id)await task.preparing;
        await api('/api/cancel?'+(task.requestId?'requestId='+task.requestId:'id='+task.id),'POST');
      }
      task.state='canceled';task.view.meta.textContent='已取消';
    } catch(error) {
      if(error.status===410){task.state='canceled';task.view.meta.textContent='已取消';}
      else {
        if (error.status === 409 && task.id) {
          try {
            const status = await uploadStatus(task, 'canceling');
            if (!status) return;
            if (status.complete) return markSaved(task, status);
            if (status.offset === task.file.size) {
              task.state = 'failed';
              task.view.meta.textContent = '文件已上传，保存未完成';
              task.retry.textContent = '继续保存';
              task.retry.hidden = false;
              return;
            }
          } catch (failure) {
            error = failure;
          }
        }
        if (ended) return;
        task.state = 'cancel-failed';
        task.view.meta.textContent = '取消未确认 · ' + error.message;
        task.retry.textContent = '重试取消';
        task.retry.hidden = false;
      }
    } finally { updateUploadSummary(); }
  }
  async function pump() {
    if (uploading || ended) return; const task = queue.find(t => t.state === 'queued'); if (!task) return;
    uploading = true; task.state = 'sending'; task.controller = new AbortController(); const started = performance.now(); let initial = 0;
    updateUploadSummary();
    try {
      if (!task.id) {task.started=true;task.view.meta.textContent='正在准备上传…';task.preparing=api('/api/prepare', 'POST', { name: task.file.name, size: task.file.size, requestId:task.requestId, relativePath:task.relativePath }, task.controller.signal).then(ready=>{task.id=ready.id;});await task.preparing;}
      if(task.state!=='sending')return;
      const status = await uploadStatus(task, 'sending', task.controller.signal);
      if (!status) return;
      if (status.complete) return markSaved(task, status);
      task.offset = status.offset;
      initial = task.offset;
      task.bar.value=task.offset;updateUploadSummary();
      while (task.offset < task.file.size) {
        if (task.state !== 'sending') return;
        const result = await api('/api/chunk?id=' + task.id + '&offset=' + task.offset, 'POST', task.file.slice(task.offset, task.offset + 1048576), task.controller.signal);
        if(task.state!=='sending')return;task.offset = result.offset; task.bar.value = task.offset;
        updateUploadSummary();
        const rate = (task.offset - initial) / Math.max(.001, (performance.now() - started) / 1000);
        const pct = task.file.size ? Math.min(99, Math.round(task.offset * 100 / task.file.size)) : 100;
        task.view.meta.textContent = pct + '% · ' + size(task.offset) + ' / ' + size(task.file.size) + ' · ' + size(rate) + '/s';
      }
      if (task.state !== 'sending') return;
      task.view.meta.textContent = '对方正在保存文件…';
      let saved;
      try {
        const timeout = Math.max(60000, Math.min(600000, 30000 + task.file.size / 262144 * 1000));
        saved = await api('/api/finish?id=' + task.id, 'POST', undefined, task.controller.signal, timeout);
      } catch (failure) {
        if (task.controller.signal.aborted || ended) throw failure;
        const state = await uploadStatus(task, 'sending', task.controller.signal);
        if (!state) return;
        if (!state.complete) throw failure;
        saved = state;
      }
      if (!ended && task.state === 'sending') markSaved(task, saved);
    } catch (e) {
      if (task.state === 'sending') {
        if (!ended && e.code === 'taskCanceled') {
          task.state = 'canceled'; task.view.meta.className = 'meta'; task.view.meta.textContent = '已取消';
          task.retry.hidden = task.cancel.hidden = true;
        } else {
          task.state = 'failed'; task.view.meta.className = 'meta failed';
          task.view.meta.textContent = ended ? '临时传输已到期，上传未完成' : '上传未完成 · ' + (e.name === 'AbortError' ? '连接超时，点击继续' : e.message);
          task.retry.hidden = ended;
        }
      }
    }
    finally { task.controller = null; uploading = false; updateUploadSummary(); pump(); }
  }
  $('picker').onchange = e => { add(e.target.files); e.target.value = ''; };
  $('folder-picker').onchange = e => { add(e.target.files); e.target.value = ''; };
  $('choose-folder').onclick = () => $('folder-picker').click();
  $('drop').onkeydown = e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); $('picker').click(); } };
  for (const event of ['dragenter', 'dragover']) $('drop').addEventListener(event, e => { e.preventDefault(); $('drop').classList.add('over'); });
  $('drop').addEventListener('dragleave', e => {e.preventDefault();$('drop').classList.remove('over');});
  $('drop').addEventListener('drop', async e => {
    e.preventDefault();$('drop').classList.remove('over');
    const roots=[...(e.dataTransfer.items||[])].map(item=>item.webkitGetAsEntry?item.webkitGetAsEntry():null);
    if(!roots.some(entry=>entry&&entry.isDirectory)){add(e.dataTransfer.files);return;}
    if(!folders){message('对方版本不支持文件夹，请更新后重开临时传输');return;}
    const entries=[];let bytes=0;
    async function walk(entry,parent,depth){
      if(ended)throw new Error('本次传输已结束');
      if(depth>32)throw new Error('文件夹最多支持 32 层路径');
      const relative=parent?parent+'/'+entry.name:entry.name;
      if(entry.isFile){const file=await new Promise((resolve,reject)=>entry.file(resolve,reject));entries.push({file,relativePath:parent?relative:undefined});bytes+=file.size;if(entries.length>countLimit||bytes>uploadLimit)throw new Error('文件夹超过本次接收上限，请分批开启');}
      else if(entry.isDirectory){const reader=entry.createReader();while(true){const batch=await new Promise((resolve,reject)=>reader.readEntries(resolve,reject));if(!batch.length)break;for(const child of batch)await walk(child,relative,depth+1);}}
    }
    try{for(const entry of roots)if(entry)await walk(entry,'',1);add(entries);}catch(error){message(error.message);}
  });
  async function init() {
    try {
      if (!/^[a-f0-9]{64}$/.test(token)) throw new Error('链接不完整，请使用对方复制的完整链接或二维码');
      const data = await api('/api/guest');
      if (ended) return;
      const neverExpires = data.neverExpires === true;
      if (!neverExpires) {
        const remaining = Number.isFinite(data.remainingMilliseconds) ? data.remainingMilliseconds : Date.parse(data.until) - Date.now();
        expires = performance.now() + Math.max(0, remaining);
      }
      requestIds=data.requestIds===true;folders=data.folders===true;
      $('choose-folder').hidden=!folders||!('webkitdirectory' in $('folder-picker'));
      if (Number.isSafeInteger(data.limit) && data.limit > 0) uploadLimit = data.limit;
      if (Number.isInteger(data.countLimit) && data.countLimit > 0 && data.countLimit <= 1000) countLimit = data.countLimit;
      $('upload-quota').textContent = `限 ${countLimit} 个 · ${size(uploadLimit)}`;
      downloadFiles = data.files;
      downloadDirectories = Array.isArray(data.directories) ? data.directories : [];
      archiveEnabled = data.archive && data.archive.enabled === true && data.files.length > 0;
      const downloadAll = $('download-all');
      downloadAll.hidden = $('archive-hint').hidden = !archiveEnabled;
      if (archiveEnabled) {
        const entries = Number.isInteger(data.archive.maxEntries) && data.archive.maxEntries > 0
          ? data.archive.maxEntries : 1000;
        const bytes = Number.isSafeInteger(data.archive.maxBytes) && data.archive.maxBytes > 0
          ? data.archive.maxBytes : 4 * 1024 ** 3;
        $('archive-hint').textContent = `单包上限 ${entries} 个文件 / ${size(bytes)}`;
        downloadAll.href = '/archive?scope=all&token=' + encodeURIComponent(token);
        downloadAll.download = '飞Q-全部文件.zip';
      }
      $('download-filter').hidden = data.files.length === 0;
      renderDownloads();
      $('upload').hidden = !data.upload;
      textEnabled = data.text === true;
      $('text-transfer').hidden = !textEnabled;
      if (textEnabled) { pollTexts(); textPollTimer = setInterval(pollTexts, 1000); }
      const formatRemaining = seconds => {
        if (seconds >= 86400) {
          const days = Math.floor(seconds / 86400), hours = Math.floor((seconds % 86400) / 3600);
          return hours ? days + '天' + hours + '小时后结束' : days + '天后结束';
        }
        if (seconds >= 3600) {
          const hours = Math.floor(seconds / 3600), mins = Math.floor((seconds % 3600) / 60);
          return mins ? hours + '小时' + mins + '分后结束' : hours + '小时后结束';
        }
        return Math.floor(seconds / 60) + '分' + String(seconds % 60).padStart(2, '0') + '秒后结束';
      };
      if (neverExpires) {
        $('session').textContent = '连接已就绪 · 不过期（手动结束前有效）';
      } else {
        const tick = () => {
          if (ended) return;
          const seconds = Math.max(0, Math.ceil((expires - performance.now()) / 1000));
          $('session').textContent = seconds ? '连接已就绪 · ' + formatRemaining(seconds) : '本次临时传输已到期结束';
          if (!seconds && !ended) {
            endSession('本次临时传输已到期结束');
          }
        };
        tick(); sessionTimer = setInterval(tick, 1000);
      }
      if (!ended && location.hash.endsWith('&qr')) {
        $('qr-panel').hidden = false;
        $('qr-toggle').setAttribute('aria-expanded', 'true');
        drawQr();
      }
    } catch (e) { $('session').textContent = '暂时无法连接'; $('count').textContent = '连接失败'; $('downloads').replaceChildren(); message(e.message); }
  }
  init();
})();
