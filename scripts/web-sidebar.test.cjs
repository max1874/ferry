// Run: go build -o /tmp/ferry-test ./cmd/ferry && FERRY_BIN=/tmp/ferry-test node --test --test-concurrency=1 scripts/web-sidebar.test.cjs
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

const NOTICE = 'Your data stays on this Ferry server.';
const { decideConfirmation } = require('../internal/webui/confirmation-test.cjs');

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
  async function open(context) {
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(url);
    await page.locator('#composer').waitFor();
    return page;
  }
  async function join(contextOptions = {}) {
    const context = await browser.newContext({viewport: {width: 1280, height: 840}, ...contextOptions});
    return open(context);
  }
  return { join, open, errors };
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

// The toggle names the action it performs and states whether the sidebar is expanded.
// `width` is the expected sidebar width, or null for the narrow overlay.
async function sidebarState(page, expanded, width = expanded ? 257 : 56) {
  const name = expanded ? 'Collapse sidebar' : 'Expand sidebar';
  const button = page.getByRole('button', {name, exact: true, expanded});
  await button.waitFor();
  assert.equal(await button.getAttribute('id'), 'sidebar-toggle');
  await page.waitForFunction(width => {
    const w = document.querySelector('#sidebar').getBoundingClientRect().width;
    return width === null ? w > 56 && w < innerWidth : w === width;
  }, width, {timeout: 5000});
  const rail = page.locator('#sidebar');
  // Destinations keep their names in both layouts; only the labels are visually hidden.
  for (const label of ['Timeline', 'Devices', 'Settings']) assert.ok(await rail.getByRole('button', {name: label, exact: true}).isVisible());
  assert.equal(await rail.locator('.sidebar-brand').isVisible(), expanded, 'The toggle takes the brand row in the rail');
  assert.equal(await rail.getByText('Ferry Server', {exact: true}).isVisible(), expanded);
  const toggle = await button.boundingBox(), timeline = await rail.locator('#timeline-button').boundingBox();
  assert.ok(toggle.y + toggle.height <= timeline.y, 'The toggle sits above the destinations');
}

async function contentLeft(page) {
  return page.evaluate(() => ({
    conversation: document.querySelector('#conversation').getBoundingClientRect().left,
    composer: document.querySelector('#composer-shell').getBoundingClientRect().left,
  }));
}

async function visibleNotice(page) {
  const note = page.getByRole('tooltip');
  await note.waitFor();
  assert.equal(await note.getAttribute('id'), 'server-notice');
  assert.equal(await note.innerText(), NOTICE);
  assert.ok((await page.locator('#server-info').getAttribute('aria-describedby')).split(/\s+/).includes('server-notice'));
  assert.ok(await note.evaluate(el => {
    const b = el.getBoundingClientRect();
    return b.left >= 0 && b.right <= innerWidth && b.top >= 0 && b.bottom <= innerHeight &&
      el.contains(document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2));
  }), 'The notice must be readable, not clipped by the rail or covered');
}

test('desktop sidebar collapses to an icon rail, is remembered, and the narrow overlay leaves that choice alone', async t => {
  const {join, open, errors} = await startFixture(t);
  const page = await join();
  const toggle = page.locator('#sidebar-toggle'), shade = page.locator('#sidebar-shade');
  async function desktop(expanded) {
    await sidebarState(page, expanded);
    assert.deepEqual(await contentLeft(page), expanded ? {conversation: 257, composer: 257} : {conversation: 56, composer: 56});
    assert.ok(!await shade.isVisible());
  }
  await desktop(true);
  await page.locator('#text').fill('Unsent draft');
  await toggle.press('Enter'); await desktop(false);
  assert.equal(await page.locator('#text').inputValue(), 'Unsent draft');
  assert.ok(await toggle.evaluate(el => el === document.activeElement), 'Focus stays on the toggle');
  // The current view survives the change, and Devices also starts after the rail.
  await page.getByRole('button', {name: 'Devices', exact: true}).click();
  await page.locator('#devices-page').waitFor();
  await toggle.click(); await sidebarState(page, true);
  assert.equal((await page.locator('#devices-page').boundingBox()).x, 257);
  await toggle.click(); await sidebarState(page, false);
  assert.equal((await page.locator('#devices-page').boundingBox()).x, 56);
  await page.getByRole('button', {name: 'Timeline', exact: true}).click();
  await page.reload(); await page.locator('#composer').waitFor(); await desktop(false);
  // Another tab of the same browser follows the saved choice.
  const other = await open(page.context());
  await sidebarState(other, false);
  await page.locator('#sidebar-toggle').click(); await desktop(true);
  await sidebarState(other, true);
  await page.locator('#sidebar-toggle').click(); await desktop(false);
  await sidebarState(other, false);
  // A temporary narrow overlay must not replace the saved desktop choice.
  await page.setViewportSize({width: 640, height: 812}); await sidebarState(page, false);
  await toggle.click(); await sidebarState(page, true, null);
  assert.deepEqual(await contentLeft(page), {conversation: 56, composer: 56}, 'The overlay covers the chat, it does not push it');
  assert.ok(await shade.isVisible());
  await page.setViewportSize({width: 641, height: 812}); await desktop(false);
  await toggle.click(); await desktop(true);
  await page.reload(); await page.locator('#composer').waitFor(); await desktop(true);
  assert.deepEqual(errors, []);
});

