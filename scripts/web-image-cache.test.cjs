const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture} = require('./web-test-fixture.cjs');

async function addPhotos(page,count=1,base='/api/v1') {
  return page.evaluate(async ({count,base}) => {
    const canvas=document.createElement('canvas');canvas.width=900;canvas.height=600;
    const ctx=canvas.getContext('2d'),gradient=ctx.createLinearGradient(0,0,900,600);
    gradient.addColorStop(0,'#167281');gradient.addColorStop(1,'#e9a149');ctx.fillStyle=gradient;ctx.fillRect(0,0,900,600);
    const blob=await new Promise(resolve=>canvas.toBlob(resolve,'image/png'));
    const messages=[];
    for(let i=0;i<count;i++){
      const form=new FormData();form.append('file',blob,`harbor-${i}.png`);
      const response=await fetch(base+'/messages/file',{method:'POST',body:form,headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token')}});
      if(response.status!==201)throw Error(await response.text());
      messages.push(await response.json());
    }
    return messages;
  },{count,base});
}
async function api(page,path,method='GET',body) {
  return page.evaluate(async({path,method,body})=>{
    const response=await fetch(path,{method,headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token'),'Content-Type':'application/json'},
      ...(body===undefined?{}:{body:JSON.stringify(body)})});
    return {status:response.status,body:await response.json()};
  },{path,method,body});
}
const figure=(page,id)=>page.locator(`#messages article[data-message-id="${id}"] .message-image`);
async function loadFigure(page,id) {
  await page.waitForFunction(id=>rendered.has(id),id);
  await page.evaluate(id=>focusTimelineMessage(id),id);
  await figure(page,id).scrollIntoViewIfNeeded();
  await figure(page,id).locator('img').waitFor();
  await page.waitForFunction(id=>{
    const f=document.querySelector(`#messages article[data-message-id="${id}"] .message-image`);
    return f && !f.classList.contains('is-loading') && f.querySelector('img').naturalWidth>0;
  },id);
}
async function stored(page) {
  return page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('ferry-image-previews-v2',1);
    open.onsuccess=()=>{const db=open.result,tx=db.transaction('previews','readonly'),get=tx.objectStore('previews').getAll();
      get.onsuccess=()=>{resolve(get.result.map(e=>({id:e.id,bytes:e.blob.size,expires:e.expires,saved:e.saved})));db.close();};get.onerror=()=>reject(get.error);};
    open.onerror=()=>reject(open.error);
  }));
}

test('rendered thumbnails survive image-count pressure, persist across reload, and open only selected original',async t=>{
  const {page,errors}=await startFixture(t,null,null,{contextOptions:{viewport:{width:1280,height:12000}}});
  const requests=[];
  page.on('request',r=>{const p=new URL(r.url()).pathname;if(r.method()==='GET'&&p.includes('/files/'))requests.push(p);});
  const messages=await addPhotos(page,15);
  await page.evaluate(()=>pager.refresh());
  for(const m of messages)await loadFigure(page,m.id);
  assert.equal(await page.locator('#messages .message-image img[src]').count(),15,'off-screen but mounted rows retain their image');
  assert.deepEqual(await figure(page,messages[0].id).locator('img').evaluate(img=>[img.naturalWidth,img.naturalHeight]),[900,600]);
  assert.equal(requests.filter(p=>p.endsWith('/thumbnail')).length,15);
  assert.equal(requests.filter(p=>!p.endsWith('/thumbnail')).length,0,'timeline never transfers originals');
  const before=await stored(page);
  assert.equal(before.length,15);assert.ok(before.every(e=>e.bytes<=384*1024));
  const thumbCount=requests.length;
  await page.setViewportSize({width:1280,height:840});
  await loadFigure(page,messages.at(-1).id);
  await page.waitForFunction(()=>document.querySelectorAll('#messages [data-timeline-spacer]').length>0);
  assert.ok(await page.locator('#messages .message-image img[src]').count()<15,'actual row virtualization releases offscreen decoded resources');
  assert.equal((await stored(page)).length,15,'virtualizing a row keeps its persistent entry');
  // An older tab may have left its own database alongside the current cache.
  await page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('ferry-image-previews-v1',1);
    open.onupgradeneeded=()=>open.result.createObjectStore('previews',{keyPath:'key'});
    open.onsuccess=()=>{open.result.close();resolve();};
    open.onerror=()=>reject(open.error);
  }));
  await page.reload();await page.locator('#composer').waitFor();
  for(const m of messages)await loadFigure(page,m.id);
  await page.waitForFunction(async()=>!(await indexedDB.databases()).some(db=>db.name==='ferry-image-previews-v1'));
  assert.equal(requests.length,thumbCount,'reload uses reconciled persistent bytes');
  assert.deepEqual((await stored(page)).map(e=>e.expires),before.map(e=>e.expires),'reading does not extend TTL');
  const selected=messages[7];await loadFigure(page,selected.id);await figure(page,selected.id).locator('img').click();
  await page.locator('.gallery-image:not([hidden])').waitFor();
  await page.waitForFunction(()=>document.querySelector('.gallery-image')?.naturalWidth===900);
  assert.deepEqual(requests.filter(p=>!p.endsWith('/thumbnail')),['/api/v1/files/'+selected.id]);
  await page.locator('.gallery-next').click();
  await page.waitForFunction(id=>document.querySelector('.image-gallery')?.dataset.messageId===id &&
    !document.querySelector('.gallery-image').hidden,messages[8].id);
  assert.deepEqual(requests.filter(p=>!p.endsWith('/thumbnail')),['/api/v1/files/'+selected.id,'/api/v1/files/'+messages[8].id]);
  await page.locator('.gallery-close').click();
  assert.equal(await page.locator('#messages .is-deferred').count(),0,'mounted rows are never blanked by the old count budget');
  assert.deepEqual(errors,[]);
});

