// Web edit state and ordering races, with a deterministic local API and polling clock.
const {test} = require('node:test');
const {clickMessageAction, openMessageActions} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const msg = (id, text, version, editedBy = 'Peer') => ({id, kind: 'text', sender_name: 'Original', text,
  created_at: '2026-11-01T12:00:00Z', ...(version ? {edit_sequence: version, edited_by: editedBy} : {})});
const file = {id: 'f', kind: 'file', sender_name: 'PC', created_at: '2026-11-01T12:00:00Z', file: {name: 'f.bin', size: 1, media_type: 'text/plain'}};
const a = msg('a', 'Original text');
const later = msg('b', 'Later');
const pageData = (messages, cursor, edited_messages = [], next_edit_cursor = 0, retracted_ids = [], next_retraction_cursor = 0) =>
  ({messages, next_cursor: cursor, edited_messages, next_edit_cursor, retracted_ids, next_retraction_cursor});
const row = (p, id) => p.locator(`article[data-message-id="${id}"]`);
const waitText = (el, value) => el.filter({hasText: value}).waitFor();
const poll = page => page.evaluate(() => window.dispatchEvent(new Event('ferry-test-poll')));
const deferred = () => { let resolve; const promise = new Promise(r => {resolve = r;}); return {resolve, promise}; };

async function fixture(t, api) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.addInitScript(() => {
    const interval = window.setInterval;
    window.setInterval = (fn, ms, ...args) => {
      if (ms !== 1500) return interval(fn, ms, ...args);
      window.addEventListener('ferry-test-poll', fn);
      return 0;
    };
    document.execCommand = op => {
      if (op !== 'copy') return false;
      document.body.dataset.copied = document.activeElement.value;
      return true;
    };
  });
  const queries = [], puts = [], pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  t.after(() => assert.deepEqual(pageErrors, []));
  await page.context().route(u => /^https?:$/.test(u.protocol) && u.origin !== 'http://localhost', route => { pageErrors.push(route.request().url()); return route.abort(); });
  await page.route('http://localhost/**', async route => {
    const req = route.request();
    const {pathname, searchParams} = new URL(req.url());
    if (pathname === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (pathname === '/api/v1/access/join') return route.fulfill({json: {token: 'test', device: {name: 'PC'}}});
    if (pathname === '/api/v1/messages') {
      queries.push(Object.fromEntries(searchParams));
      return route.fulfill(await api.list(queries.length));
    }
    if (req.method() === 'PUT' && pathname === '/api/v1/messages/a/text') {
      puts.push(req.postDataJSON());
      assert.equal(req.headers().authorization, 'Bearer test');
      return route.fulfill(await api.save(puts.length));
    }
    if (pathname.startsWith('/api/')) return route.fulfill({status: 404, json: {}});
    return route.fulfill({path: path.join(__dirname, 'assets', pathname === '/' ? 'index.html' : pathname)});
  });
  await page.goto('http://localhost/');
  await row(page, 'a').waitFor();
  return {page, puts, queries};
}

async function edit(page, draft) {
  await clickMessageAction(row(page, 'a'), 'Edit');
  const form = page.getByRole('form', {name: 'Edit posted text'});
  await form.getByLabel('Edit message').fill(draft);
  return form;
}