test('the privacy notice moves from the composer to Local and its compact icon', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  const info = page.locator('#server-info'), local = info.getByText('Local', {exact: true});
  const label = page.getByText('Ferry Server', {exact: true}), note = page.locator('#server-notice');
  const status = page.locator('#status');
  await local.waitFor();
  // Nothing covers the page at rest, and the empty timeline has no notice card under the composer.
  assert.ok(!await note.isVisible());
  assert.equal(await status.innerText(), '');
  assert.ok(!await status.isVisible());
  assert.ok(!(await page.locator('#conversation').innerText()).includes(NOTICE));
  await label.hover({position: {x: 5, y: 5}}); assert.ok(!await note.isVisible(), 'The notice belongs to Local, not the server name');
  await local.hover(); await visibleNotice(page);
  assert.ok((await note.boundingBox()).y + (await note.boundingBox()).height <= (await label.boundingBox()).y,
    'The notice opens above the server footer without covering its name');
  await page.locator('#sidebar-toggle').hover(); await note.waitFor({state: 'hidden'});
  await local.hover(); await visibleNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state: 'hidden'});
  // A click keeps it open after the pointer leaves; a second click or a press elsewhere closes it.
  await info.click(); await visibleNotice(page);
  await page.mouse.move(700, 400); await visibleNotice(page);
  await info.click(); await note.waitFor({state: 'hidden'});
  await info.click(); await visibleNotice(page);
  await page.mouse.click(700, 400); await note.waitFor({state: 'hidden'});
  // Keyboard focus shows it, and Escape closes it without leaving Local.
  await page.locator('#settings-button').focus(); await page.keyboard.press('Tab');
  assert.ok(await info.evaluate(el => el === document.activeElement && el.matches(':focus-visible')));
  await visibleNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state: 'hidden'});
  assert.ok(await info.evaluate(el => el === document.activeElement));
  await page.keyboard.press('Shift+Tab'); assert.ok(!await note.isVisible());
  // The rail shows the server icon instead of Local, with the same notice.
  await page.locator('#sidebar-toggle').click(); await sidebarState(page, false);
  assert.ok((await local.boundingBox()).width <= 1, 'Local stays only as the accessible name');
  assert.deepEqual((await info.getAttribute('aria-describedby')).split(/\s+/).sort(), ['server-notice', 'storage-details']);
  await info.locator('img:visible').hover(); await visibleNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state: 'hidden'});
  // The line under the composer still reports what is happening, such as a failed send.
  await page.route('**/api/v1/messages/text', route => route.fulfill({
    status: 500, contentType: 'application/json',
    body: JSON.stringify({error: {code: 'internal_error', message: 'Could not save the message.'}}),
  }));
  await page.locator('#text').fill('Will fail');
  await page.locator('#send').click();
  await status.filter({hasText: 'Could not save the message.'}).waitFor();
  assert.ok(await status.isVisible());
  assert.ok(await status.evaluate(el => el.classList.contains('error')));
  assert.deepEqual(errors, []);
});

