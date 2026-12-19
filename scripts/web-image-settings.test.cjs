// Image-limit settings, stored presentation and acknowledged batch notices against the real server.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const {mkdir} = require('node:fs/promises');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const MiB = 1024 ** 2;
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAIAAAASFvFNAAAAFUlEQVR4nGNUyahgYGBgYGBgYoABABIwAQik+6jsAAAAAElFTkSuQmCC', 'base64');
const photo = (name, size = png.length) => ({name, mimeType:'image/png', buffer:Buffer.concat([png, Buffer.alloc(Math.max(0, size - png.length))])});
const row = (page, name) => page.locator('#messages article.message').filter({has:page.locator(`img[alt="${name}"], .file-title:text-is("${name}")`)});
async function api(page, endpoint, method = 'GET', body) {
  return page.evaluate(async ({endpoint, method, body}) => {
    const r = await fetch(endpoint, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'), 'Content-Type':'application/json'},
      ...(body === undefined ? {} : {body:JSON.stringify(body)})});
    return {status:r.status, body:await r.json()};
  }, {endpoint, method, body});
}
async function setLimit(page, bytes) {
  const old = await api(page, '/api/v1/settings/image-limit');
  assert.equal(old.status, 200);
  const saved = await api(page, '/api/v1/settings/image-limit', 'PUT', {max_image_bytes:bytes, expected_max_image_bytes:old.body.max_image_bytes});
  assert.equal(saved.status, 200);
}
async function capture(page, name) {
  if (!process.env.FERRY_SCREENSHOTS) return;
  await mkdir(process.env.FERRY_SCREENSHOTS, {recursive:true});
  await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, name)});
}
async function queueAndSend(page, files) {
  await page.locator('#file').setInputFiles(files); await page.locator('#send').click();
  await page.waitForFunction(() => !document.querySelector('#attachment-queue').childElementCount &&
    document.querySelector('#send-progress').hidden);
}
async function refresh(page) { await page.evaluate(() => pager.refresh()); }

