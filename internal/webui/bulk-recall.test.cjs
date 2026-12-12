// Browser-side failure/race tests. No server build, stored credentials or live Ferry data.
// node --test internal/webui/bulk-recall.test.cjs (uses the same driver options as the Web journey tests)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { decideConfirmation } = require('./confirmation-test.cjs');
const { clickChatAction, openMessageActions } = require('./test-actions.cjs');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const message = id => ({ id, sequence: id.charCodeAt(0) - 96, is_current_device: id === 'b', kind: 'text', text: `Text ${id}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z' });
const row = (page, id) => page.locator(`article[data-message-id="${id}"]`);

async function fixture(t, onDelete, {width = 1280, onFavorite} = {}) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width, height: 840 } });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  const feed = { messages: ['a', 'b', 'c'].map(message), retracted_ids: [], next_cursor: 3 };
  if (onFavorite) Object.assign(feed, {favorite_changes: [], next_favorite_cursor: 0});
  const requests = [];
  const connection = {status: 200};
  await page.route('http://localhost/**', async route => {
    const req = route.request();
    const url = new URL(req.url()), name = url.pathname;
    if (name === '/api/v1/access') return route.fulfill({json: { password_required: false }});
    if (name === '/api/v1/access/join') return route.fulfill({json: { token: 'test', device: { id: '1', name: 'PC' } }});
    // Join is followed by a session read for the file limit before the timeline shows.
    if (name === '/api/v1/session') return route.fulfill({json: { device: { id: '1', name: 'PC' }, max_file_bytes: 1 << 20 }});
    if (name === '/api/v1/messages') {
      const favorite_changes = feed.favorite_changes?.filter(change => change.sequence > Number(url.searchParams.get('after_favorite')));
      return route.fulfill({status: connection.status, json: {...feed, favorite_changes}});
    }
    if (onFavorite && req.method() === 'PUT' && name.endsWith('/favorite')) {
      return route.fulfill(await onFavorite(name.split('/').at(-2), req.postDataJSON().favorite));
    }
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
  await row(page, 'c').waitFor();
  return { page, feed, requests, connection };
}

test('right-click and keyboard disclose individual actions; dismissal and view changes restore the message', async t => {
  const {page, requests} = await fixture(t);
  const article = row(page, 'a'), actions = article.getByRole('group', {name: 'Message actions'});
  const targets = page.locator('#messages .context-target');
  const body = article.locator('.message-body'), before = await body.boundingBox();
  assert.equal(await actions.isVisible(), false);
  assert.equal(await article.getByRole('button').count(), 0);
  await article.locator('.message-text').click({button: 'right'});
  await actions.waitFor();
  // This legacy server offers neither editing nor favorites.
  assert.deepEqual(await actions.getByRole('button').evaluateAll(buttons => buttons.map(button => button.getAttribute('aria-label'))), ['Copy', 'Select messages', 'Delete']);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.ok(await actions.getByRole('button', {name: 'Copy', exact: true}).evaluate(el => el === document.activeElement));
  await page.keyboard.press('ArrowDown');
  assert.ok(await actions.getByRole('button', {name: 'Select messages', exact: true}).evaluate(el => el === document.activeElement));
  await page.keyboard.press('ArrowDown');
  assert.ok(await actions.getByRole('button', {name: 'Delete', exact: true}).evaluate(el => el === document.activeElement));
  await page.keyboard.press('Home');
  assert.ok(await actions.getByRole('button', {name: 'Copy', exact: true}).evaluate(el => el === document.activeElement));
  await page.keyboard.press('End');
  assert.ok(await actions.getByRole('button', {name: 'Delete', exact: true}).evaluate(el => el === document.activeElement));
  assert.equal(await targets.getAttribute('data-message-id'), 'a');
  assert.deepEqual(await body.boundingBox(), before);

  await page.keyboard.press('Escape');
  assert.equal(await actions.isVisible(), false);
  assert.ok(await article.evaluate(el => el === document.activeElement));
  assert.equal(await targets.count(), 0);
  await page.keyboard.press('Enter');
  await actions.waitFor();
  await page.locator('#device-button').click();
  await page.locator('#devices-page').waitFor();
  assert.equal(await targets.count(), 0);
  await page.locator('#timeline-button').click();
  assert.equal(await actions.isVisible(), false);
  await openMessageActions(article);
  await row(page, 'b').locator('.message-text').click();
  assert.equal(await actions.isVisible(), false);
  assert.equal(await targets.count(), 0);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(requests, []);
});

for (const width of [1280, 320]) test(`selection adds the checkbox on the sender's side without moving the bubbles at ${width}px`, async t => {
  const {page, requests} = await fixture(t, undefined, {width});
  // Rows and bubbles stay put; only the metadata line gives way to the checkbox while selecting.
  const geometry = () => page.locator('#recall-toolbar, article.message, .message-body').evaluateAll(nodes =>
    nodes.map(el => el.getBoundingClientRect().toJSON()));
  const before = await geometry();
  // Outside selection no slot is kept for the checkbox: the metadata line ends where its row's content ends.
  const flush = () => page.locator('.message-head').evaluateAll(heads => heads.every(head => {
    const style = getComputedStyle(head), box = head.getBoundingClientRect();
    const shown = Array.from(head.children).filter(el => el.getClientRects().length);
    if (shown.some(el => el.matches('.recall-choice'))) return false;
    return head.closest('.is-current-device')
      ? Math.abs(shown.at(-1).getBoundingClientRect().right - (box.right - parseFloat(style.paddingRight))) < 1
      : Math.abs(shown[0].getBoundingClientRect().left - (box.left + parseFloat(style.paddingLeft))) < 1;
  }));
  assert.ok(await flush(), 'metadata uses the checkbox space');
  const select = () => clickChatAction(page, '#select-messages');
  const more = page.locator('#chat-more'), cancel = page.locator('#cancel-selection'), recall = page.locator('#recall-selected');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.equal(await row(page, 'a').getByRole('button', {name: 'Delete', exact: true}).count(), 0, 'Individual actions stay hidden until their context menu opens');
  await select();
  assert.equal(await recall.isDisabled(), true);
  assert.equal(await page.getByRole('checkbox', {checked: false}).count(), 3);
  assert.deepEqual(await geometry(), before);
  // Incoming rows lead with the checkbox; this device's rows end with it, after the time.
  assert.ok(await page.locator('.recall-choice').evaluateAll(choices => choices.every(el => {
    const head = el.parentElement, box = el.getBoundingClientRect();
    const icon = head.querySelector('.message-source-icon').getBoundingClientRect(), time = head.querySelector('time').getBoundingClientRect();
    if (el.closest('.is-current-device')) return el === head.lastElementChild && box.left >= time.right && box.right <= innerWidth;
    return el === head.firstElementChild && box.left >= 0 && box.right <= icon.left;
  })));
  // Selection keeps individual actions closed.
  assert.equal(await page.locator('.message-actions').first().isVisible(), false);
  assert.equal(await page.getByRole('button', {name: 'Copy'}).count(), 0);
  await cancel.click(); // Dismissible at zero, not just after marking a row.
  assert.deepEqual(await geometry(), before);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.ok(await more.evaluate(el => el === document.activeElement));
  assert.equal(await more.getAttribute('aria-expanded'), 'false');
  assert.equal(await page.locator('.message-actions').first().isVisible(), false);
  await select();
  await row(page, 'a').getByText('Text a').click();
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  assert.deepEqual(await page.locator('#recall-toolbar button:visible').evaluateAll(es => es.map(e => e.id)), ['cancel-selection', 'selection-actions', 'recall-selected']);
  assert.equal(await recall.innerText(), 'Delete');
  // A click on a row leaves focus on the page; Escape still leaves selection.
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(await geometry(), before);
  assert.deepEqual(requests, []);
});