test('the narrow overlay covers the timeline without moving it, the draft or the selection', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join({viewport: {width: 640, height: 650}, hasTouch: true, isMobile: true});
  const toggle = page.locator('#sidebar-toggle'), shade = page.locator('#sidebar-shade');
  await sidebarState(page, false); // A fresh load at the inclusive breakpoint.
  await page.setViewportSize({width: 320, height: 650}); await sidebarState(page, false);
  await page.locator('#server-info img:visible').tap(); await visibleNotice(page);
  await page.locator('#messages').tap({position: {x: 10, y: 10}, force: true});
  await page.locator('#server-notice').waitFor({state: 'hidden'});

  await seed(page, 40);
  await page.locator('#messages article.message').filter({hasText: 'Note 40'}).waitFor();
  await page.locator('#text').fill('Unsent crossing');
  await page.locator('#chat-more').tap();
  await page.locator('#chat-more-menu').getByRole('menuitem', {name: 'Select messages', exact: true}).tap();
  const checked = page.locator('#messages article.message').filter({hasText: 'Note 39'}).locator('.recall-choice');
  await checked.check();
  await page.evaluate(() => window.scrollTo({top: 240, behavior: 'instant'}));
  const position = () => page.locator('#conversation').evaluate(el => {
    const {left, width} = el.getBoundingClientRect(); return {left, width, y: scrollY};
  });
  const initial = await position();
  assert.equal(initial.y, 240);
  async function drawer(expanded) {
    await sidebarState(page, expanded, expanded ? null : 56);
    assert.equal(await shade.isVisible(), expanded);
    assert.deepEqual(await position(), initial, 'The overlay must not push or scroll the timeline');
    assert.equal(await page.locator('#text').inputValue(), 'Unsent crossing');
    assert.ok(await checked.isChecked());
    assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  }
  await toggle.tap(); await drawer(true);
  assert.ok((await page.locator('#sidebar').boundingBox()).width <= 320 - 32, 'Part of the page stays visible beside the overlay');
  await toggle.tap(); await drawer(false);
  await toggle.tap(); await drawer(true);
  await page.keyboard.press('Escape'); await drawer(false);
  assert.ok(await toggle.evaluate(el => el === document.activeElement), 'Escape returns focus to the toggle');
  await toggle.tap(); await drawer(true);
  const shadeBox = await shade.boundingBox(); // The center of the full-width shade is behind the overlay at 320px.
  await shade.tap({position: {x: shadeBox.width - 3, y: shadeBox.height / 2}}); await drawer(false);
  // Tabbing back to the page closes it too: it is a disclosure, not a focus trap.
  await toggle.tap(); await drawer(true);
  await page.locator('#text').focus(); await drawer(false);
  // Choosing a destination closes it and opens that destination.
  await toggle.tap(); await drawer(true);
  await page.locator('#device-button').tap();
  await page.locator('#devices-page').waitFor();
  await sidebarState(page, false); assert.ok(!await shade.isVisible());
  await page.locator('#timeline-button').tap();
  assert.equal(await page.locator('#text').inputValue(), 'Unsent crossing');
  assert.deepEqual(errors, []);
});

test('the 320px rail has no horizontal overflow and short screens keep every sidebar control reachable', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  for (const [height, expanded] of [[650, false], [650, true], [250, false], [250, true]]) {
    await page.setViewportSize({width: 320, height});
    await page.waitForFunction(h => innerWidth === 320 && innerHeight === h, height);
    await sidebarState(page, false);
    if (expanded) await page.locator('#sidebar-toggle').click();
    await sidebarState(page, expanded, expanded ? null : 56);
    const overflow = await page.evaluate(() => {
      const rail = document.querySelector('#sidebar'), rr = rail.getBoundingClientRect();
      const bad = [];
      function check(el, left, right, measureScroll = true) {
        const b = el.getBoundingClientRect();
        if (b.width <= 0 || b.left < left - 0.5 || b.right > right + 0.5 || (measureScroll && el.scrollWidth > el.clientWidth))
          bad.push({element: el.id || el.className || el.tagName, left: b.left, right: b.right, scroll: el.scrollWidth, client: el.clientWidth});
      }
      for (const el of document.querySelectorAll('html, body, #conversation, #composer-shell')) check(el, 0, document.documentElement.clientWidth);
      // The viewport alone can pass with overflow-x hidden; the rail's own scrollers must not pan or clip.
      for (const el of rail.querySelectorAll('.sidebar-top, .sidebar-nav, .sidebar-server')) check(el, rr.left, rr.right);
      for (const el of rail.querySelectorAll('button:not([hidden]), .sidebar-nav svg')) {
        if (el.getClientRects().length) check(el, rr.left, rr.right, false);
      }
      return bad;
    });
    assert.deepEqual(overflow, [], `${expanded ? 'overlay' : 'rail'} overflow at 320×${height}`);
    if (height !== 250) {
      if (expanded) await page.keyboard.press('Escape');
      continue;
    }
    // Every control is reachable by Tab, in visual order, and is not covered once focused.
    const destinations = await page.locator('#sidebar .sidebar-nav button:visible').evaluateAll(buttons => buttons.map(button => button.id));
    assert.deepEqual(destinations.filter(id => ['timeline-button', 'device-button', 'settings-button'].includes(id)),
      ['timeline-button', 'device-button', 'settings-button'], 'Core destinations keep their visual order');
    await page.locator('#sidebar-toggle').focus();
    // The timeline controls sit between the toggle and the destinations when shown:
    // the picker and Manage in the open rail, the switcher in the collapsed one.
    const timeline = await page.locator('#timeline-chooser > select:enabled:visible, #timeline-chooser > button:enabled:visible, #timeline-switcher:visible')
      .evaluateAll(controls => controls.map(control => control.id));
    for (const id of ['sidebar-toggle', ...timeline, ...destinations, 'server-info']) {
      if (id !== 'sidebar-toggle') await page.keyboard.press('Tab');
      assert.equal(await page.evaluate(() => document.activeElement.id), id, `Tab should reach ${id}`);
      await page.waitForFunction(id => {
        const el = document.activeElement, b = el.getBoundingClientRect();
        return el.id === id && el.contains(document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2));
      }, id, {timeout: 3000});
    }
    await visibleNotice(page);
    await page.keyboard.press('Escape'); await page.locator('#server-notice').waitFor({state: 'hidden'});
    if (expanded) { await page.keyboard.press('Escape'); await sidebarState(page, false); }
  }
  assert.deepEqual(errors, []);
});

