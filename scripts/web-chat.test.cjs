// Run: go build -o ./ferry-test ./cmd/ferry && FERRY_BIN=./ferry-test node --test scripts/web-chat.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser. No live Ferry data is used.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { mkdtemp, open, readFile, rm } = require('node:fs/promises');
const { createReadStream } = require('node:fs');
const { createHash } = require('node:crypto');
const { createServer } = require('node:net');
const { tmpdir } = require('node:os');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

async function startFixture(t) {
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-web-test-'));
  let browser, server, stopped;
  t.after(async () => {
    try { await browser?.close(); } finally {
      try { if (server?.pid) { server.kill(); await stopped; } }
      finally { await rm(dir, { recursive: true, force: true }); }
    }
  });
  const probe = createServer();
  await new Promise(resolve => probe.listen(0, '127.0.0.1', resolve));
  const address = `127.0.0.1:${probe.address().port}`;
  await new Promise(resolve => probe.close(resolve));
  const url = `http://${address}`;
  server = spawn(path.resolve(process.env.FERRY_BIN || './ferry-test'), ['-listen', address, '-data-dir', dir], {stdio: 'inherit'});
  await once(server, 'spawn');
  stopped = once(server, 'exit');
  for (let attempt = 0; ; attempt++) {
    if (server.exitCode !== null) throw new Error('Test server exited');
    try { if ((await fetch(`${url}/api/v1/access`)).ok) break; } catch { /* starting */ }
    if (attempt > 100) throw new Error('Test server did not start');
    await delay(50);
  }
  browser = await chromium.launch({headless: true, executablePath: process.env.FERRY_CHROMIUM});
  const errors = [];
  async function join() {
    const context = await browser.newContext({viewport: {width: 1280, height: 840}});
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(url);
    await page.locator('#composer').waitFor();
    return page;
  }
  return { page: await join(), peer: await join(), errors };
}

async function sendText(page, value) {
  await page.locator('#text').fill(value);
  await page.locator('#send').click();
  await page.getByText(value, {exact: true}).waitFor();
}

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

test('dropping a file stages it for explicit send and preserves its bytes', async t => {
  const {page, peer, errors} = await startFixture(t);
  const file = {name: 'drop.txt', text: 'Ferry drag test\n'};
  assert.equal(await dropFiles(page, [file]), true);
  await page.locator('#attachment-queue .file-name', {hasText: file.name}).waitFor();
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'drop-staged.png')});
  await page.locator('#attachment-queue .remove-file').click();
  assert.equal(await page.locator('#send').isDisabled(), true);
  assert.equal(await peer.locator('article.message').count(), 0);
  await dropFiles(page, [file]);
  await page.locator('#send').click();
  const downloadEvent = peer.waitForEvent('download');
  await row(peer, file.name).getByRole('button', {name: /drop\.txt/}).click();
  const downloaded = await downloadEvent;
  assert.equal(downloaded.suggestedFilename(), file.name);
  assert.equal(await readFile(await downloaded.path(), 'utf8'), file.text);
  assert.deepEqual(errors, []);
});

test('a multi-file picker retries the failed upload without duplicating the first', async t => {
  const {page, peer, errors} = await startFixture(t);
  const names = ['first.txt', 'retry.txt'];
  let attempts = 0;
  await page.route('**/api/v1/messages/file', route => {
    if (++attempts === 2) return route.fulfill({status: 503, json: {error: {message: 'Temporary upload failure'}}});
    return route.continue();
  });
  await page.locator('#file').setInputFiles(names.map(name => ({name, mimeType: 'text/plain', buffer: Buffer.from(name)})));
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: /Temporary upload failure/}).waitFor();
  await row(peer, names[0]).waitFor();
  assert.equal(await row(peer, names[1]).count(), 0);
  await page.locator('#send').click();
  await row(peer, names[1]).waitFor();
  assert.deepEqual(await peer.locator('.file-title').allTextContents(), names);
  assert.equal(attempts, 3);
  assert.deepEqual(errors, []);
});

test('multiple dropped files publish in order after one Send', async t => {
  const {page, peer, errors} = await startFixture(t);
  const files = ['drop-first.txt', 'drop-second.txt'].map(name => ({name, text: name}));
  await dropFiles(page, files);
  assert.equal(await peer.locator('article.message').count(), 0);
  await page.locator('#send').click();
  await row(peer, files[1].name).waitFor();
  assert.deepEqual(await peer.locator('.file-title').allTextContents(), files.map(file => file.name));
  assert.deepEqual(errors, []);
});

async function checksum(file) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}

test('a 512 MiB file arrives byte-for-byte; one extra byte cannot be sent', async t => {
  const {page, peer, errors} = await startFixture(t);
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-boundary-'));
  t.after(() => rm(dir, {recursive: true, force: true}));
  const size = 512 * 1024 * 1024;
  const source = path.join(dir, 'boundary.bin');
  const file = await open(source, 'w');
  try {
    await file.truncate(size);
    await file.write(Buffer.from('Ferry')); // Check both ends of the stream.
    await file.write(Buffer.from([0x7e]), 0, 1, size - 1);
  } finally { await file.close(); }
  let uploads = 0;
  page.on('request', req => { if (req.method() === 'POST' && req.url().endsWith('/messages/file')) uploads++; });
  await page.locator('#file').setInputFiles(source);
  await page.locator('#send').click();
  await row(peer, 'boundary.bin').waitFor({timeout: 120000});
  const saving = peer.waitForEvent('download');
  await row(peer, 'boundary.bin').getByRole('button', {name: /boundary\.bin/}).click();
  const saved = await saving;
  assert.equal(await checksum(await saved.path()), await checksum(source));
  const oversized = await open(path.join(dir, 'too-big.bin'), 'w');
  try { await oversized.truncate(size + 1); } finally { await oversized.close(); }
  await page.locator('#file').setInputFiles(path.join(dir, 'too-big.bin'));
  await page.locator('#status').filter({hasText: /512/}).waitFor();
  assert.equal(await page.locator('#send').isDisabled(), true);
  assert.equal(uploads, 1);
  assert.equal(await page.locator('article.message').count(), 1);
  assert.deepEqual(errors, []);
});

test('recall a selection once, preserve the rest on both clients', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(page, 'keep this');
  await sendText(peer, 'remove this text');
  await page.locator('#file').setInputFiles({name: 'remove-this-file.txt', mimeType: 'text/plain', buffer: Buffer.from('sample')});
  await page.locator('#send').click();
  await row(peer, 'remove-this-file.txt').waitFor();
  await row(page, 'remove this text').waitFor();
  await page.locator('#select-messages').click();
  for (const text of ['remove this text', 'remove-this-file.txt']) {
    await row(page, text).getByRole('checkbox').check();
  }
  page.once('dialog', dialog => dialog.dismiss());
  await page.locator('#recall-selected').click();
  assert.equal(await page.locator('article.message').count(), 3);
  page.once('dialog', dialog => dialog.accept());
  await page.locator('#recall-selected').click();
  for (const client of [page, peer]) {
    for (const text of ['remove this text', 'remove-this-file.txt']) {
      await row(client, text).waitFor({state: 'detached'});
    }
    assert.equal(await row(client, 'keep this').count(), 1);
  }
  await peer.reload();
  await row(peer, 'keep this').waitFor();
  assert.equal(await peer.locator('article.message').count(), 1);
  assert.deepEqual(errors, []);
});