test('Escape keeps the composer; a peer recalling the focused row moves focus to Cancel', async t => {
  const {page, feed, requests} = await fixture(t);
  await clickChatAction(page, '#select-messages');
  await page.locator('#text').focus();
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox').count(), 3, 'Escape in the composer does not cancel selection');
  const a = row(page, 'a').getByRole('checkbox');
  await a.focus();
  await page.keyboard.press('Space');
  assert.equal(await a.isChecked(), true);
  feed.retracted_ids = ['a'];
  await row(page, 'a').waitFor({state: 'detached'});
  assert.ok(await page.locator('#cancel-selection').evaluate(el => el === document.activeElement));
  assert.equal(await page.locator('#selection-count').innerText(), '0 selected');
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.ok(await page.locator('#chat-more').evaluate(el => el === document.activeElement));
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
  const select = () => clickChatAction(page, '#select-messages');
  const recall = page.locator('#recall-selected');
  await select();
  await row(page, 'a').getByRole('checkbox').check();
  await page.getByRole('button', {name: 'Cancel'}).click();
  await select();
  assert.equal(await recall.isDisabled(), true);
  for (const id of ['a', 'b', 'c']) await row(page, id).getByText(`Text ${id}`).click();
  const cancelled = decideConfirmation(page, false);
  await recall.click();
  await cancelled;
  assert.equal(await page.getByRole('checkbox', {checked: true}).count(), 3);
  assert.deepEqual(requests, []);
  await recall.click();
  const dialog = page.locator('#app-confirm-dialog');
  await dialog.waitFor();
  await page.keyboard.press('Escape');
  await dialog.waitFor({state: 'hidden'});
  assert.equal(await page.getByRole('checkbox', {checked: true}).count(), 3, 'Escape cancels the prompt, not the selection');
  assert.ok(await recall.evaluate(el => el === document.activeElement));
  assert.deepEqual(requests, []);

  const confirmation = decideConfirmation(page);
  await recall.click();
  assert.match(await confirmation, /^Delete 3 selected messages from all devices/);
  assert.equal(await recall.isDisabled(), true);
  // While the first DELETE is pending a peer recalls c and sends d. Neither
  // event should transfer the confirmed selection to a different row.
  feed.retracted_ids = ['c'];
  feed.messages = [message('d')];
  feed.next_cursor = 4;
  await row(page, 'd').waitFor();
  assert.equal(await row(page, 'd').getByRole('checkbox').isDisabled(), true);
  await page.keyboard.press('Escape'); // A confirmed batch cannot be dismissed halfway.
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  unblock();
  await page.getByText('Deleted 2 of 3. 1 failed.').waitFor();
  assert.deepEqual(requests, ['a', 'b']);
  assert.equal(await recall.innerText(), 'Retry');
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  await row(page, 'a').getByText('Delete failed: File is busy').waitFor();
  // The reason sits directly under the content of the row it belongs to.
  assert.ok(await row(page, 'a').locator('.recall-failure').evaluate(el => el.previousElementSibling.matches('.message-body')));
  assert.equal(await row(page, 'b').count(), 0);
  assert.equal(await row(page, 'c').count(), 0);
  assert.equal(await row(page, 'd').getByRole('checkbox').isChecked(), false);

  fail = false;
  const retry = decideConfirmation(page);
  await recall.click();
  await retry;
  await page.getByText('Deleted 1 of 1.').waitFor();
  assert.deepEqual(requests, ['a', 'b', 'a']);
  assert.equal(await row(page, 'a').count(), 0);
  assert.equal(await row(page, 'd').count(), 1);
});

