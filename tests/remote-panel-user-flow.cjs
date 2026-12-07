'use strict';
const fs = require('node:fs'), path = require('node:path'), http = require('node:http');
const {chromium} = require('playwright');
const root = path.resolve(__dirname, '..');
const output = process.env.FQ_VALIDATION_DIR, temporary = process.env.FQ_BROWSER_TEMP;
fs.mkdirSync(output, {recursive:true});
fs.mkdirSync(temporary, {recursive:true});
const server = http.createServer((request, response) => {
  const url = new URL(request.url, 'http://127.0.0.1');
  request.resume();
  const json = value => { response.writeHead(200, {'Content-Type':'application/json'}); response.end(JSON.stringify(value)); };
  if (['/api/login','/api/reconnect'].includes(url.pathname)) return json({token:'panel-session', mode:'remote'});
  if (url.pathname === '/api/status') return json({remote:true, remotePaired:true});
  if (url.pathname === '/api/displays') return json({platform:'windows', items:[{id:0, name:'合成验收画面'}]});
  if (url.pathname === '/api/input' || url.pathname === '/api/logout') return json({ok:true});
  if (url.pathname === '/api/screen') {
    response.writeHead(200, {'Content-Type':'image/gif'});
    return response.end(Buffer.from('R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7', 'base64'));
  }
  const name = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
  if (['index.html','app.js','terminal.js','remote-input.js','app.css'].includes(name)) {
    response.writeHead(200, {'Content-Type':name.endsWith('.js') ? 'application/javascript' :
      name.endsWith('.css') ? 'text/css' : 'text/html'});
    return response.end(fs.readFileSync(path.join(root, 'assets/tools', name)));
  }
  response.writeHead(204); response.end();
});
(async () => {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const browser = await chromium.launchPersistentContext(path.join(temporary, 'profile'), {
    executablePath:process.env.EDGE_PATH, headless:true, viewport:{width:640,height:360}, hasTouch:true
  });
  const results = [], errors = [];
  const check = (name, passed, details) => results.push({name, passed:Boolean(passed), details});
  try {
    const page = await browser.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.address().port}/#remote`);
    await page.locator('#code').fill('123456'); await page.locator('#connect').click();
    await page.waitForFunction(() => document.querySelector('#screen').width > 0);
    await page.evaluate(() => document.documentElement.dataset.native = 'true');
    await page.evaluate(() => document.querySelector('#rail-panel').click());
    const width = () => page.evaluate(() => document.querySelector('#control-panel').getBoundingClientRect().width);
    const drag = async distance => {
      const grip = await page.locator('#panel-resize').boundingBox();
      const x = grip.x + grip.width / 2, y = grip.y + grip.height / 2;
      await page.mouse.move(x,y); await page.mouse.down();
      await page.mouse.move(x-distance,y,{steps:8}); await page.mouse.up();
    };
    await drag(176);
    const selected = await width();
    await page.setViewportSize({width:360,height:640});
    await page.waitForTimeout(80);
    const portrait = await width();
    await page.setViewportSize({width:640,height:360});
    await page.waitForTimeout(80);
    check('横屏调宽后旋转往返保留用户宽度', Math.abs(await width()-selected)<2, {
      selected, portrait, restored:await width()
    });
    await page.setViewportSize({width:360,height:640});
    await page.evaluate(() => document.querySelector('#rail-keyboard').click());
    const before = await width();
    await drag(-60);
    const after = await width();
    check('竖屏浮动键盘手柄实际改变宽度', before-after>=40, {before, after});
    await page.screenshot({path:path.join(output,'portrait-keyboard.png')});
    await page.evaluate(() => {
      document.querySelector('#remote-text').value='未发送的中文草稿 English';
      document.querySelector('#floating-close').click();
      document.querySelector('#rail-keyboard').click();
    });
    check('浮动输入收起再开保留草稿', await page.locator('#remote-text').inputValue()==='未发送的中文草稿 English');
    await page.evaluate(() => document.documentElement.dataset.theme='dark');
    await page.screenshot({path:path.join(output,'portrait-keyboard-dark.png')});
    await page.setViewportSize({width:640,height:360});
    await page.evaluate(() => document.querySelector('#rail-panel').click());
    await page.screenshot({path:path.join(output,'landscape-panel.png')});
    check('主要操作没有横向溢出', await page.evaluate(() => {
      const panel=document.querySelector('#control-panel');return panel.scrollWidth<=panel.clientWidth;
    }));
    check('页面无脚本错误', errors.length===0, errors);
  } finally {
    fs.writeFileSync(path.join(output,'results.json'),JSON.stringify(results,null,2));
    console.log(results);
    await browser.close(); server.closeAllConnections(); await new Promise(resolve=>server.close(resolve));
    if (results.some(result=>!result.passed)) process.exitCode=1;
  }
})().catch(error=>{console.error(error);process.exitCode=1;});
