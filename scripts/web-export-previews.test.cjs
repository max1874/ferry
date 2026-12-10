// Inline export thumbnails against the packaged server and real Chromium.
// Cache-dependent journeys require PR #102; integrated gates set FERRY_REQUIRE_IMAGE_PREVIEWS=1.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {mkdir, readFile} = require('node:fs/promises');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAIAAAASFvFNAAAAFUlEQVR4nGNUyahgYGBgYGBgYoABABIwAQik+6jsAAAAAElFTkSuQmCC', 'base64');

async function upload(page, name, type, bytes) {
  const result = await page.evaluate(async ({name,type,base64}) => {
    const form = new FormData();
    form.append('file', new Blob([Uint8Array.from(atob(base64), c => c.charCodeAt(0))], {type}), name);
    const response = await fetch('/api/v1/messages/file', {method:'POST', body:form,
      headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')}});
    return {status:response.status, body:await response.json()};
  }, {name,type,base64:bytes.toString('base64')});
  assert.equal(result.status, 201, JSON.stringify(result.body));
  return result.body;
}
async function requireCache(t, page) {
  const capable = await page.evaluate(async () => {
    const response = await fetch('/api/v1/session', {headers:{
      Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
    }});
    if (!response.ok) throw new Error('Could not read the fixture image capability.');
    return response.headers.get('X-Ferry-Image-Previews') === '1';
  });
  if (process.env.FERRY_REQUIRE_IMAGE_PREVIEWS === '1') assert.equal(capable, true, 'Integrated export gate requires the image cache capability from PR #102');
  if (!capable) t.skip('Requires the shared image-cache integration from PR #102.');
  return capable;
}
const downloadButton = (page, name) => page.getByRole('button', {name:'Download ' + name, exact:true});
const settled = page => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
async function prepare(page) { await page.locator('#export-prepare').click(); await page.locator('#export-downloads').waitFor(); }
async function capture(page, name) {
  if (!process.env.FERRY_SCREENSHOTS) return;
  await mkdir(process.env.FERRY_SCREENSHOTS, {recursive:true});
  await page.locator('#export-browser').screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,name)});
}
function transfers(page) {
  const seen = [];
  page.on('request', request => {
    const url = new URL(request.url());
    if (/\/files\//.test(url.pathname)) seen.push([request.method(),url.pathname]);
  });
  return seen;
}
async function stored(page) {
  return page.evaluate(() => new Promise((resolve,reject) => {
    const open = indexedDB.open('ferry-image-previews-v1',1);
    open.onerror = () => reject(open.error);
    open.onsuccess = () => {
      const db = open.result, tx = db.transaction('previews','readonly'), get = tx.objectStore('previews').getAll();
      get.onsuccess = () => { resolve(get.result.map(e => ({id:e.id,key:e.key,saved:e.saved,expires:e.expires}))); db.close(); };
      get.onerror = () => { reject(get.error); db.close(); };
    };
  }));
}

test('inline thumbnails fetch only server previews on a cold cache and reuse them on reopening; explicit HEIC download stays original', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions:{hasTouch:true}});
  if (!await requireCache(t,page)) return;
  await page.locator('#export-button').click();
  const raster = await peer.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = 5000; canvas.height = 2;
    const context = canvas.getContext('2d'); context.fillStyle = '#287ca3'; context.fillRect(0,0,5000,2);
    const wide = canvas.toDataURL('image/png').split(',')[1];
    canvas.width = 64; canvas.height = 32; context.fillStyle = '#238967'; context.fillRect(0,0,64,32);
    return {wide, webp:canvas.toDataURL('image/webp').split(',')[1]};
  });
  const inputs = [
    ['Camera panorama', 'image/png', Buffer.from(raster.wide,'base64'), [512,1]],
    ['Harbor.data', 'image/webp', Buffer.from(raster.webp,'base64'), [64,32]],
    ['Phone photo', 'image/heic', await readFile(path.join(__dirname,'testdata/export.heic')), [24,16]],
  ];
  const sent = [];
  for (const [name,type,bytes] of inputs) sent.push(await upload(peer,name,type,bytes));
  assert.deepEqual(await stored(page), [], 'Export begins with a cold local preview cache');
  const calls = transfers(page), downloads = [];
  page.on('download', value => downloads.push(value));
  await prepare(page);
  for (const [name,,,dimensions] of inputs) {
    const image = downloadButton(page,name).locator('img');
    await image.waitFor();
    assert.deepEqual(await image.evaluate(el => [el.naturalWidth,el.naturalHeight]), dimensions);
  }
  assert.equal(await page.locator('#export-files img').count(), 3, 'every mounted row retains its thumbnail');
  assert.equal(await page.getByRole('button',{name:/^Preview /}).count(), 0, 'there is no separate Preview action');
  assert.deepEqual(calls, sent.map(message => ['GET',message.file.download_url + '/thumbnail']));
  assert.equal(downloads.length, 0);
  const saved = await stored(page);
  assert.deepEqual(saved.map(e=>e.id).sort(), sent.map(e=>e.id).sort());
  await downloadButton(page,inputs[0][0]).focus();
  await downloadButton(page,inputs[1][0]).hover();
  await page.mouse.move(0,0); await settled(page);
  assert.equal(await page.locator('#export-files img').count(), 3, 'pointer and focus changes do not evict row-owned images');
  await capture(page,'individual-preview-desktop.png');
  await page.setViewportSize({width:390,height:844});
  assert.ok(await downloadButton(page,inputs[1][0]).evaluate(el => {
    const rect = el.getBoundingClientRect(); return rect.width >= 44 && rect.height >= 44 && rect.right <= innerWidth;
  }));
  await capture(page,'individual-preview-mobile-web.png');
  await page.locator('#export-cancel').click();
  assert.equal(await page.locator('#export-files img').count(), 0);
  await prepare(page);
  for (const [name] of inputs) await downloadButton(page,name).locator('img').waitFor();
  assert.deepEqual(calls, sent.map(message => ['GET',message.file.download_url + '/thumbnail']), 'reopening reads cached thumbnails without another host transfer');
  assert.deepEqual(await stored(page), saved, 'reuse does not renew thumbnail expiration');
  const [download] = await Promise.all([page.waitForEvent('download'), downloadButton(page,inputs[2][0]).press('Enter')]);
  assert.equal(download.suggestedFilename(), inputs[2][0]);
  assert.deepEqual(await readFile(await download.path()), inputs[2][2], 'JPEG previews never change the exported HEIC original');
  assert.deepEqual(calls, [...sent.map(message => ['GET',message.file.download_url + '/thumbnail']), ['POST',sent[2].file.download_url+'/link']]);
  assert.equal(downloads.length,1);
  assert.deepEqual(errors, []);
});