test('Settings changes shared access only after Save or confirmed removal, while preserving the draft', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  await page.locator('#text').fill('Keep this draft');
  await page.locator('#settings-button').click();
  const status = page.locator('#access-settings-status');
  await status.filter({hasText: 'New devices can join without a password.'}).waitFor();
  assert.ok(await page.locator('#save-access').isDisabled(), 'Blank Save must never remove the password');
  await page.locator('#settings-password').fill('shared-test-password');
  await page.locator('#save-access').click();
  await status.filter({hasText: 'Password enabled for new devices.'}).waitFor();
  const requiresPassword = () => page.evaluate(async () => (await (await fetch('/api/v1/access')).json()).password_required);
  assert.equal(await requiresPassword(), true);
  assert.equal(await page.locator('#settings-password').inputValue(), '');
  let decision = decideConfirmation(page, false);
  await page.locator('#remove-access').click();
  await decision;
  assert.equal(await requiresPassword(), true, 'Cancel leaves server access unchanged');
  assert.ok(await page.locator('#remove-access').evaluate(el => el === document.activeElement));
  decision = decideConfirmation(page);
  await page.locator('#remove-access').click();
  await decision;
  await status.filter({hasText: 'Password removed;'}).waitFor();
  assert.equal(await requiresPassword(), false);
  await page.setViewportSize({width: 320, height: 650});
  assert.ok(await page.locator('#shared-access-settings').evaluate(el => el.scrollWidth <= el.clientWidth));
  await page.locator('#timeline-button').click();
  assert.equal(await page.locator('#text').inputValue(), 'Keep this draft');
  assert.deepEqual(errors, []);
});

test('a lost Settings write response requires a fresh read and is never replayed', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  await page.locator('#settings-button').click();
  const status = page.locator('#access-settings-status');
  await status.filter({hasText: 'New devices can join without a password.'}).waitFor();
  let writes = 0;
  await page.route('**/api/v1/settings/access', async route => {
    if (route.request().method() !== 'PUT') return route.continue();
    writes++;
    assert.ok((await route.fetch()).ok(), 'The server applies the write before its response is lost');
    await route.abort('failed');
  });
  await page.locator('#settings-password').fill('saved-without-a-response');
  await page.locator('#save-access').click();
  await status.filter({hasText: 'Read the current setting before trying again.'}).waitFor();
  assert.ok(await page.locator('#save-access').isDisabled());
  assert.ok(await page.locator('#remove-access').isDisabled());
  await page.locator('#retry-access').click();
  await status.filter({hasText: 'Password is enabled for new devices.'}).waitFor();
  assert.equal(writes, 1);
  assert.ok(await page.locator('#remove-access').isEnabled());
  await page.locator('#timeline-button').click();
  await page.locator('#settings-button').click();
  await status.filter({hasText: 'Password is enabled for new devices.'}).waitFor();
  assert.equal(await page.locator('#settings-password').inputValue(), '', 'Leaving Settings clears the secret draft');
  assert.equal(writes, 1);
  assert.deepEqual(errors, []);
});

