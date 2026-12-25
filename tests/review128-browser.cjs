'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const {chromium} = require('playwright');
const root = path.resolve(__dirname, '..');
const output = process.env.FQ_VALIDATION_DIR;
const temporary = process.env.FQ_BROWSER_TEMP;
const selected = process.argv[2] || 'interaction';
const sections = [...new Set(selected === 'all'
  ? ['interaction', 'terminal-errors', 'terminal-lifecycle'] : selected.split(','))];
assert.ok(sections.every(section => ['interaction', 'terminal-errors', 'terminal-lifecycle'].includes(section)),
  '未知浏览器用例组');
fs.mkdirSync(output, {recursive:true});
fs.mkdirSync(temporary, {recursive:true});
let phone = false, openCalls = 0, inputCalls = 0, terminalInput = '';
let terminalError = 0, pollCalls = 0, clipboardText = '';
let pollError = false, actionError = false, terminalRunning = true;
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString()) : {};
  const json = (value, status = 200) => {
    res.writeHead(status, {'Content-Type':'application/json'});
    res.end(JSON.stringify(value));
  };
  if (['/api/login','/api/reconnect'].includes(url.pathname)) return json({token:'review128',mode:'remote'});
  if (url.pathname === '/api/status') return json({remote:true,remotePaired:true});
  if (url.pathname === '/api/displays')
    return json({platform:phone ? 'android' : 'windows',chord:true,terminal:!phone,
      clipboardRead:!phone,clipboardWrite:true,items:[{id:0,name:'验收画面'}]});
  if (url.pathname === '/api/clipboard') return json({text:clipboardText,empty:clipboardText.length === 0});
  if (url.pathname === '/api/input') {
    inputCalls++;
    if (phone && inputCalls === 1) return json({error:'此界面包含密码或系统设置，请在手机上操作'}, 403);
    return json({ok:true});
  }
  if (url.pathname === '/api/logout') return json({ok:true});
  if (url.pathname === '/api/terminal') {
    if (body.action === 'open' && ++openCalls === 1) return json({error:'终端暂时不可用'}, 503);
    if (body.action === 'input') {
      terminalInput = body.text;
      if (terminalError) return json({error:'模拟命令失败，草稿应保留'}, terminalError);
    }
    if (body.action === 'clear' && actionError) return json({error:'模拟清屏失败'}, 500);
    if (body.action === 'restart') terminalRunning = true;
    if (req.method === 'GET') {
      pollCalls++;
      if (pollError) return json({error:'模拟输出拉取失败'}, 503);
    }
    return json({session:1,offset:pollCalls,running:terminalRunning,shell:'cmd',
      output:pollCalls ? '新输出 ' + pollCalls : '',reset:true});
  }
  if (url.pathname === '/api/screen') {
    res.writeHead(200, {'Content-Type':'image/gif'});
    return res.end(Buffer.from('R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7','base64'));
  }
  const name = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
  if (['index.html','app.js','terminal.js','remote-input.js','app.css'].includes(name)) {
    res.writeHead(200, {'Content-Type':name.endsWith('.js') ? 'application/javascript'
      : name.endsWith('.css') ? 'text/css' : 'text/html'});
    return res.end(fs.readFileSync(path.join(root, 'assets/tools', name)));
  }
  res.writeHead(204);
  res.end();
});