test('image setting uses task groups, explicit Save and shared CAS on desktop and mobile', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.locator('#text').fill('Keep this draft while changing Settings.');
  for (const client of [page, peer]) {
    await client.locator('#settings-button').click();
    await client.locator('#image-limit-current').filter({hasText:'16 MiB'}).waitFor();
  }
  const section = page.locator('.settings-group[aria-labelledby="settings-timeline"]');
  for (const id of ['file-limit-settings', 'image-limit-settings', 'link-preview-settings']) assert.equal(await section.locator('#' + id).count(), 1);
  assert.equal(await page.locator('.settings-group-head .settings-scope, .settings-group-head > span').count(), 0);
  assert.equal(await page.locator('#profile-title + .settings-scope').innerText(), 'This browser');
  assert.equal(await page.locator('#appearance-title + .settings-scope').innerText(), 'This browser');
  assert.equal(await page.locator('#display-title + .settings-scope').innerText(), 'This browser · All timelines');
  assert.equal(await page.locator('#authentication-title + .settings-scope').innerText(), 'Server');
  for (const id of ['features-title', 'composer-title', 'notifications-title']) assert.equal(await page.locator('#' + id + ' + .settings-scope').innerText(), 'This browser');
  const adjacent = await page.locator('#display-title').evaluate(title => {
    const a = title.getBoundingClientRect(), b = title.nextElementSibling.getBoundingClientRect();
    return b.left > a.right && b.top < a.bottom;
  });
  assert.ok(adjacent, 'desktop Timeline content scope stays beside its subtitle');
  assert.doesNotMatch(await section.innerText(), /keyboard image paste has a separate 16 MiB limit/);
  await page.emulateMedia({colorScheme:'light'});
  await page.setViewportSize({width:1280,height:1440});
  await page.locator('#settings-timeline').evaluate(el => el.scrollIntoView({block:'start'}));
  await capture(page, 'settings-timeline-light.png');
  const slider = page.locator('#image-limit-slider'), puts = [];
  page.on('request', r => { if (r.method() === 'PUT' && r.url().endsWith('/settings/image-limit')) puts.push(r.postDataJSON()); });
  assert.equal(await slider.getAttribute('min'), '1'); assert.equal(await slider.getAttribute('max'), '64'); assert.equal(await slider.getAttribute('step'), '1');
  assert.equal(await page.locator('#timeline-example .example-file').count(), 1, 'the 24 MiB sample is a file at the default');
  await slider.fill('1'); assert.equal(await page.locator('#timeline-example .example-file').count(), 2);
  await slider.fill('32'); assert.equal(await page.locator('#timeline-example .example-file').count(), 0);
  assert.equal(puts.length, 0, 'the example previews the slider draft without saving it');
  await page.locator('#image-limit-save').click();
  await page.locator('#image-limit-status').filter({hasText:'Saved.'}).waitFor();
  assert.deepEqual(puts, [{max_image_bytes:32 * MiB, expected_max_image_bytes:16 * MiB}]);
  await peer.locator('#image-limit-slider').fill('48'); await peer.locator('#image-limit-save').click();
  await peer.locator('#image-limit-status').filter({hasText:'changed on another device'}).waitFor();
  assert.equal(await peer.locator('#image-limit-current').innerText(), 'Current maximum: 32 MiB per photo.');
  assert.ok(await peer.locator('#image-limit-save').isDisabled());
  await page.emulateMedia({colorScheme:'dark'});
  await page.setViewportSize({width:1280,height:840});
  await page.locator('#settings-title').scrollIntoViewIfNeeded();
  await page.locator('#choose-profile-photo:enabled').waitFor();
  await capture(page, 'settings-profile-dark.png');
  await page.setViewportSize({width:320,height:760});
  await page.locator('#image-limit-settings').scrollIntoViewIfNeeded();
  assert.ok(await slider.isVisible());
  const bounds = await page.locator('#image-limit-settings').evaluate(element => {
    const box = element.getBoundingClientRect(), control = element.querySelector('input').getBoundingClientRect();
    return {left:box.left, right:box.right, controlWidth:control.width, overflow:document.documentElement.scrollWidth > innerWidth};
  });
  assert.ok(bounds.left >= 0 && bounds.right <= 320 && bounds.controlWidth >= 100 && !bounds.overflow, JSON.stringify(bounds));
  await capture(page, 'settings-image-limit-mobile-dark.png');
  await page.locator('#timeline-button').click();
  assert.equal(await page.locator('#text').inputValue(), 'Keep this draft while changing Settings.');
  assert.deepEqual(errors, []);
});

