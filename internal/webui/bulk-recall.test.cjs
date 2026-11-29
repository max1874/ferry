// Browser-side failure/race tests. No server build, stored credentials or live Ferry data.
// node --test internal/webui/bulk-recall.test.cjs (uses the same driver options as the Web journey tests)
const { test } = require('node:test');
const { decideConfirmation } = require('./confirmation-test.cjs');
const { clickChatAction, openChatView} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const message = id => ({ id, is_current_device: id === 'b', edit_sequence: id === 'a' ? 1 : 0, kind: 'text', text: `Text ${id}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z' });
const row = (page, id) => page.locator(`article[data-message-id="${id}"]`);

async function fixture(t, onDelete, {width = 1280, height = 840, touch = false, ids = ['a','b','c']} = {}) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage({viewport: {width, height}, hasTouch: touch, isMobile: touch});
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => assert.deepEqual(errors, []));
  const feed = { messages: ids.map(message), retracted_ids: [], next_cursor: 3 };
  const requests = [];
  await page.route('http://localhost/**', async route => {
    const req = route.request();
    const name = new URL(req.url()).pathname;
    if (name === '/api/v1/access') return route.fulfill({json: { password_required: false }});
    if (name === '/api/v1/access/join') return route.fulfill({json: { token: 'test', device: { id: '1', name: 'PC' } }});
    if (name === '/api/v1/messages') return route.fulfill({json: feed});
    if (req.method() === 'DELETE' && name.startsWith('/api/v1/messages/')) {
      const id = name.split('/').pop();
      requests.push(id);
      assert.equal(req.headers().authorization, 'Bearer test');
      return route.fulfill(await onDelete(id, feed));
    }
    if (!name.includes('/api/')) return route.fulfill({path: path.join(__dirname, 'assets', name === '/' ? 'index.html' : name)});
    return route.fulfill({status: 404, body: 'Unexpected request'});
  });
  await page.goto('http://localhost/');
  await row(page, ids.at(-1)).waitFor();
  return { page, feed, requests };
}

test('right-click and keyboard offer only individual actions; dismissal and view changes restore a clean timeline', async t => {
  const {page, requests} = await fixture(t);
  const a = row(page,'a'), actions = a.getByRole('group', {name:'Message actions'});
  const targets = page.locator('#messages .context-target');
  const body = a.locator('.message-body'), before = await body.boundingBox();
  assert.equal(await actions.isVisible(), false);
  await a.locator('.message-text').click({button:'right'});
  await actions.waitFor();
  assert.deepEqual(await actions.getByRole('button').evaluateAll(buttons => buttons.map(b => b.getAttribute('aria-label'))), ['Copy','Delete']);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await page.keyboard.press('ArrowDown');
  assert.equal(await actions.locator(':focus').getAttribute('aria-label'), 'Delete');
  assert.equal(await targets.getAttribute('data-message-id'), 'a');
  assert.equal(await body.evaluate(el => getComputedStyle(el).outlineStyle), 'solid');
  assert.deepEqual(await body.boundingBox(), before);
  await page.keyboard.press('Escape');
  assert.equal(await actions.isVisible(), false);
  assert.equal(await a.evaluate(el => el === document.activeElement), true);
  assert.equal(await targets.count(), 0);
  await page.keyboard.press('Enter');
  await actions.waitFor();
  assert.equal(await targets.getAttribute('data-message-id'), 'a');
  await openChatView(page, 'search');
  assert.equal(await targets.count(), 0);
  await page.locator('#timeline-button').click();
  assert.equal(await actions.isVisible(), false);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await a.press('Shift+F10');
  await actions.waitFor();
  await row(page,'b').locator('.message-text').click();
  assert.equal(await actions.isVisible(), false);
  assert.equal(await targets.count(), 0);
  assert.deepEqual(requests, []);
});

test('peer recall and session reset dismiss a popup instead of retargeting its actions', async t => {
  const {page, feed, requests} = await fixture(t);
  const menu = page.getByRole('group', {name:'Message actions'});
  await row(page,'b').press('Enter'); await menu.waitFor();
  feed.retracted_ids = ['b'];
  await row(page,'b').waitFor({state:'detached'});
  assert.equal(await menu.count(), 0);
  await row(page,'a').press('Enter'); await menu.waitFor();
  await page.route('**/api/v1/messages?**', route => route.fulfill({status:401, json:{}}), {times:1});
  await page.getByText('This device is no longer connected.').waitFor();
  await page.getByRole('button', {name:'Enter Ferry'}).click();
  await row(page,'a').waitFor();
  assert.equal(await menu.count(), 0);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(requests, []);
});

for (const width of [1280, 320]) test(`bulk mode adds the checkbox on the sender's side without moving the bubbles at ${width}px`, async t => {
  const {page, requests} = await fixture(t, undefined, {width});
  // Rows and bubbles stay put; only the metadata line gives way to the checkbox while selecting.
  const geometry = () => page.locator('#recall-toolbar, article.message, .message-body').evaluateAll(nodes =>
    nodes.map(el => el.getBoundingClientRect().toJSON()));
  const before = await geometry();
  // Outside selection no slot is kept for the checkbox: the metadata line ends where its row's content ends.
  const flush = () => page.locator('.message-head').evaluateAll(heads => heads.every(head => {
    const style = getComputedStyle(head), box = head.getBoundingClientRect();
    const first = head.querySelector(':scope > :not(.recall-choice)').getBoundingClientRect(), last = Array.from(head.children).filter(el => !el.matches('.recall-choice') && el.getClientRects().length).at(-1).getBoundingClientRect();
    return head.closest('.is-current-device') ? Math.abs(last.right - (box.right - parseFloat(style.paddingRight))) < 1 : Math.abs(first.left - (box.left + parseFloat(style.paddingLeft))) < 1;
  }));
  assert.ok(await flush(), 'metadata uses the checkbox space');
  const cancel = page.locator('#cancel-selection'), select = () => clickChatAction(page, '#select-messages'), del = page.locator('#recall-selected');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await select();
  assert.equal(await del.isDisabled(), true);
  assert.equal(await page.getByRole('checkbox', {checked:false}).count(), 3);
  assert.deepEqual(await geometry(), before);
  assert.ok(await page.locator('.recall-choice').evaluateAll(choices => choices.every(el => {
    const head = el.parentElement, box = el.getBoundingClientRect();
    const icon = head.querySelector('.message-source-icon').getBoundingClientRect(), time = head.querySelector('time').getBoundingClientRect();
    if (el.closest('.is-current-device')) return el === head.lastElementChild && box.left >= time.right && box.right <= innerWidth;
    const edited = head.querySelector('.edited-by:not([hidden])')?.getBoundingClientRect();
    return el === head.firstElementChild && box.left >= 0 && box.right <= icon.left &&
      (!edited || icon.right <= edited.left && edited.right <= time.left);
  })));
  await cancel.click(); // Dismissible at zero, not just after marking a row.
  assert.deepEqual(await geometry(), before);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await select();
  await row(page,'a').getByRole('checkbox').check();
  await row(page,'a').locator('.message-text').click({button:'right'});
  await row(page,'b').press('Shift+F10');
  assert.equal(await page.getByRole('group', {name:'Message actions'}).count(), 0);
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  assert.deepEqual(await page.locator('#recall-toolbar').getByRole('button').evaluateAll(es => es.map(e => e.id)), ['cancel-selection','recall-selected']);
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(requests, []);
});