test('file presentation and server pixel limits remain authoritative; closing cancels a cold thumbnail read', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  if (!await requireCache(t,page)) return;
  await page.locator('#export-button').click();
  await peer.evaluate(async () => {
    const response = await fetch('/api/v1/settings/image-limit', {method:'PUT',
      headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),'Content-Type':'application/json'},
      body:JSON.stringify({max_image_bytes:1048576,expected_max_image_bytes:16777216})});
    if (!response.ok) throw Error('Could not set fixture image policy.');
  });
  const file = await upload(peer,'Image sent as file.png','image/png',Buffer.concat([png,Buffer.alloc(1048576)]));
  assert.equal(file.file.presentation,'file');
  const huge = Buffer.from(png); huge.writeUInt32BE(8001,16); huge.writeUInt32BE(8001,20);
  const oversized = await upload(peer,'Over pixel limit.png','image/png',huge);
  const pending = await upload(peer,'Pending.png','image/png',png);
  let reached, release;
  const started = new Promise(resolve => { reached=resolve; });
  const held = new Promise(resolve => { release=resolve; });
  await page.route('**'+pending.file.download_url+'/thumbnail',async route => {
    const response = await route.fetch();
    reached(); await held; await route.fulfill({response}).catch(()=>{});
  });
  const calls = transfers(page);
  await prepare(page); await started;
  assert.equal(await downloadButton(page,file.file.name).getAttribute('class').then(x=>x.includes('has-thumbnail')), false);
  assert.equal(await downloadButton(page,file.file.name).locator('img').count(),0);
  await downloadButton(page,oversized.file.name).getByText(/Preview unavailable/).waitFor();
  assert.equal(await downloadButton(page,oversized.file.name).locator('img').count(),0);
  assert.deepEqual(calls,[['GET',oversized.file.download_url+'/thumbnail'],['GET',pending.file.download_url+'/thumbnail']]);
  const cancelled = page.waitForEvent('requestfailed', request => new URL(request.url()).pathname === pending.file.download_url+'/thumbnail');
  await page.locator('#export-cancel').click(); await cancelled;
  release(); await settled(page);
  assert.equal(await page.locator('#export-files img').count(),0);
  assert.equal(await page.locator('#export-downloads').isVisible(),false);
  assert.deepEqual(errors, []);
});

