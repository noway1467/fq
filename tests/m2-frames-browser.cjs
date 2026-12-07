'use strict';
const fs=require('node:fs'),path=require('node:path'),http=require('node:http'),assert=require('node:assert/strict');
const {chromium}=require('playwright');
const root=path.resolve(__dirname,'..');
const output=process.env.FQ_M2_RECORDS,temporary=process.env.FQ_M2_BROWSER_TEMP;
if(!output||!temporary||!path.resolve(temporary).startsWith(path.join(root,'build','tmp')+path.sep))throw new Error('浏览器夹具输出和临时目录必须显式指定在项目内');
fs.mkdirSync(output,{recursive:true});fs.mkdirSync(temporary,{recursive:true});
const read=(folder,name)=>fs.readFileSync(path.join(output,folder,name));
const windows={full:read('windows-render','windows-frame-full.fqf'),tile:read('windows-render','windows-frame-tile.fqf')};
const phone={full:read('android-render','phone-frame-full.fqf'),tile:read('android-render','phone-frame-tile.fqf'),latest:read('android-render','phone-frame-latest-full.fqf'),portrait:read('android-render','phone-frame-portrait.fqf'),landscape:read('android-render','phone-frame-landscape.fqf')};
let platform='windows',current=windows.full,corrupt=false;const errors=[],passed=[];
const server=http.createServer(async(request,response)=>{
  const url=new URL(request.url,'http://127.0.0.1');for await(const chunk of request){}
  const json=value=>{response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify(value));};
  if(url.pathname==='/api/login'||url.pathname==='/api/reconnect')return json({token:'m2-fixture',mode:'remote'});
  if(url.pathname==='/api/status')return json({remote:true,remotePaired:true,clipboardRead:false,clipboardWrite:true});
  if(url.pathname==='/api/displays')return json({platform,clipboardRead:false,clipboardWrite:true,chord:platform==='windows',items:[{id:0,name:'像素夹具'}]});
  if(url.pathname==='/api/logout'||url.pathname==='/api/input')return json({ok:true});
  if(url.pathname==='/api/screen'){
    let frame=current;const since=Number(url.searchParams.get('since'));
    if(corrupt){corrupt=false;frame=Buffer.from(phone.tile);frame.writeUInt16BE(65535,18);}
    else if(since===frame.readUInt32BE(8)){frame=Buffer.from(frame.subarray(0,18));frame[4]=0;frame.writeUInt16BE(0,16);await new Promise(resolve=>setTimeout(resolve,300));}
    else if(platform==='android'&&frame[4]===2&&since!==frame.readUInt32BE(8)-1)frame=phone.latest;
    response.writeHead(200,{'Content-Type':'application/octet-stream','Content-Length':frame.length});return response.end(frame);
  }
  const asset=url.pathname==='/'?'index.html':url.pathname.slice(1);
  if(['index.html','app.js','terminal.js','remote-input.js','app.css'].includes(asset)){response.writeHead(200,{'Content-Type':asset.endsWith('.js')?'application/javascript':asset.endsWith('.css')?'text/css':'text/html'});return response.end(fs.readFileSync(path.join(root,'assets','tools',asset)));}
  response.writeHead(204);response.end();
});
(async()=>{
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));const browser=await chromium.launchPersistentContext(path.join(temporary,'profile'),{headless:true,executablePath:process.env.EDGE_PATH,viewport:{width:1000,height:760},downloadsPath:temporary});const page=await browser.newPage();
  page.on('pageerror',error=>errors.push(error.message));page.on('console',message=>{if(['error','warning'].includes(message.type()))errors.push(message.text());});
  await page.addInitScript(()=>{const original=HTMLCanvasElement.prototype.getContext;HTMLCanvasElement.prototype.getContext=function(type,options){return original.call(this,type,type==='2d'?{...options,willReadFrequently:true}:options);};});
  const connect=async()=>{await page.locator('#code').fill('123456');await page.locator('#connect').click();await page.waitForFunction(()=>document.querySelector('#screen').width===400&&document.querySelector('#screen').height===300);};
  const pixel=async(x,y)=>page.locator('#screen').evaluate((canvas,p)=>Array.from(canvas.getContext('2d').getImageData(p.x,p.y,1,1).data),{x,y});
  try{
    await page.goto(`http://127.0.0.1:${server.address().port}/#remote`);await connect();assert.ok((await pixel(20,20)).slice(0,3).every(value=>value>240));passed.push('Windows 首帧 JPEG 解码');current=windows.tile;
    await page.waitForFunction(()=>{const data=document.querySelector('#screen').getContext('2d').getImageData(144,144,1,1).data;return data[0]<10&&data[1]<10&&data[2]<10;});assert.ok((await pixel(300,250)).slice(0,3).every(value=>value>240));passed.push('Windows kind2 脏块合成且保留未变区域');
    await page.evaluate(()=>window.feiqStop());platform='android';current=phone.full;await connect();assert.ok((await pixel(20,20)).slice(0,3).every(value=>value>240));passed.push('Android 原生编码首帧解码');current=phone.tile;
    await page.waitForFunction(()=>{const data=document.querySelector('#screen').getContext('2d').getImageData(144,144,1,1).data;return data[0]<10&&data[1]<10&&data[2]<10;});assert.ok((await pixel(300,250)).slice(0,3).every(value=>value>240));passed.push('Android kind2 原生 JPEG 脏块合成');
    for(const dark of [false,true]){await page.emulateMedia({colorScheme:dark?'dark':'light'});await page.screenshot({path:path.join(output,`phone-delta-browser-${dark?'dark':'light'}.png`)});}passed.push('亮暗主题真实浏览器渲染');
    corrupt=true;await page.waitForFunction(()=>document.querySelector('#remote-error').textContent.includes('重试'));await page.waitForFunction(()=>document.querySelector('#remote-error').hidden);assert.ok((await pixel(144,144)).slice(0,3).every(value=>value<10));passed.push('错误图块清基线后整帧恢复');
    current=phone.portrait;await page.waitForFunction(()=>document.querySelector('#screen').width===200&&document.querySelector('#screen').height===300);assert.ok((await pixel(144,144)).slice(0,3).every(value=>value>240));passed.push('竖屏尺寸变化丢弃旧脏块');
    current=phone.landscape;await page.waitForFunction(()=>document.querySelector('#screen').width===300&&document.querySelector('#screen').height===200);assert.ok((await pixel(144,144)).slice(0,3).every(value=>value>240));await page.screenshot({path:path.join(output,'phone-landscape-browser.png')});passed.push('横屏重建基线且无残影');
    await page.evaluate(()=>window.feiqStop());assert.equal(errors.length,0,errors.join('\n'));passed.push('无 JavaScript 错误或警告');console.log(`RESULT real browser frame checks=${passed.length} failures=0`);
  }catch(error){await page.screenshot({path:path.join(output,'frame-browser-failure.png')});throw error;}
  finally{fs.writeFileSync(path.join(output,'frame-browser-results.json'),JSON.stringify({passed,errors},null,2));await browser.close();server.closeAllConnections();await new Promise(resolve=>server.close(resolve));}
})().catch(error=>{console.error(error);process.exitCode=1;});
