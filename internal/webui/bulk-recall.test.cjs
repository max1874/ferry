// Browser-side failure/race tests. No server build, stored credentials or live Ferry data.
// node --test internal/webui/bulk-recall.test.cjs (uses the same driver options as the Web journey tests)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const message = id => ({ id, kind: 'text', text: `Text ${id}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z' });
const row = (page, id) => page.locator(`article[data-message-id="${id}"]`);

async function fixture(t, onDelete) {
  const browser = await chromium.launch({ executablePath: process.env.FERRY_CHROMIUM });
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width: 1280, height: 840 } });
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
  unblock();
  await page.getByText('Recalled 2 of 3. 1 failed.').waitFor();
  assert.deepEqual(requests, ['a', 'b']);
  assert.equal(await row(page, 'a').getByRole('checkbox').isChecked(), true);
  await row(page, 'a').getByText('Recall failed: File is busy').waitFor();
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