test('reconnecting removes persisted previews of an off-timeline original deleted while client was offline',async t=>{
  const {page,peer,errors}=await startFixture(t);
  const created=await api(page,'/api/v1/timelines','POST',{name:'Cached photos'});
  assert.equal(created.status,201);
  const timeline=created.body.id,base='/api/v1/timelines/'+timeline;
  const [m]=await addPhotos(page,1,base);
  await page.goto(new URL('/?timeline='+timeline,page.url()).href);
  await loadFigure(page,m.id);
  assert.ok((await stored(page)).some(e=>e.id===m.id));
  const context=page.context(),url=new URL('/?timeline=default',page.url()).href;
  await context.setOffline(true);await page.close();
  const removed=await api(peer,base+'/messages/'+m.id,'DELETE');
  assert.equal(removed.status,200);
  await context.setOffline(false);
  const returning=await context.newPage();await returning.goto(url);await returning.locator('#composer').waitFor();
  await returning.waitForFunction(async()=>new Promise(resolve=>{
    const open=indexedDB.open('ferry-image-previews-v2',1);
    open.onsuccess=()=>{const db=open.result,get=db.transaction('previews').objectStore('previews').getAll();
      get.onsuccess=()=>{resolve(get.result.length===0);db.close();};};
  }));
  assert.equal((await stored(returning)).length,0,'deletion cleanup does not wait for two-month expiration or revisit');
  assert.deepEqual(errors,[]);
});

test('thumbnail failure preserves the original and an authoritative recall closes the explicit viewer',async t=>{
  const {page,peer,errors}=await startFixture(t);
  await page.context().route('**/api/v1/files/*/thumbnail',route=>route.fulfill({status:404,json:{error:{message:'Unsupported preview'}}}));
  const [m]=await addPhotos(page);await page.evaluate(()=>pager.refresh());
  const article=page.locator('#messages article[data-message-id="'+m.id+'"]');
  await article.getByRole('button',{name:'Open image',exact:true}).waitFor();
  const other=await page.context().newPage();await other.goto(page.url());await other.locator('#composer').waitFor();
  await other.locator('#messages article[data-message-id="'+m.id+'"]').getByRole('button',{name:'Open image',exact:true}).waitFor();
  assert.equal(await article.count(),1,'a decoder failure in another tab must not broadcast an original deletion');
  await article.getByRole('button',{name:'Open image',exact:true}).click();
  await page.locator('.gallery-image:not([hidden])').waitFor();
  assert.equal((await api(peer,'/api/v1/messages/'+m.id,'DELETE')).status,200);
  await page.evaluate(()=>imagePreviewCache.reconcile(true));
  await page.locator('.image-gallery').waitFor({state:'detached'});
  await article.waitFor({state:'detached'});
  await other.locator('#messages article[data-message-id="'+m.id+'"]').waitFor({state:'detached'});
  assert.deepEqual(errors,[]);
});

