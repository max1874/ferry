// Individual-export preview regressions against the packaged server and real Chromium.
// export.heic is a 24x16 synthetic raster encoded with the repository's existing Go HEIC encoder.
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
async function serverThumbnails(page) {
  return page.evaluate(async () => {
    const response = await fetch('/api/v1/session', {headers:{
      Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
    }});
    if (!response.ok) throw new Error('Could not read the fixture image capability.');
    return response.headers.get('X-Ferry-Image-Previews') === '1';
  });
}
const downloadButton = (page, name) => page.getByRole('button', {name:'Download ' + name, exact:true});
const previewButton = (page, name) => page.getByRole('button', {name:'Preview ' + name, exact:true});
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

test('MIME metadata restores renamed PNG, wide camera images, WebP and HEIC; explicit Preview works with keyboard and touch', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions:{hasTouch:true}});
  const thumbnails = await serverThumbnails(page);
  await page.locator('#export-button').click();
  const raster = await peer.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = 5000; canvas.height = 2;
    const context = canvas.getContext('2d'); context.fillStyle = '#287ca3'; context.fillRect(0,0,5000,2);
    const wide = canvas.toDataURL('image/png').split(',')[1];
    canvas.width = 64; canvas.height = 32; context.fillStyle = '#238967'; context.fillRect(0,0,64,32);
    return {wide, webp:canvas.toDataURL('image/webp').split(',')[1]};
  });
  const inputs = [
    ['Camera panorama', 'image/png', Buffer.from(raster.wide,'base64'), [5000,2]],
    ['Harbor.data', 'image/webp', Buffer.from(raster.webp,'base64'), [64,32]],
    ['Phone photo', 'image/heic', await readFile(path.join(__dirname,'testdata/export.heic')), [24,16]],
  ];
  const sent = [];
  for (const [name,type,bytes] of inputs) sent.push(await upload(peer,name,type,bytes));
  const calls = transfers(page), downloads = [];
  page.on('download', value => downloads.push(value));
  await prepare(page);
  assert.deepEqual(calls, [], 'preparation reads metadata only');
  await previewButton(page,inputs[0][0]).focus(); await settled(page);
  assert.deepEqual(calls, [], 'passive focus reads no image');
  for (let i = 0; i < inputs.length; i++) {
    const [name,, , dimensions] = inputs[i], button = downloadButton(page,name);
    await previewButton(page,name).press('Enter');
    await button.locator('img').waitFor();
    assert.deepEqual(await button.locator('img').evaluate(el => [el.naturalWidth,el.naturalHeight]),
      thumbnails && i === 0 ? [512,1] : dimensions);
    assert.equal(await page.locator('#export-files img').count(), 1, 'only the active preview remains decoded');
    assert.equal(await previewButton(page,name).getAttribute('aria-pressed'), 'true');
  }
  assert.deepEqual(calls, sent.map((message,i) => ['GET',message.file.download_url + (thumbnails ? '/thumbnail' : i===2 ? '/preview' : '')]));
  assert.equal(downloads.length, 0);
  await downloadButton(page,inputs[2][0]).hover();
  await page.mouse.move(0,0); await settled(page);
  assert.equal(await page.locator('#export-files img').count(), 1, 'explicit previews remain open after the pointer leaves');
  await capture(page,'individual-preview-desktop.png');
  await page.setViewportSize({width:390,height:844});
  await previewButton(page,inputs[1][0]).tap();
  await downloadButton(page,inputs[1][0]).locator('img').waitFor();
  assert.ok(await previewButton(page,inputs[1][0]).evaluate(el => {
    const rect = el.getBoundingClientRect(); return rect.width >= 44 && rect.height >= 44 && rect.right <= innerWidth;
  }));
  await capture(page,'individual-preview-mobile-web.png');
  await page.setViewportSize({width:1280,height:840});
  const original = downloadButton(page,inputs[2][0]);
  const [download] = await Promise.all([page.waitForEvent('download'), original.press('Enter')]);
  assert.equal(download.suggestedFilename(), inputs[2][0]);
  assert.deepEqual(await readFile(await download.path()), inputs[2][2], 'preview conversion never changes the exported HEIC original');
  await page.locator('#export-cancel').click();
  assert.equal(await page.locator('#export-files img').count(), 0);
  assert.deepEqual(errors, []);
});

