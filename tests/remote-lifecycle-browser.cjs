'use strict';
const fs=require('node:fs'),path=require('node:path'),http=require('node:http');
const {chromium}=require('playwright');
const root=path.resolve(__dirname,'..');
const output=process.env.FQ_VALIDATION_DIR;
const temporary=process.env.FQ_BROWSER_TEMP;
fs.mkdirSync(output,{recursive:true});
fs.mkdirSync(temporary,{recursive:true});
let logins=0,inputs=0;
const server=http.createServer(async(req,res)=>{
  const url=new URL(req.url,'http://127.0.0.1');
  const chunks=[];for await(const chunk of req)chunks.push(chunk);
  const json=value=>{res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(value));};
  if(['/api/login','/api/reconnect'].includes(url.pathname))return json({token:'session-'+(++logins),mode:'remote'});
  if(url.pathname==='/api/status')return json({remote:true,remotePaired:true});
  if(url.pathname==='/api/displays')return json({platform:'windows',chord:true,items:[{id:0,name:'验收画面'}]});
  if(url.pathname==='/api/input'){inputs++;return json({ok:true});}
  if(url.pathname==='/api/logout')return json({ok:true});
  if(url.pathname==='/api/screen'){
    res.writeHead(200,{'Content-Type':'image/gif'});
    return res.end(Buffer.from('R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7','base64'));
  }
  const name=url.pathname==='/'?'index.html':url.pathname.slice(1);
  if(['index.html','app.js','terminal.js','remote-input.js','app.css'].includes(name)){
    res.writeHead(200,{'Content-Type':name.endsWith('.js')?'application/javascript':name.endsWith('.css')?'text/css':'text/html'});
    return res.end(fs.readFileSync(path.join(root,'assets/tools',name)));
  }
  res.writeHead(204);res.end();
});
(async()=>{
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const browser=await chromium.launchPersistentContext(path.join(temporary,'profile'),{
    executablePath:process.env.EDGE_PATH,headless:true,viewport:{width:960,height:540}
  });
  const results=[];
  const check=(name,value,details)=>results.push({name,passed:Boolean(value),details});
  try {
    const page=await browser.newPage();
    await page.goto(`http://127.0.0.1:${server.address().port}/#remote`);
    if (process.argv[2] === 'first-frame') {
      let release;
      const held = new Promise(resolve => release = resolve);
      await page.route('**/api/screen?*', async route => { await held; await route.continue(); });
      await page.locator('#reconnect').click();
      await page.waitForFunction(() => document.body.classList.contains('remote-active'));
      await page.evaluate(() => {
        document.querySelector('#drag').click();
        document.querySelector('#remote-text').value = '首帧等待期间的草稿';
        document.querySelector('#type-text').click();
      });
      const state = await page.evaluate(() => ({
        drag: document.querySelector('#drag').getAttribute('aria-pressed'),
        disabled: document.querySelector('#type-text').disabled
      }));
      check('首帧前不发送输入、不假装拖拽或锁住发送按钮', inputs === 0 && state.drag === 'false' && !state.disabled, state);
      release();
      await page.waitForFunction(() => document.querySelector('#screen').width > 0);
      await page.evaluate(() => document.querySelector('#type-text').click());
      await page.waitForFunction(() => document.querySelector('#remote-text').value === '');
      check('首帧后原草稿仍能正常发送', inputs === 1, {inputs});
      return;
    }
    await page.locator('#code').fill('123456');await page.locator('#connect').click();
    await page.waitForFunction(()=>document.querySelector('#screen').width>0);
    if (process.argv[2] === 'manual-stop') {
      const before = logins;
      await page.evaluate(() => window.feiqStop());
      await page.evaluate(() => window.feiqResume());
      await page.waitForTimeout(350);
      check('主动断开后返回页面不自动重连', logins === before, {before, after:logins});
      return;
    }
    const before=logins;
    await page.evaluate(()=>{
      if(window.feiqPause)window.feiqPause();else window.feiqStop();
    });
    await page.evaluate(()=>window.feiqCheck());
    await page.waitForTimeout(250);
    check('页面暂停后迟到状态检查不自动登录',logins===before,{before,after:logins});
    await page.evaluate(()=>{if(window.feiqResume)window.feiqResume();else window.feiqCheck();});
    await page.waitForFunction(()=>document.querySelector('#screen').width>0);
    let releaseOld,seenOld;
    const seen=new Promise(resolve=>seenOld=resolve),held=new Promise(resolve=>releaseOld=resolve);
    await page.route('**/api/input',async route=>{
      if(route.request().postDataJSON().text==='old'){
        seenOld();await held;
        await route.fulfill({json:{ok:true}}).catch(()=>{});
      } else await route.continue();
    });
    await page.locator('#keyboard').click();await page.locator('#remote-text').fill('old');
    await page.locator('#type-text').click();await seen;
    await page.evaluate(()=>window.feiqStop());await page.locator('#reconnect').click();
    await page.waitForFunction(()=>document.querySelector('#screen').width>0);
    await page.locator('#keyboard').click();await page.locator('#remote-text').fill('new');
    const inputBefore=inputs,started=Date.now();await page.locator('#type-text').click();
    await page.waitForTimeout(600);
    check('新会话输入无需等待旧请求超时',inputs===inputBefore+1,{milliseconds:Date.now()-started,inputs:inputs-inputBefore});
    releaseOld();
    await page.waitForTimeout(80);
    await page.unroute('**/api/input');
    await page.evaluate(()=>window.feiqStop());
  } finally {
    fs.writeFileSync(path.join(output,'lifecycle.json'),JSON.stringify(results,null,2));
    console.log(JSON.stringify(results));
    await browser.close();server.closeAllConnections();await new Promise(resolve=>server.close(resolve));
    if(results.some(item=>!item.passed))process.exitCode=1;
  }
})().catch(error=>{console.error(error);process.exitCode=1;});