(async () => {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const browser = await chromium.launchPersistentContext(path.join(temporary, 'profile'), {
    executablePath:process.env.EDGE_PATH,headless:true,viewport:{width:960,height:540}
  });
  const results = [], errors = [];
  const pass = name => { results.push({name,passed:true}); console.log('PASS ' + name); };
  try {
    for (const section of sections) {
    phone = false;
    openCalls = inputCalls = pollCalls = terminalError = 0;
    terminalInput = clipboardText = '';
    pollError = actionError = false;
    terminalRunning = true;
    const page = await browser.newPage();
    page.on('pageerror', error => errors.push(error.message));
    const connect = async () => {
      await page.goto('about:blank');
      await page.goto(`http://127.0.0.1:${server.address().port}/#remote`);
      await page.locator('#code').fill('123456');
      await page.locator('#connect').click();
      await page.waitForFunction(() => document.querySelector('#screen').width > 0);
    };
    if (section === 'terminal-errors') {
      for (const error of [400,500,408]) {
        openCalls = 0;
        pollCalls = 0;
        terminalError = error;
        pollError = false;
        terminalRunning = true;
        await connect();
        await page.locator('#open-terminal').click();
        await page.waitForFunction(() => document.querySelector('#terminal-status').textContent.includes('重新连接'));
        await page.locator('#terminal-input').fill('echo 失败草稿 English');
        await page.locator('#terminal-send').click();
        await page.waitForFunction(() => document.querySelector('#terminal-text').textContent.startsWith('新输出'));
        const prior = pollCalls;
        await page.waitForFunction(prior => Number(document.querySelector('#terminal-text').textContent.split(' ')[1])
          > prior + 2, prior);
        assert.equal(await page.locator('#terminal-status').textContent(), '模拟命令失败，草稿应保留');
        assert.equal(await page.locator('#terminal-status').isVisible(), true);
        assert.equal(await page.locator('#terminal-input').inputValue(), 'echo 失败草稿 English');
        assert.equal(openCalls, 2);
        pollError = true;
        await page.waitForResponse(response => new URL(response.url()).pathname === '/api/terminal'
          && response.request().method() === 'GET' && response.status() === 503);
        pollError = false;
        await page.waitForResponse(response => new URL(response.url()).pathname === '/api/terminal'
          && response.request().method() === 'GET' && response.status() === 200);
        assert.equal(await page.locator('#terminal-status').textContent(), '模拟命令失败，草稿应保留');
        if (error === 408) {
          for (const dark of [false,true]) {
            await page.evaluate(dark => { document.documentElement.dataset.theme = dark ? 'dark' : 'light'; }, dark);
            await page.screenshot({path:path.join(output, 'terminal-error-' + (dark ? 'dark' : 'light') + '.png')});
          }
        }
        terminalError = 0;
        await page.locator('#terminal-send').click();
        await page.waitForFunction(() => document.querySelector('#terminal-input').value === '');
        assert.equal(await page.locator('#terminal-status').isHidden(), true);
        pass(`命令 ${error} 错误跨成功/失败轮询保留，明确重发成功后清除`);
        await page.locator('#terminal-back').click();
      }
      openCalls = 1;
      await connect();
      await page.locator('#open-terminal').click();
      await page.waitForFunction(() => !document.querySelector('#terminal-send').disabled);
      pollError = true;
      await page.waitForFunction(() => document.querySelector('#terminal-status').textContent === '模拟输出拉取失败');
      pollError = false;
      await page.waitForFunction(() => document.querySelector('#terminal-status').hidden);
      pass('纯输出拉取错误在恢复后自动清除');
      actionError = true;
      await page.locator('#terminal-clear-btn').click();
      await page.waitForFunction(() => document.querySelector('#terminal-status').textContent === '模拟清屏失败');
      const afterAction = pollCalls;
      await page.waitForFunction(prior => Number(document.querySelector('#terminal-text').textContent.split(' ')[1])
        > prior + 2, afterAction);
      assert.equal(await page.locator('#terminal-status').textContent(), '模拟清屏失败');
      terminalRunning = false;
      await page.waitForFunction(() => document.querySelector('#terminal-dot').classList.contains('stopped'));
      assert.equal(await page.locator('#terminal-status').textContent(), '模拟清屏失败');
      await page.locator('#terminal-more').click();
      await page.locator('#terminal-menu-restart').click();
      await page.waitForFunction(() => !document.querySelector('#terminal-dot').classList.contains('stopped'));
      assert.equal(await page.locator('#terminal-status').isHidden(), true);
      pass('操作错误不被轮询或进程退出覆盖，重启成功后清除');
      actionError = true;
      await page.locator('#terminal-clear-btn').click();
      await page.waitForFunction(() => document.querySelector('#terminal-status').textContent === '模拟清屏失败');
      await page.locator('#terminal-back').click();
      await page.locator('#open-terminal').click();
      await page.waitForFunction(() => !document.querySelector('#terminal-send').disabled);
      assert.equal(await page.locator('#terminal-status').isHidden(), true);
      pass('面板重开不继承旧操作错误');
    } else if (section === 'terminal-lifecycle') {
      openCalls = 1;
      await connect();
      await page.locator('#open-terminal').click();
      await page.waitForFunction(() => !document.querySelector('#terminal-send').disabled);
      let releaseInput, enteredInput;
      const inputEntered = new Promise(resolve => { enteredInput = resolve; });
      const inputGate = new Promise(resolve => { releaseInput = resolve; });
      await page.route('**/api/terminal', async route => {
        if (route.request().postDataJSON().action !== 'input') return route.continue();
        enteredInput();
        await inputGate;
        await route.fulfill({status:500,contentType:'application/json',body:'{"error":"旧面板输入失败"}'});
      });
      await page.locator('#terminal-input').fill('旧命令');
      await page.locator('#terminal-send').click();
      await inputEntered;
      await page.locator('#terminal-back').click();
      await page.locator('#open-terminal').click();
      await page.waitForFunction(() => !document.querySelector('#terminal-send').disabled);
      await page.locator('#terminal-input').fill('新面板草稿');
      releaseInput();
      await page.waitForTimeout(150);
      assert.equal(await page.locator('#terminal-input').inputValue(), '新面板草稿');
      assert.equal(await page.locator('#terminal-send').isEnabled(), true);
      assert.notEqual(await page.locator('#terminal-status').textContent(), '旧面板输入失败');
      await page.unroute('**/api/terminal');
      pass('终端旧输入失败回调不改重开面板的草稿和发送状态');
      let releasePoll, enteredPoll;
      const pollEntered = new Promise(resolve => { enteredPoll = resolve; });
      const pollGate = new Promise(resolve => { releasePoll = resolve; });
      let latePolls = 0;
      await page.route('**/api/terminal?*', async route => {
        latePolls++;
        enteredPoll();
        await pollGate;
        await route.fulfill({status:500,contentType:'application/json',body:'{"error":"迟到轮询失败"}'}).catch(() => {});
      });
      await pollEntered;
      await page.locator('#terminal-back').click();
      releasePoll();
      await page.waitForTimeout(750);
      assert.equal(latePolls, 1);
      assert.equal(await page.locator('#terminal-view').isHidden(), true);
      pass('终端隐藏后迟到轮询异常不重新安排轮询');
    } else {
    await connect();
    await page.locator('#open-terminal').click();
    await page.waitForFunction(() => document.querySelector('#terminal-status').textContent.includes('重新连接'));
    assert.equal(await page.locator('#terminal-send').isEnabled(), true);
    const command = 'rem ' + 'a'.repeat(3996);
    await page.locator('#terminal-input').fill(command);
    await page.locator('#terminal-send').click();
    await page.waitForFunction(() => document.querySelector('#terminal-input').value === '');
    assert.equal(openCalls, 2);
    assert.equal(terminalInput, command + '\n');
    pass('终端首次失败后发送可重新连接，4000字正文完整提交一次');
    await page.screenshot({path:path.join(output, 'terminal-recovered-light.png')});
    await page.locator('#terminal-back').click();
    await page.evaluate(() => {
      document.querySelector('#rail-keyboard').click();
      document.querySelector('#remote-text').value = '收起保留的草稿';
      document.querySelector('#floating-close').click();
    });
    assert.equal(await page.locator('#keyboard').textContent(), '键盘');
    assert.equal(await page.locator('#keyboard').getAttribute('aria-pressed'), 'false');
    assert.equal(await page.locator('#remote-text').inputValue(), '收起保留的草稿');
    pass('浮动键盘收起同步按钮状态并保留草稿');
    for (const dark of [false,true]) {
      const draft = '草稿 English 😀 ' + '长文本'.repeat(100);
      await page.evaluate(({draft,dark}) => {
        document.documentElement.dataset.theme = dark ? 'dark' : 'light';
        if (!document.body.classList.contains('typing-mode')) document.querySelector('#rail-keyboard').click();
        document.querySelector('#remote-text').value = draft;
      }, {draft,dark});
      clipboardText = '';
      let releaseClipboard;
      const clipboardGate = new Promise(resolve => { releaseClipboard = resolve; });
      await page.route('**/api/clipboard', async route => { await clipboardGate; await route.continue(); });
      await page.locator('#clipboard-read').click();
      await page.evaluate(() => document.querySelector('#floating-close').click());
      releaseClipboard();
      await page.waitForFunction(() => document.querySelector('#remote-error').textContent === '对方剪贴板没有文本');
      await page.unroute('**/api/clipboard');
      assert.equal(await page.locator('#remote-text').inputValue(), draft);
      assert.equal(await page.locator('#keyboard').getAttribute('aria-pressed'), 'false');
      assert.equal(await page.evaluate(() => document.body.classList.contains('typing-mode')), false);
      assert.equal(await page.evaluate(() => document.body.classList.contains('rail-drawer-open')), false);
      await page.screenshot({path:path.join(output, 'empty-clipboard-' + (dark ? 'dark' : 'light') + '.png')});
      clipboardText = '非空剪贴板 中文 English';
      await page.evaluate(() => document.querySelector('#rail-keyboard').click());
      await page.locator('#clipboard-read').click();
      await page.waitForFunction(() => document.querySelector('#remote-text').value === '非空剪贴板 中文 English');
      assert.equal(await page.locator('#keyboard').getAttribute('aria-pressed'), 'true');
      pass('空剪贴板保草稿及收起状态，非空仍能读取：' + (dark ? '暗' : '亮'));
    }
    const field = page.locator('#remote-text');
    const submitted = await field.inputValue();
    let finishInput;
    const heldInput = new Promise(resolve => { finishInput = resolve; });
    let textPosts = 0;
    await page.route('**/api/input', async route => {
      textPosts++;
      await heldInput;
      await route.fulfill({json:{ok:true}});
    });
    const sent = page.waitForRequest('**/api/input');
    await field.press('Control+Enter');
    assert.equal((await sent).postDataJSON().text, submitted);
    await field.fill('');
    await field.fill(submitted);
    finishInput();
    await page.waitForFunction(() => !document.querySelector('#type-text').disabled);
    assert.equal(await field.inputValue(), submitted);
    const prevented = await field.evaluate(node => ['repeat','ime'].map(kind => {
      const event = new KeyboardEvent('keydown', {
        key:'Enter', ctrlKey:true, bubbles:true, cancelable:true, repeat:kind === 'repeat', keyCode:kind === 'ime' ? 229 : 13
      });
      return !node.dispatchEvent(event);
    }));
    assert.deepEqual(prevented, [true, false]);
    assert.equal(await page.locator('#type-text').isEnabled(), true);
    assert.equal(textPosts, 1);
    await page.unroute('**/api/input');
    pass('快捷发送保留重新编辑的同文草稿，长按及输入法选词不重复提交');
    const sentTypes = [];
    await page.route('**/api/input', async route => {
      sentTypes.push(route.request().postDataJSON().type);
      await route.continue();
    });
    const lastDrag = page.waitForResponse(r => r.url().endsWith('/api/input') && sentTypes.length === 3);
    await page.evaluate(() => {
      document.querySelector('#drag').click();
      document.querySelector('[data-input="click"]').click();
      if (document.querySelector('#drag').getAttribute('aria-pressed') !== 'false') throw Error('左击后仍在拖拽');
      document.querySelector('#drag').click();
    });
    await lastDrag;
    assert.deepEqual(sentTypes, ['drag', 'click', 'drag']);
    assert.equal(await page.locator('#drag').getAttribute('aria-pressed'), 'true');
    pass('拖拽中左击复位，第二次拖拽重新按下');
    let clipboardRequests = 0;
    await page.route('**/api/clipboard', async route => {
      clipboardRequests++;
      await route.fulfill({status:401, contentType:'application/json', body:'{"error":"会话已结束"}'});
    });
    const renewed = page.waitForResponse(r => r.url().endsWith('/api/reconnect') && r.status() === 200);
    await page.evaluate(() => document.querySelector('#clipboard-send').click());
    await renewed;
    await page.waitForFunction(() => document.querySelector('#screen').width > 0);
    assert.equal(clipboardRequests, 1);
    assert.equal(await page.locator('#drag').getAttribute('aria-pressed'), 'false');
    pass('剪贴板 401 恢复会话，写操作只提交一次');
    await page.unroute('**/api/input');
    await page.unroute('**/api/clipboard');
    phone = true;
    inputCalls = 0;
    await page.goto('about:blank');
    await connect();
    await page.evaluate(() => document.querySelector('[data-phone-key=home]').click());
    await page.waitForFunction(() => document.querySelector('#remote-error').textContent.includes('密码'));
    await page.waitForTimeout(500);
    await page.evaluate(() => document.querySelector('[data-phone-key=home]').click());
    await page.waitForTimeout(250);
    assert.equal(inputCalls, 2);
    assert.equal(await page.locator('#remote-error').isVisible(), true);
    assert.match(await page.locator('#remote-error').getAttribute('class'), /error/);
    assert.match(await page.locator('#remote-error').textContent(), /请在手机上操作/);
    pass('控手机受限提示在新画面和随后成功操作后保持可见');
    for (const dark of [false,true]) {
      await page.evaluate(value => {
        document.documentElement.dataset.theme = value ? 'dark' : 'light';
      }, dark);
      await page.screenshot({
        animations: 'disabled',
        path: path.join(output, 'phone-restricted-' + (dark ? 'dark' : 'light') + '.png')
      });
    }
    await page.waitForTimeout(5000);
    assert.equal(await page.locator('#remote-error').isVisible(), false);
    pass('提示展示期结束后恢复普通画面状态');
    for (const width of [960, 768, 640]) {
      await page.setViewportSize({width, height:540});
      for (const label of ['上下布局', '左右布局']) {
        assert.equal(await page.locator('#layout').textContent(), label);
        const clipped = await page.locator('.remote-toolbar > button:visible').evaluateAll(buttons =>
          buttons.filter(button => {
            const box = button.getBoundingClientRect();
            const range = document.createRange();
            range.selectNodeContents(button);
            const text = range.getBoundingClientRect();
            return text.left < box.left || text.right > box.right || button.scrollWidth > button.clientWidth;
          }).map(button => button.textContent));
        assert.deepEqual(clipped, [], width + 'px 下工具栏文字超出按钮');
        await page.locator('#layout').click();
      }
    }
    pass('控手机横屏面板在宽窄窗口与两种布局下完整显示按钮文字');
    }
    await page.close();
    }
    assert.deepEqual(errors, []);
    pass('浏览器无未处理脚本异常');
  } catch (error) {
    results.push({passed:false,error:String(error.stack || error)});
    console.error(error);
    process.exitCode = 1;
  } finally {
    fs.writeFileSync(path.join(output, 'review128-browser-' + selected + '.json'),
      JSON.stringify(results, null, 2));
    await browser.close();
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
})();