test('Cancel and Save are separate from the ordinary draft; text, Copy, card, editor marker and ARIA change in place', async t => {
  const draft = 'Corrected\nhttps://github.com/max1874/ferry';
  const {page, puts} = await fixture(t, {
    list: () => ({json: pageData([a, later, file], 3)}),
    save: n => n === 1 ? {status: 503, json: {error: {message: 'Disk busy'}}} : {json: msg('a', draft, 8, 'PC')},
  });
  await page.locator('#text').fill('ordinary draft');
  await page.locator('#file').setInputFiles({name: 'draft.bin', mimeType: 'text/plain', buffer: Buffer.from('data')});
  let form = await edit(page, 'discard');
  await form.getByRole('button', {name: 'Cancel'}).click();
  assert.deepEqual(puts, []);
  form = await edit(page, '   ');
  const save = form.getByRole('button', {name: 'Save'});
  assert.equal(await save.isDisabled(), true);
  await form.locator('textarea').fill(draft);
  await save.click();
  await waitText(form.locator('.edit-status'), 'Disk busy');
  assert.equal(await form.locator('textarea').inputValue(), draft);
  await save.click();
  await form.waitFor({state: 'detached'});
  assert.deepEqual(puts, Array(2).fill({text: draft, expected_edit_sequence: 0}));
  const r = row(page, 'a');
  assert.equal(await r.locator('.message-text').textContent(), draft);
  assert.equal(await r.locator('.edited-by').textContent(), 'Edited by PC');
  assert.equal(await r.locator('.sender').textContent(), 'Original');
  assert.equal(await r.locator('.message-source-icon').getAttribute('title'), 'Original');
  assert.equal(await r.locator('.sender').evaluate(el => getComputedStyle(el).position), 'absolute');
  assert.equal(await r.locator('.edited-by').getAttribute('title'), 'Edited by PC');
  assert.equal(await r.locator('.edited-by + time').count(), 1);
  assert.equal(await r.locator('a').getAttribute('href'), 'https://github.com/max1874/ferry');
  assert.equal(await r.locator('.recall-choice').getAttribute('aria-label'), `Select message from Original: ${draft}`);
  const order = await (await openMessageActions(r)).getByRole('button').evaluateAll(bs => bs.map(b => b.getAttribute('aria-label') || b.textContent.trim()));
  const rank = ['Reply', 'Edit', 'Copy', 'Add to favorites', 'Tags', 'Delete'];
  const seen = order.map(l => rank.findIndex(n => l.startsWith(n))).filter(i => i >= 0);
  assert.ok(seen.length >= 3 && seen.every((v, i) => !i || seen[i - 1] < v), `menu order: ${order}`);
  await page.keyboard.press('Escape');
  await clickMessageAction(r, 'Copy');
  assert.equal(await page.locator('body').getAttribute('data-copied'), draft);
  assert.deepEqual(await page.locator('.message-text').allTextContents(), [draft, 'Later']);
  const fileActions = await openMessageActions(row(page, 'f'));
  assert.equal(await fileActions.getByRole('button', {name: 'Edit'}).count(), 0);
  assert.equal(await page.locator('#text').inputValue(), 'ordinary draft');
  assert.deepEqual(await page.locator('.file-name').allTextContents(), ['draft.bin']);
});

test('409 keeps the draft: no rebase until the latest version arrives and no write without a separate Save', async t => {
  const draft = 'My conflicting draft';
  let feed = pageData([a], 1);
  const {page, puts} = await fixture(t, {
    list: () => ({json: feed}),
    save: n => n === 1 ? {status: 409, json: {error: {code: 'edit_conflict', message: 'Changed'}}} : {json: msg('a', draft, 9, 'PC')},
  });
  const form = await edit(page, draft);
  const save = form.getByRole('button', {name: 'Save'}), rebase = form.getByRole('button', {name: 'Use latest version as base'});
  await save.click();
  await waitText(form.locator('.edit-status'), 'Waiting for the latest version');
  assert.equal(await save.isDisabled(), true);
  assert.equal(await rebase.isVisible(), false);
  feed = pageData([], 1, [msg('a', 'Their edit', 4)], 4);
  await poll(page);
  await waitText(form.locator('.edit-latest'), 'Their edit');
  assert.equal(await form.locator('textarea').inputValue(), draft);
  await rebase.click();
  assert.equal(await save.isEnabled(), true);
  assert.equal(puts.length, 1);
  feed = pageData([], 1, [msg('a', 'Even newer', 6)], 6);
  await poll(page);
  await waitText(form.locator('.edit-latest'), 'Even newer');
  assert.equal(await save.isDisabled(), true);
  await rebase.click();
  await save.click();
  await form.waitFor({state: 'detached'});
  assert.deepEqual(puts.map(p => p.expected_edit_sequence), [0, 6]);
  assert.equal(await row(page, 'a').locator('.message-text').textContent(), draft);
});