test('More options lists only available items, hides when none is, and opens and closes by touch', async t => {
  const {page, feed} = await fixture(t, undefined, {width: 320, height: 640, touch: true});
  const bar = page.getByRole('group', {name: 'Timeline controls'}), more = bar.getByRole('button', {name: 'More options', exact: true});
  const menu = page.getByRole('menu', {name: 'More options'}), focused = loc => loc.evaluate(el => el === document.activeElement);
  const barButtons = () => bar.getByRole('button').evaluateAll(es => es.map(e => e.id));
  assert.deepEqual(await barButtons(), ['timeline-filter', 'chat-favorites', 'chat-search', 'chat-more']);
  await more.tap(); await menu.waitFor();
  // This server has no shared timelines to clear, so only Select messages is offered.
  assert.deepEqual(await menu.getByRole('menuitem').evaluateAll(es => es.map(e => e.id)), ['select-messages']);
  assert.ok(await focused(page.locator('#select-messages')));
  const filter = await page.locator('.timeline-filter-control').boundingBox(), favorites = await page.locator('#chat-favorites').boundingBox();
  assert.ok(favorites.x - (filter.x + filter.width) > 24);
  await page.touchscreen.tap(filter.x + filter.width + 12, filter.y + filter.height / 2); // Empty bar space, outside the menu.
  await menu.waitFor({state: 'hidden'});
  assert.equal(await more.getAttribute('aria-expanded'), 'false'); assert.ok(await focused(more));
  await more.tap(); await menu.getByRole('menuitem', {name: 'Select messages'}).tap(); await menu.waitFor({state: 'hidden'});
  // Selection mode keeps only its own controls in the bar.
  assert.deepEqual(await barButtons(), ['cancel-selection', 'recall-selected']);
  assert.ok(await focused(page.locator('#cancel-selection')));
  await page.getByRole('button', {name: 'Cancel'}).tap();
  assert.deepEqual(await barButtons(), ['timeline-filter', 'chat-favorites', 'chat-search', 'chat-more']); assert.ok(await focused(more));
  // A peer recalls everything while the menu is open: with nothing to select or clear, it closes and is not offered.
  await more.tap(); await menu.waitFor();
  feed.messages = []; feed.retracted_ids = ['a', 'b', 'c'];
  await row(page, 'c').waitFor({state: 'detached'}); await more.waitFor({state: 'hidden'});
  assert.ok(await page.locator('#chat-more-menu').isHidden()); assert.equal(await page.locator('#chat-more').getAttribute('aria-expanded'), 'false');
  assert.deepEqual(await barButtons(), ['timeline-filter', 'chat-favorites', 'chat-search']);
});