test('the shared thumbnail loader is exclusive; failure, null and scoped pending invalidation never read originals', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const a = await upload(peer,'Cached first.png','image/png',png);
  const b = await upload(peer,'Cached second.png','image/png',png);
  const c = await upload(peer,'Unavailable.png','image/png',png);
  const jpeg = await peer.evaluate(() => {
    const canvas = document.createElement('canvas');canvas.width=24;canvas.height=16;
    return canvas.toDataURL('image/jpeg').split(',')[1];
  });
  await page.route('**/export.js', async route => {
    const response = await route.fetch();
    const body = await response.text() + `
      const originalExportManager = FerryExport.manager;
      FerryExport.manager = options => originalExportManager({...options, previewThumbnail: async (message, signal) => {
        (window.exportPreviewCalls ??= []).push(message);
        if (window.nullExportPreview) return null;
        const response = await options.request('/api/v1/files/' + message.id + '/thumbnail', signal);
        return boundedPreviewBlob(response,384*1024);
      }});
    `;
    await route.fulfill({response,body});
  });
  for (const item of [a,b]) await page.route('**'+item.file.download_url+'/thumbnail',route=>route.fulfill({body:Buffer.from(jpeg,'base64'),contentType:'image/jpeg'}));
  await page.route('**'+c.file.download_url+'/thumbnail',route=>route.fulfill({status:404,json:{error:{message:'Preview unavailable'}}}));
  await page.addInitScript(() => localStorage.setItem('ferry.web.v1.images',JSON.stringify('tap')));
  await page.reload(); await page.locator('#export-button').click();
  const calls = transfers(page);
  await prepare(page);
  await downloadButton(page,a.file.name).locator('img').waitFor();
  await downloadButton(page,b.file.name).locator('img').waitFor();
  await downloadButton(page,c.file.name).getByText(/Preview unavailable/).waitFor();
  assert.deepEqual(await page.evaluate(() => exportManager.activePreviewIDs), [a.id,b.id]);
  await page.evaluate(id => exportManager.invalidatePreview(id),b.id);
  assert.equal(await downloadButton(page,a.file.name).locator('img').count(),1,'invalidating the second row preserves the first');
  assert.equal(await downloadButton(page,b.file.name).locator('img').count(),0);
  assert.deepEqual(await page.evaluate(() => exportManager.activePreviewIDs), [a.id]);
  await page.locator('#export-cancel').click();
  let reached, release;
  const started = new Promise(resolve => { reached=resolve; });
  const held = new Promise(resolve => { release=resolve; });
  await page.unroute('**'+b.file.download_url+'/thumbnail');
  await page.route('**'+b.file.download_url+'/thumbnail',async route=>{
    reached();await held;await route.fulfill({body:Buffer.from(jpeg,'base64'),contentType:'image/jpeg'}).catch(()=>{});
  });
  await prepare(page);await started;
  assert.deepEqual(await page.evaluate(() => exportManager.activePreviewIDs),[a.id,b.id,c.id],'queued, loading and displayed rows all remain in the inventory');
  await page.evaluate(id=>exportManager.invalidatePreview(id),c.id);
  const cancelled = page.waitForEvent('requestfailed',request=>new URL(request.url()).pathname===b.file.download_url+'/thumbnail');
  await page.evaluate(id=>exportManager.invalidatePreview(id),b.id);await cancelled;
  release();await settled(page);
  assert.equal(await downloadButton(page,b.file.name).locator('img').count(),0,'a cancelled pending preview cannot return late');
  assert.equal(await downloadButton(page,a.file.name).locator('img').count(),1);
  assert.deepEqual(calls,[a,b,c,a,b].map(m=>['GET',m.file.download_url+'/thumbnail']),'a cancelled queued row never starts a read');
  assert.equal(await downloadButton(page,c.file.name).count(),1,'thumbnail failure never deletes the download item');
  await page.locator('#export-cancel').click();
  await page.evaluate(()=>{window.nullExportPreview=true;});
  await prepare(page);
  for (const item of [a,b,c]) await downloadButton(page,item.file.name).getByText(/Preview unavailable/).waitFor();
  assert.deepEqual(await page.evaluate(()=>exportManager.activePreviewIDs),[]);
  assert.deepEqual(calls,[a,b,c,a,b].map(m=>['GET',m.file.download_url+'/thumbnail']),'null does not select an original compatibility path');
  assert.equal(await page.getByRole('button',{name:/^Preview /}).count(),0);
  assert.deepEqual(errors,[]);
});