test('edit cursor and row position are independent; recall beats buffered, duplicate and late versions', async t => {
  const pages = [pageData([a], 1, [{...msg('c', 'C newest', 6), sequence:3}, {...msg('z', 'Unseen', 7), sequence:4}], 7),
    pageData([later], 2, [msg('a', 'A newest', 9)], 9, ['z'], 1),
    pageData([msg('c', 'Stale C'), a, msg('z', 'Late Z')], 3, [msg('z', 'Post-recall Z', 10)], 10, [], 1)];
  const {page, queries} = await fixture(t, {list: n => ({json: pages[n-1]})});
  assert.deepEqual(await page.locator('.message-text').allTextContents(), ['Original text']);
  await poll(page);
  await row(page, 'b').waitFor();
  assert.equal(await row(page, 'z').count(), 0);
  await poll(page);
  await row(page, 'c').waitFor();
  assert.deepEqual(await page.locator('.message-text').allTextContents(), ['A newest', 'Later', 'C newest']);
  assert.deepEqual(queries.map(q => [q.after, q.after_retraction, q.after_edit]), [['0','0','0'], ['1','0','7'], ['2','1','9']]);
});

test('a late Save ACK cannot downgrade newer text; recall closes the editor and stale replies cannot restore it', async t => {
  let feed = pageData([a], 1);
  const first = deferred(), second = deferred();
  const {page} = await fixture(t, {list: () => ({json: feed}), save: n => n === 1 ? first.promise : second.promise});
  const form = await edit(page, 'My draft');
  const save = form.getByRole('button', {name: 'Save'});
  await save.click();
  await waitText(form.locator('.edit-status'), 'Saving');
  feed = pageData([], 1, [msg('a', 'Newer than my ACK', 3)], 3);
  await poll(page);
  await waitText(row(page, 'a').locator('.message-text'), 'Newer than my ACK');
  first.resolve({json: msg('a', 'My draft', 2)});
  await form.getByRole('button', {name: 'Use latest version as base'}).click();
  assert.equal(await form.locator('textarea').inputValue(), 'My draft');
  await save.click();
  feed = pageData([a, later], 2, [msg('a', 'More stale data', 4)], 4, ['a'], 1);
  await poll(page);
  await row(page, 'b').waitFor();
  second.resolve({json: msg('a', 'My draft', 4)});
  assert.equal(await form.count(), 0);
  assert.deepEqual(await page.locator('.message-text').allTextContents(), ['Later']);
});

test('a full edit-only page drains without waiting for new messages', async t => {
  const batch = Array.from({length: 200}, (_, i) => msg(`other${i}`, `Edited ${i}`, i + 1));
  const pages = [pageData([a], 1), pageData([], 1, batch, 200), pageData([], 1, [msg('a', 'Caught up', 201)], 201)];
  const {page, queries} = await fixture(t, {list: n => ({json: pages[n-1]})});
  await poll(page);
  await waitText(row(page, 'a').locator('.message-text'), 'Caught up');
  assert.equal(await page.locator('article.message').count(), 1);
  assert.deepEqual(queries.map(q => q.after_edit), ['0', '0', '200']);
});

test('session loss clears the editor and all cursors; old callbacks cannot change the next session', async t => {
  const held = deferred();
  const {page, queries} = await fixture(t, {
    list: n => n === 1 ? {json: pageData([msg('a', 'Old session', 5)], 7, [msg('c', 'Buffered old edit', 8)], 8, ['z'], 3)} :
      n === 2 ? {status: 401, json: {}} : {json: pageData([a, msg('c', 'Fresh C'), msg('z', 'Fresh Z')], 3)},
    save: () => held.promise,
  });
  const form = await edit(page, 'Old pending save');
  const started = page.waitForRequest('**/api/v1/messages/a/text');
  await form.getByRole('button', {name: 'Save'}).click();
  await started;
  await poll(page);
  await page.getByText('This device is no longer connected.').waitFor();
  assert.equal(await form.count(), 0);
  await page.getByRole('button', {name: 'Enter Ferry'}).click();
  await row(page, 'z').waitFor();
  held.resolve({json: msg('a', 'Stale success', 10)});
  assert.deepEqual(queries.map(q => [q.after, q.after_retraction, q.after_edit]), [['0','0','0'], ['7','3','8'], ['0','0','0']]);
  assert.deepEqual(await page.locator('.message-text').allTextContents(), ['Original text', 'Fresh C', 'Fresh Z']);
});

test('old-server pages are readable, with no unsupported edit action', async t => {
  const {page} = await fixture(t, {list: () => ({json: {messages: [a], next_cursor: 1}})});
  await openMessageActions(row(page, 'a'));
  assert.equal(await row(page, 'a').getByRole('button', {name: 'Edit'}).count(), 0);
  assert.equal(await row(page, 'a').getByRole('button', {name: 'Copy'}).isVisible(), true);
});