test('stored file presentation and pixel limits stay authoritative, and closing the list cancels a pending preview', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const thumbnails = await serverThumbnails(page);
  const previewPath = message => message.file.download_url + (thumbnails ? '/thumbnail' : '');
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
  const calls = transfers(page);
  await prepare(page);
  assert.equal(await previewButton(page,'Image sent as file.png').count(),0);
  await downloadButton(page,'Image sent as file.png').hover(); await settled(page);
  assert.deepEqual(calls, [], 'a policy-classified file is never previewed');
  await previewButton(page,'Over pixel limit.png').press('Enter');
  await downloadButton(page,'Over pixel limit.png').getByText(/Preview unavailable/).waitFor();
  assert.equal(await downloadButton(page,'Over pixel limit.png').locator('img').count(),0);
  assert.deepEqual(calls,[['GET',previewPath(oversized)]]);
  let reached, release;
  const started = new Promise(resolve => { reached=resolve; });
  const held = new Promise(resolve => { release=resolve; });
  await page.route('**'+previewPath(pending),async route => {
    const response = await route.fetch();
    reached(); await held; await route.fulfill({response}).catch(()=>{});
  });
  await previewButton(page,'Pending.png').press('Enter'); await started;
  const cancelled = page.waitForEvent('requestfailed', request => new URL(request.url()).pathname === previewPath(pending));
  await page.locator('#export-cancel').click(); await cancelled;
  release(); await settled(page);
  assert.equal(await page.locator('#export-files img').count(),0);
  assert.equal(await page.locator('#export-downloads').isVisible(),false);
  assert.deepEqual(errors, []);
});

test('an optional shared thumbnail loader is used exclusively, and its failure never triggers an original read', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const a = await upload(peer,'Cached.png','image/png',png);
  const b = await upload(peer,'Unavailable.png','image/png',png);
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
        const response = await options.request('/api/v1/files/' + message.id + '/thumbnail', signal);
        return boundedPreviewBlob(response,384*1024);
      }});
    `;
    await route.fulfill({response,body});
  });
  await page.route('**'+a.file.download_url+'/thumbnail',route=>route.fulfill({body:Buffer.from(jpeg,'base64'),contentType:'image/jpeg'}));
  await page.route('**'+b.file.download_url+'/thumbnail',route=>route.fulfill({status:404,json:{error:{message:'Preview unavailable'}}}));
  // Keep timeline images deferred during boot so this test observes only export preview reads.
  await page.addInitScript(() => localStorage.setItem('ferry.web.v1.images',JSON.stringify('tap')));
  await page.reload(); await page.locator('#export-button').click();
  const calls = transfers(page);
  await prepare(page);
  await previewButton(page,'Cached.png').press('Enter');
  await downloadButton(page,'Cached.png').locator('img').waitFor();
  assert.equal(await page.evaluate(() => exportManager.activePreviewID),a.id);
  await page.evaluate(id => exportManager.invalidatePreview(id), b.id);
  assert.equal(await downloadButton(page,'Cached.png').locator('img').count(),1,'another item invalidation leaves the active preview alone');
  await page.evaluate(id => exportManager.invalidatePreview(id), a.id);
  assert.equal(await downloadButton(page,'Cached.png').locator('img').count(),0,'authoritative removal releases the displayed object URL');
  assert.equal(await previewButton(page,'Cached.png').getAttribute('aria-pressed'),'false');
  assert.equal(await page.evaluate(() => exportManager.activePreviewID),null);
  let reached, release;
  const started = new Promise(resolve => { reached=resolve; });
  const held = new Promise(resolve => { release=resolve; });
  await page.unroute('**'+a.file.download_url+'/thumbnail');
  await page.route('**'+a.file.download_url+'/thumbnail',async route=>{
    reached();await held;await route.fulfill({body:Buffer.from(jpeg,'base64'),contentType:'image/jpeg'}).catch(()=>{});
  });
  await previewButton(page,'Cached.png').press('Enter');await started;
  assert.equal(await page.evaluate(() => exportManager.activePreviewID),a.id,'pending previews remain in the reconciliation inventory');
  const cancelled = page.waitForEvent('requestfailed',request=>new URL(request.url()).pathname===a.file.download_url+'/thumbnail');
  await page.evaluate(id=>exportManager.invalidatePreview(id),a.id);await cancelled;
  release();await settled(page);
  assert.equal(await downloadButton(page,'Cached.png').locator('img').count(),0,'invalidating a pending preview cancels it without late redisplay');
  await previewButton(page,'Unavailable.png').press('Enter');
  await downloadButton(page,'Unavailable.png').getByText(/Preview unavailable/).waitFor();
  assert.deepEqual(calls,[['GET',a.file.download_url+'/thumbnail'],['GET',a.file.download_url+'/thumbnail'],['GET',b.file.download_url+'/thumbnail']]);
  const seen = await page.evaluate(() => window.exportPreviewCalls);
  assert.deepEqual(seen.map(m=>({id:m.id,file:m.file})),[a,a,b].map(m=>({id:m.id,file:{
    name:m.file.name,media_type:m.file.media_type,size:m.file.size,presentation:m.file.presentation,download_url:m.file.download_url,
  }})));
  assert.equal(await downloadButton(page,'Unavailable.png').count(),1,'thumbnail 404 does not delete the export item');
  assert.equal(await page.evaluate(() => exportManager.activePreviewID),null,'failed previews no longer hold a live image');
  assert.deepEqual(errors,[]);
});
