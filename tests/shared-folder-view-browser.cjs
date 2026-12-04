'use strict';
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const {chromium}=require('playwright');
const {folderFixtures,waitForListing,textContrast}=require('./shared-browser-helpers.cjs');
const root=path.resolve(__dirname,'..'),data=path.resolve(process.env.FQ_BROWSER_DATA),output=path.resolve(process.env.FQ_VALIDATION_DIR),temp=path.resolve(process.env.FQ_BROWSER_TEMP);
assert.ok([data,output,temp].every(file=>file.startsWith(root+path.sep)));
fs.mkdirSync(output,{recursive:true});fs.mkdirSync(temp,{recursive:true});folderFixtures(data);
fs.writeFileSync(path.join(data,'shared/说明 中文 English.txt'),'中文 English <script>window.bad=true</script>');
fs.writeFileSync(path.join(data,'shared/无法解码.png'),'broken image');
fs.writeFileSync(path.join(data,'shared/长文件名-用于检查中文与English混排时图标视图两行截断且按钮不会挤在一起.txt'),'fixture');
for(let i=0;i<48;i++)fs.copyFileSync(path.join(data,'shared/图片 sample.png'),path.join(data,`shared/滚动图片-${String(i).padStart(2,'0')}.png`));
const server=JSON.parse(fs.readFileSync(path.join(data,'server.json'),'utf8'));
(async()=>{
  const browser=await chromium.launchPersistentContext(path.join(temp,'profile'),{executablePath:process.env.EDGE_PATH,headless:true,viewport:{width:1100,height:800},downloadsPath:temp});
  const page=await browser.newPage(),errors=[],checks=[];page.on('pageerror',error=>errors.push(error.message));
  const check=(name,value)=>{assert.ok(value,name);checks.push(name);};
  const row=name=>page.locator('.file-row').filter({has:page.locator('.file-name',{hasText:name})});
  try{
    await page.goto(`http://127.0.0.1:${server.port}/#share`);await page.evaluate(()=>localStorage.removeItem('feiq-share-view'));await page.reload();
    if(await page.locator('#code').isVisible()){await page.locator('#code').fill(server.share);await page.locator('#connect').click();}await page.locator('.file-row').first().waitFor();
    check('默认中图视图',await page.locator('#file-list').getAttribute('data-view')==='medium');
    check('移除刷新按钮',await page.locator('#refresh').count()===0);
    for(const name of ['图片 sample.png','playback.webm']){
      await row(name).scrollIntoViewIfNeeded();await row(name).locator('canvas').waitFor({timeout:18000});
      check(name+'显示真实封面',await row(name).locator('canvas').evaluate(canvas=>canvas.width>10&&canvas.height>10&&new Set(canvas.getContext('2d').getImageData(0,0,canvas.width,canvas.height).data).size>16));
    }
    for(const theme of ['light','dark'])for(const width of [360,768,1280])for(const view of ['medium','list']){
      await page.emulateMedia({colorScheme:theme,reducedMotion:'reduce'});await page.setViewportSize({width,height:800});await page.locator('#view-'+view).click();
      check(`无横向溢出 ${theme} ${width} ${view}`,await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
      check(`操作不重叠 ${theme} ${width} ${view}`,await page.locator('.file-actions').evaluateAll(groups=>groups.every(group=>{const children=[...group.children].map(node=>node.getBoundingClientRect());return children.every((rect,index)=>index===0||rect.left-children[index-1].right>=7);})));
      const contrast=await textContrast(page,'.file-name,.file-size,.file-actions a,.file-actions button,#view-list,#view-medium');
      check(`对比度 ${theme} ${width} ${view}`,contrast.every(item=>item.ratio>=4.5));
      await page.screenshot({path:path.join(output,`shared-${theme}-${width}-${view}.png`)});
    }
    await page.locator('#view-list').click();await page.reload();await page.locator('#reconnect').click();await page.locator('.file-row').first().waitFor();check('刷新记住视图',await page.locator('#file-list').getAttribute('data-view')==='list');
    await page.locator('#view-medium').click();await row('滚动图片-47.png').scrollIntoViewIfNeeded();await row('滚动图片-47.png').locator('canvas').waitFor();
    await row('图片 sample.png').scrollIntoViewIfNeeded();await row('图片 sample.png').locator('canvas').waitFor();check('滚动回首屏重新加载封面',true);
    check('离屏封面资源释放',await page.locator('.file-kind canvas').count()<30);
    const opened=browser.waitForEvent('page');await page.getByRole('link',{name:'查看 图片 sample.png',exact:true}).click();const image=await opened;await image.waitForFunction(()=>document.querySelector('img')?.naturalWidth===480);await image.close();check('独立打开图片',true);
    await page.locator('#search').fill('无法解码');await waitForListing(page);check('损坏图片保留下载操作',await page.getByRole('link',{name:'下载 无法解码.png',exact:true}).isVisible());
    await page.locator('#search').fill('不存在');await waitForListing(page);check('空搜索结果',await page.locator('.empty').innerText()==='没有匹配的文件');
    await page.locator('#search').fill('');await waitForListing(page);await page.getByRole('button',{name:'进入 空目录',exact:true}).click();await waitForListing(page);check('进入空目录',await page.locator('.empty').innerText()==='这个文件夹是空的');
    await page.locator('#breadcrumbs button').first().click();await waitForListing(page);await page.locator('#disconnect').click();check('退出释放封面',await page.locator('.file-kind canvas').count()===0);
    assert.deepEqual(errors,[]);checks.push('无脚本异常');fs.writeFileSync(path.join(output,'results.json'),JSON.stringify({passed:checks.length,checks},null,2));console.log(`PASS ${checks.length} shared folder checks`);
  }catch(error){await page.screenshot({path:path.join(output,'failure.png')});throw error;}finally{await browser.close();}
})().catch(error=>{console.error(error);process.exitCode=1;});
