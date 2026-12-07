'use strict';
const fs=require('node:fs'),path=require('node:path'),http=require('node:http'),assert=require('node:assert/strict');
const {chromium}=require('playwright');
const root=path.resolve(__dirname,'..'),out=path.join(root,'build/verification-124/shared-browser'),temp=path.join(root,'build/tmp/c124browser');
fs.mkdirSync(out,{recursive:true});fs.mkdirSync(temp,{recursive:true});
let busy=true,attempts=0;
const server=http.createServer((req,res)=>{
  const url=new URL(req.url,'http://127.0.0.1');
  const json=(data,code=200)=>{res.writeHead(code,{'Content-Type':'application/json'});res.end(JSON.stringify(data));};
  if(url.pathname==='/api/login'||url.pathname==='/api/reconnect')return json({token:'test-token'});
  if(url.pathname==='/api/status')return json({listPaging:true,directoryArchive:true,entryCheck:false});
  if(url.pathname==='/api/share-status')return json({revision:1});
  if(url.pathname==='/api/logout')return json({ok:true});
  if(url.pathname==='/api/list'){
    attempts++;if(busy){busy=false;return json({error:'目录正在读取，请稍后刷新'},429);}
    const query=url.searchParams.get('q')||'',id=url.searchParams.get('id')||'';
    const data={revision:1,id,items:[{id:'file',name:(query||'正常')+'.txt',size:12,dir:false,seek:true}],nextCursor:null};
    return setTimeout(()=>json(data),query==='old'?500:10);
  }
  const name=url.pathname==='/'?'index.html':url.pathname.slice(1);
  if(!['index.html','app.js','terminal.js','remote-input.js','app.css','qrcodegen.js'].includes(name)){res.writeHead(404);return res.end();}
  res.writeHead(200,{'Content-Type':name.endsWith('.js')?'text/javascript':name.endsWith('.css')?'text/css':'text/html'});res.end(fs.readFileSync(path.join(root,'assets/tools',name)));
});
(async()=>{
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const browser=await chromium.launchPersistentContext(path.join(temp,'profile'),{headless:true,executablePath:process.env.EDGE_PATH,viewport:{width:900,height:700}});
  try{
    const page=await browser.newPage(),errors=[];page.on('pageerror',error=>errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.address().port}/#share`);await page.locator('#code').fill('123456');await page.locator('#connect').click();
    await page.getByText('正常.txt',{exact:true}).waitFor();assert.equal(attempts,2);
    await page.locator('#search').fill('old');await page.waitForTimeout(300);busy=true;await page.locator('#search').fill('latest');
    await page.getByText('latest.txt',{exact:true}).waitFor();await page.waitForTimeout(600);assert.equal(await page.getByText('old.txt',{exact:true}).count(),0);
    assert.equal(await page.getByText('目录读取失败，可点击上方目录重新打开。',{exact:true}).count(),0);assert.deepEqual(errors,[]);
    await page.screenshot({path:path.join(out,'retry-latest.png')});fs.writeFileSync(path.join(out,'results.json'),JSON.stringify({passed:3,checks:['429自动重试','最后搜索结果胜出','无清屏错误与脚本异常']},null,2));console.log('PASS 3 shared listing retry checks');
  }finally{await browser.close();await new Promise(resolve=>server.close(resolve));}
})().catch(error=>{console.error(error);process.exitCode=1;server.close();});
