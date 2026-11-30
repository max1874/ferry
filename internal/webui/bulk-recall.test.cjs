// Browser-side failure/race tests. No server build, stored credentials or live Ferry data.
// node --test internal/webui/bulk-recall.test.cjs (uses the same driver options as the Web journey tests)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const message = id => ({ id, is_current_device: id === 'b', kind: 'text', text: `Text ${id}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z' });
const row = (page, id) => page.locator(`article[data-message-id="${id}"]`);

async function fixture(t, onDelete, {width = 1280} = {}) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width, height: 840 } });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  const feed = { messages: ['a', 'b', 'c'].map(message), retracted_ids: [], next_cursor: 3 };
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
  await row(page, 'c').waitFor();
  return { page, feed, requests };
}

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
  const select = page.locator('#select-messages'), cancel = page.locator('#cancel-selection'), recall = page.locator('#recall-selected');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await select.click();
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
  // The row's own actions step aside without giving up their space.
  assert.equal(await page.locator('.message-actions').first().isVisible(), false);
  assert.equal(await page.getByRole('button', {name: 'Copy'}).count(), 0);
  await cancel.click(); // Dismissible at zero, not just after marking a row.
  assert.deepEqual(await geometry(), before);
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.ok(await select.evaluate(el => el === document.activeElement));
  assert.equal(await page.locator('.message-actions').first().isVisible(), true);
  await select.click();
  await row(page, 'a').getByText('Text a').click();
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  assert.deepEqual(await page.locator('#recall-toolbar button:visible').evaluateAll(es => es.map(e => e.id)), ['cancel-selection', 'recall-selected']);
  assert.equal(await recall.innerText(), 'Recall');
  // A click on a row leaves focus on the page; Escape still leaves selection.
  await page.keyboard.press('Escape');
  assert.equal(await page.getByRole('checkbox').count(), 0);
  assert.deepEqual(await geometry(), before);
  assert.deepEqual(requests, []);
});

test('Escape keeps the composer; a peer recalling the focused row moves focus to Cancel', async t => {
  const {page, feed, requests} = await fixture(t);
  await page.locator('#select-messages').click();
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
  assert.ok(await page.locator('#select-messages').evaluate(el => el === document.activeElement));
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
  const select = page.getByRole('button', {name: 'Select messages'});
  const recall = page.locator('#recall-selected');
  await select.click();
  await row(page, 'a').getByRole('checkbox').check();
  await page.getByRole('button', {name: 'Cancel'}).click();
  await select.click();
  assert.equal(await recall.isDisabled(), true);
  for (const id of ['a', 'b', 'c']) await row(page, id).getByText(`Text ${id}`).click();
  page.once('dialog', d => d.dismiss());
  await recall.click();
  assert.equal(await page.getByRole('checkbox', {checked: true}).count(), 3);
  assert.deepEqual(requests, []);

  let prompt;
  page.once('dialog', d => { prompt = d.message(); return d.accept(); });
  await recall.click();
  assert.match(prompt, /3 selected messages from all devices/);
  assert.equal(await recall.isDisabled(), true);
  // While the first DELETE is pending a peer recalls c and sends d. Neither
  // event should transfer the confirmed selection to a different row.
  feed.retracted_ids = ['c'];
  feed.messages = [message('d')];
  await row(page, 'd').waitFor();
  assert.equal(await row(page, 'd').getByRole('checkbox').isDisabled(), true);
  await page.keyboard.press('Escape'); // A confirmed batch cannot be dismissed halfway.
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  unblock();
  await page.getByText('Recalled 2 of 3. 1 failed.').waitFor();
  assert.deepEqual(requests, ['a', 'b']);
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  await row(page, 'a').getByText('Recall failed: File is busy').waitFor();
  // The reason sits directly under the content of the row it belongs to.
  assert.ok(await row(page, 'a').locator('.recall-failure').evaluate(el => el.previousElementSibling.matches('.message-body')));
  assert.equal(await row(page, 'b').count(), 0);
  assert.equal(await row(page, 'c').count(), 0);
  assert.equal(await row(page, 'd').getByRole('checkbox').isChecked(), false);

  fail = false;
  page.once('dialog', d => d.accept());
  await recall.click();
  await page.getByText('Recalled 1 of 1.').waitFor();
  assert.deepEqual(requests, ['a', 'b', 'a']);
  assert.equal(await row(page, 'a').count(), 0);
  assert.equal(await row(page, 'd').count(), 1);
});

test('a revoked device stops the confirmed queue', async t => {
  const { page, requests } = await fixture(t, () => ({status: 401, json: {}}));
  await page.getByRole('button', {name: 'Select messages'}).click();
  for (const id of ['a', 'b']) await row(page, id).getByRole('checkbox').check();
  page.once('dialog', d => d.accept());
  await page.locator('#recall-selected').click();
  await page.getByText('This device is no longer connected.').waitFor();
  assert.deepEqual(requests, ['a']);
});