test('the local lock works over HTTP, survives reopening, and keeps its password off the server', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join(), apiRequests = [], workers = [];
  const first = 'local-opening-\u00e9', replacement = 'changed-opening-\u00e9';
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/')) apiRequests.push(request.postData() || '');
    if (new URL(request.url()).pathname === '/lock-worker.js') workers.push(request.url());
  });
  // Loopback HTTP is treated as secure by browsers; force the LAN HTTP path.
  await page.addInitScript(() => Object.defineProperty(crypto, 'subtle', {value: undefined}));
  await page.reload(); await page.locator('#composer').waitFor();
  const token = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  await page.locator('#settings-button').click();
  const status = page.locator('#lock-status'), field = page.locator('#lock-new');
  assert.equal(await page.locator('#lock-settings input[type=password]:visible').count(), 1);
  await field.fill(first); await page.locator('#lock-save').click();
  await status.filter({hasText: 'Local password saved.'}).waitFor();
  assert.ok(workers.length, 'LAN HTTP derives the verifier in the worker');
  assert.ok(!(await page.evaluate(() => localStorage.getItem('ferry.local-lock.v1'))).includes(first));

  await page.reload(); await page.locator('#local-gate').waitFor();
  assert.ok(await page.locator('#app-shell').evaluate(el => el.hidden && el.inert));
  const lockedRequests = apiRequests.length;
  await delay(1700); // More than one poll interval, with the shell still locked.
  assert.equal(apiRequests.length, lockedRequests);
  async function unlock(password, success) {
    await page.locator('#unlock-password').fill(password);
    await page.locator('#unlock-form button').click();
    await (success ? page.locator('#app-shell') : page.locator('#unlock-error').filter({hasText: 'Could not unlock'})).waitFor();
  }
  await unlock('wrong', false);
  assert.ok(!await page.locator('#app-shell').isVisible());
  await unlock(first, true); await page.locator('#composer').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry_device_token')), token);
  await page.locator('#settings-button').click();
  await field.fill(replacement); await page.locator('#lock-save').click();
  assert.equal(await page.locator('#lock-label').innerText(), 'Current local password');
  assert.equal(await field.inputValue(), '', 'The single field switches from replacement to proof');
  await field.fill('wrong'); await page.locator('#lock-save').click();
  await status.filter({hasText: 'Could not change the lock.'}).waitFor();
  await field.fill(first); await page.locator('#lock-save').click();
  await status.filter({hasText: 'Local password saved.'}).waitFor();
  await page.reload(); await page.locator('#local-gate').waitFor();
  await unlock(first, false); await unlock(replacement, true);
  await page.locator('#composer').waitFor();
  await page.locator('#settings-button').click();
  await page.locator('#settings-page').waitFor();
  await page.locator('#lock-disable').click();
  await field.fill(replacement); await page.locator('#lock-save').click();
  await status.filter({hasText: 'Local app lock removed.'}).waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.local-lock.v1')), null);
  await page.reload(); await page.locator('#composer').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry_device_token')), token);
  assert.ok(!apiRequests.some(body => body.includes(first) || body.includes(replacement)));
  assert.deepEqual(errors, []);
});

