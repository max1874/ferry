// Run: go build -o ./ferry-test ./cmd/ferry && FERRY_BIN=./ferry-test node --test scripts/web-chat.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser. No live Ferry data is used.
const { test } = require('node:test');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const {clickMessageAction, openMessageActions, clickChatAction, openChatView, openView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const { readFile } = require('node:fs/promises');
const path = require('node:path');

const row = (page, text) => page.locator('article.message').filter({hasText: text});

async function dropFiles(page, files) {
  return page.locator('#conversation').evaluate((element, items) => {
    const dataTransfer = new DataTransfer();
    for (const {name, text} of items) dataTransfer.items.add(new File([text], name, {type: 'text/plain'}));
    for (const type of ['dragenter', 'dragover', 'drop']) {
      const event = new DragEvent(type, {bubbles: true, cancelable: true, dataTransfer});
      element.dispatchEvent(event);
      if (type === 'drop') return event.defaultPrevented;
    }
  }, files);
}

async function sidebarState(page, expanded, width = expanded ? 257 : 56) {
  const name = expanded ? 'Collapse sidebar' : 'Expand sidebar';
  const button = page.getByRole('button', {name, exact:true, expanded});
  await button.waitFor();
  assert.equal(await button.getAttribute('id'), 'sidebar-toggle');
  assert.equal(await button.getAttribute('aria-expanded'), String(expanded));
  await button.locator('svg:visible').first().waitFor();
  await page.waitForFunction(width => {
    const w = document.querySelector('#sidebar').getBoundingClientRect().width;
    return width === null ? w > 56 && w < innerWidth : w === width;
  }, width, {timeout:5000});
  const rail = page.locator('#sidebar');
  const top = await button.boundingBox(), profile = rail.locator('#profile-button');
  const switcher = rail.locator('button#timeline-switcher');
  if (expanded) {
    const chooser = rail.locator('#timeline-chooser');
    const native = chooser.locator('select#timeline-select'); await native.waitFor();
    const select = await native.boundingBox();
    const manage = chooser.getByRole('button', {name:'Manage timelines', exact:true});
    const icon = await manage.boundingBox();
    assert.ok(select && icon && icon.x >= select.x + select.width && Math.abs((icon.y+icon.height/2) - (select.y+select.height/2)) <= 1,
      'The select and its single manager button share one row');
    assert.deepEqual(await chooser.locator('button:not(select button)').evaluateAll(els => els.map(el => el.id)), ['timeline-manage']);
    assert.ok(await manage.locator('svg').isVisible()); assert.equal((await manage.innerText()).trim(), '');
    if (await page.evaluate(() => matchMedia('(pointer: coarse)').matches)) {
      assert.ok(select.height >= 44 && icon.width >= 44 && icon.height >= 44, 'Keep the touch targets usable');
    } else assert.ok(Math.max(select.height,icon.height) < 50, 'Do not reserve the old two-button stack height');
    const b = await profile.boundingBox();
    assert.ok(b && b.x + b.width <= top.x + 1 && Math.abs((b.y + b.height/2) - (top.y + top.height/2)) <= 1,
      'The toggle is on the profile row, to its right');
    assert.ok(await switcher.isHidden());
  } else {
    await switcher.waitFor();
    assert.ok(await profile.isHidden());
    assert.ok(await page.locator('#timeline-chooser').isHidden());
    assert.equal(await page.locator('select#timeline-select:visible').count(), 0);
    const b = await switcher.boundingBox(), view = await rail.locator('#timeline-button').boundingBox();
    const r = await rail.boundingBox();
    assert.ok([top, b].every(box => box.x >= r.x && box.x + box.width <= r.x + r.width));
    assert.ok(top.y + top.height <= b.y + 1 && b.y + b.height <= view.y + 1,
      'The compact rail starts with the toggle, then the timeline switcher, above the views');
  }
  const settings = await rail.locator('#settings-button').boundingBox(), footer = await rail.locator('.sidebar-server').boundingBox();
  assert.ok(footer.y - (settings.y + settings.height) >= 12, 'Leave at least 12px between Settings and the server footer');
}






async function visibleServerNotice(page) {
  const note = page.getByRole('tooltip');
  await note.waitFor();
  assert.equal(await note.getAttribute('id'), 'server-notice');
  assert.equal(await note.innerText(), 'Your data stays on this Ferry server.');
  assert.ok((await page.locator('#server-info').getAttribute('aria-describedby') || '').split(/\s+/).includes('server-notice'));
  assert.ok(await note.evaluate(el => {
    const b = el.getBoundingClientRect();
    return b.left >= 0 && b.right <= innerWidth && b.top >= 0 && b.bottom <= innerHeight &&
      el.contains(document.elementFromPoint(b.x + b.width/2, b.y + b.height/2));
  }), 'The tooltip must be readable, not clipped by the rail');
}











// The native OS folder dialog is outside the browser automation protocol. Substitute
// only the picker; all file handles, streams, persistence and HTTP requests are real.
async function useBrowserTestFolder(page) {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'showDirectoryPicker', {configurable: true,
      value: () => navigator.storage.getDirectory()});
  });
  await page.reload();
  await page.locator('#composer').waitFor();
}