test('a touch hold opens individual actions without activating them on release; dragging scrolls instead', async t => {
  const ids = Array.from({length:40}, (_,i) => String(i));
  const {page, feed, requests} = await fixture(t, undefined, {width:390, height:720, touch:true, ids});
  feed.messages = [];
  const text = row(page,'28').locator('.message-text');
  await text.evaluate(el => { window.scrollTo({top:0, behavior:'instant'}); el.scrollIntoView({block:'center', behavior:'instant'}); });
  const {x,y,width,height} = await text.boundingBox();
  const pt = {x:x+width/2, y:y+height/2};
  const cdp = await page.context().newCDPSession(page);
  const touch = (type, point) => cdp.send('Input.dispatchTouchEvent', {type, touchPoints:point ? [point] : []});
  await touch('touchStart', pt);
  const actions = row(page,'28').getByRole('group', {name:'Message actions'});
  await actions.waitFor(); await touch('touchEnd');
  const copy = actions.getByRole('button', {name:'Copy'}); await copy.waitFor();
  assert.equal(await page.locator('#messages .context-target').getAttribute('data-message-id'), '28');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await copy.tap(); await page.locator('#recall-result').filter({hasText:/Copied|Text selected/}).waitFor();
  assert.equal(await actions.isVisible(), false);
  assert.equal(await page.locator('#messages .context-target').count(), 0);
  const scroll = await page.evaluate(() => scrollY);
  await touch('touchStart', pt);
  for (const dy of [20,45,80]) await touch('touchMove', {...pt, y:pt.y-dy});
  await page.waitForFunction(old => scrollY > old, scroll);
  // Wait longer than a stationary hold with the finger still down.
  await page.waitForTimeout(650);
  await touch('touchEnd');
  assert.equal(await page.getByRole('group', {name:'Message actions'}).count(), 0);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(requests, []);
});