test('individual export reuses bounded thumbnails and revokes a preview after confirmed deletion',async t=>{
  const {page,peer,errors}=await startFixture(t);
  const reads=[];
  page.on('request',r=>{const p=new URL(r.url()).pathname;if(r.method()==='GET'&&p.includes('/files/'))reads.push(p);});
  const [m]=await addPhotos(page);await page.evaluate(()=>pager.refresh());await loadFigure(page,m.id);
  await page.locator('#export-button').click();await page.locator('#export-prepare').click();
  const download=page.getByRole('button',{name:'Download harbor-0.png',exact:true});
  await download.hover();await download.locator('img').waitFor();
  assert.equal(reads.filter(p=>!p.endsWith('/thumbnail')).length,0,'individual preview does not transfer the original');
  assert.equal(reads.filter(p=>p.endsWith('/thumbnail')).length,1,'timeline and export share persistent bytes');
  assert.equal((await api(peer,'/api/v1/messages/'+m.id,'DELETE')).status,200);
  await page.evaluate(()=>imagePreviewCache.reconcile(true));
  await download.locator('img').waitFor({state:'detached'});
  assert.equal((await stored(page)).length,0);
  assert.deepEqual(errors,[]);
});

test('a new client on an older server does not fetch originals for export hover previews',async t=>{
  const {page,errors}=await startFixture(t);
  const [m]=await addPhotos(page);
  await page.route('**/api/v1/session',async route=>{
    const response=await route.fetch(),headers={...response.headers()};
    delete headers['x-ferry-image-previews'];await route.fulfill({response,headers});
  });
  await page.reload();await page.locator('#composer').waitFor();
  const reads=[];
  page.on('request',r=>{if(new URL(r.url()).pathname==='/api/v1/files/'+m.id)reads.push(r.url());});
  await page.locator('#export-button').click();await page.locator('#export-prepare').click();
  const download=page.getByRole('button',{name:'Download harbor-0.png',exact:true});
  await download.hover();
  await page.waitForFunction(()=>!document.querySelector('#export-files [aria-busy]'));
  assert.equal(reads.length,0);assert.equal(await download.locator('img').count(),0);
  assert.deepEqual(errors,[]);
});

test('authoritative preview validation closes a Search or Favorites gallery and retires every local URL for the deleted original',async t=>{
  const {openView}=require('../internal/webui/test-actions.cjs');
  const {page,peer,errors}=await startFixture(t);
  const messages=await addPhotos(page,2);
  await page.evaluate(()=>pager.refresh());
  for(const message of messages)await loadFigure(page,message.id);
  assert.equal((await api(peer,'/api/v1/messages/'+messages[1].id+'/favorite','PUT',{favorite:true})).status,200);
  // Drain and stop the ordinary feed before deleting. The assertions below
  // specifically exercise global cache reconciliation while a result view owns
  // a distinct message body, rather than succeeding through a timeline poll.
  await page.evaluate(async()=>{clearInterval(pollTimer);await pager.refresh();});
  await page.evaluate(()=>{
    window.previewRevocations=[];
    const revoke=URL.revokeObjectURL.bind(URL);
    URL.revokeObjectURL=url=>{window.previewRevocations.push(url);revoke(url);};
  });
  for(const [view,message] of [['search',messages[0]],['favorites',messages[1]]]){
    await openView(page,view);
    if(view==='search'){
      await page.locator('#search-query').fill(message.file.name);
      await page.locator('#search-submit').click();
    }
    const result=page.locator('#'+view+'-results article[data-message-id="'+message.id+'"]');
    await result.locator('.message-image img').waitFor();
    await page.waitForFunction(({view,id})=>{
      const figure=document.querySelector('#'+view+'-results article[data-message-id="'+id+'"] .message-image');
      return figure&&!figure.classList.contains('is-loading')&&figure.querySelector('img').naturalWidth>0;
    },{view,id:message.id});
    await result.locator('.message-image img').click();
    await page.waitForFunction(id=>document.querySelector('.image-gallery')?.dataset.messageId===id&&
      document.querySelector('.gallery-image:not([hidden])')?.naturalWidth===900,message.id);
    await page.locator('.gallery-strip img:not([hidden])').waitFor();
    const urls=await page.evaluate(id=>[...new Set([
      ...Array.from(messageImages,([figure,url])=>pendingImages.get(figure)?.id===id?url:null),
      ...Array.from(document.querySelectorAll('.image-gallery img[src]'),image=>image.src),
    ].filter(url=>url?.startsWith('blob:')))],message.id);
    assert.ok(urls.length>=2,'the selected full image and its result preview own URLs');
    assert.ok((await stored(page)).some(record=>record.id===message.id));
    assert.equal((await api(peer,'/api/v1/messages/'+message.id,'DELETE')).status,200);
    const validated=page.waitForResponse(response=>response.request().method()==='POST'&&
      new URL(response.url()).pathname.endsWith('/image-previews/validate')&&
      response.request().postDataJSON().ids.includes(message.id));
    await page.evaluate(()=>imagePreviewCache.reconcile(true));
    assert.ok(!(await (await validated).json()).valid_ids.includes(message.id));
    await page.locator('.image-gallery').waitFor({state:'detached'});
    // Validation retires the preview only; the feed decides whether the message itself was recalled.
    await result.locator('.file-card').waitFor();
    assert.equal(await result.locator('.message-image').count(),0);
    await page.waitForFunction(urls=>urls.every(url=>window.previewRevocations.includes(url)),urls);
    assert.equal((await stored(page)).some(record=>record.id===message.id),false);
  }
  assert.deepEqual(errors,[]);
});