async function readBrowserExport(page) {
  return page.evaluate(async () => {
    const dest = await navigator.storage.getDirectory();
    const archives = [];
    for await (const [name, dir] of dest.entries()) {
      if (dir.kind !== 'directory' || !/^Ferry-[0-9a-f]{32}$/.test(name)) continue;
      const fileDir = await dir.getDirectoryHandle('files');
      const files = {};
      for await (const [key, handle] of fileDir.entries()) {
        if (/^[0-9a-f]{32}-/.test(key)) files[`files/${key}`] = await (await handle.getFile()).text();
      }
      const transcript = await (await (await dir.getFileHandle('conversation.txt')).getFile()).text();
      archives.push({files, transcript});
    }
    return archives;
  });
}















test('a browser without a folder picker downloads an English transcript and the original bytes from a real server', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.addInitScript(() => Object.defineProperty(window, 'showDirectoryPicker', {value: undefined, configurable: true}));
  await page.reload();
  await sendText(peer, 'Read on both devices');
  const bytes = Buffer.from([0, 128, 255, 10, 13]);
  await peer.locator('#file').setInputFiles({name: 'sample.bin', mimeType: 'application/octet-stream', buffer: bytes});
  await peer.locator('#send').click();
  await row(peer, 'sample.bin').waitFor();
  await page.bringToFront();
  const tickets = [];
  page.on('request', r => { if (r.method() === 'POST' && new URL(r.url()).pathname.endsWith('/link')) tickets.push(r.url()); });
  await page.locator('#export-button').click();
  await page.locator('#export-prepare').click();
  const download = async (button, name) => {
    const [d] = await Promise.all([page.waitForEvent('download'), button.click()]);
    assert.equal(d.suggestedFilename(), name);
    return readFile(await d.path());
  };
  const transcript = await download(page.locator('#export-transcript'), 'conversation.txt');
  assert.match(transcript.toString('utf8'), /Read on both devices/);
  assert.match(transcript.toString('utf8'), /sample\.bin/);
  assert.equal(tickets.length, 0, 'No attachment ticket before choosing the file');
  assert.deepEqual(await download(page.locator('#export-files button').filter({hasText:'sample.bin'}), 'sample.bin'), bytes);
  assert.equal(tickets.length, 1);
  assert.deepEqual(errors, []);
});

