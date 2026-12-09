'use strict';
window.createFeiqInput = host => {
  const $ = id => document.getElementById(id);
  const clamp = (n, limit) => Math.max(-limit, Math.min(limit, Math.round(n)));
  let pending = [], sending = false, dragging = false;
  function setDrag(pressed) {
    dragging = pressed;
    $('drag').setAttribute('aria-pressed', String(pressed));
    $('drag').textContent = pressed ? '松开拖拽' : '拖拽';
  }
  $('drag').onclick = () => input({type:dragging ? 'release' : 'drag'});
  function input(data, done) {
    const {token, mode, pagePaused, phone, display, generation} = host.state();
    if (!token || pagePaused || mode !== 'remote' || !$('screen').width) return;
    host.clearNotice();
    data.display = display;
    if (phone) {
      data.frameWidth = $('screen').naturalWidth;
      data.frameHeight = $('screen').naturalHeight;
    }
    const last = pending[pending.length - 1];
    if (!done && last && last.data.display === data.display &&
        (data.type === 'move' || data.type === 'wheel') && last.data.type === data.type) {
      if (data.type === 'move') last.data.x = clamp(last.data.x + data.x, 2000);
      last.data.y = clamp(last.data.y + data.y, data.type === 'move' ? 2000 : 1200);
      return;
    }
    if (pending.length >= 32) {
      host.end('网络响应过慢，已停止控制以避免积压操作。请重新连接。', true);
      return;
    }
    if (data.type === 'drag') setDrag(true);
    else if (dragging && (data.type === 'click' || data.type === 'release')) setDrag(false);
    pending.push({data, done, time: Date.now(), version: generation});
    pump();
  }
  async function pump() {
    if (sending) return;
    sending = true;
    const version = host.state().generation;
    try {
      while (pending.length && host.state().token && version === host.state().generation) {
        const item = pending.shift();
        if (item.version !== host.state().generation) continue;
        if (Date.now() - item.time > 5000) throw new Error('操作等待过久，已停止控制，不会补发旧操作。');
        try { await host.request('/api/input', item.data, 5000); }
        catch (error) {
          if (host.state().phone && (error.status === 403 || error.status === 409)) {
            if (item.version === host.state().generation) {
              host.status(error.message, true);
            }
            continue;
          }
          throw error;
        }
        if (item.version !== host.state().generation || version !== host.state().generation || !host.state().token) return;
        if (item.version === host.state().generation && item.done) item.done();
      }
    } catch (error) {
      if (version !== host.state().generation) return;
      if (error.retryable) {
        pending = [];
        try {
          await host.request('/api/displays', undefined, 4000);
          if (version === host.state().generation) host.status('操作结果未确认，请检查画面后再试。', true);
        } catch (_) {
          if (version === host.state().generation)
            host.recover(version, '操作结果未确认，请检查画面后再试。');
        }
      } else if (error.status === 401) host.recover(version, '控制连接已更新，请重新操作。');
      else host.end(error.message, true);
    }
    finally {
      if (version === host.state().generation) {
        sending = false;
        $('type-text').disabled = false;
        if (pending.length && host.state().token) pump();
      }
    }
  }
  function wheel(y, position) {
    const display = host.state().display;
    if (position) {
      const last = pending[pending.length - 1], point = pending[pending.length - 2];
      if (point && point.data.type === 'point' && last.data.type === 'wheel' &&
          point.data.display === display && last.data.display === display) {
        Object.assign(point.data, position);
        last.data.y = clamp(last.data.y + y, 1200);
        return;
      }
      input({type:'point', ...position});
    }
    input({type:'wheel', y});
  }
  return {send:input, wheel, releaseDrag:() => { if (dragging) input({type:'release'}); }, reset:() => {
    setDrag(false);
    pending = [];
    sending = false;
  }};
};
