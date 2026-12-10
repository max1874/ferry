// Real browser input verifies opening, bounded wheel/pinch/pan, lifecycle and original downloads.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

async function photoData(page, width = 800, height = 600) {
  return page.evaluate(({width, height}) => {
    const canvas = document.createElement('canvas'); canvas.width = width; canvas.height = height;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = '#133754'; ctx.fillRect(0, 0, width, height);
    ctx.fillStyle = '#56c5d0'; ctx.fillRect(0, 0, width / 2, height / 2);
    ctx.fillStyle = '#f4bc64'; ctx.fillRect(width / 2, height / 2, width / 2, height / 2);
    ctx.strokeStyle = '#fff'; ctx.lineWidth = 10; ctx.strokeRect(20, 20, width - 40, height - 40);
    return canvas.toDataURL('image/png').split(',')[1];
  }, {width, height});
}
async function uploadProfile(page, data) {
  return page.evaluate(async data => {
    const headers = {Authorization: 'Bearer ' + localStorage.getItem('ferry_device_token')};
    const device = (await (await fetch('/api/v1/session', {headers})).json()).device;
    const body = Uint8Array.from(atob(data), c => c.charCodeAt(0));
    const response = await fetch('/api/v1/devices/' + device.id + '/photo',
      {method: 'PUT', headers: {...headers, 'Content-Type': 'image/png'}, body});
    if (!response.ok) throw Error('Profile upload failed: ' + response.status);
    return device.id;
  }, data);
}
async function transform(page) {
  return page.locator('.viewer .gallery-image').evaluate(image => {
    const matrix = new DOMMatrixReadOnly(getComputedStyle(image).transform);
    return {zoom: matrix.a, x: matrix.e, y: matrix.f};
  });
}

test('a timeline avatar opens its shared raster by keyboard and closes when its revision is removed', async t => {
  const {page, peer, errors} = await startFixture(t);
  const data = await photoData(page, 128, 128), device = await uploadProfile(page, data);
  let reads = 0;
  peer.on('request', request => { if (request.method() === 'GET' && new URL(request.url()).pathname === '/api/v1/devices/' + device + '/photo') reads++; });
  await sendText(page, 'A sender with a shared profile');
  const avatar = peer.locator('#messages').getByRole('button', {name: /^View profile photo of /});
  await avatar.waitFor();
  await avatar.focus(); await peer.keyboard.press('Enter');
  await peer.locator('.profile-viewer[open]').waitFor();
  await peer.waitForFunction(() => document.querySelector('.profile-viewer img')?.naturalWidth === 128);
  assert.equal(reads, 1, 'expanded photo reuses the existing shared raster');
  assert.equal(await peer.locator('.profile-viewer .viewer-save, .profile-viewer .gallery-strip').count(), 0);
  await peer.getByRole('button', {name: 'Zoom in', exact: true}).click();
  assert.ok((await transform(peer)).zoom > 1);
  if (process.env.FERRY_PROFILE_SCREENSHOT) await peer.screenshot({path: process.env.FERRY_PROFILE_SCREENSHOT});
  await peer.keyboard.press('Escape');
  assert.equal(await avatar.evaluate(el => el === document.activeElement), true);
  await peer.keyboard.press('Space');
  await peer.locator('.profile-viewer[open]').waitFor();
  await page.evaluate(async id => {
    const response = await fetch('/api/v1/devices/' + id + '/photo',
      {method: 'DELETE', headers: {Authorization: 'Bearer ' + localStorage.getItem('ferry_device_token')}});
    if (!response.ok) throw Error('Photo deletion failed');
  }, device);
  await sendText(page, 'The profile photo was removed');
  await peer.locator('.profile-viewer').waitFor({state: 'detached'});
  assert.equal(await peer.locator('#messages button.sender-avatar').count(), 0);
  assert.deepEqual(errors, []);
});

