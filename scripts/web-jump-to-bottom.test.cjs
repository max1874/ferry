// Run: go build -o /tmp/ferry-test ./cmd/ferry && FERRY_BIN=/tmp/ferry-test node --test --test-concurrency=1 scripts/web-jump-to-bottom.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser
// (FERRY_BROWSER_DRIVER and FERRY_CHROMIUM override them). No live Ferry data is used.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { mkdtemp, rm } = require('node:fs/promises');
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
  async function join(contextOptions = {}, initScript) {
    const context = await browser.newContext({viewport: {width: 1280, height: 840}, ...contextOptions});
    if (initScript) await context.addInitScript(initScript);
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(url);
    await page.locator('#composer').waitFor();
    return page;
  }
  return { join, errors };
}

// One request per message, through the same API the composer uses.
async function seed(page, count) {
  await page.evaluate(async count => {
    const headers = {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`, 'Content-Type': 'application/json'};
    for (let i = 1; i <= count; i++) {
      const response = await fetch('/api/v1/messages/text', {method: 'POST', headers, body: JSON.stringify({text: `Note ${i}`})});
      if (!response.ok) throw new Error(`Seed message ${i}: ${response.status}`);
    }
  }, count);
}

async function sendText(page, value) {
  await page.locator('#text').fill(value);
  await page.locator('#send').click();
  await page.locator('#messages article.message').filter({hasText: value}).waitFor({state: 'attached'});
}

// A tap during an inertial fling stops scrolling instead of activating a control.
function waitForScrollToSettle(page) {
  return page.evaluate(() => new Promise(resolve => {
    let last = scrollY, stable = 0;
    function check() {
      stable = last === scrollY ? stable + 1 : 0; last = scrollY;
      if (stable >= 6) resolve(); else requestAnimationFrame(check);
    }
    requestAnimationFrame(check);
  }));
}

test('Jump to bottom stays hidden in an empty chat', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  await page.locator('#welcome-guide').waitFor();
  assert.ok(await page.locator('#jump-to-bottom').isHidden());
  assert.deepEqual(errors, []);
});

for (const touch of [false, true]) test(`Jump to bottom: ${touch ? 'narrow touch' : 'desktop'} reader`, async t => {
  const {join, errors} = await startFixture(t);
  const peer = await join();
  await seed(peer, 40);
  const page = await join(touch ? {viewport: {width: 390, height: 780}, isMobile: true, hasTouch: true} : {}, () => {
    // Count painted frames that show the arrow while the chat opens.
    window.arrowFrames = 0;
    requestAnimationFrame(function count() {
      const arrow = document.querySelector('#jump-to-bottom');
      if (arrow && arrow.checkVisibility()) window.arrowFrames++;
      requestAnimationFrame(count);
    });
  });
  const control = page.locator('#jump-to-bottom'), jump = page.getByRole('button', {name: 'Jump to bottom', exact: true});
  const rows = page.locator('#messages article.message'), field = page.locator('#text');
  const draft = 'Trip checklist\nTickets\nPassport\nCharger\nAdapter\nWater\nLunch\nRaincoat';
  const update = 'Peer added the train times', latest = rows.last().filter({hasText: update});
  const cdp = await page.context().newCDPSession(page);
  async function readUp() {
    // Stay within the old 140px auto-follow band, but outside the 48px end zone.
    if (touch) {
      await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: [{x: 210, y: 200}]});
      try {
        for (const y of [220, 240, 260, 280, 300]) await cdp.send('Input.dispatchTouchEvent', {type: 'touchMove', touchPoints: [{x: 210, y}]});
        await jump.waitFor({timeout: 5000});
      } finally { await cdp.send('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []}); }
      await waitForScrollToSettle(page);
    } else {
      await page.mouse.move(850, 200); await page.mouse.wheel(0, -100);
    }
    await jump.waitFor({timeout: 5000});
  }
  async function atEnd() {
    await page.waitForFunction(() => {
      const el = document.scrollingElement;
      return Math.abs(el.scrollHeight - el.clientHeight - el.scrollTop) <= 1;
    });
    await control.waitFor({state: 'hidden'});
  }

  await page.bringToFront();
  await rows.nth(39).waitFor({state: 'attached'});
  await atEnd();
  assert.equal(await page.evaluate(() => window.arrowFrames), 0, 'Opening the chat must not flash the arrow');
  await field.fill(draft); // A taller composer must not cover the newest message.
  await atEnd();
  const requests = [];
  page.on('request', r => {
    const u = new URL(r.url());
    if (!/\/messages(?:\/|$)/.test(u.pathname)) return;
    const poll = r.method() === 'GET' && u.searchParams.has('after');
    if (!poll) requests.push(`${r.method()} ${u.pathname}${u.search}`);
  });
  await readUp();
  assert.ok(await jump.evaluate(el => {
    const {x, y, width, height} = el.getBoundingClientRect();
    return width >= 44 && height >= 44 && el.contains(document.elementFromPoint(x + width / 2, y + height / 2));
  }), 'Jump must present a reachable 44px target');
  const arrow = await jump.boundingBox(), form = await page.locator('#composer').boundingBox();
  assert.ok(arrow.y + arrow.height <= form.y, 'The arrow must sit above the composer');
  const anchor = await rows.evaluateAll(els => {
    const row = els.find(el => el.getBoundingClientRect().top >= 100);
    return {id: row.dataset.messageId, y: row.getBoundingClientRect().top};
  });
  await sendText(peer, update);
  await page.bringToFront();
  await latest.waitFor({state: 'attached'});
  // Allow a mistaken smooth auto-follow to finish before measuring the same row.
  await page.waitForResponse(r => new URL(r.url()).searchParams.has('after'));
  const anchored = page.locator(`#messages article[data-message-id="${anchor.id}"]`);
  assert.ok(Math.abs((await anchored.boundingBox()).y - anchor.y) <= 2, 'A peer update moved the reader');
  assert.ok(await jump.isVisible(), 'The arrow must stay while the reader is away from the end');

  if (touch) await jump.tap(); else await jump.click();
  await atEnd();
  const last = await latest.boundingBox(), shell = await page.locator('#composer-shell').boundingBox();
  assert.ok(last.y >= 0 && last.y + last.height <= shell.y, 'The expanded composer covers the newest message');
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'composer', 'Focus must move to the composer, not the page');
  if (!touch) { await readUp(); await jump.press('Enter'); await atEnd(); }
  assert.equal(await field.inputValue(), draft);

  // Back at the end, new messages are followed again.
  await sendText(peer, 'Peer confirmed the platform');
  await page.bringToFront();
  await rows.last().filter({hasText: 'Peer confirmed the platform'}).waitFor({state: 'attached'});
  await atEnd();

  await readUp(); // Leave chat while its control is showing.
  await page.locator('#device-button').click();
  await page.locator('#devices-page').waitFor();
  assert.ok(await control.isHidden(), 'Jump to bottom leaked into Devices');
  await page.locator('#timeline-button').click();
  await page.locator('#conversation').waitFor();
  const away = await page.evaluate(() => document.documentElement.scrollHeight - innerHeight - scrollY > 48);
  assert.equal(await control.isVisible(), away, 'Returning to the timeline must refresh the arrow');
  assert.deepEqual(requests, [], 'Jumping must not send or read anything; ordinary live polls are allowed');
  assert.deepEqual(errors, []);
});
