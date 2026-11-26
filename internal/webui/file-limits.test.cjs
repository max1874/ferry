// Browser-side metadata boundary tests; the Files below have only a few real bytes.
// node --test internal/webui/file-limits.test.cjs (same driver options as the Web journey tests)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const MiB = 1024 * 1024;
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');

async function fixture(t) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.addInitScript(({ MiB }) => {
    const getSize = Object.getOwnPropertyDescriptor(Blob.prototype, 'size').get;
    Object.defineProperty(File.prototype, 'size', { get() {
      if (this.name === 'over.png' || document.documentElement.dataset.grew) return 512 * MiB + 1;
      if (this.name === 'limit.png') return 512 * MiB;
      return getSize.call(this);
    }});
  }, { MiB });
  const mediaRequests = [];
  const fileRow = (id, size) => ({ id, kind: 'file', sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z',
    file: { name: `${id}.png`, size, media_type: 'image/png', download_url: `/media/${id}` } });
  const feed = { messages: [fileRow('preview', 8 * MiB), fileRow('card', 8 * MiB + 1)], next_cursor: 2 };
  await page.route('http://localhost/**', route => {
    const req = route.request();
    const name = new URL(req.url()).pathname;
    if (name === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (name === '/api/v1/access/join') return route.fulfill({json: {token: 'test', device: {name: 'PC'}}});
    if (name === '/api/v1/messages') return route.fulfill({json: feed});
    if (name === '/api/v1/messages/file' || name.startsWith('/media/')) {
      mediaRequests.push(`${req.method()} ${name}`);
      if (name === '/media/preview' || name === '/media/card') return route.fulfill({body: png, contentType: 'image/png'});
      if (name === '/media/card/link') return route.fulfill({json: {url: '/save'}});
      return route.fulfill({json: {}});
    }
    if (name === '/save') return route.fulfill({body: png, headers: {'Content-Disposition': 'attachment; filename="card.png"'}});
    return route.fulfill({path: path.join(__dirname, 'assets', name === '/' ? 'index.html' : name)});
  });
  await page.goto('http://localhost/');
  await page.locator('article[data-message-id="preview"] figure:not(.is-loading) img').waitFor();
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
    assert.match(await page.locator('#status').innerText(), /512 MiB per file/);
    assert.equal(await page.locator('#send').isDisabled(), true);
    await selectFile(page, source, 'limit.png');
    assert.equal(await page.locator('#file-name').innerText(), 'limit.png');
    assert.equal(await page.locator('#file-preview').getAttribute('src'), null);
    assert.equal(await page.locator('#send').isEnabled(), true);
    await selectFile(page, source, 'over.png');
    assert.match(await page.locator('#status').innerText(), /512 MiB per file/);
    assert.equal(await page.locator('#file-name').innerText(), 'limit.png');
    await page.locator('#remove-file').click();
  }
  await selectFile(page, 'file', 'small.png');
  assert.match(await page.locator('#file-preview').getAttribute('src'), /^blob:/);
  // Exercise the final send check independently of staging.
  await page.evaluate(() => { document.documentElement.dataset.grew = 'yes'; });
  await page.locator('#send').click();
  assert.match(await page.locator('#status').innerText(), /512 MiB per file/);
  assert.deepEqual(mediaRequests, ['GET /media/preview']);
});

test('above the preview ceiling a timeline image is a normal download, not an automatic blob fetch', async t => {
  const {page, mediaRequests} = await fixture(t);
  const row = page.locator('article[data-message-id="card"]');
  assert.equal(await row.locator('figure').count(), 0);
  const download = page.waitForEvent('download');
  await row.locator('.file-card').click();
  assert.equal((await download).suggestedFilename(), 'card.png');
  assert.deepEqual(mediaRequests, ['GET /media/preview', 'POST /media/card/link']);
});
