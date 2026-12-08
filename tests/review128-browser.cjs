'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const {chromium} = require('playwright');
const root = path.resolve(__dirname, '..');
const output = process.env.FQ_VALIDATION_DIR;
const temporary = process.env.FQ_BROWSER_TEMP;
fs.mkdirSync(output, {recursive:true});
fs.mkdirSync(temporary, {recursive:true});
let phone = false, openCalls = 0, inputCalls = 0, terminalInput = '';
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
    return json({platform:phone ? 'android' : 'windows',chord:true,terminal:!phone,items:[{id:0,name:'验收画面'}]});
  if (url.pathname === '/api/input') {
    inputCalls++;
    if (phone && inputCalls === 1) return json({error:'此界面包含密码或系统设置，请在手机上操作'}, 403);
    return json({ok:true});
  }
  if (url.pathname === '/api/logout') return json({ok:true});
  if (url.pathname === '/api/terminal') {
    if (body.action === 'open' && ++openCalls === 1) return json({error:'终端暂时不可用'}, 503);
    if (body.action === 'input') terminalInput = body.text;
    return json({session:1,offset:0,running:true,shell:'cmd',output:'',reset:true});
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
    const page = await browser.newPage();
    page.on('pageerror', error => errors.push(error.message));
    const connect = async () => {
      await page.goto(`http://127.0.0.1:${server.address().port}/#remote`);
      await page.locator('#code').fill('123456');
      await page.locator('#connect').click();
      await page.waitForFunction(() => document.querySelector('#screen').width > 0);
    };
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
      await page.screenshot({path:path.join(output, 'phone-restricted-' + (dark ? 'dark' : 'light') + '.png')});
    }
    await page.waitForTimeout(5000);
    assert.equal(await page.locator('#remote-error').isVisible(), false);
    pass('提示展示期结束后恢复普通画面状态');
    assert.deepEqual(errors, []);
    pass('浏览器无未处理脚本异常');
  } catch (error) {
    results.push({passed:false,error:String(error.stack || error)});
    console.error(error);
    process.exitCode = 1;
  } finally {
    fs.writeFileSync(path.join(output, 'review128-browser.json'), JSON.stringify(results, null, 2));
    await browser.close();
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
})();
