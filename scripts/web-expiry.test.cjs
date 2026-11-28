// Expiring messages and timeline auto-cleanup against the packaged server (FERRY_BIN).
// node --test scripts/web-expiry.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {clickMessageAction, clickChatAction, openChatView} = require('../internal/webui/test-actions.cjs');

const HOUR = 3600, DAY = 86400, WEEK = 7 * DAY;
const timer = p => p.getByRole('button', {name: 'Message expiry', exact: true});
const expiryMenu = p => p.getByRole('menu', {name: 'Message expiry'});
const article = (p, text, root = '#messages') => p.locator(`${root} article.message`).filter({hasText: text});
const txt = (name, body = name) => ({name, mimeType: 'text/plain', buffer: Buffer.from(body)});
async function screenshot(p, filename) {
  if (process.env.FERRY_SCREENSHOTS) await p.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}
async function api(p, pathname, method = 'GET', body) {
  return p.evaluate(async ({pathname, method, body}) => {
    const r = await fetch(pathname, {method, redirect: 'error', headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`,
      'Content-Type': 'application/json'}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: r.status, json: await r.json()};
  }, {pathname, method, body});
}
// Every Ferry API request the page makes, in order.
function record(p) {
  const calls = [];
  p.on('request', r => {
    const u = new URL(r.url());
    if (!u.pathname.startsWith('/api/v1/')) return;
    calls.push({method: r.method(), path: u.pathname, query: u.search, headers: r.headers(), body: r.postData()});
  });
  return calls;
}
async function choose(p, name) {
  await timer(p).click();
  await expiryMenu(p).waitFor();
  await expiryMenu(p).getByRole(name.endsWith('…') && name !== 'Custom…' ? 'menuitem' : 'menuitemradio', {name, exact: true}).click();
  await expiryMenu(p).waitFor({state: 'hidden'});
}
const shown = p => p.locator('#expiry-value').innerText();

test('composer timer: menu, Custom and Change default dialogs, wire fields and reset rules', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions: {reducedMotion: 'reduce', locale: 'en-US'}});
  const calls = record(page);
  // Right after "+", before the message field.
  assert.ok(await page.locator('#attachment-picker + #expiry-picker > #expiry-button').count());
  const [plus, clock, field] = await Promise.all(['#attach', '#expiry-button', '#text'].map(s => page.locator(s).boundingBox()));
  assert.ok(plus.x + plus.width <= clock.x && clock.x + clock.width <= field.x && Math.abs((plus.y + plus.height / 2) - (clock.y + clock.height / 2)) <= 1);
  assert.equal(await shown(page), '');
  assert.equal(await timer(page).getAttribute('aria-haspopup'), 'menu');

  await timer(page).click(); const menu = expiryMenu(page); await menu.waitFor();
  assert.equal(await page.locator('.expiry-menu-title').innerText(), 'Message expiry');
  assert.deepEqual(await menu.locator('[role^="menuitem"], hr').evaluateAll(es => es.map(e => e.tagName === 'HR' ? '—' : `${e.textContent}|${e.getAttribute('aria-checked')}`)),
    ["Don't expire|true", '5 minutes|false', '1 hour|false', '1 day|false', '1 week|false', 'Custom…|false', '—', 'Change default…|null']);
  assert.equal(await page.locator('#expiry-note').innerText(), "Applies to your next send. Default: Don't expire.");
  assert.ok(await menu.getByRole('menuitemradio', {name: "Don't expire"}).evaluate(e => e === document.activeElement));
  const box = await menu.boundingBox(), vp = page.viewportSize();
  assert.ok(box.x >= 0 && box.x + box.width <= vp.width && box.y + box.height <= clock.y, 'Menu opens above the composer, on screen');
  await screenshot(page, 'expiry-menu.png');
  await page.keyboard.press('Escape'); await menu.waitFor({state: 'hidden'});
  assert.ok(await timer(page).evaluate(e => e === document.activeElement));

  // A text send carries expires_in; success returns the choice to the default.
  await choose(page, '1 hour');
  assert.equal(await shown(page), '1h'); assert.equal(await timer(page).getAttribute('title'), 'Message expiry: 1 hour');
  assert.ok(await timer(page).evaluate(e => e.classList.contains('is-set')));
  const acked = page.waitForResponse(r => r.url().endsWith('/api/v1/messages/text') && r.request().method() === 'POST');
  await sendText(page, 'expiring hello');
  const ack = await (await acked).json();
  assert.deepEqual(JSON.parse(calls.findLast(c => c.path === '/api/v1/messages/text').body), {text: 'expiring hello', expires_in: HOUR});
  assert.equal((Date.parse(ack.expires_at) - Date.parse(ack.created_at)) / 1000 >= HOUR - 1, true);
  assert.ok((Date.parse(ack.expires_at) - Date.parse(ack.created_at)) / 1000 <= HOUR + 1);
  assert.equal(await shown(page), '', 'Back to the default after a confirmed send');
  // The badge: timer icon and time left beside the time, with the exact local expiry.
  const badge = article(page, 'expiring hello').locator('.message-head > time + .expiry-badge');
  await badge.waitFor();
  assert.match(await badge.locator('.expiry-left').innerText(), /^(59m|1h)$/);
  const title = await page.evaluate(at => `Expires at ${new Intl.DateTimeFormat([], {dateStyle: 'medium', timeStyle: 'short'}).format(Date.parse(at))}`, ack.expires_at);
  assert.equal(await badge.getAttribute('title'), title);
  assert.equal(await badge.locator('.sr-only').innerText(), title);
  assert.equal(await badge.locator('svg.expiry-icon').count(), 1);
  await sendText(page, 'plain hello');
  assert.deepEqual(JSON.parse(calls.findLast(c => c.path === '/api/v1/messages/text').body), {text: 'plain hello'});
  assert.equal(await article(page, 'plain hello').locator('.expiry-badge').count(), 0);
  await article(peer, 'expiring hello').locator('.expiry-badge').waitFor(); // Every device shows it.

  // A failed send keeps the choice; the retry carries it.
  await choose(page, '5 minutes');
  await page.route('**/api/v1/messages/text', route => route.fulfill({status: 503, json: {error: {code: 'unavailable', message: 'Simulated outage'}}}), {times: 1});
  await page.locator('#text').fill('retry me'); await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Simulated outage'}).waitFor();
  assert.equal(await shown(page), '5m');
  await page.locator('#send').click();
  await article(page, 'retry me').locator('.expiry-badge').waitFor();
  assert.deepEqual(calls.filter(c => c.path === '/api/v1/messages/text').slice(-2).map(c => JSON.parse(c.body)), [{text: 'retry me', expires_in: 300}, {text: 'retry me', expires_in: 300}]);
  assert.equal(await shown(page), '');

  // Custom…: whole numbers from 1 minute to 365 days; Cancel changes nothing.
  await choose(page, 'Custom…');
  const custom = page.getByRole('dialog', {name: 'Custom expiry'}), amount = custom.getByLabel('Number', {exact: true}), unit = custom.getByLabel('Unit', {exact: true});
  await custom.waitFor();
  assert.deepEqual(await unit.locator('option').allInnerTexts(), ['Minutes', 'Hours', 'Days']);
  const set = custom.getByRole('button', {name: 'Set', exact: true});
  for (const [value, u] of [['0', 'minutes'], ['366', 'days'], ['1.5', 'hours'], ['-2', 'minutes']]) {
    await unit.selectOption(u); await amount.fill(value);
    assert.equal(await custom.locator('.duration-error').innerText(), 'Choose between 1 minute and 365 days.', value);
    assert.ok(await set.isDisabled());
  }
  await amount.fill('365'); await unit.selectOption('days'); assert.ok(await set.isEnabled());
  assert.equal(await custom.locator('.duration-error').innerText(), '');
  await amount.fill('90'); await unit.selectOption('minutes'); await set.click();
  await custom.waitFor({state: 'hidden'});
  assert.equal(await shown(page), '90m'); assert.equal(await timer(page).getAttribute('title'), 'Message expiry: 90 minutes');
  await timer(page).click();
  assert.equal(await expiryMenu(page).getByRole('menuitemradio', {name: 'Custom…'}).getAttribute('aria-checked'), 'true');
  await expiryMenu(page).getByRole('menuitemradio', {name: 'Custom…'}).click(); await custom.waitFor();
  assert.deepEqual([await amount.inputValue(), await unit.inputValue()], ['90', 'minutes'], 'Prefilled with the current choice');
  await amount.fill('2'); await unit.selectOption('hours');
  await custom.getByRole('button', {name: 'Cancel', exact: true}).click(); await custom.waitFor({state: 'hidden'});
  assert.equal(await shown(page), '90m');

  // Change default…: saved in this browser; the current choice keeps the user's pick.
  await choose(page, 'Change default…');
  const defaults = page.getByRole('dialog', {name: 'Default message expiry'}); await defaults.waitFor();
  assert.deepEqual(await defaults.getByRole('radio').evaluateAll(es => es.map(e => `${e.parentElement.textContent}|${e.checked}`)),
    ["Don't expire|true", '5 minutes|false', '1 hour|false', '1 day|false', '1 week|false', 'Custom…|false']);
  assert.ok(await defaults.locator('.duration-custom').isHidden());
  await defaults.getByRole('radio', {name: 'Custom…'}).check();
  await defaults.getByLabel('Number', {exact: true}).fill('400'); await defaults.getByLabel('Unit', {exact: true}).selectOption('days');
  assert.ok(await defaults.getByRole('button', {name: 'Save', exact: true}).isDisabled());
  await defaults.getByRole('radio', {name: '1 day'}).check();
  await defaults.getByRole('button', {name: 'Save', exact: true}).click(); await defaults.waitFor({state: 'hidden'});
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.default-expiry')), String(DAY));
  assert.equal(await shown(page), '90m');
  await timer(page).click();
  assert.equal(await page.locator('#expiry-note').innerText(), 'Applies to your next send. Default: 1 day.');
  await page.keyboard.press('Escape');

  // Files: every file of one send carries the same header; the whole queue resets the choice.
  await page.locator('#file').setInputFiles([txt('one.txt'), txt('two.txt')]);
  await page.locator('#send').click();
  await page.locator('#messages details.file-batch .batch-meta .expiry-badge').waitFor();
  const uploads = calls.filter(c => c.path === '/api/v1/messages/file');
  assert.deepEqual(uploads.map(c => c.headers['x-ferry-expires-in']), ['5400', '5400']);
  assert.ok(uploads[0].headers['x-ferry-batch-id'] && uploads[0].headers['x-ferry-batch-id'] === uploads[1].headers['x-ferry-batch-id']);
  assert.equal(await shown(page), '1d', 'Back to the new default');
  assert.equal(await page.locator('#messages details.file-batch .message-head > .expiry-badge').evaluateAll(es => es.filter(e => e.checkVisibility()).length), 0,
    'Members share the header badge');
  await screenshot(page, 'expiry-badges.png');

  // A failed file keeps the choice and the tail keeps the expiry of the send it belongs to.
  await choose(page, '1 week');
  let posts = 0;
  await page.route('**/api/v1/messages/file', route => ++posts === 2 ?
    route.fulfill({status: 503, json: {error: {code: 'unavailable', message: 'Simulated outage'}}}) : route.continue());
  await page.locator('#file').setInputFiles([txt('three.txt'), txt('four.txt')]);
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Sent 1 of 2'}).waitFor();
  assert.equal(await shown(page), '1w');
  await choose(page, "Don't expire");
  await page.locator('#send').click();
  await article(page, 'four.txt').waitFor();
  assert.deepEqual(calls.filter(c => c.path === '/api/v1/messages/file').slice(-3).map(c => c.headers['x-ferry-expires-in']), [String(WEEK), String(WEEK), String(WEEK)]);
  assert.equal(await shown(page), '1d');
  await page.unroute('**/api/v1/messages/file');

  // Selection mode hides the timer; a reload keeps the stored default, not the pick.
  await clickChatAction(page, '#select-messages');
  assert.ok(await page.locator('#expiry-picker').isHidden());
  await page.locator('#cancel-selection').click();
  assert.ok(await timer(page).isVisible());
  await choose(page, '5 minutes');
  await page.reload(); await page.locator('#composer').waitFor(); await article(page, 'retry me').waitFor();
  assert.equal(await shown(page), '1d');
  // Another timeline is another document: it starts at the default.
  await choose(page, '5 minutes');
  const {json: room} = await api(page, '/api/v1/timelines', 'POST', {name: 'Expiry room'});
  await page.goto(`${new URL(page.url()).origin}/?timeline=${room.id}`); await page.locator('#composer').waitFor();
  assert.equal(await shown(page), '1d');
  // A disconnect resets it too.
  await choose(page, '1 hour');
  await page.route('**/api/v1/timelines/*/messages?**', route => route.fulfill({status: 401, json: {}}), {times: 1});
  await page.getByText('This device is no longer connected.').waitFor();
  await page.getByRole('button', {name: 'Enter Ferry'}).click(); await page.locator('#composer').waitFor();
  assert.equal(await shown(page), '1d');
  assert.deepEqual(errors, []);
});

test('expiry badge in Search, Favorites and filter results; one shared minute ticker repaints every badge', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions: {reducedMotion: 'reduce', locale: 'en-US'}});
  // Count the app's intervals and keep the 60 s one callable.
  await page.context().addInitScript(() => {
    const set = window.setInterval; window.__intervals = [];
    window.setInterval = (fn, ms, ...args) => { window.__intervals.push(ms); if (ms === 60000) window.__tick = fn; return set(fn, ms, ...args); };
  });
  await page.reload(); await page.locator('#composer').waitFor();
  await choose(page, '1 day'); await sendText(page, 'needle expiring');
  await choose(page, '1 day');
  await page.locator('#file').setInputFiles([txt('needle.txt')]); await page.locator('#send').click();
  await article(page, 'needle.txt').locator('.expiry-badge').waitFor();
  await clickMessageAction(article(page, 'needle expiring'), 'Add to favorites');

  await openChatView(page, 'search');
  await page.locator('#search-query').fill('needle'); await page.locator('#search-submit').click();
  for (const text of ['needle expiring', 'needle.txt']) assert.match(await article(page, text, '#search-results').locator('.expiry-left').innerText(), /^(23h|1d)$/);
  await page.locator('#search-page .back-to-chat').click();
  await openChatView(page, 'favorites');
  await article(page, 'needle expiring', '#favorites-results').locator('.expiry-badge').waitFor();
  await page.locator('#favorites-page .back-to-chat').click();
  { await page.locator('#timeline-filter').click(); await page.locator('#timeline-filter-menu [data-value="document"]').click(); await page.keyboard.press('Escape'); }
  const filtered = article(page, 'needle.txt', '#timeline-filter-results').locator('.expiry-badge'), left = filtered.locator('.expiry-left');
  await filtered.waitFor();
  assert.match(await filtered.getAttribute('title'), /^Expires at /);

  // Advance the clock 23 h 30 min 10 s: the one ticker repaints the filter result and the hidden chat rows alike.
  assert.equal((await page.evaluate(() => window.__intervals)).filter(ms => ms === 60000).length, 1);
  const advance = ms => page.evaluate(ms => { const now = Date.now; Date.now = () => now() + ms; window.__tick(); }, ms);
  await advance(84610000);
  assert.equal(await left.innerText(), '29m');
  const chat = await page.locator('#messages .expiry-left').evaluateAll(es => es.map(e => e.textContent));
  assert.deepEqual(chat, ['29m', '29m']);
  await advance(1800000);
  assert.equal(await left.innerText(), '<1m', 'Past due stays until the server recalls it');
  assert.equal((await page.evaluate(() => window.__intervals)).filter(ms => ms === 60000).length, 1);

  // At 320px the set timer keeps its duration as a corner badge and the field stays usable.
  { await page.locator('#timeline-filter').click(); await page.locator('#timeline-filter-menu [data-value=""]').click(); await page.keyboard.press('Escape'); }
  await choose(page, '1 week');
  await page.setViewportSize({width: 320, height: 640});
  await page.locator('#sidebar-toggle[aria-expanded="false"]').waitFor();
  const row = await page.evaluate(() => ['#attach', '#expiry-button', '#text', '#voice-record', '#send'].map(s => document.querySelector(s).getBoundingClientRect().toJSON()));
  for (let i = 1; i < row.length; i++) assert.ok(row[i - 1].right <= row[i].left + 0.5 && row[i].right <= 320, `control ${i} overlaps or overflows`);
  assert.ok(row[1].width <= 42 && row[2].width >= 40, JSON.stringify(row.map(r => r.width)));
  assert.equal(await shown(page), '1w');
  await screenshot(page, 'expiry-320.png');
  assert.deepEqual(errors, []);
});

test('auto-cleanup: preview, destructive confirmation, PUT bound to the value read, 409 and the chat bar indicator', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions: {reducedMotion: 'reduce', locale: 'en-US'}});
  const calls = record(page), cleanupCalls = () => calls.filter(c => c.path === '/api/v1/timelines/default/retention');
  await sendText(page, 'first message');
  const more = page.locator('#chat-more'), dialog = page.getByRole('dialog', {name: 'Auto-cleanup'});
  const status = dialog.locator('#auto-cleanup-status'), indicator = page.locator('#chat-auto-cleanup');
  const save = dialog.getByRole('button', {name: 'Save', exact: true}), cancel = dialog.getByRole('button', {name: 'Cancel', exact: true});
  await more.click();
  assert.deepEqual(await page.locator('#chat-more-menu [role="menuitem"]:not([hidden])').evaluateAll(es => es.map(e => [e.id, e.textContent, !!e.querySelector('svg.action-icon')])),
    [['select-messages', 'Select messages', true], ['auto-cleanup', 'Auto-cleanup', true], ['clear-history', 'Clear history', true]]);
  assert.ok(await indicator.isHidden());
  await page.locator('#auto-cleanup').click(); await dialog.waitFor();
  assert.equal(await dialog.locator('#auto-cleanup-info').innerText(), 'Automatically delete messages in “Default” after they reach this age. Applies to all devices.');
  await dialog.getByRole('radio', {name: 'Off', exact: true}).waitFor();
  assert.deepEqual(await dialog.getByRole('radio').evaluateAll(es => es.map(e => `${e.parentElement.textContent}|${e.checked}`)),
    ['Off|true', '5 minutes|false', '1 hour|false', '1 day|false', '1 week|false', 'Custom…|false']);
  assert.deepEqual(cleanupCalls().map(c => [c.method, c.query]), [['GET', '']]);
  await cancel.click(); await dialog.waitFor({state: 'hidden'});
  assert.ok(await more.evaluate(e => e === document.activeElement));

  // Turning it on: preview first, then the destructive step in the same dialog.
  await clickChatAction(page, '#auto-cleanup'); await dialog.getByRole('radio', {name: '1 day'}).check();
  await save.click();
  const turnOn = dialog.getByRole('button', {name: 'Turn on auto-cleanup', exact: true}); await turnOn.waitFor();
  assert.equal(await dialog.locator('#auto-cleanup-info').innerText(),
    'Messages in “Default” older than 1 day will be deleted from all devices, including favorites and tagged messages. No messages are older yet.');
  assert.ok(await turnOn.evaluate(e => e.classList.contains('revoke')));
  assert.ok(await save.isHidden()); assert.ok(await dialog.getByRole('radio').first().isHidden());
  assert.deepEqual(cleanupCalls().map(c => [c.method, c.query]).slice(-1), [['GET', `?seconds=${DAY}`]]);
  await screenshot(page, 'auto-cleanup-confirm.png');
  await cancel.click(); // Back to the choices; nothing was sent.
  assert.ok(await dialog.getByRole('radio', {name: '1 day'}).isChecked());
  assert.equal(cleanupCalls().filter(c => c.method === 'PUT').length, 0);
  await save.click(); await turnOn.click(); await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(JSON.parse(cleanupCalls().at(-1).body), {seconds: DAY, expected_seconds: 0});
  assert.equal((await api(page, '/api/v1/timelines/default/retention')).json.retention_seconds, DAY);
  // The indicator sits right after the filter and opens the same dialog.
  await indicator.waitFor();
  assert.equal(await indicator.innerText(), '1d');
  assert.equal(await indicator.getAttribute('title'), 'Auto-cleanup: messages are deleted after 1 day');
  assert.equal(await indicator.getAttribute('aria-label'), 'Auto-cleanup: messages are deleted after 1 day');
  const [filter, flag, star] = await Promise.all(['.timeline-filter-control', '#chat-auto-cleanup', '#chat-favorites'].map(s => page.locator(s).boundingBox()));
  assert.ok(filter.x + filter.width <= flag.x && flag.x - (filter.x + filter.width) <= 12 && flag.x + flag.width < star.x);
  await more.click();
  assert.equal(await page.locator('#auto-cleanup').innerText(), 'Auto-cleanup: 1d');
  await page.keyboard.press('Escape');
  await screenshot(page, 'auto-cleanup-indicator.png');
  await peer.reload(); await peer.locator('#chat-auto-cleanup').filter({hasText: '1d'}).waitFor(); // Applies to all devices.

  // Lengthening needs no preview or confirmation.
  await indicator.click(); await dialog.getByRole('radio', {name: '1 day'}).waitFor();
  assert.ok(await dialog.getByRole('radio', {name: '1 day'}).isChecked());
  const before = cleanupCalls().length;
  await dialog.getByRole('radio', {name: '1 week'}).check(); await save.click(); await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(cleanupCalls().slice(before).map(c => [c.method, c.query, c.body && JSON.parse(c.body)]), [['PUT', '', {seconds: WEEK, expected_seconds: DAY}]]);
  await indicator.filter({hasText: '1w'}).waitFor();

  // Shortening asks first, with the count of messages already older.
  await page.route('**/api/v1/timelines/default/retention?seconds=300', async route => {
    const real = await route.fetch(); const json = await real.json();
    assert.equal(json.retention_seconds, WEEK);
    return route.fulfill({response: real, json: {...json, affected: 2}});
  }, {times: 1});
  await indicator.click(); await dialog.getByRole('radio', {name: '5 minutes'}).check(); await save.click();
  const change = dialog.getByRole('button', {name: 'Change auto-cleanup', exact: true}); await change.waitFor();
  assert.equal(await dialog.locator('#auto-cleanup-info').innerText(),
    'Messages in “Default” older than 5 minutes will be deleted from all devices, including favorites and tagged messages. 2 messages are already older and will be deleted within a few seconds.');
  await cancel.click(); await cancel.click(); await dialog.waitFor({state: 'hidden'});
  assert.equal((await api(page, '/api/v1/timelines/default/retention')).json.retention_seconds, WEEK);

  // Changed on another device while open: 409, reload, never an automatic retry.
  await indicator.click(); await dialog.getByRole('radio', {name: '1 week'}).waitFor();
  assert.equal((await api(peer, '/api/v1/timelines/default/retention', 'PUT', {seconds: HOUR, expected_seconds: WEEK})).status, 200);
  const puts = cleanupCalls().filter(c => c.method === 'PUT').length;
  await dialog.getByRole('radio', {name: 'Off', exact: true}).check(); await save.click();
  await status.filter({hasText: 'Auto-cleanup was changed on another device. Review the current setting.'}).waitFor();
  await dialog.getByRole('radio', {name: '1 hour'}).waitFor();
  assert.ok(await dialog.getByRole('radio', {name: '1 hour'}).isChecked());
  assert.equal(cleanupCalls().filter(c => c.method === 'PUT').length, puts + 1);
  assert.equal(JSON.parse(cleanupCalls().filter(c => c.method === 'PUT').at(-1).body).expected_seconds, WEEK);
  await indicator.filter({hasText: '1h'}).waitFor();
  await dialog.getByRole('radio', {name: 'Off', exact: true}).check(); await save.click(); await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(JSON.parse(cleanupCalls().at(-1).body), {seconds: 0, expected_seconds: HOUR});
  await indicator.waitFor({state: 'hidden'});
  await more.click(); assert.equal(await page.locator('#auto-cleanup').innerText(), 'Auto-cleanup'); await page.keyboard.press('Escape');

  // Custom… in the same list.
  await clickChatAction(page, '#auto-cleanup'); await dialog.getByRole('radio', {name: 'Custom…'}).check();
  await dialog.getByLabel('Number', {exact: true}).fill('0');
  assert.equal(await dialog.locator('.duration-error').innerText(), 'Choose between 1 minute and 365 days.');
  assert.ok(await save.isDisabled());
  await dialog.getByLabel('Number', {exact: true}).fill('2'); await dialog.getByLabel('Unit', {exact: true}).selectOption('hours');
  await save.click(); await turnOn.click(); await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(JSON.parse(cleanupCalls().at(-1).body), {seconds: 2 * HOUR, expected_seconds: 0});
  await indicator.filter({hasText: '2h'}).waitFor();
  // Selection mode keeps only its own controls in the bar.
  await clickChatAction(page, '#select-messages'); assert.ok(await indicator.isHidden());
  await page.locator('#cancel-selection').click(); await indicator.waitFor();
  assert.deepEqual(errors, []);
});

test('the managed Agent timeline hides the composer timer but keeps Auto-cleanup', async t => {
  const {page, errors} = await startFixture(t, null, null, {enrollOperator: true, contextOptions: {reducedMotion: 'reduce'}});
  assert.ok(await timer(page).isVisible());
  // An empty ordinary timeline explains sending and offers to connect a device; Agent explains the connector instead.
  const guide = () => page.evaluate(() => [document.querySelector('#welcome-text').textContent, document.querySelector('#welcome-connect').hidden]);
  assert.deepEqual(await guide(), ['Paste text or a link, or choose or drop files here. Then press Send.', false]);
  await page.locator('#settings-button').click();
  await page.getByLabel('AI compatibility', {exact: true}).check();
  await page.locator('#ai-open').click();
  await page.waitForURL(/\?timeline=[0-9a-f]{32}$/); await page.locator('#composer').waitFor();
  await page.locator('#conversation.interactive-chat').waitFor();
  await page.locator('#welcome-guide').waitFor();
  assert.deepEqual(await guide(), ['Write to your AI connector, or type / for its commands. Then press Send.', true]);
  assert.ok(await page.locator('#welcome-connect').isHidden());
  assert.ok(await page.locator('#expiry-picker').isHidden());
  assert.equal(await page.locator('#expiry-button').count(), 1);
  assert.equal(await timer(page).count(), 0);
  await page.locator('#chat-more').click(); await page.locator('#auto-cleanup').waitFor();
  assert.equal(await page.locator('#auto-cleanup').innerText(), 'Auto-cleanup');
  assert.deepEqual(errors, []);
});