test('timeline and Export share persistent thumbnails; deletion after disk eviction invalidates only the second rendered row', {timeout:60000}, async t => {
  const {page,peer,errors}=await startFixture(t);
  if (!await requireCache(t,page)) return;
  const calls=transfers(page);
  const a=await upload(peer,'Shared first.png','image/png',png);
  const b=await upload(peer,'Shared second.png','image/png',png);
  await page.evaluate(()=>pager.refresh());
  for (const item of [a,b]) {
    await page.waitForFunction(id=>rendered.has(id),item.id);
    await page.evaluate(id=>focusTimelineMessage(id),item.id);
    const figure=page.locator('#messages article[data-message-id="'+item.id+'"] .message-image');
    await figure.scrollIntoViewIfNeeded();await figure.locator('img').waitFor();
    await page.waitForFunction(id=>{
      const figure=document.querySelector('#messages article[data-message-id="'+id+'"] .message-image');
      return figure && !figure.classList.contains('is-loading') && figure.querySelector('img')?.naturalWidth>0;
    },item.id);
  }
  const expected=calls.slice();
  assert.deepEqual(expected.map(call=>call.join(' ')).sort(),
    [a,b].map(m=>'GET '+m.file.download_url+'/thumbnail').sort());
  const saved=await stored(page);assert.equal(saved.length,2);
  await page.locator('#export-button').click();await prepare(page);
  for(const item of[a,b]) await downloadButton(page,item.file.name).locator('img').waitFor();
  assert.deepEqual(calls,expected,'Export reuses the exact entries already populated by the timeline');
  assert.deepEqual(await stored(page),saved);
  // Drain and stop the ordinary feed so only explicit cache reconciliation
  // can observe the later deletion; a feed recall must not mask the inventory.
  await page.evaluate(async()=>{clearInterval(pollTimer);await pager.refresh();});
  // Drop the timeline's rendered owners and persistent entries. Only Export's
  // plural resident inventory can now keep BOTH IDs in deletion validation.
  await page.evaluate(()=> {
    for(const figure of [...messageImages.keys()]) disposeFigure(figure);
  });
  await page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('ferry-image-previews-v1',1);
    open.onerror=()=>reject(open.error);
    open.onsuccess=()=>{
      const db=open.result,tx=db.transaction('previews','readwrite');
      tx.objectStore('previews').clear();
      tx.oncomplete=()=>{db.close();resolve();};
      tx.onerror=tx.onabort=()=>{db.close();reject(tx.error);};
    };
  }));
  assert.deepEqual(await stored(page),[]);
  assert.equal(await page.locator('#export-files img').count(),2);
  assert.deepEqual(await page.evaluate(()=>exportManager.activePreviewIDs),[a.id,b.id]);
  const removed=await peer.evaluate(async id=>{
    const response=await fetch('/api/v1/messages/'+id,{method:'DELETE',headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token')}});
    return response.status;
  },b.id);
  assert.equal(removed,200);
  const validations=[];
  page.on('request',request=>{
    if(new URL(request.url()).pathname==='/api/v1/image-previews/validate') validations.push(request.postDataJSON().ids);
  });
  await page.evaluate(()=>imagePreviewCache.reconcile(true));
  assert.ok(validations.some(ids=>ids.includes(a.id)&&ids.includes(b.id)), 'both rendered export IDs must be checked after disk eviction');
  await downloadButton(page,b.file.name).locator('img').waitFor({state:'detached'});
  assert.equal(await downloadButton(page,a.file.name).locator('img').count(),1);
  assert.deepEqual(await page.evaluate(()=>exportManager.activePreviewIDs),[a.id]);
  assert.deepEqual(calls,expected,'deletion checks do not refetch a thumbnail or original');
  assert.deepEqual(errors,[]);
});

test('paging retires a stalled decoder and skips every queued old-page thumbnail', {timeout:60000},async t=>{
  const {page,peer,errors}=await startFixture(t);
  if(!await requireCache(t,page))return;
  await page.locator('#export-button').click();
  const items=[];
  for(let i=1;i<=26;i++)items.push(await upload(peer,'Page photo '+String(i).padStart(2,'0')+'.png','image/png',png));
  await page.addScriptTag({content:`
    const originalExportDecode=HTMLImageElement.prototype.decode;
    let holdExportDecode=true;
    HTMLImageElement.prototype.decode=function() {
      const result=originalExportDecode.call(this);
      if(!holdExportDecode || !this.src.startsWith('blob:'))return result;
      holdExportDecode=false;
      return new Promise((resolve,reject)=>{
        window.releaseExportDecode=()=>result.then(resolve,reject);
        document.body.dataset.exportDecodeWaiting='yes';
      });
    };
  `});
  const calls=transfers(page);
  await prepare(page);
  await page.locator('body[data-export-decode-waiting=yes]').waitFor();
  assert.equal((await page.evaluate(()=>exportManager.activePreviewIDs)).length,25);
  await page.locator('#export-next').click();
  await downloadButton(page,items[25].file.name).locator('img').waitFor();
  assert.deepEqual(calls,[items[0],items[25]].map(item=>['GET',item.file.download_url+'/thumbnail']));
  assert.deepEqual(await page.evaluate(()=>exportManager.activePreviewIDs),[items[25].id]);
  await page.evaluate(()=>window.releaseExportDecode());await settled(page);
  assert.equal(await page.locator('#export-files img').count(),1);
  assert.equal(await downloadButton(page,items[0].file.name).count(),0,'late completion cannot publish into the retired page');
  assert.deepEqual(errors,[]);
});