for (const changed of [false, true]) test(`favorites stops after ${changed ? 'a version change' : 'a failed write'} and retries the remainder`, async t => {
  let release;
  const held = new Promise(resolve => { release = resolve; });
  t.after(release);
  const writes = [];
  let retry = false;
  const {page, feed} = await fixture(t, undefined, {onFavorite: async (id, favorite) => {
    writes.push([id, favorite]);
    await held;
    if (!changed && !retry && id === 'b') return {status: 500, json: {error: {message: 'Favorite unavailable'}}};
    return {json: {id, favorite, sequence: writes.length + 1}};
  }});
  await clickChatAction(page, '#select-messages');
  for (const id of ['a', 'b', 'c']) await row(page, id).getByRole('checkbox').check();
  const choose = async name => {
    await page.locator('#selection-actions').click();
    await page.locator('#selection-actions-menu').getByRole('button', {name, exact: true}).click();
  };
  await choose('Add to favorites');
  await page.getByText('Updating favorites…').waitFor();
  if (changed) {
    feed.favorite_changes = [{id: 'b', favorite: false, sequence: 1}];
    feed.next_favorite_cursor = 1;
    feed.messages = [message('d')];
    feed.next_cursor = 4;
    await row(page, 'd').waitFor();
  }
  release();
  await page.getByText(/Updated favorites for 1 of 3 messages/).waitFor();
  assert.deepEqual(writes, changed ? [['a', true]] : [['a', true], ['b', true]]);
  const failure = await row(page, 'b').locator('.selection-failure').innerText();
  assert.match(failure, changed ? /No update was sent/ : /may already have been applied/);
  retry = true;
  await choose('Retry favorites');
  await page.getByText(/Updated favorites for 2 of 2 messages/).waitFor();
  assert.deepEqual(writes.slice(changed ? 1 : 2), [['b', true], ['c', true]]);
});