test('tab switches retain sends and pagehide guards stale responses before the next unlock', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join(), password = 'background-opening';
  async function background(hidden) {
    await page.evaluate(hidden => {
      Object.defineProperty(document, 'hidden', {value: hidden, configurable: true});
      document.dispatchEvent(new Event('visibilitychange'));
    }, hidden);
  }
  async function transition(type) {
    await page.evaluate(type => window.dispatchEvent(new PageTransitionEvent(type, {persisted: true})), type);
  }
  let sessions = 0;
  page.on('request', request => { if (new URL(request.url()).pathname === '/api/v1/session') sessions++; });
  await page.locator('#text').fill('Keep this draft without a local password');
  await background(true);
  assert.ok(await page.locator('#app-shell').evaluate(el => !el.hidden && !el.inert));
  await background(false);
  assert.equal(await page.locator('#text').inputValue(), 'Keep this draft without a local password');
  assert.equal(sessions, 0, 'Hiding without a password must not reset the server session');
  await page.locator('#settings-button').click();
  await page.locator('#lock-new').fill(password); await page.locator('#lock-save').click();
  await page.locator('#lock-status').filter({hasText: 'Local password saved.'}).waitFor();
  await page.locator('#timeline-button').click();
  const token = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  // Hold responses even after their signal aborts, including after a new
  // session starts. PNG previews read the bounded original file bytes; HEIC
  // may use /preview. A cancellation alone is not sufficient to guard the UI.
  await page.evaluate(() => {
    window.held = [];
    window.realFetch = window.fetch.bind(window);
    window.holdRequests = true;
    window.fetch = (url, options = {}) => {
      const pathname = new URL(url, location.href).pathname;
      if (window.holdRequests && (pathname === '/api/v1/messages' || pathname === '/api/v1/messages/file' ||
          pathname.startsWith('/api/v1/files/') || pathname === '/api/v1/session')) {
        return new Promise(resolve => {
          const entry = {pathname, signal: options.signal, settled: false};
          entry.resolve = response => { entry.settled = true; resolve(response); };
          window.held.push(entry);
        });
      }
      return window.realFetch(url, options);
    };
    // A file upload reports progress through XMLHttpRequest: hold it the same way,
    // answering with load when resolved and recording the abort the app requests.
    const RealRequest = window.XMLHttpRequest;
    window.XMLHttpRequest = class extends RealRequest {
      open(method, url) { this.heldURL = new URL(url, location.href); return super.open(method, url); }
      send(body) {
        if (!window.holdRequests || this.heldURL.pathname !== '/api/v1/messages/file') return super.send(body);
        const request = this, entry = {pathname: this.heldURL.pathname, signal: {aborted: false}, settled: false};
        entry.resolve = async response => {
          if (entry.settled) return; // a second resolve is a no-op, as for a held fetch
          entry.settled = true;
          if (entry.signal.aborted) return;
          const text = await response.text();
          for (const [name, value] of [['status', response.status], ['responseURL', request.heldURL.href], ['responseText', text]]) {
            Object.defineProperty(request, name, {value});
          }
          request.getAllResponseHeaders = () => [...response.headers].map(([name, value]) => name + ': ' + value).join('\r\n');
          request.dispatchEvent(new ProgressEvent('load'));
        };
        this.abort = () => { entry.signal.aborted = true; request.dispatchEvent(new ProgressEvent('abort')); };
        window.held.push(entry);
      }
    };
  });
  await page.waitForFunction(() => window.held.some(value => value.pathname === '/api/v1/messages'));
  await page.evaluate(() => window.held.find(value => value.pathname === '/api/v1/messages').resolve(Response.json({
    messages: [{id: 'a'.repeat(32), sequence: 1, kind: 'file', sender_name: 'Other device', sender_kind: 'browser',
      created_at: new Date().toISOString(), file: {name: 'photo.png', size: 1, media_type: 'image/png', download_url: '/api/v1/files/' + 'a'.repeat(32)}}],
    next_cursor: 1, retracted_ids: [], next_retraction_cursor: 0,
    edited_messages: [], next_edit_cursor: 0, favorite_changes: [], next_favorite_cursor: 0,
    has_more: false, next_before: 0,
  })));
  await page.waitForFunction(() => window.held.some(value => value.pathname.startsWith('/api/v1/files/')));
  await page.waitForFunction(() => window.held.filter(value => value.pathname === '/api/v1/messages').length >= 2);
  await page.locator('#file').setInputFiles([
    {name: 'first.txt', mimeType: 'text/plain', buffer: Buffer.from('Continue this batch')},
    {name: 'unsent.txt', mimeType: 'text/plain', buffer: Buffer.from('Retain this queue')},
  ]);
  await page.locator('#send').click();
  await page.waitForFunction(() => window.held.some(value => value.pathname === '/api/v1/messages/file'));
  await background(true);
  assert.ok(await page.locator('#app-shell').evaluate(el => !el.hidden && !el.inert));
  assert.ok(await page.evaluate(() => !window.held.find(value => value.pathname === '/api/v1/messages/file').signal.aborted));
  const count = await page.evaluate(() => window.held.length);
  await delay(1700);
  assert.equal(await page.evaluate(() => window.held.length), count, 'Polling stays suspended while hidden');
  await page.evaluate(() => window.held.find(value => value.pathname === '/api/v1/messages/file').resolve(Response.json({id: 'first-upload'})));
  await page.waitForFunction(() => window.held.filter(value => value.pathname === '/api/v1/messages/file').length === 2);
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 1, 'The batch advances while the tab is hidden');
  await background(false);
  assert.ok(await page.locator('#local-gate').evaluate(el => el.hidden));
  assert.equal(sessions, 0, 'Returning to an unlocked tab must not reset the server session');

  await transition('pagehide');
  assert.ok(await page.locator('#app-shell').evaluate(el => el.hidden && el.inert));
  // Completed page requests release their owner links. Only requests still
  // pending at pagehide must be aborted; late responses remain guarded below.
  const pending = await page.evaluate(() => window.held.filter(value => !value.settled)
    .map(value => ({pathname: value.pathname, aborted: value.signal.aborted})));
  assert.ok(pending.some(value => value.pathname === '/api/v1/messages'));
  assert.ok(pending.some(value => value.pathname.startsWith('/api/v1/files/')));
  assert.ok(pending.some(value => value.pathname === '/api/v1/messages/file'));
  assert.ok(pending.every(value => value.aborted), JSON.stringify(pending));
  await page.evaluate(() => {
    for (const value of window.held) value.resolve(Response.json({
      id: 'late-upload', messages: [{id: 'late-text', sequence: 2, kind: 'text', text: 'Must not repaint', sender_name: 'Other device', created_at: new Date().toISOString()}],
      next_cursor: 2, retracted_ids: [], next_retraction_cursor: 0,
      edited_messages: [], next_edit_cursor: 0, favorite_changes: [], next_favorite_cursor: 0,
      has_more: false, next_before: 0,
    }));
  });
  assert.equal(await page.locator('#messages article').count(), 0);
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 1, 'An unconfirmed send stays queued');
  await transition('pageshow'); await page.locator('#local-gate').waitFor();
  async function unlock() {
    await page.locator('#unlock-password').fill(password); await page.locator('#unlock-form button').click();
    // The held Session response keeps every child view hidden, so the shell
    // has no layout box yet. Verify the local gate separately; the composer
    // must become visible only after the current Session is released below.
    await page.waitForFunction(() => {
      const shell = document.querySelector('#app-shell');
      return document.querySelector('#local-gate').hidden && !shell.hidden && !shell.inert;
    });
    assert.ok(!await page.locator('#composer').isVisible(), 'The composer waits for the current server session');
  }
  await unlock();
  await page.waitForFunction(() => window.held.filter(value => value.pathname === '/api/v1/session').length === 1);
  await transition('pagehide'); await transition('pageshow'); await page.locator('#local-gate').waitFor();
  await unlock();
  await page.waitForFunction(() => window.held.filter(value => value.pathname === '/api/v1/session').length === 2);
  await page.evaluate(async () => {
    const [old, current] = window.held.filter(value => value.pathname === '/api/v1/session');
    if (!old.signal.aborted || current.signal.aborted) throw new Error('Session cancellation did not follow the gate');
    old.resolve(Response.json({device: {id: 'stale-device', name: 'Stale'}, max_file_bytes: 1}));
    window.holdRequests = false;
    current.resolve(await window.realFetch('/api/v1/session', {headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}}));
  });
  await page.locator('#composer').waitFor();
  assert.equal(await page.locator('#messages article').count(), 0, 'Neither stale feed nor fake upload is rendered');
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 1);
  await page.locator('#status').filter({hasText: 'Check the timeline before sending'}).waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry_device_token')), token);
  assert.deepEqual(errors, []);
});