test('only large photos become files and a partial retry reports confirmed downgrades once', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions:{viewport:{width:390,height:780}, colorScheme:'dark'}});
  await setLimit(page, MiB);
  const files = [photo('harbor-large.png', MiB + 17), photo('sunset-large.png', MiB + 31), photo('pier-small.png')];
  let uploads = 0;
  await page.route('**/api/v1/messages/file', route => ++uploads === 2 ?
    route.fulfill({status:503, json:{error:{message:'Temporary fixture failure'}}}) : route.continue());
  await page.locator('#file').setInputFiles(files); await page.locator('#send').click();
  await page.locator('#status').filter({hasText:'Sent 1 of 3; 2 still queued.'}).waitFor();
  assert.match(await page.locator('#status').innerText(), /1 photo sent as a file/);
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 2);
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText:'2 photos sent as files'}).waitFor();
  assert.equal(uploads, 4, 'the acknowledged first file is never resent');
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 0);
  await refresh(page);
  const list = await api(page, '/api/v1/messages?history=timeline&limit=50');
  assert.equal(list.status, 200);
  const messages = list.body.messages.filter(m => files.some(f => f.name === m.file?.name)).sort((a,b) => a.sequence - b.sequence);
  assert.equal(messages.length, 3);
  assert.deepEqual(messages.map(m => m.file.presentation), ['file', 'file', 'image']);
  for (const original of files) {
    const m = messages.find(m => m.file.name === original.name);
    const downloaded = await page.evaluate(async url => {
      const r = await fetch(url, {headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')}});
      const bytes = await r.arrayBuffer();
      const digest = await crypto.subtle.digest('SHA-256', bytes);
      return {status:r.status, size:bytes.byteLength, hash:Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2,'0')).join('')};
    }, m.file.download_url);
    assert.deepEqual(downloaded, {status:200, size:original.buffer.length, hash:createHash('sha256').update(original.buffer).digest('hex')});
  }
  assert.equal(await row(page, 'harbor-large.png').locator('.message-image, .preview-image').count(), 0);
  assert.equal(await row(page, 'sunset-large.png').locator('.message-image, .preview-image').count(), 0);
  await row(page, 'pier-small.png').locator('.message-image:not(.is-loading) img').waitFor();
  await capture(page, 'photos-as-files-mobile-dark.png');
  await setLimit(page, 16 * MiB); await refresh(page);
  assert.equal(await row(page, 'harbor-large.png').locator('.message-image, .preview-image').count(), 0, 'changing the setting cannot reclassify a saved file');
  await row(page, 'pier-small.png').locator('img').click();
  await page.locator('.gallery-caption').filter({hasText:'1 / 1'}).waitFor();
  await page.locator('.gallery-close').click();
  await page.locator('#export-button').click(); await page.locator('#export-prepare').click();
  const exported = page.getByRole('button', {name:'Download harbor-large.png', exact:true});
  await exported.waitFor();
  assert.equal(await exported.evaluate(el => el.classList.contains('has-thumbnail')), false);
  let previews = 0;
  page.on('request', request => { if (new URL(request.url()).pathname === messages[0].file.download_url) previews++; });
  await exported.hover(); await page.evaluate(() => new Promise(requestAnimationFrame));
  assert.equal(previews, 0, 'an export hover also respects download-only presentation');
  assert.equal(await exported.locator('img').count(), 0);
  assert.deepEqual(errors, []);
});

test('new images beyond the legacy limit preview; legacy or file presentation never bypasses eligibility', async t => {
  const {page, errors} = await startFixture(t);
  await queueAndSend(page, [photo('wide-photo.png', 9 * MiB), photo('next-photo.png', 9 * MiB)]);
  await row(page, 'wide-photo.png').locator('.message-image:not(.is-loading) img').waitFor();
  await row(page, 'wide-photo.png').locator('img').click();
  await page.waitForFunction(() => document.querySelector('.gallery-image')?.naturalWidth === 3);
  await page.waitForFunction(() => document.querySelectorAll('.gallery-strip img:not([hidden])').length === 2);
  assert.ok(await page.locator('.gallery-strip img').evaluateAll(images => images.every(image =>
    Math.max(image.naturalWidth, image.naturalHeight) <= 2048 && image.naturalWidth * image.naturalHeight <= 1024 * 768)),
    'large originals have bounded server thumbnails');
  await page.locator('.gallery-next').click();
  await page.waitForFunction(() => document.querySelector('.gallery-image')?.alt === 'next-photo.png' && document.querySelector('.gallery-image').naturalWidth === 3);
  assert.equal(await page.locator('.gallery-strip img:not([hidden])').count(), 2);
  await page.locator('.gallery-close').click();
  // An older server's stored message lacks presentation. The same 9 MiB bytes
  // must retain the legacy download-only behavior even on this updated client.
  await page.route(url => url.pathname.endsWith('/messages') && url.searchParams.has('history'), async route => {
    const r = await route.fetch(), body = await r.json();
    for (const m of body.messages || []) if (m.file?.name === 'wide-photo.png') delete m.file.presentation;
    await route.fulfill({response:r, json:body});
  });
  await page.reload(); await page.locator('#composer').waitFor(); await row(page, 'wide-photo.png').waitFor();
  assert.equal(await row(page, 'wide-photo.png').locator('.message-image, .preview-image').count(), 0);
  assert.deepEqual(errors, []);
});

