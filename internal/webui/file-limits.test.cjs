// Browser-side attachment queue and boundary tests; all Files have only a few real bytes.
// node --test internal/webui/file-limits.test.cjs (same driver options as the Web journey tests)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

require('./assets/file-limit.js');
const {maxBytes, maxMiB} = globalThis.FerryFileLimit;
const limitMessage = new RegExp(`The limit is ${maxMiB} MiB per file`);
const MiB = 1024 * 1024;
const previewID = '1'.repeat(32), cardID = '2'.repeat(32);
const previewPath = `/api/v1/files/${previewID}`, cardPath = `/api/v1/files/${cardID}`;
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');

async function fixture(t, onUpload, preview = png) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.addInitScript(limit => {
    const getSize = Object.getOwnPropertyDescriptor(Blob.prototype, 'size').get;
    Object.defineProperty(File.prototype, 'size', { get() {
      if (this.name === 'over.png' || document.documentElement.dataset.grew) return limit + 1;
      if (this.name === 'limit.png') return limit;
      return getSize.call(this);
    }});
  }, maxBytes);
  const mediaRequests = [];
  const fileRow = (id, name, size) => ({ id, kind: 'file', sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z',
    file: { name, size, media_type: 'image/png', download_url: `/api/v1/files/${id}` } });
  const feed = { messages: [fileRow(previewID, 'preview.png', preview.length), fileRow(cardID, 'card.png', 8 * MiB + 1)], next_cursor: 2 };
  await page.route('http://localhost/**', route => {
    const req = route.request();
    const name = new URL(req.url()).pathname;
    if (req.method() === 'GET' && name === '/api/v1/server/storage') return route.fulfill({status:404});
    if (name === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (name === '/api/v1/access/join') return route.fulfill({json: {token: 'test', device: {name: 'PC'}}});
    if (name === '/api/v1/messages') return route.fulfill({json: feed});
    if (name === '/api/v1/messages/file' || name.startsWith('/api/v1/files/')) {
      mediaRequests.push(`${req.method()} ${name}`);
      if (name === '/api/v1/messages/file' && onUpload) return onUpload(route);
      if (name === previewPath || name === cardPath) return route.fulfill({body: preview, contentType: 'image/png'});
      if (name === `${cardPath}/link`) return route.fulfill({json: {url: '/save'}});
      return route.fulfill({json: {}});
    }
    if (name === '/save') return route.fulfill({body: png, headers: {'Content-Disposition': 'attachment; filename="card.png"'}});
    return route.fulfill({path: path.join(__dirname, 'assets', name === '/' ? 'index.html' : name)});
  });
  await page.goto('http://localhost/');
  await page.locator(`article[data-message-id="${previewID}"] figure:not(.is-loading) img`).waitFor();
  return {page, mediaRequests};
}

async function selectFile(page, source, name) {
  if (source === 'file' || source === 'photo') {
    return page.locator(`#${source}`).setInputFiles({name, mimeType: 'image/png', buffer: png});
  }
  await page.evaluate(({source, name}) => {
    const dt = new DataTransfer();
    dt.items.add(new File(['x'], name, {type: 'image/png'}));
    const options = {bubbles: true, cancelable: true};
    if (source === 'paste') document.querySelector('#text').dispatchEvent(new ClipboardEvent('paste', {...options, clipboardData: dt}));
    else document.querySelector('#conversation').dispatchEvent(new DragEvent('drop', {...options, dataTransfer: dt}));
  }, {source, name});
}

test('both pickers, drop and paste enforce the inclusive per-file ceiling without replacing a valid draft', async t => {
  const {page, mediaRequests} = await fixture(t);
  for (const source of ['file', 'photo', 'drop', 'paste']) {
    await selectFile(page, source, 'over.png');
    assert.match(await page.locator('#status').innerText(), limitMessage);
    assert.equal(await page.locator('#send').isDisabled(), true);
    await selectFile(page, source, 'limit.png');
    assert.equal(await page.locator('.file-name').innerText(), 'limit.png');
    if (maxBytes > 8 * MiB) assert.equal(await page.locator('.file-preview').getAttribute('src'), null);
    assert.equal(await page.locator('#send').isEnabled(), true);
    await selectFile(page, source, 'over.png');
    assert.match(await page.locator('#status').innerText(), limitMessage);
    assert.equal(await page.locator('.file-name').innerText(), 'limit.png');
    await page.locator('.remove-file').click();
  }
  await selectFile(page, 'file', 'small.png');
  assert.match(await page.locator('.file-preview').getAttribute('src'), /^blob:/);
  // Exercise the final send check independently of staging.
  await page.evaluate(() => { document.documentElement.dataset.grew = 'yes'; });
  await page.locator('#send').click();
  assert.match(await page.locator('#status').innerText(), limitMessage);
  assert.deepEqual(mediaRequests, [`GET ${previewPath}`]);
});

const picked = (name, contents = name) => ({name, mimeType: 'image/png', buffer: Buffer.from(contents)});