test('local profiles autosave the latest edit, survive sync failures and expand their saved photo', async t => {
  const {join, errors} = await startFixture(t);
  const page = await join();
  // A browser with no local profile must not erase a profile already on its device.
  const id = await page.evaluate(async () => {
    const headers = {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`};
    const {device} = await (await fetch('/api/v1/session', {headers})).json();
    const response = await fetch(`/api/v1/devices/${device.id}/name`, {
      method: 'PUT', headers: {...headers, 'Content-Type': 'application/json'}, body: JSON.stringify({name: 'Existing profile'}),
    });
    if (!response.ok) throw new Error('Could not seed the existing profile');
    return device.id;
  });
  let removals = 0;
  page.on('request', request => { if (request.method() === 'DELETE' && request.url().endsWith(`/devices/${id}/name`)) removals++; });
  await page.reload();
  await page.locator('#sidebar-name').filter({hasText: 'Existing profile'}).waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.profile-name')), null);
  assert.equal(removals, 0);
  await page.locator('#profile-button').click();
  const name = page.locator('#profile-name');
  assert.equal(await name.inputValue(), 'Existing profile');
  assert.equal(await page.locator('#save-profile-name').count(), 0);

  const nameRoute = `**/api/v1/devices/${id}/name`;
  let release;
  const held = new Promise(resolve => { release = resolve; });
  let captured = false;
  await page.route(nameRoute, async route => {
    if (route.request().method() !== 'PUT' || captured) return route.continue();
    captured = true;
    const response = await route.fetch();
    await held;
    await route.fulfill({response});
  });
  const nameSaved = value => page.waitForResponse(response => response.url().endsWith(`/devices/${id}/name`) &&
    response.request().method() === 'PUT' && response.request().postDataJSON().name === value && response.ok());
  try {
    const earlierSent = page.waitForRequest(request => request.url().endsWith(`/devices/${id}/name`) && request.method() === 'PUT');
    await name.fill('Earlier draft');
    await earlierSent;
    const latestSaved = nameSaved('Latest name');
    await name.fill('Latest name');
    assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.profile-name')), '"Latest name"');
    assert.equal(await page.locator('#sidebar-name').innerText(), 'Latest name');
    assert.equal(await name.isEnabled(), true, 'The local name remains editable while an earlier server reply is delayed');
    release();
    await latestSaved;
    assert.equal(await name.inputValue(), 'Latest name', 'The older receipt must not replace a newer local edit');
  } finally { release(); }
  await page.unroute(nameRoute);

  await page.route(nameRoute, route => route.request().method() === 'PUT' ? route.fulfill({
    status: 500, contentType: 'application/json', body: JSON.stringify({error: {code: 'test_failure', message: 'Profile sync unavailable'}}),
  }) : route.continue());
  await name.fill('Kept locally');
  await page.locator('#profile-status').filter({hasText: 'Profile sync unavailable'}).waitFor();
  assert.equal(await name.inputValue(), 'Kept locally');
  assert.equal(await page.locator('#sidebar-name').innerText(), 'Kept locally');
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.profile-name')), '"Kept locally"');
  await page.unroute(nameRoute);
  const retried = nameSaved('Kept locally');
  await page.locator('#retry-profile').click();
  await retried;

  // The normal crop produces the local raster; sharing it does not change the
  // picture inspected by the user, and Close restores the preview button's focus.
  const png = await page.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = 256; canvas.height = 192;
    const drawing = canvas.getContext('2d'); drawing.fillStyle = '#236fbb'; drawing.fillRect(0, 0, 256, 192);
    return canvas.toDataURL('image/png').split(',')[1];
  });
  await page.locator('#profile-photo').setInputFiles({name: 'profile.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64')});
  await page.locator('#photo-editor').waitFor();
  const photoSaved = page.waitForResponse(response => response.url().endsWith(`/devices/${id}/photo`) && response.request().method() === 'PUT' && response.ok());
  await page.locator('#crop-save').click();
  await photoSaved;
  await page.locator('#photo-editor').waitFor({state: 'hidden'});
  const photo = await page.evaluate(() => JSON.parse(localStorage.getItem('ferry.web.v1.profile-photo')));
  assert.ok(photo.startsWith('data:image/png;base64,'));
  assert.equal(await page.locator('#sidebar-photo').getAttribute('src'), photo);
  await page.locator('#expand-profile-photo').click();
  const viewer = page.locator('.profile-viewer');
  await viewer.waitFor();
  assert.equal(await viewer.locator('img').getAttribute('src'), photo);
  const close = viewer.getByRole('button', {name: 'Close profile photo', exact: true});
  assert.equal(await close.innerText(), 'Close');
  await close.click();
  await viewer.waitFor({state: 'detached'});
  assert.ok(await page.locator('#expand-profile-photo').evaluate(element => element === document.activeElement));

  await page.reload();
  await page.locator('#sidebar-name').filter({hasText: 'Kept locally'}).waitFor();
  assert.equal(await page.locator('#sidebar-photo').getAttribute('src'), photo);
  await page.locator('#profile-button').click();
  assert.equal(await name.inputValue(), 'Kept locally');
  assert.equal(await page.locator('#profile-preview').getAttribute('src'), photo);
  assert.deepEqual(errors, []);
});