test('virtualizing a cached image retires a stalled decoder without blocking another rendered preview',async t=>{
  const {page,errors}=await startFixture(t,null,null,{contextOptions:{viewport:{width:1280,height:12000}}});
  const reads=[];
  page.on('request',request=>{
    const path=new URL(request.url()).pathname;
    if(request.method()==='GET'&&path.includes('/files/'))reads.push(path);
  });
  const messages=await addPhotos(page,15);
  await page.evaluate(()=>pager.refresh());
  for(const message of messages)await loadFigure(page,message.id);
  const before=await stored(page), transfers=reads.length;
  assert.equal(before.length,15);
  await page.setViewportSize({width:1280,height:840});
  await loadFigure(page,messages.at(-1).id);
  // Chromium can leave decode() pending after a virtualized image loses its
  // source. Hold exactly that browser boundary so cancellation is deterministic.
  await page.addInitScript(()=>{
    const decode=HTMLImageElement.prototype.decode;
    window.retiredImageDecode=null;
    HTMLImageElement.prototype.decode=function(){
      const article=this.closest('article.message'), figure=this.closest('.message-image');
      if(article&&figure&&!window.retiredImageDecode){
        let reject;
        const promise=new Promise((resolve,no)=>{reject=no;});
        window.retiredImageDecode={id:article.dataset.messageId,figure,reject};
        return promise;
      }
      return decode.call(this);
    };
  });
  await page.reload();await page.locator('#composer-controls:enabled').waitFor({state:'attached'});
  await page.waitForFunction(()=>!!window.retiredImageDecode);
  const retiredID=await page.evaluate(()=>window.retiredImageDecode.id);
  const retiredIndex=messages.findIndex(message=>message.id===retiredID);
  const target=messages[retiredIndex<Math.floor(messages.length/2)?messages.length-1:0];
  // Move beyond the virtualizer's overscan, not merely outside the viewport.
  await page.setViewportSize({width:1280,height:480});
  await page.evaluate(id=>focusTimelineMessage(id),target.id);
  await page.waitForFunction(id=>{
    const article=rendered.get(id)?.article;
    return article&&!article.isConnected&&timelineVirtualizer.isSuspended(article);
  },retiredID);
  await loadFigure(page,target.id);
  assert.equal(await page.evaluate(()=>imageRequests.has(window.retiredImageDecode.figure)),false,
    'the removed decoder releases its serial slot before it settles');
  assert.equal(reads.length,transfers,'remaining rows reuse persistent bytes without another host read');
  assert.equal(reads.filter(path=>!path.endsWith('/thumbnail')).length,0);
  assert.deepEqual((await stored(page)).map(entry=>entry.expires),before.map(entry=>entry.expires));
  await page.evaluate(()=>new Promise(resolve=>{
    window.retiredImageDecode.reject(new DOMException('Retired browser decoder.','EncodingError'));
    requestAnimationFrame(()=>resolve());
  }));
  assert.equal(await page.evaluate(()=>messageImages.has(window.retiredImageDecode.figure)),false,
    'a late decoder cannot restore a released URL');
  assert.deepEqual(errors,[]);
});
