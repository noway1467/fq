'use strict';
window.createFeiqTerminal = host => {
  const $ = id => document.getElementById(id);
  let opened = false, session = 0, offset = 0, running = false, sending = false;
  let timer = 0, pollAbort = null, epoch = 0;
  const history = [];
  let historyIndex = -1;
  let operationError = '';

  function status(text, error = false, source = 'operation') {
    if (source === 'operation') operationError = error ? text : '';
    const message = operationError || text;
    $('terminal-status').textContent = message;
    $('terminal-status').hidden = !message;
    $('terminal-status').classList.toggle('error', Boolean(operationError) || error);
  }
  function stopPolling() {
    clearTimeout(timer);
    timer = 0;
    const previous = pollAbort;
    pollAbort = null;
    if (previous) previous.abort();
  }
  function closeMenu() {
    $('terminal-menu').hidden = true;
    $('terminal-more').setAttribute('aria-expanded', 'false');
  }
  function reset() {
    epoch++;
    opened = false;
    session = 0;
    offset = 0;
    running = false;
    sending = false;
    history.length = 0;
    historyIndex = -1;
    stopPolling();
    closeMenu();
    $('terminal-view').hidden = true;
    $('terminal-send').disabled = false;
    $('terminal-text').textContent = '';
    $('terminal-input').value = '';
    $('terminal-input').style.height = '';
    $('terminal-dot').classList.add('stopped');
    $('terminal-cursor').classList.add('hidden');
    status('');
  }
  function current(version) {
    return opened && version === epoch && host.connected();
  }
  function applySnapshot(data) {
    session = data.session;
    offset = data.offset;
    running = data.running === true;
    $('terminal-title').textContent = '终端 · ' + (data.shell || 'cmd') + (session ? ' #' + session : '');
    $('terminal-dot').classList.toggle('stopped', !running);
    $('terminal-cursor').classList.toggle('hidden', !running);
    const scroll = $('terminal-scroll');
    const nearBottom = scroll.scrollHeight - scroll.scrollTop - scroll.clientHeight < 48;
    const output = $('terminal-text');
    if (data.reset) output.textContent = data.output || '';
    else if (data.output) output.textContent = (output.textContent + data.output).slice(-131072);
    if (nearBottom || data.reset) scroll.scrollTop = scroll.scrollHeight;
    if (!running && session > 0) {
      const code = data.exitCode == null ? '' : `（退出码 ${data.exitCode}）`;
      status(`终端已结束${code}，可在右上角“···”中重启终端。`, false, 'output');
    } else if (running) status('', false, 'output');
  }
  async function poll(version) {
    if (!current(version)) return;
    stopPolling();
    const abort = new AbortController();
    pollAbort = abort;
    try {
      const data = await host.request(`/api/terminal?since=${offset}&session=${session}`, undefined, 6000, abort);
      // 中止的轮询可能已经收到响应；只有当前请求能更新偏移量并安排下一轮。
      if (!current(version) || pollAbort !== abort) return;
      applySnapshot(data);
      timer = setTimeout(() => poll(version), running ? 40 : 400);
    } catch (error) {
      if (!current(version) || pollAbort !== abort) return;
      if (error.status === 401) return host.recover();
      status(error.message || '终端输出拉取失败，正在重试…', true, 'output');
      timer = setTimeout(() => poll(version), 600);
    } finally {
      if (pollAbort === abort) pollAbort = null;
    }
  }
  function resumePolling(version) {
    if (current(version) && session > 0 && !timer && !pollAbort) poll(version);
  }
  async function open() {
    if (opened || !host.connected() || !host.supported()) return;
    const version = ++epoch;
    opened = true;
    session = 0;
    sending = true;
    $('terminal-send').disabled = true;
    closeMenu();
    stopPolling();
    host.suspendScreen();
    $('terminal-view').hidden = false;
    status('正在连接终端…');
    try {
      const data = await host.request('/api/terminal', {action: 'open'}, 8000);
      if (!current(version)) return;
      applySnapshot(data);
      $('terminal-input').focus();
    } catch (error) {
      if (!current(version)) return;
      if (error.status === 401) return host.recover();
      status((error.message || '无法开启远程终端') + '，点击发送可重新连接。', true);
    } finally {
      if (current(version)) {
        sending = false;
        $('terminal-send').disabled = false;
        resumePolling(version);
      }
    }
  }
  function hide() {
    if (!opened) return;
    epoch++;
    opened = false;
    sending = false;
    $('terminal-send').disabled = false;
    stopPolling();
    closeMenu();
    $('terminal-view').hidden = true;
    $('terminal-input').blur();
    host.resumeScreen();
  }
  async function action(action) {
    if (!opened || !host.connected() || sending) return;
    const version = epoch;
    sending = true;
    $('terminal-send').disabled = true;
    stopPolling();
    closeMenu();
    try {
      const data = await host.request('/api/terminal', {action}, 6000);
      if (!current(version)) return;
      status('');
      if (action === 'close') {
        reset();
        host.resumeScreen();
        return;
      }
      if (action === 'clear') {
        $('terminal-text').textContent = '';
        offset = data.offset;
      } else if (action === 'restart') applySnapshot(data);
    } catch (error) {
      if (!current(version)) return;
      if (error.status === 401) return host.recover();
      status(error.message || '终端操作失败', true);
    } finally {
      if (current(version)) {
        sending = false;
        $('terminal-send').disabled = false;
        resumePolling(version);
      }
    }
  }
  async function send() {
    if (!opened || !host.connected() || sending) return;
    const version = epoch;
    const raw = $('terminal-input').value;
    const trimmed = raw.trim();
    sending = true;
    $('terminal-send').disabled = true;
    try {
      if (session === 0) {
        const data = await host.request('/api/terminal', {action: 'open'}, 8000);
        if (!current(version)) return;
        applySnapshot(data);
      }
      await host.request('/api/terminal', {action: 'input', text: raw + '\n'}, 6000);
      if (!current(version)) return;
      status('');
      if (trimmed && history[history.length - 1] !== trimmed) {
        history.push(trimmed);
        if (history.length > 50) history.shift();
      }
      historyIndex = -1;
      if ($('terminal-input').value === raw) {
        $('terminal-input').value = '';
        $('terminal-input').style.height = '';
      }
    } catch (error) {
      if (!current(version)) return;
      if (error.status === 401) return host.recover();
      status(error.message || '命令发送失败', true);
    } finally {
      if (current(version)) {
        sending = false;
        $('terminal-send').disabled = false;
        resumePolling(version);
      }
    }
  }
  function stepHistory(delta) {
    if (!history.length) return;
    if (historyIndex < 0) historyIndex = delta < 0 ? history.length - 1 : -1;
    else historyIndex = Math.max(0, Math.min(history.length, historyIndex + delta));
    $('terminal-input').value = historyIndex >= 0 && historyIndex < history.length ? history[historyIndex] : '';
    if (historyIndex >= history.length) historyIndex = -1;
    $('terminal-input').focus();
  }
  $('rail-terminal').onclick = $('open-terminal').onclick = open;
  $('terminal-back').onclick = $('terminal-to-remote').onclick = hide;
  $('terminal-more').onclick = () => {
    const next = $('terminal-menu').hidden;
    $('terminal-menu').hidden = !next;
    $('terminal-more').setAttribute('aria-expanded', String(next));
  };
  $('terminal-menu-interrupt').onclick = $('terminal-ctrlc').onclick = () => action('interrupt');
  $('terminal-menu-clear').onclick = $('terminal-clear-btn').onclick = () => action('clear');
  $('terminal-menu-restart').onclick = () => action('restart');
  $('terminal-menu-close').onclick = () => action('close');
  $('terminal-hist-up').onclick = () => stepHistory(-1);
  $('terminal-hist-down').onclick = () => stepHistory(1);
  $('terminal-clear-input').onclick = () => {
    $('terminal-input').value = '';
    $('terminal-input').style.height = '';
    $('terminal-input').focus();
  };
  $('terminal-send').onclick = send;
  $('terminal-input').addEventListener('input', () => {
    const field = $('terminal-input');
    field.style.height = 'auto';
    field.style.height = Math.min(92, field.scrollHeight) + 'px';
  });
  $('terminal-input').addEventListener('keydown', event => {
    if (event.isComposing) return;
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      send();
    } else if (['ArrowUp', 'ArrowDown'].includes(event.key) && !$('terminal-input').value.includes('\n')) {
      event.preventDefault();
      stepHistory(event.key === 'ArrowUp' ? -1 : 1);
    }
  });
  $('terminal-scroll').addEventListener('pointerdown', closeMenu);
  return {open, reset, isOpen: () => opened};
};