for (const fail of [false, true]) test('Stop waits for the in-flight ' + (fail ? 'failure' : 'success') + ' and retries only the remainder', async t => {
  let release, started;
  const pending = new Promise(resolve => { release = resolve; });
  const firstRequest = new Promise(resolve => { started = resolve; });
  t.after(() => release());
  let first = true;
  const {page, feed, requests} = await fixture(t, async id => {
    if (first) {
      first = false;
      started();
      await pending;
      if (fail) return {status: 500, json: {error: {message: 'File is busy'}}};
    }
    return {json: {retracted_id: id}};
  }, {width: fail ? 320 : 1280});
  await clickChatAction(page, '#select-messages');
  for (const id of ['a', 'b', 'c']) await row(page, id).getByRole('checkbox').check();
  let confirmation = decideConfirmation(page);
  await page.getByRole('button', {name: 'Delete', exact: true}).click();
  await confirmation;
  await firstRequest;
  await page.getByRole('button', {name: 'Stop', exact: true}).click();
  assert.equal(await page.getByRole('button', {name: 'Stopping…', exact: true}).isDisabled(), true);
  await page.getByText('Stopping after the current request.').waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox', {checked: true}).count(), 3);
  // A peer can finish another selected item while Stop waits. A new item must never join the retry.
  feed.retracted_ids = ['c'];
  feed.messages = [message('d')];
  feed.next_cursor = 4;
  await row(page, 'd').waitFor();
  assert.equal(await row(page, 'd').getByRole('checkbox').isDisabled(), true);
  assert.deepEqual(requests, ['a']);
  release();
  await page.getByText(fail ? 'Deleted 1 of 3. 1 failed. 1 not sent.' : 'Deleted 2 of 3. 1 not sent.').waitFor();
  assert.deepEqual(requests, ['a'], 'Stop must not begin the next DELETE');
  assert.equal(await row(page, 'b').getByRole('checkbox').isChecked(), true);
  assert.equal(await row(page, 'd').getByRole('checkbox').isChecked(), false);
  const retry = page.getByRole('button', {name: 'Retry', exact: true});
  assert.equal(await retry.isEnabled(), true);
  assert.equal(await page.getByRole('button', {name: 'Cancel', exact: true}).isEnabled(), true);
  if (fail) {
    await row(page, 'a').getByText('Delete failed: File is busy').waitFor();
    // Manually choosing a new scope resets the attempt's summary and action name.
    await row(page, 'd').getByRole('checkbox').check();
    assert.equal(await page.locator('#recall-selected').innerText(), 'Delete');
    await row(page, 'd').getByRole('checkbox').uncheck();
  } else {
    assert.equal(await row(page, 'a').count(), 0);
  }
  confirmation = decideConfirmation(page);
  await page.locator('#recall-selected').click();
  await confirmation;
  await page.getByText(fail ? 'Deleted 2 of 2.' : 'Deleted 1 of 1.').waitFor();
  assert.deepEqual(requests, fail ? ['a', 'a', 'b'] : ['a', 'b']);
  assert.equal(await row(page, 'b').count(), 0);
  assert.equal(await row(page, 'd').count(), 1);
  assert.equal(await page.getByRole('checkbox').count(), 0);
});

test('a revoked device stops the confirmed queue', async t => {
  const { page, requests } = await fixture(t, () => ({status: 401, json: {}}));
  await clickChatAction(page, '#select-messages');
  for (const id of ['a', 'b']) await row(page, id).getByRole('checkbox').check();
  const confirmation = decideConfirmation(page);
  await page.locator('#recall-selected').click();
  await confirmation;
  await page.getByText('This device is no longer connected.').waitFor();
  assert.deepEqual(requests, ['a']);
});