async function dropFiles(page, names) {
  await page.evaluate(names => {
    const dt = new DataTransfer();
    for (const name of names) dt.items.add(new File([name], name));
    document.querySelector('#conversation').dispatchEvent(new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer: dt}));
  }, names);
}

test('mixed selections append in order; serial retry starts at the first unacknowledged entry', async t => {
  const attempts = [], batchIDs = [];
  let release;
  const blocked = new Promise(resolve => { release = resolve; });
  const {page} = await fixture(t, async route => {
    const req = route.request();
    const form = await new Response(req.postDataBuffer(), {headers: {'content-type': req.headers()['content-type']}}).formData();
    attempts.push(await form.get('file').text());
    batchIDs.push(req.headers()['x-ferry-batch-id']);
    if (attempts.length === 1) await blocked;
    if (attempts.length === 2) return route.fulfill({status: 503, json: {error: {message: 'Disk busy'}}});
    return route.fulfill({json: {}});
  });
  await page.locator('#text').fill('unsent text draft');
  await dropFiles(page, ['no.txt', 'nor-this.txt']);
  assert.equal(await page.locator('.file-chip').count(), 0);
  await page.locator('#file').setInputFiles([picked('dup.txt', 'remove'), picked('over.png'), picked('dup.txt', 'keep')]);
  assert.match(await page.locator('#status').innerText(), limitMessage);
  await page.locator('#photo').setInputFiles([picked('2.png'), picked('3.png')]);
  await dropFiles(page, ['4.txt', '5.txt']);
  const names = page.locator('#attachment-queue .file-name');
  assert.deepEqual(await names.allTextContents(), ['dup.txt', 'dup.txt', '2.png', '3.png', '4.txt', '5.txt']);
  await page.locator('.remove-file').first().click();
  assert.deepEqual(attempts, []);

  const started = page.waitForRequest('**/api/v1/messages/file');
  await page.locator('#send').click();
  await started;
  await page.locator('#send-progress-label').filter({hasText: 'Sending 1 of 5'}).waitFor();
  assert.equal(await page.locator('.remove-file').first().isDisabled(), true);
  await dropFiles(page, ['not-in-this-send']);
  await page.locator('#composer').evaluate(form => form.requestSubmit());
  assert.equal(await names.count(), 5);
  release();
  await page.locator('#status').filter({hasText: 'Disk busy'}).waitFor();
  assert.deepEqual(attempts, ['keep', '2.png']);
  assert.deepEqual(await names.allTextContents(), ['2.png', '3.png', '4.txt', '5.txt']);
  await dropFiles(page, ['added-1.txt', 'added-2.txt']);
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Sent 6 files.'}).waitFor();
  assert.deepEqual(attempts, ['keep', '2.png', '2.png', '3.png', '4.txt', '5.txt', 'added-1.txt', 'added-2.txt']);
  assert.match(batchIDs[0], /^[a-f0-9]{32}$/);
  assert.deepEqual(batchIDs.slice(0, 6), Array(6).fill(batchIDs[0]));
  assert.match(batchIDs[6], /^[a-f0-9]{32}$/);
  assert.equal(batchIDs[6], batchIDs[7]);
  assert.notEqual(batchIDs[0], batchIDs[6]);
  assert.equal(await names.count(), 0);
  assert.equal(await page.locator('#text').inputValue(), 'unsent text draft');
  assert.equal(await page.locator('#text').isEnabled(), true);
});

test('losing the session aborts a pending batch and the new identity does not inherit its queue', async t => {
  let release;
  const blocked = new Promise(resolve => { release = resolve; });
  const {page, mediaRequests} = await fixture(t, async route => {
    await blocked;
    return route.fulfill({json: {}});
  });
  await dropFiles(page, ['old-first', 'old-second']);
  const started = page.waitForRequest('**/api/v1/messages/file');
  await page.locator('#send').click();
  await started;
  await page.route('**/api/v1/messages?*', route => route.fulfill({status: 401, json: {}}), {times: 1});
  await page.getByText('This device is no longer connected.').waitFor();
  assert.equal(await page.locator('.file-chip').count(), 0);
  await page.getByRole('button', {name: 'Enter Ferry'}).click();
  await page.locator('#composer').waitFor();
  await dropFiles(page, ['new-draft']);
  release();
  assert.deepEqual(await page.locator('.file-name').allTextContents(), ['new-draft']);
  assert.equal(await page.locator('#send').isEnabled(), true);
  assert.equal(mediaRequests.filter(r => r === 'POST /api/v1/messages/file').length, 1);
});

test('the 8 MiB preview ceiling is inclusive; above it use a normal download, not an automatic blob fetch', async t => {
  // A decodable original whose delivered byte count really is 8 MiB.
  const {page, mediaRequests} = await fixture(t, null, Buffer.concat([png], 8 * MiB));
  const row = page.locator(`article[data-message-id="${cardID}"]`);
  assert.equal(await row.locator('figure').count(), 0);
  const download = page.waitForEvent('download');
  await row.locator('.file-card').click();
  assert.equal((await download).suggestedFilename(), 'card.png');
  assert.deepEqual(mediaRequests, [`GET ${previewPath}`, `POST ${cardPath}/link`]);
});