window.createFeiqRail = host => {
  const $ = id => document.getElementById(id);
  const grip = $('panel-resize');
  let panelWidth = 224, pointer = null;
  try {
    const saved = Number(localStorage.getItem('fq-remote-panel-width'));
    if (Number.isFinite(saved) && saved >= 180 && saved <= 420) panelWidth = saved;
  } catch (_) { /* 页面内仍可调节。 */ }
  const limits = () => {
    const typing = document.body.classList.contains('typing-mode');
    const margin = innerHeight > innerWidth ? 16 : typing ? 88 : 84;
    const maximum = Math.min(420, innerWidth - margin);
    return {minimum:Math.min(typing ? 280 : 180, maximum), maximum};
  };
  const renderWidth = () => {
    const {minimum, maximum} = limits();
    const shown = Math.max(minimum, Math.min(maximum, panelWidth));
    // 旋转和键盘避让只约束当前显示，不覆盖用户选定的宽度。
    document.documentElement.style.setProperty('--remote-panel-width', shown + 'px');
    grip.setAttribute('aria-valuemin', String(minimum));
    grip.setAttribute('aria-valuemax', String(maximum));
    grip.setAttribute('aria-valuenow', String(Math.round(shown)));
    return shown;
  };
  const resizeTo = value => {
    const {minimum, maximum} = limits();
    panelWidth = Math.max(minimum, Math.min(maximum, value));
    renderWidth();
  };
  const saveWidth = () => {
    try { localStorage.setItem('fq-remote-panel-width', String(Math.round(panelWidth))); }
    catch (_) { /* 浏览器禁用存储时保留本次选择。 */ }
    if (document.documentElement.dataset.native === 'true')
      location.href = '/native/panel-width?value=' + Math.round(panelWidth);
  };
  grip.onpointerdown = event => {
    event.preventDefault();
    pointer = {id:event.pointerId,x:event.clientX,width:renderWidth(),original:panelWidth};
    grip.setPointerCapture(event.pointerId);
  };
  grip.onpointermove = event => {
    if (pointer && pointer.id === event.pointerId) resizeTo(pointer.width + pointer.x - event.clientX);
  };
  grip.onpointerup = event => {
    if (!pointer || pointer.id !== event.pointerId) return;
    pointer = null;
    saveWidth();
  };
  grip.onpointercancel = () => {
    if (pointer) panelWidth = pointer.original;
    pointer = null;
    renderWidth();
  };
  grip.onkeydown = event => {
    if (!['ArrowLeft','ArrowRight','Home'].includes(event.key)) return;
    event.preventDefault();
    resizeTo(event.key === 'Home' ? 224 : renderWidth() + (event.key === 'ArrowLeft' ? 16 : -16));
    saveWidth();
  };
  renderWidth();
  window.feiqPanelWidth = value => {
    if (value >= 180 && value <= 420) {
      panelWidth = value;
      renderWidth();
    }
  };
  window.addEventListener('resize', renderWidth);
  $('floating-close').onclick = () => {
    document.body.classList.remove('typing-mode', 'rail-drawer-open');
    $('keyboard').setAttribute('aria-pressed', 'false');
    $('keyboard').textContent = '键盘';
    $('remote-text').blur();
    syncRailState();
  };
  function syncRailState() {
    renderWidth();
    const drawerOpen = document.body.classList.contains('rail-drawer-open');
    const typing = document.body.classList.contains('typing-mode');
    $('rail-panel').setAttribute('aria-pressed', String(drawerOpen && !typing));
    $('rail-keyboard').setAttribute('aria-pressed', String(drawerOpen && typing));
  }
  $('rail-panel').onclick = () => {
    const open = document.body.classList.contains('rail-drawer-open');
    const typing = document.body.classList.contains('typing-mode');
    if (open && !typing) document.body.classList.remove('rail-drawer-open');
    else {
      document.body.classList.add('rail-drawer-open');
      document.body.classList.remove('typing-mode');
      $('keyboard').setAttribute('aria-pressed', 'false');
      $('keyboard').textContent = '键盘';
      $('remote-text').blur();
    }
    syncRailState();
  };
  $('rail-keyboard').onclick = () => {
    const open = document.body.classList.contains('rail-drawer-open');
    const typing = document.body.classList.contains('typing-mode');
    if (open && typing) {
      document.body.classList.remove('rail-drawer-open', 'typing-mode');
      $('keyboard').setAttribute('aria-pressed', 'false');
      $('keyboard').textContent = '键盘';
      $('remote-text').blur();
    } else {
      document.body.classList.add('rail-drawer-open', 'typing-mode');
      $('keyboard').setAttribute('aria-pressed', 'true');
      $('keyboard').textContent = '鼠标';
      $('remote-text').focus();
    }
    syncRailState();
  };
  $('rail-desktop').onclick = () => host.sendChord('d', ['win']);
  $('rail-taskview').onclick = () => host.sendChord('tab', ['win']);
  $('rail-mute').onclick = () => host.mute(() => {
    host.notice();
  });
  return {sync: syncRailState};
};