test('one ZIP download from Go, without folder access, manifest preparation or per-file requests', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.addInitScript(() => Object.defineProperty(window, 'showDirectoryPicker', {value: undefined}));
  await page.reload();
  await sendText(peer, 'Crossing at noon ⛴\nBring notes.');
  const originals = [Buffer.from([0x00, 0x80, 0xff, 0x0d, 0x0a]), Buffer.alloc(0)];
  await peer.locator('#file').setInputFiles(originals.map(buffer => ({name: 'same.bin', mimeType: 'application/octet-stream', buffer})));
  await peer.locator('#send').click(); await peer.locator('.file-title').nth(1).waitFor();
  await page.bringToFront();
  const requests = [], downloads = [];
  page.on('request', req => { if (/^\/api\/v1\/(export\b|files\/|downloads\/)/.test(new URL(req.url()).pathname)) requests.push(req); });
  page.on('download', d => downloads.push(d));
  await page.locator('#export-button').click();
  const zip = page.getByRole('button', {name: 'Download all (.zip)', exact: true});
  assert.equal(await page.getByRole('region', {name: 'Folder export'}).count(), 0);
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  for (const [width, colorScheme] of [[320, 'dark'], [1280, 'light']]) {
    await page.setViewportSize({width, height: 812}); await page.emulateMedia({colorScheme});
    const b = await zip.boundingBox(), secondary = await page.locator('#export-browser').boundingBox();
    assert.ok(b.x >= 0 && b.x + b.width <= width && b.y >= 0 && b.y + b.height <= Math.min(812, secondary.y));
    assert.ok(await zip.isEnabled());
    assert.deepEqual(await page.locator('#export-page button.primary:visible').allTextContents(), ['Download all (.zip)']);
  }
  assert.deepEqual(requests, []); assert.deepEqual(downloads, []);
  const issue = page.waitForResponse('**/api/v1/export/zip-link');
  const [d] = await Promise.all([page.waitForEvent('download'), zip.click()]);
  const response = await issue, ticket = await response.json();
  assert.equal(response.status(), 201); assert.equal(response.request().method(), 'POST');
  assert.ok((await response.request().allHeaders()).authorization?.startsWith('Bearer '));
  assert.equal(response.request().postData(), null);
  assert.match(ticket.url, /^\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}$/);
  assert.ok(d.url() === new URL(ticket.url, page.url()).href); // Not a JS-created Blob URL.
  assert.equal(await d.failure(), null);
  await page.locator('#export-zip-status').filter({hasText: 'ZIP requested.'}).waitFor();
  await page.locator('#timeline-button').click();
  // Browser-managed GETs can bypass Playwright request events. The real download
  // above is authoritative. No fetch/XHR of ZIP bytes, list, ticket or originals.
  assert.deepEqual(requests.filter(r => r.method() !== 'GET').map(r => new URL(r.url()).pathname), ['/api/v1/export/zip-link']);
  const gets = requests.filter(r => r.method() === 'GET'); assert.ok(gets.length <= 1);
  for (const r of gets) {
    assert.equal(r.url(), d.url()); assert.ok(!['xhr', 'fetch'].includes(r.resourceType()));
    assert.equal((await r.allHeaders()).authorization, undefined);
  }
  assert.equal(downloads.length, 1); assert.ok(downloads[0] === d);
  // Independent oracle *after* download, from the other device. Exact UTF-8
  // transcript (including timestamps), relative paths and original binary data.
  const manifest = await peer.evaluate(async () => (await fetch('/api/v1/export', {
    headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`},
  })).json());
  assert.equal(manifest.items.length, 3); assert.equal(d.suggestedFilename(), `Ferry-${manifest.archive_id}.zip`);
  const expected = [['conversation.txt', Buffer.from(manifest.items.map(m => m.entry).join(''))],
    ...manifest.items.slice(1).map((m, i) => [`files/${m.id}-same.bin`, originals[i]])];
  const members = await readZIPMembers(d);
  assert.deepEqual(members.sort(), expected.map(([name, bytes]) => [name, 0, bytes.toString('base64')]).sort());
  assert.deepEqual(errors, []);
});

async function serverThumbnails(page) {
  return page.evaluate(async () => {
    const response = await fetch('/api/v1/session', {headers:{
      Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
    }});
    if (!response.ok) throw new Error('Could not read the fixture image capability.');
    return response.headers.get('X-Ferry-Image-Previews') === '1';
  });
}

test('individual export shows cached thumbnails directly; Enter downloads exactly the chosen original', {timeout:60000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const thumbnails = await serverThumbnails(page);
  if (process.env.FERRY_REQUIRE_IMAGE_PREVIEWS === '1') assert.ok(thumbnails, 'This integrated gate requires the image-cache dependency (#102).');
  await page.setViewportSize({width: 1280, height: 1280});
  await page.locator('#export-button').click(); // No visible timeline image on this client.
  const transfers = [], downloads = [];
  page.on('request', req => {
    const pathname = new URL(req.url()).pathname;
    if (/^\/api\/v1\/(?:files|downloads)\/|^\/api\/v1\/export\//.test(pathname)) transfers.push([req.method(), pathname]);
  });
  page.on('download', d => downloads.push(d));
  const png = await peer.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 23; c.height = 11;
    const ctx = c.getContext('2d');
    ctx.fillStyle = '#cee6ee'; ctx.fillRect(0, 0, 23, 7);
    ctx.fillStyle = '#285d72'; ctx.fillRect(0, 7, 23, 4);
    ctx.fillStyle = '#83522d'; ctx.fillRect(0, 5, 14, 1); ctx.fillRect(11, 5, 1, 5);
    return c.toDataURL().split(',')[1];
  });
  const bytes = Buffer.from(png, 'base64');
  await peer.locator('#file').setInputFiles([{name: 'pier.png', mimeType: 'image/png', buffer: bytes},
    {name: 'README', mimeType: 'text/plain', buffer: Buffer.from('notes')}]);
  await peer.locator('#send').click(); await row(peer, 'README').waitFor();
  const originalPath = await peer.evaluate(async () => {
    const response = await fetch('/api/v1/export', {headers: {Authorization: 'Bearer ' + localStorage.getItem('ferry_device_token')}});
    const manifest = await response.json();
    return manifest.items.find(item => item.file?.name === 'pier.png').file.download_url;
  });
  await page.bringToFront(); await page.locator('#export-prepare').click();
  const image = page.getByRole('button', {name: 'Download pier.png', exact: true});
  const notes = page.getByRole('button', {name: 'Download README', exact: true});
  await notes.getByText('File · 5 B').waitFor();
  const thumb = image.locator('img'), thumbnailPath = originalPath + '/thumbnail';
  if (thumbnails) {
    await thumb.waitFor(); // Automatic on mount: no pointer or Preview action.
    assert.deepEqual(await thumb.evaluate(i => [i.naturalWidth, i.naturalHeight, i.src.startsWith('blob:')]), [23, 11, true]);
    await image.getByText('Image · ' + bytes.length + ' B', {exact: true}).waitFor();
    const source = await thumb.getAttribute('src');
    await notes.hover(); await image.focus();
    assert.equal(await thumb.getAttribute('src'), source, 'mounted inline previews survive pointer and focus changes');
  } else {
    await image.locator('small').filter({hasText: 'Preview unavailable'}).waitFor();
    assert.equal(await thumb.count(), 0, 'without the cache dependency, retain the original download without fetching it');
  }
  assert.equal(await page.getByRole('button', {name: /^Preview /}).count(), 0);
  assert.notEqual(await notes.locator('svg path').getAttribute('d'), await image.locator('svg path').getAttribute('d'));
  assert.deepEqual(transfers, thumbnails ? [['GET', thumbnailPath]] : []);
  assert.deepEqual(downloads, []);
  if (process.env.FERRY_SCREENSHOTS) await page.locator('#export-browser').screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'individual-export-preview.png')});

  await image.focus();
  const [download] = await Promise.all([page.waitForEvent('download'), page.keyboard.press('Enter')]);
  assert.equal(download.suggestedFilename(), 'pier.png'); assert.deepEqual(await readFile(await download.path()), bytes);
  assert.deepEqual(transfers.filter(([, p]) => p === thumbnailPath), thumbnails ? [['GET', thumbnailPath]] : [],
    'focus and Enter do not fetch another preview');
  assert.deepEqual(transfers.filter(([method]) => method === 'POST'), [['POST', originalPath + '/link']]);
  assert.deepEqual(transfers.filter(([, p]) => p.startsWith('/api/v1/files/')),
    [...(thumbnails ? [['GET', thumbnailPath]] : []), ['POST', originalPath + '/link']],
    'automatic previews never transfer an authenticated original');
  assert.equal(downloads.length, 1); assert.deepEqual(errors, []);
});