test('a lost upload receipt does not count a photo as a confirmed file', async t => {
  const {page, errors} = await startFixture(t);
  await setLimit(page, MiB);
  await page.route('**/api/v1/messages/file', async route => { await route.fetch(); await route.abort(); });
  await page.locator('#file').setInputFiles(photo('unconfirmed-photo.png', MiB + 1));
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText:'still queued'}).waitFor();
  assert.doesNotMatch(await page.locator('#status').innerText(), /photo(?:s)? sent as/);
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 1);
  assert.deepEqual(errors, []);
});

test('older servers leave the new setting unavailable and do not receive an image-limit request', async t => {
  const {page, errors} = await startFixture(t);
  await page.route('**/api/v1/session', async route => {
    const r = await route.fetch(), headers = {...r.headers()};
    delete headers['x-ferry-image-limit'];
    const body = await r.json(); delete body.max_image_bytes;
    await route.fulfill({response:r, headers, json:body});
  });
  let reads = 0;
  page.on('request', r => { if (r.url().endsWith('/settings/image-limit')) reads++; });
  await page.reload(); await page.locator('#composer').waitFor();
  await page.locator('#settings-button').click();
  await page.locator('#image-limit-status').filter({hasText:'Update the Ferry server'}).waitFor();
  assert.ok(await page.locator('#image-limit-slider').isDisabled());
  assert.ok(await page.locator('#image-limit-save').isDisabled());
  assert.equal(reads, 0);
  assert.deepEqual(errors, []);
});

test('image reads are serial and mounted thumbnails stay when more images load', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions:{viewport:{width:1280,height:900}}});
  let active = 0, peak = 0;
  await page.route(url => /^\/api\/v1\/files\/[a-f0-9]{32}(?:\/thumbnail)?$/.test(url.pathname), async route => {
    active++; peak = Math.max(peak, active);
    try { const response = await route.fetch(); await route.fulfill({response}); }
    finally { active--; }
  });
  await queueAndSend(page, Array.from({length:13}, (_, i) => photo('preview-' + i + '.png')));
  await page.waitForFunction(() => messageImages.size === 13);
  assert.equal(await page.locator('#messages .is-deferred').count(), 0, 'previews on screen are kept over the object budget');
  assert.equal(peak, 1, 'timeline fetches use the shared read/decode slot');
  const retained = row(page, 'preview-0.png').locator('.message-image');
  const before = await retained.boundingBox(), source = await retained.locator('img').getAttribute('src');
  const firstID = await row(page, 'preview-0.png').getAttribute('data-message-id');
  let transferred = 0;
  page.on('request',request=>{if(new URL(request.url()).pathname.endsWith('/thumbnail'))transferred++;});
  // A large scroll may unload the message itself, keeping its persistent thumbnail.
  await page.evaluate(async () => {
    const headers = {Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'), 'Content-Type':'application/json'};
    for (let i = 0; i < 40; i++) await fetch('/api/v1/messages/text', {method:'POST', headers, body:JSON.stringify({text:'Filler ' + i})});
  });
  await refresh(page);
  await page.locator('#messages').getByText('Filler 39', {exact:true}).waitFor();
  await queueAndSend(page, [photo('latest.png')]);
  await row(page,'latest.png').locator('.message-image:not(.is-loading) img').waitFor();
  await page.waitForFunction(id=>!rendered.get(id).article.isConnected,firstID);
  assert.equal(await page.locator('#messages .is-deferred').count(), 0, 'only detached message views release their thumbnails');
  await page.evaluate(id=>focusTimelineMessage(id),firstID);
  await retained.locator('img[src]').waitFor();
  await page.waitForFunction(id=>!rendered.get(id).body.querySelector('.message-image').classList.contains('is-loading'),firstID);
  const after = await retained.boundingBox();
  assert.notEqual(await retained.locator('img').getAttribute('src'), source, 'remount creates its own object URL');
  assert.equal(transferred,1,'only the newly sent image transfers; remounted views use disk bytes');
  assert.ok(Math.abs(before.height - after.height) <= 1 && Math.abs(before.width - after.width) <= 1, JSON.stringify({before,after}));
  assert.deepEqual(errors, []);
});