test('wheel and real touch pinch retain the viewer, clamp zoom and pan, reset on navigation and save originals', async t => {
  const {page, errors} = await startFixture(t);
  const data = await photoData(page), other = await photoData(page, 600, 800);
  await page.locator('#photo').setInputFiles([
    {name: 'Harbor.png', mimeType: 'image/png', buffer: Buffer.from(data, 'base64')},
    {name: 'Beacon.png', mimeType: 'image/png', buffer: Buffer.from(other, 'base64')},
  ]);
  await page.locator('#send').click();
  const trigger = page.locator('#messages .message-image img[alt="Harbor.png"]');
  await trigger.waitFor(); await trigger.click();
  await page.waitForFunction(() => document.querySelector('.gallery-image:not([hidden])')?.naturalWidth === 800);
  const stage = page.locator('.gallery-stage'), bounds = await stage.boundingBox();
  const cx = bounds.x + bounds.width / 2, cy = bounds.y + bounds.height / 2;
  await page.mouse.move(cx, cy);
  await page.mouse.wheel(0, -240);
  await page.waitForFunction(() => new DOMMatrixReadOnly(getComputedStyle(document.querySelector('.gallery-image')).transform).a > 1);
  await page.mouse.down(); await page.mouse.move(cx + 260, cy + 70, {steps: 8}); await page.mouse.up();
  assert.equal(await page.locator('.image-gallery[open]').count(), 1, 'panning never closes the viewer');
  assert.ok(Math.abs((await transform(page)).x) > 1, 'drag moves the enlarged raster');
  for (let i = 0; i < 8; i++) await page.mouse.wheel(0, -240);
  await page.waitForFunction(() => new DOMMatrixReadOnly(getComputedStyle(document.querySelector('.gallery-image')).transform).a === 8);
  await page.getByRole('button', {name: 'Reset image zoom', exact: true}).click();
  assert.deepEqual(await transform(page), {zoom: 1, x: 0, y: 0});
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Emulation.setTouchEmulationEnabled', {enabled: true, maxTouchPoints: 5});
  const touches = distance => [{id: 1, x: cx - distance, y: cy}, {id: 2, x: cx + distance, y: cy}];
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: touches(40)});
  for (const distance of [55, 70, 90, 110]) await cdp.send('Input.dispatchTouchEvent', {type: 'touchMove', touchPoints: touches(distance)});
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  assert.ok((await transform(page)).zoom > 2, 'two real touch contacts enlarge the image');
  assert.equal(await page.locator('.image-gallery[open]').count(), 1, 'pinch release never closes the viewer');
  if (process.env.FERRY_VIEWER_SCREENSHOT) await page.screenshot({path: process.env.FERRY_VIEWER_SCREENSHOT});
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: touches(50)});
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchCancel', touchPoints: []});
  await page.getByRole('button', {name: 'Reset image zoom', exact: true}).click();
  await page.mouse.move(cx + 100, cy);
  assert.deepEqual(await transform(page), {zoom: 1, x: 0, y: 0}, 'cancelled contacts cannot move a later frame');
  await page.locator('.gallery-next').click();
  await page.waitForFunction(() => document.querySelector('.gallery-image')?.alt === 'Beacon.png' && document.querySelector('.gallery-image').naturalHeight === 800);
  assert.deepEqual(await transform(page), {zoom: 1, x: 0, y: 0}, 'each original starts fitted');
  await page.getByRole('button', {name: 'Zoom in', exact: true}).click();
  await page.locator('.gallery-prev').click();
  await page.waitForFunction(() => document.querySelector('.gallery-image')?.alt === 'Harbor.png');
  assert.deepEqual(await transform(page), {zoom: 1, x: 0, y: 0});
  const downloading = page.waitForEvent('download');
  await page.locator('.viewer-save').click();
  assert.deepEqual(await readFile(await (await downloading).path()), Buffer.from(data, 'base64'));
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('.viewer').count(), 0);
  await trigger.click();
  await page.waitForFunction(() => document.querySelector('.gallery-image:not([hidden])')?.naturalWidth === 800);
  assert.deepEqual(await transform(page), {zoom: 1, x: 0, y: 0}, 'reopening owns a fresh transform');
  await page.locator('.gallery-close').click();
  await cdp.detach();
  assert.deepEqual(errors, []);
});

test('recalling a neighboring gallery image preserves the selected image zoom and pan', async t => {
  const {page, peer, errors} = await startFixture(t);
  const data = await photoData(page);
  await page.locator('#photo').setInputFiles(['Harbor.png', 'Beacon.png', 'Headland.png'].map(name =>
    ({name, mimeType:'image/png', buffer:Buffer.from(data,'base64')})));
  await page.locator('#send').click();
  const previous = page.locator('#messages .message-image img[alt="Harbor.png"]');
  const selected = page.locator('#messages .message-image img[alt="Beacon.png"]');
  await selected.waitFor();
  await page.locator('#messages .message-image img[alt="Headland.png"]').waitFor();
  await page.waitForFunction(() => document.querySelector('#messages img[alt="Harbor.png"]')?.naturalWidth > 0);
  const previousID = await previous.evaluate(image => image.closest('article').dataset.messageId);
  await selected.click();
  await page.waitForFunction(() => document.querySelector('.gallery-image:not([hidden])')?.naturalWidth === 800);
  for (let i=0;i<2;i++) await page.getByRole('button',{name:'Zoom in',exact:true}).click();
  const bounds = await page.locator('.gallery-stage').boundingBox();
  const cx = bounds.x+bounds.width/2, cy = bounds.y+bounds.height/2;
  await page.mouse.move(cx,cy); await page.mouse.down();
  await page.mouse.move(cx+60,cy+40,{steps:6}); await page.mouse.up();
  const before = await transform(page);
  assert.ok(before.zoom > 2 && Math.abs(before.x) > 1 && Math.abs(before.y) > 1);

  await peer.evaluate(async id => {
    const response = await fetch('/api/v1/messages/'+id,{method:'DELETE',
      headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token')}});
    if(response.status!==200)throw Error('Neighbor deletion failed: '+response.status);
  },previousID);
  await page.evaluate(() => pager.refresh());
  await page.waitForFunction(() => document.querySelector('.gallery-caption')?.textContent === '1 / 2 · Beacon.png');
  assert.equal(await page.locator('.image-gallery[open]').count(),1);
  assert.deepEqual(await transform(page),before,'changing the neighbor list does not change the selected raster transform');

  await page.locator('.gallery-next').click();
  await page.waitForFunction(() => document.querySelector('.gallery-image')?.alt === 'Headland.png');
  assert.deepEqual(await transform(page),{zoom:1,x:0,y:0},'an actual image change still resets to fit');
  await page.locator('.gallery-close').click();
  assert.deepEqual(errors,[]);
});