test('single-message confirmation starts on Cancel, restores focus and sends only after acceptance', async t => {
  const {page, requests} = await fixture(t, id => ({json: {retracted_id: id}}), {width: 320});
  const article = row(page, 'a');
  async function recall() {
    const actions = await openMessageActions(article);
    await actions.getByRole('button', {name: 'Delete', exact: true}).click();
  }
  const dialog = page.getByRole('alertdialog', {name: 'Delete message?', exact: true});
  await page.locator('#text').fill('keep my draft');
  await recall();
  await dialog.waitFor();
  assert.ok(await dialog.getByRole('button', {name: 'Cancel', exact: true}).evaluate(el => el === document.activeElement));
  assert.ok(await dialog.evaluate(el => {
    const box = el.getBoundingClientRect();
    return box.left >= 0 && box.right <= innerWidth && el.scrollWidth <= el.clientWidth;
  }), 'the confirmation remains usable on a narrow viewport');
  await page.keyboard.press('Enter'); // The default action is Cancel.
  await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(requests, []);
  assert.ok(await article.evaluate(el => el === document.activeElement));
  assert.equal(await article.locator('.message-actions').isVisible(), false);
  await recall();
  await dialog.waitFor();
  await page.keyboard.press('Escape');
  await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(requests, []);
  assert.ok(await article.evaluate(el => el === document.activeElement));
  assert.equal(await article.locator('.message-actions').isVisible(), false);
  assert.equal(await page.locator('#text').inputValue(), 'keep my draft');

  const confirmation = decideConfirmation(page);
  await recall();
  await confirmation;
  await row(page, 'a').waitFor({state: 'detached'});
  assert.deepEqual(requests, ['a']);
  assert.equal(await row(page, 'b').count(), 1);
});

test('a pending batch cannot authorize changed targets or a later visit to the timeline', async t => {
  const {page, feed, requests} = await fixture(t, id => ({json: {retracted_id: id}}));
  const recall = page.locator('#recall-selected'), dialog = page.getByRole('alertdialog', {name: 'Delete selected messages?', exact: true});
  await clickChatAction(page, '#select-messages');
  for (const id of ['a', 'b']) await row(page, id).getByRole('checkbox').check();
  await recall.click();
  await dialog.waitFor();
  assert.match(await dialog.locator('#app-confirm-message').innerText(), /^Delete 2 selected messages/);
  // Polling still runs while the prompt is open. A peer recall changes the reviewed set.
  feed.retracted_ids = ['a'];
  feed.messages = [message('d')];
  feed.next_cursor = 4;
  await row(page, 'd').waitFor();
  await dialog.locator('#app-confirm-accept').click();
  await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(requests, []);
  assert.equal(await row(page, 'b').getByRole('checkbox').isChecked(), true);
  assert.equal(await row(page, 'd').getByRole('checkbox').isChecked(), false);

  await recall.click();
  await dialog.waitFor();
  // A destination changed elsewhere in the app must invalidate the pending decision.
  await page.locator('#device-button').evaluate(el => el.click());
  await page.locator('#devices-page').waitFor();
  await dialog.waitFor({state: 'hidden'});
  await page.locator('#app-confirm-accept').evaluate(el => el.click());
  await page.locator('#select-messages').evaluate(el => el.click()); // A hidden item cannot start selection in another view.
  await page.locator('#timeline-button').click();
  assert.deepEqual(requests, []);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await clickChatAction(page, '#select-messages');
  await row(page, 'b').getByRole('checkbox').check();
  const fresh = decideConfirmation(page);
  await recall.click();
  assert.match(await fresh, /1 selected message/);
  await row(page, 'b').waitFor({state: 'detached'});
  assert.deepEqual(requests, ['b']);
});

test('session loss dismisses a pending decision without sending a DELETE', async t => {
  const {page, requests, connection} = await fixture(t);
  const actions = await openMessageActions(row(page, 'a'));
  await actions.getByRole('button', {name: 'Delete', exact: true}).click();
  await page.locator('#app-confirm-dialog').waitFor();
  connection.status = 401;
  await page.getByText('This device is no longer connected.').waitFor();
  await page.locator('#app-confirm-dialog').waitFor({state: 'hidden'});
  await page.locator('#app-confirm-accept').evaluate(el => el.click());
  assert.deepEqual(requests, []);
});
