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

async function readUpFromEnd(page, cdp, touch, jump) {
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

test('Jump to bottom stays hidden in an empty chat', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  await page.locator('#welcome-guide').waitFor();
  assert.ok(await page.locator('#jump-to-bottom').isHidden());
  assert.deepEqual(errors, []);
});

test('Opening a chat of images stays at the newest message while they load', async t => {
  const {join, errors} = await startFixture(t);
  const peer = await join();
  await peer.evaluate(async () => {
    const canvas = document.createElement('canvas'); canvas.width = 400; canvas.height = 900;
    canvas.getContext('2d').fillRect(0, 0, 400, 900);
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
    for (let i = 0; i < 6; i++) {
      const body = new FormData(); body.append('file', blob, `tall-${i}.png`);
      const response = await fetch('/api/v1/messages/file', {method: 'POST', body, headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
      if (!response.ok) throw new Error(`Seed image ${i}: ${response.status}`);
    }
  });
  const page = await join();
  const gap = () => page.evaluate(() => document.documentElement.scrollHeight - innerHeight - scrollY);
  const newestLoaded = () => page.waitForFunction(() => [...document.querySelectorAll('#messages .message-image img')].at(-1)?.naturalWidth > 0);
  await newestLoaded(); await waitForScrollToSettle(page);
  assert.ok(await gap() <= 1, 'The newest image must be in view');
  // The reader's own scroll ends the hold, and reopening starts at the newest message again.
  await page.mouse.move(640, 300); await page.mouse.wheel(0, -500);
  await page.locator('#jump-to-bottom').waitFor(); await waitForScrollToSettle(page);
  assert.ok(await gap() > 48);
  await page.reload(); await newestLoaded(); await waitForScrollToSettle(page);
  assert.ok(await gap() <= 1, 'Reload must open at the newest message');
  assert.deepEqual(errors, []);
});

for (const touch of [false, true]) test(`Jump to bottom: ${touch ? 'narrow touch' : 'desktop'} reader`, async t => {
  const {join, errors} = await startFixture(t);
  const peer = await join();
  await seed(peer, 40);
  const page = await join(touch ? {viewport: {width: 390, height: 780}, isMobile: true, hasTouch: true} : {}, () => {
    // Count painted frames from the initial script, before the app opens.
    // A DOM attribute exposes the observation across isolated browser worlds.
    let arrowFrames = 0;
    requestAnimationFrame(function count() {
      const arrow = document.querySelector('#jump-to-bottom');
      if (arrow && arrow.checkVisibility()) arrowFrames++;
      if (document.documentElement) document.documentElement.dataset.arrowFrames = String(arrowFrames);
      requestAnimationFrame(count);
    });
  });
  const control = page.locator('#jump-to-bottom'), jump = page.getByRole('button', {name: 'Jump to bottom', exact: true});
  const rows = page.locator('#messages article.message'), field = page.locator('#text');
  const draft = 'Trip checklist\nTickets\nPassport\nCharger\nAdapter\nWater\nLunch\nRaincoat';
  const update = 'Peer added the train times', latest = rows.last().filter({hasText: update});
  const cdp = await page.context().newCDPSession(page);
  const readUp = () => readUpFromEnd(page, cdp, touch, jump);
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
  const frames = page.locator('html[data-arrow-frames]');
  await frames.waitFor({state: 'attached'});
  assert.equal(await frames.getAttribute('data-arrow-frames'), '0', 'Opening the chat must not flash the arrow');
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

// Own text and file sends follow the same reading-position rule as peer arrivals.
for (const touch of [false, true]) test(`Own send follows only from the newest message: ${touch ? 'narrow touch' : 'desktop'} reader`, async t => {
  const contextOptions = touch ? {viewport:{width:390,height:780}, isMobile:true, hasTouch:true} : {};
  const {join, errors} = await startFixture(t);
  const peer = await join();
  await seed(peer, 40);
  const page = await join(contextOptions);
  const jump = page.locator('#jump-to-bottom'), rows = page.locator('#messages article.message'), field = page.locator('#text');
  const send = page.locator('#send'), press = control => touch ? control.tap() : control.click();
  const cdp = await page.context().newCDPSession(page);
  const gap = () => page.evaluate(() => { const el = document.scrollingElement; return el.scrollHeight - el.clientHeight - el.scrollTop; });
  const extent = () => page.evaluate(() => document.scrollingElement.scrollHeight);
  const tall = label => `${label}\nTickets\nPassport\nCharger\nAdapter\nWater\nLunch\nRaincoat`;
  const sent = label => rows.filter({hasText:label});
  async function atEnd() {
    await page.waitForFunction(() => {
      const el = document.scrollingElement;
      return Math.abs(el.scrollHeight - el.clientHeight - el.scrollTop) <= 1;
    });
    await jump.waitFor({state:'hidden'});
  }
  // The same older row, measured before and after: the reader's place, not a scroll offset.
  async function place() {
    const anchor = await rows.evaluateAll(els => {
      const row = els.find(el => el.getBoundingClientRect().top >= 100);
      return {id:row.dataset.messageId, y:row.getBoundingClientRect().top};
    });
    return async why => {
      // Allow a mistaken smooth follow to finish before measuring.
      await page.waitForResponse(r => new URL(r.url()).searchParams.has('after'));
      await waitForScrollToSettle(page);
      const y = (await page.locator(`#messages article[data-message-id="${anchor.id}"]`).boundingBox()).y;
      assert.ok(Math.abs(y - anchor.y) <= 2, `${why}: the reader moved by ${y - anchor.y}px`);
      assert.ok(await jump.isVisible(), `${why}: the arrow is the way back`);
      assert.ok(await gap() > 48, `${why}: the reader is at the end`);
    };
  }
  // Hold matching requests until released; settle every held route before removing the handler.
  async function gate(match) {
    let open;
    const opened = new Promise(resolve => { open = resolve; }), routes = new Set();
    const hold = route => { const done = opened.then(() => route.continue()).catch(() => {}); routes.add(done); return done; };
    await page.route(match, hold);
    return async () => { open(); await Promise.all(routes); await page.unroute(match, hold); };
  }
  // Hold a response that predates the send, then fail the fresh read. The next
  // successful poll still needs the place sampled before the composer shrank.
  async function stalePoll() {
    let ready, open, failed, held, first = true;
    const arrived = new Promise(resolve => { ready = resolve; });
    const opened = new Promise(resolve => { open = resolve; });
    const failure = new Promise(resolve => { failed = resolve; });
    const match = url => url.pathname.endsWith('/messages') && url.searchParams.has('after');
    const handler = route => {
      if (!first) return route.fulfill({status:503, json:{error:{message:'Timeline refresh interrupted'}}}).then(failed);
      first = false;
      held = (async () => {
        const response = await route.fetch();
        ready();
        await opened;
        await route.fulfill({response});
      })();
      return held;
    };
    await page.route(match, handler);
    await arrived;
    return async () => {
      open(); await held; await failure;
      await page.getByText('Timeline refresh interrupted', {exact:true}).waitFor();
      await page.unroute(match, handler);
    };
  }
  // Preserve the real 201 while losing its receipt body: it must never put
  // confirmed text or a confirmed file back in the composer for duplicate retry.
  async function unreadableReceipt(pattern) {
    await page.route(pattern, async route => {
      const response = await route.fetch();
      await route.fulfill({response, body:'{'});
    }, {times:1});
  }
  // Hold this device's POST so the reader can move while the Send is in flight.
  async function held(pattern, act) {
    const release = await gate(pattern);
    try {
      const asked = page.waitForRequest(pattern);
      await press(send); await asked;
      await act();
    } finally { await release(); }
  }

  await page.bringToFront();
  await rows.nth(39).waitFor({state:'attached'});
  await atEnd();

  // A tall draft makes the page taller; sending it gives that height back. A reader who is away
  // from the end by less than that ends up inside the end zone without having moved.
  const rest = await extent();
  await field.fill(tall('Away with a tall draft'));
  await page.waitForFunction(old => document.scrollingElement.scrollHeight > old, rest);
  await atEnd();
  const shrink = await extent() - rest;
  assert.ok(shrink > 48, `The draft must outgrow the end zone (${shrink}px)`);
  await page.evaluate(up => window.scrollBy({top:-up, behavior:'instant'}), shrink + 24);
  await jump.waitFor();
  let kept = await place();
  // Keep the row back until the composer has given that height up: by then only the place
  // sampled at Send tells this reader from one who is at the end.
  const rowsArrive = await stalePoll();
  if (!touch) await unreadableReceipt('**/api/v1/messages/text');
  try {
    await press(send);
    await page.waitForFunction(old => document.querySelector('#text').value === '' && document.scrollingElement.scrollHeight <= old + 1, rest);
    assert.ok(await gap() <= 48, 'The cleared draft must leave this reader inside the end zone');
    // Reopening the compact editor while the read is still pending must keep
    // the older reading position sampled before the previous draft shrank.
    await field.focus();
  } finally { await rowsArrive(); }
  await sent('Away with a tall draft').waitFor({state:'attached'});
  await kept('A confirmed send after an interrupted timeline read');

  await press(jump); await atEnd();
  await field.fill(tall('From the end with a tall draft'));
  await atEnd();
  await press(send);
  await sent('From the end with a tall draft').waitFor({state:'attached'});
  await atEnd();
  const last = await sent('From the end with a tall draft').boundingBox(), composer = await page.locator('#composer-shell').boundingBox();
  assert.ok(last.y >= 0 && last.y + last.height <= composer.y, 'A send from the end must show its message above the composer');

  // Inside the end zone, where no arrow shows, is the end too.
  await page.evaluate(() => window.scrollBy({top:-30, behavior:'instant'}));
  assert.ok(await jump.isHidden());
  await field.fill('From the end zone'); await press(send);
  await sent('From the end zone').waitFor({state:'attached'});
  await atEnd();

  // Several files are one Send: each row lands by where the reader was when they chose it.
  const txt = name => ({name, mimeType:'text/plain', buffer:Buffer.from(name)});
  await page.locator('#file').setInputFiles([txt('end-one.txt'), txt('end-two.txt'), txt('end-three.txt')]);
  await atEnd();
  await press(send);
  await page.locator('#messages').getByText('end-three.txt').first().waitFor({state:'attached'});
  await page.locator('#attachment-queue').waitFor({state:'hidden'});
  await atEnd();
  await readUpFromEnd(page, cdp, touch, jump);
  await page.locator('#file').setInputFiles([txt('away-one.txt'), txt('away-two.txt'), txt('away-three.txt')]);
  kept = await place();
  await unreadableReceipt('**/api/v1/messages/file');
  await press(send);
  await page.locator('#messages').getByText('away-three.txt').first().waitFor({state:'attached'});
  await page.locator('#attachment-queue').waitFor({state:'hidden'});
  await kept('A file queue sent from older messages');

  // The reader's own travel while the Send is in flight counts; the place sampled at Send does not outlive it.
  await press(jump); await atEnd();
  await field.fill('Left the end while sending');
  await held('**/api/v1/messages/text', async () => {
    await readUpFromEnd(page, cdp, touch, jump);
    kept = await place();
  });
  await sent('Left the end while sending').waitFor({state:'attached'});
  await kept('A reader who left the end during the send');

  await field.fill('Returned to the end while sending');
  await held('**/api/v1/messages/text', async () => { await press(jump); await atEnd(); });
  await sent('Returned to the end while sending').waitFor({state:'attached'});
  await atEnd();
  assert.deepEqual(errors, []);
});
