'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const mode = location.hash === '#remote' ? 'remote' : 'share';
  const queryParams = new URLSearchParams(location.search);
  const gatewayAccess = queryParams.get('gateway') || queryParams.get('access') || '';
  let token = '', generation = 0, frameTimer = 0, drag = false, frameFailures = 0;
  let lastSeq = 0, chordSupported = false, muteSupported = false, terminalSupported = false, actionNoticeUntil = 0;
  let frameCycle = 0;
  const modifiers = new Set();
  const rail = window.createFeiqRail({
    sendChord,
    mute: done => input({type: 'key', key: 'mute'}, done),
    notice: () => {
      status('已切换电脑静音');
      actionNoticeUntil = Date.now() + 2000;
    }
  });
  const terminal = window.createFeiqTerminal({
    connected: () => Boolean(token) && mode === 'remote',
    supported: () => terminalSupported,
    request: (path, data, timeout, abort) => request(path, data, timeout, token, abort),
    recover: () => recoverRemoteSession(generation),
    suspendScreen: () => {
      frameCycle++;
      clearTimeout(frameTimer);
      if (frameAbort) frameAbort.abort();
      document.body.classList.remove('rail-drawer-open', 'controls-hidden');
      $('restore-panel').hidden = true;
      $('remote-text').blur();
      rail.sync();
    },
    resumeScreen: () => {
      frameCycle++;
      clearTimeout(frameTimer);
      lastSeq = 0;
      if (token && mode === 'remote') frames(generation);
    }
  });
  Object.defineProperties($('screen'), {naturalWidth:{get(){return this.width;}}, naturalHeight:{get(){return this.height;}}});
  let frameAbort=null;
  let display = 0, displayVersion = 0, zoomLevel = 0;
  let phone = false, scale = 1, fillHeight = false;
  let trail = [{id: '', name: '共享文件夹'}], items = [], listing = 0;
  let pending = [], sending = false, closing = Promise.resolve();
  let recoveryNotice='';
  let recoveryAttempts=0;
  let capabilityTimer=0, statusChecking=false;
  let shareTimer=0, shareRevision=null;
  let listPaging=false,directoryArchive=false,entryCheck=false,nextCursor=null,listTruncated=false,directoryId='';
  let searchTimer=0,listAbort=null;
  let fileView='medium';
  try { if(localStorage.getItem('feiq-share-view')==='list')fileView='list'; } catch (_) { /* 浏览器禁用存储时仍可切换视图。 */ }
  const previewWaiting=new Map(),previewRunning=new Map();
  let previewObserver=null;
  function clearPreviews() {
    if(previewObserver)previewObserver.disconnect();previewObserver=null;
    previewWaiting.clear();
    for(const cancel of previewRunning.values())cancel();
    previewRunning.clear();
  }
  function loadPreviews() {
    while(previewRunning.size<3&&previewWaiting.size){
      const [container,item]=previewWaiting.entries().next().value;previewWaiting.delete(container);
      if(!container.isConnected)continue;
      const video=classifyItem(item).kind==='video',media=document.createElement(video?'video':'img');
      let timer=0,finished=false;
      const release=()=>{
        clearTimeout(timer);media.onload=media.onerror=media.onloadeddata=media.onseeked=media.onloadedmetadata=null;
        media.removeAttribute('src');if(video)media.load();
      };
      const finish=()=>{
        if(finished)return;finished=true;release();previewRunning.delete(container);loadPreviews();
      };
      previewRunning.set(container,()=>{finished=true;release();});
      const draw=()=>{
        if(finished||!container.isConnected)return;
        const width=video?media.videoWidth:media.naturalWidth,height=video?media.videoHeight:media.naturalHeight;
        if(!width||!height)return;
        try {
          const canvas=document.createElement('canvas'),ratio=Math.min(192/width,128/height,1);
          canvas.width=Math.max(1,Math.round(width*ratio));canvas.height=Math.max(1,Math.round(height*ratio));
          canvas.getContext('2d').drawImage(media,0,0,canvas.width,canvas.height);
          container.append(canvas);container.classList.add('has-preview');
        } catch (_) { container.title='封面不可用，可打开或下载文件'; }
        finish();
      };
      media.onerror=()=>{container.title='封面不可用，可打开或下载文件';finish();};
      timer=setTimeout(finish,12000);
      if(video){
        media.muted=true;media.playsInline=true;media.preload='auto';
        media.onloadedmetadata=()=>{if(Number.isFinite(media.duration)&&media.duration>0.2)media.currentTime=Math.min(1,media.duration/4);};
        media.onseeked=draw;media.onloadeddata=()=>{if(!media.seeking)draw();};
      }else {media.decoding='async';media.onload=draw;}
      media.src=fileUrl(item.id,false);
    }
  }
  function observePreview(container,item) {
    if(!previewObserver)previewObserver=new IntersectionObserver(entries=>{
      for(const entry of entries){
        const target=entry.target;
        if(entry.isIntersecting){if(!target.classList.contains('has-preview')&&!previewRunning.has(target))previewWaiting.set(target,target.previewItem);}
        else {
          previewWaiting.delete(target);
          const cancel=previewRunning.get(target);if(cancel){cancel();previewRunning.delete(target);}
          target.querySelectorAll('canvas').forEach(canvas=>{canvas.width=canvas.height=0;canvas.remove();});
          target.classList.remove('has-preview');
        }
      }
      loadPreviews();
    },{rootMargin:'160px'});
    container.previewItem=item;previewObserver.observe(container);
  }
  function setFileView(view) {
    fileView=view;$('file-list').dataset.view=view;
    $('view-list').setAttribute('aria-pressed',view==='list');$('view-medium').setAttribute('aria-pressed',view==='medium');
    try { localStorage.setItem('feiq-share-view',view); } catch (_) { /* 当前页面保留选择。 */ }
  }
  $('view-list').onclick=()=>setFileView('list');$('view-medium').onclick=()=>setFileView('medium');
  setFileView(fileView);
  const status = (text, error = false) => {
    const activeRemote=mode==='remote'&&Boolean(token);
    $('status').textContent=text;$('status').hidden=!text||activeRemote;$('status').classList.toggle('error',error);
    if (mode === 'remote') {
      $('remote-error').textContent = text;
      $('remote-error').hidden = !text || !activeRemote;
      $('remote-error').classList.toggle('error', error);
    }
  };
  const clamp = (n, limit) => Math.max(-limit, Math.min(limit, Math.round(n)));
  if (mode === 'remote') {
    document.title = '飞Q · 远程控制'; $('page-title').textContent = '远程控制';
    $('login-title').textContent = '连接远程设备';
    if ($('login-desc')) $('login-desc').textContent = '输入对方设备显示的 6 位远控连接码，或直接恢复已配对连接';
  }
  $('code').addEventListener('input', () => {
    const digits = $('code').value.replace(/\D/g, '').slice(0, 6);
    if ($('code').value !== digits) $('code').value = digits;
  });
  async function request(path, data, timeout = 10000, currentToken = token, controller = null) {
    const abort = controller || new AbortController(), timer = setTimeout(() => abort.abort(), timeout);
    if(path.startsWith('/api/screen?'))frameAbort=abort;
    try {
      const options = {signal: abort.signal, cache: 'no-store', credentials: 'same-origin', headers: {}};
      if (gatewayAccess) options.headers['X-FQ-Gateway'] = gatewayAccess;
      if (currentToken) options.headers['X-FQ-Token'] = currentToken;
      if (data !== undefined) { options.method = 'POST'; options.headers['Content-Type'] = 'application/json'; options.headers['X-FQ-Token'] = currentToken; options.headers['X-FQ-Reconnect'] = '1'; options.body = JSON.stringify(data); }
      const response = await fetch(path, options);
      if (!response.ok) {
        let error; try { error = (await response.json()).error; } catch (_) { error = ''; }
        const failure = new Error(error || `请求失败 (${response.status})`); failure.status = response.status; failure.retryable = response.status === 408 || response.status === 425 || response.status === 429 || response.status >= 500; throw failure;
      }
      // 超时覆盖完整响应体；仅收到响应头不能算画面或输入确认已完成。
      return await (path.startsWith('/api/screen?') ? response.blob() : response.json());
    } catch (error) {
      if (error.name === 'AbortError') { const failure = new Error('连接超时，请检查对方是否在线；远控操作不会自动重发。'); failure.retryable = true; throw failure; }
      if (!error.status) error.retryable = true;
      throw error;
    }
    finally { clearTimeout(timer); if(frameAbort===abort)frameAbort=null; }
  }
  function unavailable() { end('设备未连接或尚未开启远控', true, {navigate:true}); }
  window.feiqCheck = async (quiet=false) => {
    if(mode!=='remote'||statusChecking)return;
    statusChecking=true;
    const version=generation, activeToken=token;
    try {
      const data=await request('/api/status',undefined,4000);
      if(version!==generation||activeToken!==token)return;
      if(token){
        if(typeof data.clipboardWrite==='boolean')$('clipboard-send').hidden=!data.clipboardWrite;
        if(typeof data.clipboardRead==='boolean')$('clipboard-read').hidden=phone||!data.clipboardRead;
      }
      if(!data.remote)unavailable();
      else if((data.remotePaired||data.paired)&&!token&&!$('connect').disabled)connect(true);
    } catch (error) {
      if(version!==generation||activeToken!==token||error.status===404)return;
      if(error.status===401&&activeToken)recoverRemoteSession(version);
      else if(token&&!quiet)status('连接状态检查暂时不可用，当前远控会话保持中。',true);
      else if(!token&&!quiet)status('连接状态暂时不可用，可点“连接上次”重试。',true);
    } finally {statusChecking=false;}
  };
  function logout(previousToken) {
    if(!previousToken)return Promise.resolve();
    const abort=new AbortController(),timeout=setTimeout(()=>abort.abort(),5000);
    const headers={'Content-Type':'application/json','X-FQ-Token':previousToken};
    if(gatewayAccess)headers['X-FQ-Gateway']=gatewayAccess;
    return fetch('/api/logout',{method:'POST',headers,body:JSON.stringify({mode}),credentials:'same-origin',keepalive:true,signal:abort.signal})
      .catch(()=>{}).finally(()=>clearTimeout(timeout));
  }
  function end(message, error = false, options = {}) {
    const previousToken = token; token = ''; generation++; listing++; clearTimeout(frameTimer); pending = []; drag = false;
    clearTimeout(capabilityTimer);
    clearTimeout(shareTimer);shareRevision=null;
    clearTimeout(searchTimer);nextCursor=null;directoryId='';
    if(listAbort){listAbort.abort();listAbort=null;}
    clearPreviews();$('file-list').replaceChildren();
    $('file-list').setAttribute('aria-busy','false');$('load-more').hidden=true;$('download-folder').hidden=true;
    frameFailures=0;
    if(frameAbort){frameAbort.abort();frameAbort=null;}
    $('drag').setAttribute('aria-pressed', 'false'); $('disconnect').hidden = true; $('remote').hidden = true; $('files').hidden = true; $('login').hidden = false;
    points.clear(); previous = null; start = null; $('drag').textContent = '拖拽';
    resetWheel();
    $('type-text').disabled = false;
    $('clipboard-send').disabled = $('clipboard-read').disabled = false;
    lastSeq = 0; resetModifiers(); actionNoticeUntil = 0;
    muteSupported = false;
    terminalSupported = false;
    terminal.reset();
    $('mute-key').hidden = true; $('open-terminal').hidden = true;
    $('rail-desktop').hidden = $('rail-taskview').hidden = $('rail-terminal').hidden = $('rail-mute').hidden = true;
    $('connect').disabled = $('reconnect').disabled = false;
    document.body.classList.remove('remote-active', 'controls-hidden', 'typing-mode', 'rail-drawer-open');
    rail.sync();
    $('restore-panel').hidden = true;
    $('remote-text').blur();
    $('keyboard').textContent = '键盘';
    $('keyboard').setAttribute('aria-pressed', 'false');
    zoomLevel=0; $('screen-wrap').classList.remove('zoomed','zoom-large'); $('zoom').textContent='放大';
    scale=1; fillHeight=false; screenPoints.clear(); screenDown=null; pinch=null;
    $('remote-error').hidden=true;
    $('screen').width = $('screen').height = 0; status(message, error);
    if (previousToken && options.logout !== false) closing = logout(previousToken);
    if(options.navigate&&document.documentElement.dataset.native==='true')location.href='/native/unavailable';
  }
  $('disconnect').onclick = $('remote-disconnect').onclick = () => end('');
  window.feiqStop = () => end('');
  window.addEventListener('hashchange', () => { if ((location.hash === '#remote' ? 'remote' : 'share') !== mode) { end('正在切换页面'); location.reload(); } });
  async function connect(reconnect, recovery = false) {
    if(recovery) {
      if(recoveryAttempts>=4){end('远控连接连续失效，已停止自动恢复。请检查对方状态，再点“连接上次”。',true);return;}
      recoveryAttempts++;
    } else {recoveryNotice='';recoveryAttempts=0;}
    $('connect').disabled = $('reconnect').disabled = true; status(mode === 'remote' ? '等待对方设备确认…' : '连接中…');
    const version = ++generation;
    let finishGeneration=version;
    try {
      await closing; if (version !== generation) return;
      const data = await request(reconnect ? '/api/reconnect' : '/api/login', reconnect ? {mode} : {mode, code: $('code').value.trim()}, 40000);
      if (version !== generation) return;
      token = data.token; $('code').value = ''; $('login').hidden = true; $('disconnect').hidden = false;
      $(mode === 'remote' ? 'remote' : 'files').hidden = false;
      status(recoveryNotice); document.body.classList.toggle('remote-active', mode === 'remote');
      if (mode === 'remote') {
        const screens = await request('/api/displays'); if (version !== generation) return;
        phone=screens.platform==='android'; document.body.classList.toggle('phone-target',phone);$('phone-controls').hidden=!phone;$('phone-enter').hidden=!phone||!screens.imeEnter;
        chordSupported=!phone&&screens.chord===true; $('chord-controls').hidden=!chordSupported;
        document.querySelectorAll('[data-chord]').forEach(button=>button.hidden=!chordSupported);
        muteSupported=!phone&&screens.mute===true; $('mute-key').hidden=!muteSupported;
        terminalSupported=!phone&&screens.terminal===true; $('open-terminal').hidden=!terminalSupported;
        $('rail-desktop').hidden=!chordSupported; $('rail-taskview').hidden=!chordSupported;
        $('rail-terminal').hidden=!terminalSupported; $('rail-mute').hidden=!muteSupported;
        rail.sync();
        $('clipboard-send').hidden=screens.clipboardWrite!==true; $('clipboard-read').hidden=phone||screens.clipboardRead!==true;
        $('remote-text').setAttribute('aria-label',phone?'输入到手机':'输入到电脑'); lastSeq=0;
        $('display').replaceChildren(); screens.items.forEach((item,index) => { const option = document.createElement('option'); option.value = item.id; option.textContent = '屏幕 ' + (index+1); $('display').append(option); });
        $('display').hidden = screens.items.length < 2;
        if(document.documentElement.dataset.nativePairing==='true')location.href='/native/paired';
        display = Number($('display').value); frameFailures=0; viewport();
        if(recoveryNotice)status(recoveryNotice);
        frames(version);
        clearTimeout(capabilityTimer);
        const checkCapabilities=async()=>{
          if(version!==generation||!token)return;
          await window.feiqCheck(true);
          if(version===generation&&token)capabilityTimer=setTimeout(checkCapabilities,3000);
        };
        capabilityTimer=setTimeout(checkCapabilities,3000);
      } else {
        const capabilities=await request('/api/status');if(version!==generation)return;
        listPaging=capabilities.listPaging===true;directoryArchive=capabilities.directoryArchive===true;entryCheck=capabilities.entryCheck===true;
        trail = [{id: '', name: '共享文件夹'}];$('search').value='';await loadDirectory();watchSharing(version);
      }
    } catch (error) {
      if(version===generation) {
        if(recovery&&(error.retryable||error.status===401||error.status===409)&&recoveryAttempts<4) {
          const wait=[500,1000,2000,4000][recoveryAttempts-1];
          end('连接暂时中断，正在尝试恢复…',true);
          const retryGeneration=generation;
          frameTimer=setTimeout(()=>{if(retryGeneration===generation)connect(true,true);},wait);
        } else if(mode==='remote'&&error.status===404)unavailable();
        else end(error.message,true);
        finishGeneration=generation;
      }
    } finally { if(finishGeneration===generation)$('connect').disabled = $('reconnect').disabled = false; }
  }
  function recoverRemoteSession(version, notice = '') {
    if(version!==generation||!token||mode!=='remote')return;
    const previousToken=token;end('连接已失效，正在尝试恢复…',true,{logout:false});
    recoveryNotice=notice;
    closing=logout(previousToken);
    connect(true,true);
  }
  $('connect-form').onsubmit = event => { event.preventDefault(); connect(!$('code').value.trim()); };
  $('reconnect').onclick = () => connect(true);
  const size = value => value < 0 ? '大小未知' : value >= 1073741824 ? (value / 1073741824).toFixed(1) + ' GB' : value >= 1048576 ? (value / 1048576).toFixed(1) + ' MB' : value >= 1024 ? Math.ceil(value / 1024) + ' KB' : value + ' B';
  async function watchSharing(version) {
    if(version!==generation||!token)return;
    try {
      const data=await request('/api/share-status');
      if(version!==generation||!token)return;
      if(!listAbort){
        if(shareRevision!==null&&data.revision>shareRevision){trail=[{id:'',name:'共享文件夹'}];$('search').value='';await loadDirectory();}
        if(shareRevision===null||data.revision>shareRevision)shareRevision=data.revision;
      }
    }catch(error){
      if(version!==generation||!token)return;
      if(error.status===404)return;
      if(error.status===401||error.status===403){end(error.message,true);return;}
    }
    if(version===generation&&token)shareTimer=setTimeout(()=>watchSharing(version),3000);
  }
  async function loadDirectory(more=false,reset=false) {
    if(more&&!nextCursor)return;
    clearTimeout(searchTimer);
    const version = ++listing,selectedCursor=more?nextCursor:null;
    if(listAbort)listAbort.abort();
    const controller=new AbortController();listAbort=controller;
    $('load-more').disabled=true;$('load-more').textContent='正在加载…';
    $('file-list').setAttribute('aria-busy','true');
    if(!more){clearPreviews();items=[];nextCursor=null;listTruncated=false;$('file-list').textContent='正在加载目录…';$('count').textContent='正在加载';$('list-footer').hidden=true;$('download-folder').hidden=true;}
    try {
      let url='/api/list?id='+encodeURIComponent(trail[trail.length-1].id);
      if(listPaging)url+='&limit=100&q='+encodeURIComponent($('search').value)+'&sort='+$('sort').value+'&order='+$('order').value+(selectedCursor?'&cursor='+encodeURIComponent(selectedCursor):'');
      let data;
      for(let attempt=0;;attempt++) {
        try {data=await request(url,undefined,10000,token,controller);break;}
        catch(error) {
          if(error.status!==429||attempt>=4)throw error;
          await new Promise(resolve=>setTimeout(resolve,[180,400,800,1500][attempt]));
          if(version!==listing||!token||controller.signal.aborted)return;
        }
      }
      if (version !== listing || !token) return;
      items=more?items.concat(data.items):data.items;nextCursor=data.nextCursor||null;listTruncated=data.truncated===true;directoryId=data.id||trail[trail.length-1].id;
      if(typeof data.revision==='number')shareRevision=data.revision;renderFiles();breadcrumbs();status('');
    } catch (error) { if (version === listing) {
      if(!reset&&((error.status===404&&trail.length>1)||(listPaging&&(error.status===409||error.status===410)))){trail=[{id:'',name:'共享文件夹'}];$('search').value='';await loadDirectory(false,true);return;}
      if(error.status===401||error.status===403){end(error.message,true);return;}
      if(!more)$('file-list').textContent = '目录读取失败，可点击上方目录重新打开。';status(error.message,true);breadcrumbs();
    } }
    finally { if (version === listing){$('load-more').disabled=false;$('load-more').textContent='加载更多';$('file-list').setAttribute('aria-busy','false');if(listAbort===controller)listAbort=null;} }
  }
  function breadcrumbs() {
    $('breadcrumbs').replaceChildren();
    trail.forEach((entry, index) => {
      if (index > 0) {
        const sep = document.createElement('span');
        sep.className = 'crumb-sep';
        sep.setAttribute('aria-hidden', 'true');
        sep.textContent = '›';
        $('breadcrumbs').append(sep);
      }
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = entry.name;
      button.title = entry.name;
      if (index === trail.length - 1) button.setAttribute('aria-current', 'location');
      button.onclick = () => { trail = trail.slice(0, index + 1); $('search').value = ''; loadDirectory(); };
      $('breadcrumbs').append(button);
    });
  }
  function classifyItem(item) {
    if (item.dir) return {kind: 'dir', label: '目录', media: false};
    if (/\.(mp4|m4v|webm|mkv|mov)$/i.test(item.name)) return {kind: 'video', label: '视频', media: true};
    if (/\.(mp3|ogg)$/i.test(item.name)) return {kind: 'audio', label: '音频', media: true};
    if (/\.(wav|flac|aac|m4a)$/i.test(item.name)) return {kind: 'audio', label: '音频', media: true};
    if (/\.(png|jpe?g|gif|webp|bmp|svg)$/i.test(item.name)) return {kind: 'image', label: '图片', preview: true};
    if (/\.pdf$/i.test(item.name)) return {kind:'doc',label:'PDF',preview:true};
    if (/\.(txt|md|json|csv|log|xml)$/i.test(item.name)) return {kind:'doc',label:'文本',preview:true};
    if (/\.(zip|rar|7z|tar|gz)$/i.test(item.name)) return {kind: 'archive', label: '压缩', media: false};
    if (/\.(docx?|xlsx?|pptx?)$/i.test(item.name)) return {kind: 'doc', label: '文档', media: false};
    if (/\.(apk|exe|msi|dmg|deb|rpm)$/i.test(item.name)) return {kind: 'app', label: '应用', media: false};
    return {kind: 'file', label: '文件', media: false};
  }
  function enterDirectory(dirItem) {
    if (trail[trail.length - 1].id === dirItem.id) return;
    trail.push({id: dirItem.id, name: dirItem.name});
    $('search').value = '';
    loadDirectory();
  }
  function fileUrl(id, dl, archive=false) {
    let u = '/file?id=' + encodeURIComponent(id) + (dl ? '&download=1' : '') + (archive ? '&archive=store' : '');
    if (token) u += '&token=' + encodeURIComponent(token);
    if (gatewayAccess) u += '&gateway=' + encodeURIComponent(gatewayAccess);
    return u;
  }
  const checkedLinks=new WeakSet();
  document.addEventListener('click',async event=>{
    const link=event.target.closest('a');
    if(!entryCheck||!link||checkedLinks.has(link)||new URL(link.href,location.href).pathname!=='/file')return;
    event.preventDefault();
    const version=generation,currentListing=listing,url=new URL(link.href,location.href);
    const preview=link.target==='_blank'?window.open('about:blank','_blank'):null;
    if(preview)preview.opener=null;
    try{
      await request('/api/entry?id='+encodeURIComponent(url.searchParams.get('id')||''));
      if(version!==generation||currentListing!==listing){if(preview)preview.close();return;}
      status('');
      if(preview)preview.location.href=link.href;
      else {checkedLinks.add(link);try{link.click();}finally{checkedLinks.delete(link);}}
    }catch(error){
      if(preview)preview.close();
      if(version!==generation||currentListing!==listing)return;
      if(error.status===404||error.status===410){await loadDirectory();if(version===generation&&token)status('文件链接已过期或目录已移除，已刷新列表。请重新选择文件下载。',true);}
      else if(error.status===401||error.status===403)end(error.message,true);
      else status(error.message,true);
    }
  });
  const kindIcons = {
    dir: '<path d="M3.5 18V6.5L5 5h4.2l2 2.5H19L20.5 9v9L19 19.5H5z"/>',
    video: '<rect x="3.5" y="5.5" width="17" height="13" rx="2.5"/><path d="M10 9.5l5 2.5-5 2.5z"/>',
    audio: '<circle cx="8" cy="17.5" r="2.5"/><circle cx="17" cy="15.5" r="2.5"/><path d="M10.5 17.5V6.5l9-2v11"/>',
    image: '<rect x="3.5" y="4.5" width="17" height="15" rx="2.5"/><circle cx="8.5" cy="9.5" r="1.5"/><path d="M4.5 17.5l5-4.5 3.3 2.8 2.5-2.3 4.2 3.5"/>',
    archive: '<rect x="4" y="4.5" width="16" height="15" rx="2.5"/><path d="M12 4.5v15M9.5 8h5M9.5 11.5h5M9.5 15h5"/>',
    doc: '<path d="M13.5 3.5H7L5.5 5v14L7 20.5h10l1.5-1.5V8.5z"/><path d="M13.5 3.5v5h5M8.5 12.5h7M8.5 16h5"/>',
    app: '<rect x="4" y="4" width="6.5" height="6.5" rx="1.6"/><rect x="13.5" y="4" width="6.5" height="6.5" rx="1.6"/><rect x="4" y="13.5" width="6.5" height="6.5" rx="1.6"/><rect x="13.5" y="13.5" width="6.5" height="6.5" rx="1.6"/>',
    file: '<path d="M13.5 3.5H7L5.5 5v14L7 20.5h10l1.5-1.5V8.5z"/><path d="M13.5 3.5v5h5"/>'
  };
  function renderFiles() {
    const filter=$('search').value.toLocaleLowerCase();
    const list=listPaging?items:items.filter(item=>item.name.toLocaleLowerCase().includes(filter)).sort((a,b)=>{
      if(a.dir!==b.dir)return Number(b.dir)-Number(a.dir);
      const sort=$('sort').value,order=$('order').value==='desc'?-1:1;
      if(sort!=='name'){
        const first=sort==='size'?a.size:a.mtime,second=sort==='size'?b.size:b.mtime;
        const knownFirst=Number.isFinite(first)&&first>=0,knownSecond=Number.isFinite(second)&&second>=0;
        if(knownFirst!==knownSecond)return knownFirst?-1:1;
        if(knownFirst&&first!==second)return (first-second)*order;
      }else {const compared=a.name.localeCompare(b.name);if(compared)return compared*order;}
      return a.name.localeCompare(b.name)||a.id.localeCompare(b.id);
    });
    $('count').textContent=listPaging&&(nextCursor||listTruncated)?`已加载 ${list.length} ${filter?'条匹配结果':'项'}`:filter?`匹配 ${list.length} 项`:`共 ${list.length} 项`;
    $('load-more').hidden=!nextCursor;$('list-warning').hidden=!listTruncated;$('list-footer').hidden=!nextCursor&&!listTruncated;
    $('list-warning').textContent=listTruncated?'此目录结果不完整，搜索和排序仅覆盖已扫描内容。可进入子目录，或请对方共享更小的文件夹。':'';
    const folderDownload=$('download-folder');folderDownload.hidden=!directoryArchive||!directoryId;
    if(!folderDownload.hidden){folderDownload.href=fileUrl(directoryId,true,true);folderDownload.download=trail[trail.length-1].name+'.zip';}
    clearPreviews();$('file-list').replaceChildren();
    if (!list.length) { const empty = document.createElement('p'); empty.className = 'empty'; empty.textContent = listTruncated?'已扫描内容中没有匹配的文件':filter?'没有匹配的文件':'这个文件夹是空的'; $('file-list').append(empty); }
    list.forEach(item => {
      const meta = classifyItem(item);
      const row = document.createElement('div'); row.className = 'file-row';
      if (item.dir) {
        row.dataset.dir = '1'; row.title = '双击进入文件夹';
        row.ondblclick = event => { if (event.target && event.target.closest('button, a')) return; enterDirectory(item); };
      }
      const kind = document.createElement('span'); kind.className = 'file-kind'; kind.dataset.kind = meta.kind; kind.title = meta.label; kind.setAttribute('aria-hidden', 'true');
      const icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); icon.setAttribute('viewBox', '0 0 24 24'); icon.innerHTML = kindIcons[meta.kind] || kindIcons.file; kind.append(icon); row.append(kind);
      if(meta.kind==='image'||meta.kind==='video')observePreview(kind,item);
      const detail = document.createElement('div'); detail.className = 'file-detail';
      const name = document.createElement('div'); name.className = 'file-name'; name.textContent = item.name; name.title = item.name;
      const info = document.createElement('div'); info.className = 'file-size';
      const modified=Number.isFinite(item.mtime)&&item.mtime>0?new Date(item.mtime).toLocaleString():'时间未知';
      info.textContent=(item.dir?'文件夹 · 双击进入':`${meta.label} · ${size(item.size)}`)+' · '+modified;info.title=info.textContent;detail.append(name,info);row.append(detail);
      const actions = document.createElement('div'); actions.className = 'file-actions';
      if (item.dir) {
        const open = document.createElement('button'); open.type = 'button'; open.className = 'btn-enter';
        open.textContent = '进入'; open.setAttribute('aria-label', '进入 ' + item.name);
        open.onclick = () => enterDirectory(item); actions.append(open);
        const folderLink=document.createElement('button');folderLink.type='button';folderLink.className='file-open';folderLink.textContent=item.name;folderLink.onclick=()=>enterDirectory(item);name.replaceChildren(folderLink);
        if(directoryArchive){const download=document.createElement('a');download.className='btn-download';download.textContent='下载 ZIP';download.href=fileUrl(item.id,true,true);download.download=item.name+'.zip';download.setAttribute('aria-label','下载目录 '+item.name+' ZIP');actions.append(download);}
      }
      if(meta.media||meta.preview){
        const open=document.createElement('a');open.className='btn-play';open.textContent=meta.media?'播放':'查看';open.setAttribute('aria-label',open.textContent+' '+item.name);
        open.href=fileUrl(item.id,false);open.target='_blank';open.rel='noopener noreferrer';
        actions.append(open);
        const fileLink=document.createElement('a');fileLink.className='file-open';fileLink.href=open.href;fileLink.target=open.target;fileLink.rel=open.rel;fileLink.textContent=item.name;
        name.replaceChildren(fileLink);
        row.ondblclick=event=>{if(!event.target.closest('a,button'))fileLink.click();};
      }
      if (!item.dir) { const download = document.createElement('a'); download.className = 'btn-download'; download.textContent = '下载'; download.href = fileUrl(item.id, true); download.download = item.name; download.setAttribute('aria-label', '下载 ' + item.name); actions.append(download); }
      row.append(actions); $('file-list').append(row);
    });
  }
  $('load-more').onclick=()=>loadDirectory(true);
  $('sort').onchange=$('order').onchange=()=>{if(listPaging)loadDirectory();else renderFiles();};
  $('search').oninput=()=>{
    if(!listPaging){renderFiles();return;}
    clearTimeout(searchTimer);listing++;if(listAbort){listAbort.abort();listAbort=null;}
    nextCursor=null;$('load-more').hidden=true;$('file-list').setAttribute('aria-busy','true');$('count').textContent='正在搜索…';
    searchTimer=setTimeout(()=>loadDirectory(),250);
  };
  async function decodeImage(blob) {
    if (typeof createImageBitmap === 'function') return createImageBitmap(blob);
    const url=URL.createObjectURL(blob), image=new Image();
    try { await new Promise((resolve,reject)=>{image.onload=resolve;image.onerror=()=>reject(new Error('画面图片无法解码'));image.src=url;});return image; }
    finally { URL.revokeObjectURL(url); }
  }
  async function drawFrame(blob, version, screenVersion) {
    const canvas=$('screen'), images=[];
    let width,height,seq=0,kind=1,tiles=[];
    const legacy=blob.type.startsWith('image/');
    try {
      if (legacy) {
        const image=await decodeImage(blob);images.push(image);width=image.width;height=image.height;tiles.push({x:0,y:0,w:width,h:height});
      } else {
        const bytes=await blob.arrayBuffer(), data=new DataView(bytes);
        if(data.byteLength<18||data.getUint32(0)!==0x46514631||data.getUint8(5)||data.getUint16(6))throw new Error('远控帧格式无效');
        kind=data.getUint8(4);seq=data.getUint32(8);width=data.getUint16(12);height=data.getUint16(14);
        const count=data.getUint16(16);
        if(kind>2||!seq||!width||!height||width>1600||width*height>40000000||count>4096||(kind===0&&count!==0)||(kind===1&&count!==1)||(kind===2&&!count))throw new Error('远控帧尺寸或类型无效');
        if(kind!==1&&(!lastSeq||width!==canvas.width||height!==canvas.height||(kind===0&&seq!==lastSeq)))throw new Error('远控帧基线已变化');
        let offset=18;
        for(let i=0;i<count;i++) {
          if(offset+12>data.byteLength)throw new Error('远控帧被截断');
          const x=data.getUint16(offset),y=data.getUint16(offset+2),w=data.getUint16(offset+4),h=data.getUint16(offset+6),length=data.getUint32(offset+8);offset+=12;
          if(!w||!h||x+w>width||y+h>height||!length||length>data.byteLength-offset||(kind===1&&(x||y||w!==width||h!==height)))throw new Error('远控图块范围无效');
          tiles.push({x,y,w,h,blob:new Blob([bytes.slice(offset,offset+length)],{type:'image/jpeg'})});offset+=length;
        }
        if(offset!==data.byteLength)throw new Error('远控帧包含多余数据');
        for(const tile of tiles) {
          const image=await decodeImage(tile.blob);images.push(image);
          if(image.width!==tile.w||image.height!==tile.h)throw new Error('远控图块尺寸不匹配');
        }
      }
      // 全部图块解码完再一次性提交；切屏、退出或重新连接后的旧回调不得污染画布。
      if(!token||version!==generation||screenVersion!==displayVersion)return legacy;
      if(canvas.width!==width||canvas.height!==height){canvas.width=width;canvas.height=height;sizeScreen();}
      const context=canvas.getContext('2d');
      tiles.forEach((tile,index)=>context.drawImage(images[index],tile.x,tile.y,tile.w,tile.h));
      lastSeq=seq;return legacy;
    } finally { images.forEach(image=>{if(image.close)image.close();}); }
  }
  async function frames(version) {
    if (!token || version !== generation || terminal.isOpen()) return;
    const screenVersion = displayVersion, cycle = frameCycle;
    try {
      const blob = await request('/api/screen?display=' + display + '&delta=1&since=' + lastSeq, undefined, 8000);
      if (!token || version !== generation || cycle !== frameCycle) return;
      if (screenVersion !== displayVersion) { frameTimer = setTimeout(() => frames(version), 0); return; }
      let legacy;
      try { legacy=await drawFrame(blob,version,screenVersion); }
      catch(error){if(version===generation&&screenVersion===displayVersion)lastSeq=0;error.retryable=true;throw error;}
      if(!token||version!==generation||cycle!==frameCycle)return;
      frameFailures=0;recoveryAttempts=0;
      if(!recoveryNotice&&Date.now()>actionNoticeUntil)status('');
      frameTimer = setTimeout(() => frames(version), legacy ? 250 : 16);
    } catch (error) {
      if(version!==generation||cycle!==frameCycle)return;
      if(error.status===401){recoverRemoteSession(version);return;}
      if((error.retryable||error.status===409)&&frameFailures<6) {
        const wait=[250,500,1000,2000,4000,8000][frameFailures++];
        status('画面连接短暂中断，正在重试…',true);
        frameTimer=setTimeout(()=>frames(version),wait);return;
      }
      end(error.retryable?'远控画面连续请求失败，连接已结束。'+error.message:error.message,true);
    }
  }
  function input(data, done) {
    if (!token || mode !== 'remote') return;
    if(recoveryNotice){recoveryNotice='';status('');}
    data.display = display;
    if(phone){data.frameWidth=$('screen').naturalWidth;data.frameHeight=$('screen').naturalHeight;}
    const last = pending[pending.length - 1];
    if (!done && last && last.data.display === data.display && (data.type === 'move' || data.type === 'wheel') && last.data.type === data.type) {
      if (data.type === 'move') last.data.x = clamp(last.data.x + data.x, 2000);
      last.data.y = clamp(last.data.y + data.y, data.type === 'move' ? 2000 : 1200); return;
    }
    if (pending.length >= 32) { end('网络响应过慢，已停止控制以避免积压操作。请重新连接。', true); return; }
    pending.push({data, done, time: Date.now(), version: generation}); pump();
  }
  async function pump() {
    if (sending) return; sending = true; const version = generation;
    try {
      while (pending.length && token && version === generation) {
        const item = pending.shift(); if (item.version !== generation) continue;
        if (Date.now() - item.time > 5000) throw new Error('操作等待过久，已停止控制，不会补发旧操作。');
        try { await request('/api/input', item.data, 5000); }
        catch(error){if(phone&&(error.status===403||error.status===409)){if(item.version===generation){$('remote-error').textContent=error.message;$('remote-error').hidden=false;}continue;}throw error;}
        if(item.version!==generation||version!==generation||!token)return;
        $('remote-error').hidden=true;
        if (item.version === generation && item.done) item.done();
      }
    } catch (error) {
      if(version!==generation)return;
      if(error.status===401||error.retryable)recoverRemoteSession(version,'控制请求结果不确定，操作未自动重发；远控已重新连接。');
      else end(error.message,true);
    }
    finally { sending = false; if (version === generation) $('type-text').disabled = false; if (pending.length && token) pump(); }
  }
  function resetModifiers() { modifiers.clear();document.querySelectorAll('[data-modifier]').forEach(button=>button.setAttribute('aria-pressed','false')); }
  function sendChord(key, selected = [...modifiers]) {
    if(!chordSupported)return;
    if(!/^(?:[a-z0-9]|f[1-9]|f1[0-2]|enter|escape|tab|backspace|delete|insert|space|up|down|left|right|home|end|pageup|pagedown|win)$/.test(key)) { status('请输入字母、数字、F1–F12 或常用导航键',true);actionNoticeUntil=Date.now()+5000;return; }
    if((key==='win'&&selected.length)||(selected.includes('ctrl')&&selected.includes('alt')&&['delete','f12'].includes(key))) { status('系统安全组合键和本机停止热键不支持远程模拟',true);actionNoticeUntil=Date.now()+5000;resetModifiers();return; }
    resetModifiers();input({type:'chord',modifiers:[...new Set(selected)],key});
  }
  document.querySelectorAll('[data-modifier]').forEach(button=>button.onclick=()=>{const key=button.dataset.modifier;if(modifiers.has(key))modifiers.delete(key);else modifiers.add(key);button.setAttribute('aria-pressed',String(modifiers.has(key)));});
  document.querySelectorAll('[data-chord]').forEach(button=>button.onclick=()=>{const keys=button.dataset.chord.split('+');sendChord(keys.pop(),keys);});
  $('chord-send').onclick=()=>sendChord($('chord-key').value.trim().toLowerCase());
  $('chord-key').onkeydown=event=>{if(event.key==='Enter'&&!event.isComposing){event.preventDefault();$('chord-send').click();}};
  document.querySelectorAll('[data-key]').forEach(button => { button.onclick = () => {
    if(button.dataset.key==='mute'){input({type:'key',key:'mute'},()=>{status('已切换电脑静音');actionNoticeUntil=Date.now()+2000;});return;}
    if(chordSupported&&modifiers.size) {
      const fixed={selectall:['ctrl','a'],copy:['ctrl','c'],paste:['ctrl','v'],undo:['ctrl','z'],find:['ctrl','f'],switch:['alt','tab'],ctrlenter:['ctrl','enter'],newline:['shift','enter']};
      const keys=fixed[button.dataset.key]||[button.dataset.key];sendChord(keys[keys.length-1],[...modifiers,...keys.slice(0,-1)]);
    } else input({type: 'key', key: button.dataset.key});
  }; });
  async function clipboard(read) {
    if(!token)return;
    const version=generation; $('clipboard-send').disabled=$('clipboard-read').disabled=true;
    try {
      if(read) {
        const data=await request('/api/clipboard',undefined,5000);if(version!==generation)return;
        $('remote-text').value = data.text;
        document.body.classList.add('typing-mode', 'rail-drawer-open');
        $('keyboard').textContent = '鼠标';
        $('keyboard').setAttribute('aria-pressed', 'true');
        rail.sync();
        status(data.empty?'对方剪贴板没有文本':'已读取到输入框，可选择并复制');
      } else {
        let text=$('remote-text').value;
        if(!text) {
          try { text=await navigator.clipboard.readText(); }
          catch (_) { throw new Error('请先将文字粘贴到输入框，再点发到剪贴板'); }
        }
        if(version!==generation)return;
        if(!text||text.length>4000||text.includes('\0')||new TextEncoder().encode(text).length>12000||new TextEncoder().encode(JSON.stringify({text})).length>16384)throw new Error('请输入 1 至 4000 字的纯文本，过长内容请用文件传输');
        await request('/api/clipboard',{text},5000);if(version!==generation)return;status('已写入对方剪贴板');
      }
    } catch(error) { if(version===generation)status(error.retryable?'剪贴板请求结果不确定，未自动重发。请检查对方状态。':error.message,true); }
    finally { if(version===generation){actionNoticeUntil=Date.now()+5000;$('clipboard-send').disabled=$('clipboard-read').disabled=false;} }
  }
  $('clipboard-send').onclick=()=>clipboard(false);$('clipboard-read').onclick=()=>clipboard(true);
  document.querySelectorAll('[data-input]').forEach(button => { button.onclick = () => input({type: button.dataset.input}); });
  $('double-click').onclick = () => { input({type: 'click'}); input({type: 'click'}); };
  $('drag').onclick = () => { drag = !drag; $('drag').setAttribute('aria-pressed', String(drag)); $('drag').textContent = drag ? '松开拖拽' : '拖拽'; input({type: drag ? 'drag' : 'release'}); };
  $('type-text').onclick = () => {
    const text = $('remote-text').value; if (!text) return; $('type-text').disabled = true;
    input({type: 'text', text}, () => { if ($('remote-text').value === text) $('remote-text').value = ''; });
  };
  document.querySelectorAll('[data-phone-key]').forEach(button=>button.onclick=()=>input({type:'phone-key',key:button.dataset.phoneKey}));
  $('phone-enter').onclick=()=>input({type:'phone-enter'});
  const points = new Map(); let previous = null, start = null, moved = false, multi = false;
  const center = () => { const values = [...points.values()]; return {x: values.reduce((s,p) => s+p.x,0)/values.length, y: values.reduce((s,p) => s+p.y,0)/values.length}; };
  $('touchpad').onpointerdown = event => {
    event.preventDefault(); $('touchpad').setPointerCapture(event.pointerId); points.set(event.pointerId, {x:event.clientX,y:event.clientY});
    previous = center(); if (points.size === 1) { start = {x:event.clientX,y:event.clientY,time:Date.now()}; moved = false; multi = false; } else multi = true;
  };
  $('touchpad').onpointermove = event => {
    if (!points.has(event.pointerId)) return; event.preventDefault(); points.set(event.pointerId, {x:event.clientX,y:event.clientY}); const next = center();
    if (!previous) { previous = next; return; }
    const x = next.x - previous.x, y = next.y - previous.y;
    if (start && Math.hypot(next.x - start.x, next.y - start.y) > 5) moved = true;
    if (points.size >= 2) input({type:'wheel',y:clamp(-y * 9,1200)}); else if (moved) input({type:'move',x:clamp(x*1.8,2000),y:clamp(y*1.8,2000)});
    previous = next;
  };
  const lift = event => {
    if (!points.has(event.pointerId)) return; points.delete(event.pointerId);
    if (!points.size && !moved && !multi && start && Date.now()-start.time<400 && event.type === 'pointerup') input({type:'click'});
    previous = points.size ? center() : null;
  };
  $('touchpad').onpointerup = lift; $('touchpad').onpointercancel = lift;
  $('touchpad').oncontextmenu = event => event.preventDefault();
  let wheelPointer = null;
  function resetWheel() { wheelPointer = null; $('wheel-pad').classList.remove('scrolling'); }
  function scrollRemote(y, position) {
    if (!token || phone || mode !== 'remote') return;
    y = clamp(y,1200); if (!y) return;
    if (position) {
      const last=pending[pending.length-1], point=pending[pending.length-2];
      // 画面滚轮的定位与滚动成对合并，避免高频触控板事件挤满输入队列。
      if (point && point.data.type==='point' && last.data.type==='wheel' && point.data.display===display && last.data.display===display) {
        Object.assign(point.data,position); last.data.y=clamp(last.data.y+y,1200); return;
      }
      input({type:'point',...position});
    }
    input({type:'wheel',y});
  }
  $('wheel-pad').onpointerdown = event => {
    if (!token || phone || wheelPointer || event.button !== 0) return;
    event.preventDefault(); $('wheel-pad').setPointerCapture(event.pointerId);
    wheelPointer = {id:event.pointerId,y:event.clientY}; $('wheel-pad').classList.add('scrolling');
  };
  $('wheel-pad').onpointermove = event => {
    if (!wheelPointer || wheelPointer.id !== event.pointerId) return;
    event.preventDefault(); scrollRemote((wheelPointer.y-event.clientY)*9); wheelPointer.y=event.clientY;
  };
  const liftWheel = event => { if (wheelPointer && wheelPointer.id === event.pointerId) resetWheel(); };
  $('wheel-pad').onpointerup=liftWheel; $('wheel-pad').onpointercancel=liftWheel; $('wheel-pad').onlostpointercapture=liftWheel;
  $('wheel-pad').oncontextmenu = event => event.preventDefault();
  $('wheel-pad').onkeydown = event => {
    if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
    event.preventDefault(); scrollRemote(event.key === 'ArrowUp' ? 120 : -120);
  };
  const wheel = event => {
    if (!token || phone || mode !== 'remote' || event.ctrlKey || !event.deltaY) return;
    event.preventDefault();
    // 浏览器可能按像素、行或页报告滚动量，统一后再交给 Windows 滚轮接口。
    const unit = event.deltaMode === 1 ? 40 : event.deltaMode === 2 ? event.currentTarget.clientHeight : 1;
    scrollRemote(-event.deltaY*unit,event.currentTarget === $('screen') ? screenPosition(event.clientX,event.clientY) : null);
  };
  ['touchpad','wheel-pad','screen'].forEach(id => $(id).addEventListener('wheel',wheel,{passive:false}));
  const screenPoints=new Map();let screenDown=null,pinch=null,screenMulti=false;
  function sizeScreen(){
    const wrap=$('screen-wrap'),image=$('screen');if(!image.naturalWidth||!wrap.clientWidth||!wrap.clientHeight)return;
    const landscape=window.innerWidth>window.innerHeight&&!document.body.classList.contains('layout-stacked');
    const fullHeight=fillHeight&&!phone&&landscape;
    const fit=fullHeight?wrap.clientHeight/image.naturalHeight:Math.min(wrap.clientWidth/image.naturalWidth,wrap.clientHeight/image.naturalHeight);
    const width=image.naturalWidth*fit*scale,height=image.naturalHeight*fit*scale;
    image.style.width=width+'px';image.style.height=height+'px';$('screen-stage').style.width=Math.max(wrap.clientWidth,width)+'px';$('screen-stage').style.height=Math.max(wrap.clientHeight,height)+'px';
    wrap.classList.toggle('zoomed',scale>1.01);$('zoom').textContent=scale>1.01?'适应':'放大';
    $('fit-screen').hidden=phone||!landscape;$('fit-screen').textContent=fullHeight?'完整':'满高';
  }
  const screenPosition=(x,y)=>{const r=$('screen').getBoundingClientRect();return {x:Math.max(0,clamp((x-r.left)/r.width*10000,10000)),y:Math.max(0,clamp((y-r.top)/r.height*10000,10000))};};
  const pair=()=>{const p=[...screenPoints.values()];return {x:(p[0].x+p[1].x)/2,y:(p[0].y+p[1].y)/2,d:Math.max(1,Math.hypot(p[0].x-p[1].x,p[0].y-p[1].y))};};
  $('screen-wrap').onpointerdown=event=>{
    if(!token||!$('screen').naturalWidth)return;event.preventDefault();$('screen-wrap').setPointerCapture(event.pointerId);
    screenPoints.set(event.pointerId,{x:event.clientX,y:event.clientY});
    if(screenPoints.size===1){const r=$('screen').getBoundingClientRect();screenMulti=false;screenDown={inside:event.clientX>=r.left&&event.clientX<=r.right&&event.clientY>=r.top&&event.clientY<=r.bottom,x:event.clientX,y:event.clientY,time:Date.now(),left:$('screen-wrap').scrollLeft,top:$('screen-wrap').scrollTop,position:screenPosition(event.clientX,event.clientY),version:displayVersion,width:$('screen').naturalWidth,height:$('screen').naturalHeight};}
    if(screenPoints.size===2){screenMulti=true;const p=pair(),r=$('screen').getBoundingClientRect();pinch={...p,scale,xRatio:(p.x-r.left)/r.width,yRatio:(p.y-r.top)/r.height};}
  };
  $('screen-wrap').onpointermove=event=>{
    if(!screenPoints.has(event.pointerId))return;event.preventDefault();screenPoints.set(event.pointerId,{x:event.clientX,y:event.clientY});
    if(screenPoints.size>=2&&pinch){const p=pair();scale=Math.max(1,Math.min(4,pinch.scale*p.d/pinch.d));sizeScreen();const r=$('screen').getBoundingClientRect();$('screen-wrap').scrollLeft+=r.left+pinch.xRatio*r.width-p.x;$('screen-wrap').scrollTop+=r.top+pinch.yRatio*r.height-p.y;}
    else if(!phone&&!screenMulti&&screenDown){$('screen-wrap').scrollLeft=screenDown.left+screenDown.x-event.clientX;$('screen-wrap').scrollTop=screenDown.top+screenDown.y-event.clientY;}
  };
  const screenUp=event=>{
    if(!screenPoints.has(event.pointerId))return;screenPoints.delete(event.pointerId);
    if(!screenPoints.size&&screenDown&&screenDown.inside&&!screenMulti&&event.type==='pointerup'&&screenDown.version===displayVersion&&screenDown.width===$('screen').naturalWidth&&screenDown.height===$('screen').naturalHeight){
      const distance=Math.hypot(event.clientX-screenDown.x,event.clientY-screenDown.y),duration=Date.now()-screenDown.time,position=screenPosition(event.clientX,event.clientY);
      if(phone)input({type:'gesture',...screenDown.position,endX:position.x,endY:position.y,duration:Math.max(50,Math.min(1500,distance<5&&duration<400?50:duration))});
      else if(distance<5&&duration<400){input({type:'point',...position});input({type:'click'});}
    }
    if(screenPoints.size<2)pinch=null;if(!screenPoints.size)screenDown=null;
  };
  $('screen-wrap').onpointerup=screenUp;$('screen-wrap').onpointercancel=screenUp;$('screen-wrap').oncontextmenu=event=>event.preventDefault();
  $('zoom').onclick=()=>{scale=scale>1.01?1:2;sizeScreen();};
  $('fit-screen').onclick=()=>{fillHeight=!fillHeight;scale=1;$('screen-wrap').scrollLeft=0;$('screen-wrap').scrollTop=0;sizeScreen();};
  $('keyboard').onclick = () => {
    const typing = document.body.classList.toggle('typing-mode');
    $('keyboard').setAttribute('aria-pressed', String(typing));
    $('keyboard').textContent = typing ? '鼠标' : '键盘';
    if (typing) $('remote-text').focus(); else $('remote-text').blur();
    rail.sync();
  };
  $('panels').onclick = $('restore-panel').onclick = () => {
    const hidden = document.body.classList.toggle('controls-hidden');
    if (hidden) document.body.classList.remove('rail-drawer-open');
    rail.sync();
    $('restore-panel').hidden = !hidden;
    if (hidden) $('remote-text').blur();
  };
  const setLayout = stacked => { document.body.classList.toggle('layout-stacked', stacked); $('layout').textContent = stacked ? '左右布局' : '上下布局'; $('layout').setAttribute('aria-pressed', String(stacked)); };
  try { setLayout(localStorage.getItem('fq-remote-layout') === 'stacked'); } catch (_) { setLayout(false); }
  $('layout').onclick = () => { const stacked = !document.body.classList.contains('layout-stacked'); setLayout(stacked); try { localStorage.setItem('fq-remote-layout', stacked ? 'stacked' : 'side'); } catch (_) { /* 无痕或禁用存储时只保留本次布局。 */ } };
  $('rotate').onclick = () => { location.href = '/native/rotate'; };
  $('display').onchange = () => {
    if (drag) { input({type:'release'}); drag = false; $('drag').setAttribute('aria-pressed','false'); $('drag').textContent = '拖拽'; }
    display = Number($('display').value); displayVersion++; lastSeq=0;resetModifiers();zoomLevel=0;scale=1;sizeScreen();screenDown=null;resetWheel();
    $('screen-wrap').scrollTop = 0; $('screen-wrap').scrollLeft = 0;
  };
  const viewport = () => {
    const height = window.visualViewport ? window.visualViewport.height : window.innerHeight;
    document.documentElement.style.setProperty('--view-height', height + 'px');
    document.body.classList.toggle('keyboard-open', document.activeElement === $('remote-text') && height < window.innerHeight * .8);
  };
  if (window.visualViewport) window.visualViewport.addEventListener('resize', viewport);
  new ResizeObserver(sizeScreen).observe($('screen-wrap'));
  window.addEventListener('resize', viewport); $('remote-text').addEventListener('focus', viewport); $('remote-text').addEventListener('blur', viewport); viewport();
  $('remote-text').addEventListener('focus',()=>{if(phone)document.body.classList.add('typing-mode');});$('remote-text').addEventListener('blur',()=>{if(phone)document.body.classList.remove('typing-mode');});
  document.querySelectorAll('[data-key],#type-text,#phone-enter').forEach(button => button.addEventListener('pointerdown', event => { if (document.activeElement === $('remote-text')) event.preventDefault(); }));
  $('fullscreen').onclick = async () => { try { if (document.fullscreenElement) await document.exitFullscreen(); else await $('remote').requestFullscreen(); } catch (_) { $('fullscreen').hidden = true; } };
  document.addEventListener('visibilitychange', () => { if (document.hidden && mode === 'remote') end('页面已切到后台，远控已断开。'); });
  document.addEventListener('keydown', event => {
    if (!token || phone || terminal.isOpen() || mode !== 'remote' || event.isComposing ||
        !['screen-wrap','touchpad'].includes(document.activeElement.id)) return;
    const keys = {Escape:'escape',Tab:'tab',Backspace:'backspace',ArrowLeft:'left',ArrowRight:'right',ArrowUp:'up',ArrowDown:'down',PageUp:'pageup',PageDown:'pagedown',Home:'home',End:'end'};
    const chords = {a:'selectall',c:'copy',v:'paste',z:'undo',f:'find'};
    if(chordSupported) {
      const special={...keys,Enter:'enter',Delete:'delete',Insert:'insert',' ':'space'};
      const main=special[event.key]||(/^(?:[a-z0-9]|F[1-9]|F1[0-2])$/i.test(event.key)?event.key.toLowerCase():'');
      if(main&&(event.ctrlKey||event.altKey||event.metaKey||event.shiftKey||modifiers.size||special[event.key]||/^f\d+$/.test(main))) {
        event.preventDefault();const held=[...modifiers];if(event.ctrlKey)held.push('ctrl');if(event.altKey)held.push('alt');if(event.shiftKey)held.push('shift');if(event.metaKey&&main!=='win')held.push('win');sendChord(main,held);return;
      }
    }
    let key = event.key === 'Enter' ? (event.ctrlKey ? 'ctrlenter' : event.shiftKey ? 'newline' : 'enter') : keys[event.key];
    if (event.ctrlKey && chords[event.key.toLowerCase()]) key = chords[event.key.toLowerCase()];
    if (key) {event.preventDefault();input({type:'key',key});}
    else if (!event.ctrlKey && !event.altKey && !event.metaKey && [...event.key].length === 1) {event.preventDefault();input({type:'text',text:event.key});}
  });
  window.addEventListener('pagehide', () => { if (token) end('连接已关闭'); });
})();
