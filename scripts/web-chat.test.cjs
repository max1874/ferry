// Run: go build -o ./ferry-test ./cmd/ferry && FERRY_BIN=./ferry-test node --test scripts/web-chat.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser. No live Ferry data is used.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { mkdtemp, rm } = require('node:fs/promises');
const { createServer } = require('node:net');
const { tmpdir } = require('node:os');
const path = require('node:path');
const { decideConfirmation } = require('../internal/webui/confirmation-test.cjs');
const { clickChatAction } = require('../internal/webui/test-actions.cjs');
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

test('recall a selection once, preserve the rest on both clients', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(page, 'keep this');
  await sendText(peer, 'remove this text');
  await page.locator('#file').setInputFiles({name: 'remove-this-file.txt', mimeType: 'text/plain', buffer: Buffer.from('sample')});
  await page.locator('#send').click();
  await row(peer, 'remove-this-file.txt').waitFor();
  await row(page, 'remove this text').waitFor();
  await clickChatAction(page, '#select-messages');
  for (const text of ['remove this text', 'remove-this-file.txt']) {
    await row(page, text).getByRole('checkbox').check();
  }
  const cancelled = decideConfirmation(page, false);
  await page.locator('#recall-selected').click();
  await cancelled;
  assert.equal(await page.locator('article.message').count(), 3);
  const confirmation = decideConfirmation(page);
  await page.locator('#recall-selected').click();
  await confirmation;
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


test('Enter sends only after keyboard composition ends and without Alt', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.bringToFront();
  await page.evaluate(() => {
    window.fixtureSubmissions = 0;
    document.querySelector('#composer').addEventListener('submit', () => window.fixtureSubmissions++);
  });
  await page.locator('#text').fill('Keep this draft while composing');
  await page.locator('#text').press('Alt+Enter');
  assert.equal(await page.evaluate(() => window.fixtureSubmissions), 0, 'Alt+Enter must not submit');
  // Some IMEs expose the final key as Enter with isComposing=false and code 229.
  for (const flags of [{isComposing: true}, {isComposing: false, keyCode: 229}]) {
    await page.locator('#text').dispatchEvent('keydown', {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true, ...flags});
    assert.equal(await page.evaluate(() => window.fixtureSubmissions), 0, 'IME confirmation must not submit');
  }
  assert.match(await page.locator('#text').inputValue(), /Keep this draft while composing/);
  await page.locator('#text').fill('Ready to send');
  await page.locator('#text').press('Enter');
  await row(peer, 'Ready to send').waitFor();
  assert.equal(await page.evaluate(() => window.fixtureSubmissions), 1);
  assert.deepEqual(errors, []);
});