test('cancel sends nothing; partial failure retains just the failed selection for retry', async t => {
  let unblock;
  const pending = new Promise(resolve => { unblock = resolve; });
  let fail = true;
  const { page, feed, requests } = await fixture(t, async id => {
    await pending;
    if (id === 'a' && fail) return {status: 500, json: {error: {message: 'File is busy'}}};
    return {json: {retracted_id: id}};
  });
  const select = async () => {
    await page.getByRole('button', {name: 'More options'}).click();
    await page.getByRole('menu', {name: 'More options'}).getByRole('menuitem', {name: 'Select messages'}).click();
  };
  const recall = page.locator('#recall-selected');
  await select();
  await row(page, 'a').getByRole('checkbox').check();
  await page.getByRole('button', {name: 'Cancel'}).click();
  await select();
  assert.equal(await recall.isDisabled(), true);
  for (const id of ['a', 'b', 'c']) await row(page, id).getByText(`Text ${id}`).click();
  await Promise.all([decideConfirmation(page, false), recall.click()]);
  assert.equal(await page.getByRole('checkbox', {checked: true}).count(), 3);
  assert.deepEqual(requests, []);

  const [prompt] = await Promise.all([decideConfirmation(page), recall.click()]);
  assert.match(prompt, /3 selected messages from all devices/);
  assert.equal(await recall.isDisabled(), true);
  // While the first DELETE is pending a peer recalls c and sends d. Neither
  // event should transfer the confirmed selection to a different row.
  feed.retracted_ids = ['c'];
  feed.messages = [message('d')];
  await row(page, 'd').waitFor();
  assert.equal(await row(page, 'd').getByRole('checkbox').isDisabled(), true);
  unblock();
  await page.getByText('Recalled 2 of 3. 1 failed.').waitFor();
  assert.deepEqual(requests, ['a', 'b']);
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  await row(page, 'a').getByText('Recall failed: File is busy').waitFor();
  assert.equal(await row(page, 'b').count(), 0);
  assert.equal(await row(page, 'c').count(), 0);
  assert.equal(await row(page, 'd').getByRole('checkbox').isChecked(), false);

  fail = false;
  await Promise.all([decideConfirmation(page), recall.click()]);
  await page.getByText('Recalled 1 of 1.').waitFor();
  assert.deepEqual(requests, ['a', 'b', 'a']);
  assert.equal(await row(page, 'a').count(), 0);
  assert.equal(await row(page, 'd').count(), 1);
});

test('peer recall while the individual delete prompt is open cannot delete a different or vanished row', async t => {
  const {page, feed, requests} = await fixture(t, id => ({json:{retracted_id:id}}));
  const a = row(page, 'a');
  await a.press('Shift+F10'); await a.getByRole('button', {name:'Delete'}).click();
  const dialog = page.locator('#app-confirm-dialog'); await dialog.waitFor();
  assert.deepEqual(requests, []);
  feed.retracted_ids = ['a']; feed.messages = [message('d')];
  await a.waitFor({state:'detached'}); await row(page, 'd').waitFor();
  // A late activation must be harmless, including if the prompt was invalidated.
  await page.locator('#app-confirm-accept').evaluate(button => button.click());
  await dialog.waitFor({state:'hidden'});
  assert.deepEqual(requests, []); assert.equal(await row(page, 'd').count(), 1);
});

test('a revoked device stops the confirmed queue', async t => {
  const { page, requests } = await fixture(t, () => ({status: 401, json: {}}));
  await clickChatAction(page, '#select-messages');
  for (const id of ['a', 'b']) await row(page, id).getByRole('checkbox').check();
  await Promise.all([decideConfirmation(page), page.locator('#recall-selected').click()]);
  await page.getByText('This device is no longer connected.').waitFor();
  assert.deepEqual(requests, ['a']);
});
