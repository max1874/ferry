// Browser behavior with real OPFS handles, atomic writables, IndexedDB and
// Web Locks. Substitute the OS picker and script the manifest/transport faults.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const archive = 'a'.repeat(32), directory = `Ferry-${archive}`;
const marker = `Ferry export v1\n${archive}\n`;
const id = i => i.toString(16).padStart(32, '0');
function attachment(i, size) {
  const key = id(i), path = `files/${key}-same.bin`;
  return {id: key, sequence: i, entry: `附件\n${path}\r\n\n`, file: {name: 'same.bin', path, size, download_url: `/api/v1/files/${key}`}};
}
const message = (i, entry) => ({id: id(i), sequence: i, entry});
const start = page => page.locator('#export-start').click();
const wait = (page, text) => page.locator('#export-status').filter({hasText: text}).waitFor();

async function fixture(t, {insecure = false} = {}) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const context = await browser.newContext();
  const origin = insecure ? 'http://192.0.2.5' : 'http://localhost';
  const page = await context.newPage(), errors = [], requests = [], queries = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => assert.deepEqual(errors, []));
  const state = {items: [], rev: 'rev_1', data: new Map(), pageSize: 25};
  await context.addInitScript(() => {
    if (!isSecureContext) return;
    window.showDirectoryPicker = async () => {
      document.body.dataset.picks = String(1 + Number(document.body.dataset.picks || 0));
      const root = await navigator.storage.getDirectory();
      return sessionStorage.parentFolder ? root.getDirectoryHandle(sessionStorage.parentFolder, {create: true}) : root;
    };
    const put = IDBObjectStore.prototype.put;
    IDBObjectStore.prototype.put = function(value, key) {
      if (this.name === 'receipts' && value.complete && key[1] === sessionStorage.failReceipt) {
        delete sessionStorage.failReceipt;
        throw new Error('injected receipt failure');
      }
      return put.call(this, value, key);
    };
    const read = Blob.prototype.arrayBuffer;
    Blob.prototype.arrayBuffer = function() {
      if (this.size > 1024 * 1024) throw new Error('Unbounded file read');
      return read.call(this);
    };
    const create = FileSystemFileHandle.prototype.createWritable;
    FileSystemFileHandle.prototype.createWritable = async function(options) {
      const out = await create.call(this, options);
      if (this.name === sessionStorage.failClose) {
        delete sessionStorage.failClose;
        out.close = async () => { await out.abort(); throw new Error('injected close failure'); };
      }
      if (this.name === 'conversa.txt') document.body.dataset.transcriptWrites = String(1 + Number(document.body.dataset.transcriptWrites || 0));
      return out;
    };
  });
  await context.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin !== origin) { requests.push(req.url()); return route.abort(); }
    if (p === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (p === '/api/v1/access/join' || p === '/api/v1/session') return route.fulfill({json: {token: 'test', device: {name: 'PC'}}});
    if (p === '/api/v1/messages') return route.fulfill({json: {messages: [], next_cursor: 0}});
    if (p === '/api/v1/export' || p.startsWith('/api/v1/files/')) {
      assert.equal(req.headers().authorization, 'Bearer test');
      if (p !== '/api/v1/export') {
        requests.push(p);
        return route.fulfill(await state.data.get(p)());
      }
      const q = Object.fromEntries(url.searchParams);
      queries.push(q);
      assert.equal(q.limit, '25');
      if (q.revision !== undefined && q.revision !== state.rev) return route.fulfill({status: 409, json: {}});
      const remaining = state.items.filter(item => item.sequence > Number(q.after));
      const items = remaining.slice(0, state.pageSize);
      return route.fulfill({json: {archive_id: archive, revision: state.rev, items,
        next_cursor: items.at(-1)?.sequence ?? Number(q.after), has_more: items.length < remaining.length}});
    }
    return route.fulfill({path: path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
  });
  await page.goto(origin);
  await page.locator('#export-button').click();
  assert.deepEqual(queries, []);
  return {page, state, requests, queries, context, origin};
}

// Inspect persisted disk bytes rather than relying on a queue status alone.
async function disk(page, path, write) {
  return page.evaluate(async ({path, write}) => {
    let dir = await navigator.storage.getDirectory();
    const parts = path.split('/'), name = parts.pop();
    for (const part of parts) dir = await dir.getDirectoryHandle(part, {create: write !== undefined});
    const handle = await dir.getFileHandle(name, {create: write !== undefined});
    if (write !== undefined) {
      const out = await handle.createWritable(); await out.write(write); await out.close();
    }
    return (await handle.getFile()).text();
  }, {path: `${directory}/${path}`, write});
}

test('close failure on an empty attachment is retryable; refresh, reopen and double-click do not redownload successes', async t => {
  const {page, state, requests, queries} = await fixture(t);
  const a = attachment(2, 3), empty = attachment(3, 0), later = attachment(4, 1);
  state.items = [message(1, '👋 Original\r\n \n'), a, empty];
  state.pageSize = 2;
  for (const [item, body] of [[a, 'one'], [empty, ''], [later, 'z']]) state.data.set(item.file.download_url, () => ({body}));
  await page.evaluate(name => { sessionStorage.failClose = name; }, empty.file.path.split('/')[1]);
  await page.locator('#export-start').evaluate(button => { button.click(); button.click(); });
  await wait(page, 'injected close failure');
  assert.equal(await page.locator('body').getAttribute('data-picks'), '1');
  assert.deepEqual(requests, [a, empty].map(item => item.file.download_url));
  assert.equal(await disk(page, '.ferry-export-v1'), marker);
  assert.equal(await disk(page, a.file.path), 'one');
  assert.equal(await disk(page, 'conversa.txt'), '');
  assert.deepEqual(queries, [{after: '0', limit: '25'}, {after: '2', limit: '25', revision: state.rev}]);
  await start(page);
  await wait(page, 'Export complete: 1 saved · 1 already saved');
  assert.equal(await disk(page, empty.file.path), '');
  assert.equal(await disk(page, 'conversa.txt'), state.items.map(i => i.entry).join(''));
  await page.reload(); await page.locator('#export-button').click();
  await start(page); await wait(page, 'Export complete: 0 saved · 2 already saved');
  assert.equal(await page.locator('body').getAttribute('data-transcript-writes'), null);
  state.items = [message(1, 'Edited.\n'), empty, later]; state.rev = 'new-revision';
  await start(page); await wait(page, 'Export complete: 1 saved · 1 already saved');
  assert.deepEqual(requests, [a, empty, empty, later].map(item => item.file.download_url));
  assert.equal(await disk(page, 'conversa.txt'), state.items.map(i => i.entry).join(''));
  assert.equal(await disk(page, later.file.path), 'z');
  assert.equal(await disk(page, a.file.path), 'one'); // Recall doesn't erase a saved copy.
  state.items = []; state.rev = 'all-recalled';
  await start(page); await wait(page, 'Export complete: 0 saved · 0 already saved');
  assert.equal(await disk(page, 'conversa.txt'), '');
  assert.equal(await disk(page, later.file.path), 'z');
});

test('short/overlong bodies, revision races and local conflicts never replace the previous transcript', async t => {
  const {page, state, requests} = await fixture(t);
  state.items = [message(1, 'Known good')];
  await start(page); await wait(page, 'Export complete');
  const a = attachment(2, 4);
  state.items.push(a); state.rev = 'next';
  for (const [body, reason] of [['abc', 'expected 4'], ['abcde', 'exceeds the expected size']]) {
    state.data.set(a.file.download_url, () => ({body}));
    await start(page); await wait(page, reason);
    assert.equal(await disk(page, 'conversa.txt'), 'Known good');
    assert.equal(await disk(page, a.file.path), '');
  }
  state.data.set(a.file.download_url, () => { state.rev = 'changed'; return {body: 'abcd'}; });
  await start(page); await wait(page, 'timeline changed');
  assert.equal(await disk(page, 'conversa.txt'), 'Known good');
  assert.equal(await disk(page, a.file.path), 'abcd');
  await disk(page, 'conversa.txt', 'Personal notes');
  await start(page); await wait(page, 'Conflict at conversa.txt');
  assert.equal(await disk(page, 'conversa.txt'), 'Personal notes');
  assert.equal(requests.length, 3);
});

test('marker and path conflicts are fail-closed, including an unrelated empty file with a valid marker', async t => {
  const {page, state, requests} = await fixture(t);
  const empty = attachment(1, 0); state.items = [empty];
  await disk(page, empty.file.path, '');
  await start(page); await wait(page, `Conflict at ${directory}`);
  await disk(page, '.ferry-export-v1', 'user data');
  await start(page); await wait(page, `Conflict at ${directory}`);
  assert.equal(await disk(page, '.ferry-export-v1'), 'user data');
  await disk(page, '.ferry-export-v1', marker);
  await start(page); await wait(page, `Conflict at ${empty.file.path}`);
  assert.deepEqual(requests, []);
  for (const change of [{path: `files/${empty.id}-../bad`}, {download_url: 'https://example.invalid/leak'},
    {download_url: `/api/v1/files/${empty.id}?other=1`}, {path: `files/${empty.id}-%2Fbad`}]) {
    state.items = [{...empty, file: {...empty.file, ...change}}];
    await start(page); await wait(page, 'Invalid export manifest');
  }
  assert.deepEqual(requests, []);
});

test('an explicit cancel releases the lock; another tab cannot start or queue a duplicate run', async t => {
  const {page, state, requests, queries, context, origin} = await fixture(t);
  const a = attachment(1, 1), b = attachment(2, 2); state.items = [a, b];
  let release;
  state.data.set(a.file.download_url, () => new Promise(resolve => { release = () => resolve({body: 'a'}); }));
  const other = await context.newPage(); await other.goto(origin); await other.locator('#export-button').click();
  const started = page.waitForRequest('**' + a.file.download_url);
  await start(page); await started;
  assert.deepEqual(await page.locator('#export-queue small').allTextContents(), ['Checking', 'Queued']);
  await start(other); await wait(other, 'Another Ferry tab is exporting');
  assert.equal(queries.length, 1);
  await page.locator('#export-cancel').click(); await wait(page, 'Export cancelled'); release();
  assert.equal(await disk(page, 'conversa.txt'), '');
  assert.deepEqual(requests, [a.file.download_url]);
  state.data.set(a.file.download_url, () => ({body: 'a'})); state.data.set(b.file.download_url, () => ({status: 401, body: ''}));
  await start(other); await other.getByText('This device is no longer connected.').waitFor();
  assert.equal(await other.locator('#export-page').isVisible(), false);
  assert.equal(await disk(page, 'conversa.txt'), '');
  assert.equal(await disk(page, a.file.path), 'a');
});

test('a close followed by a lost receipt recovers from local bytes; a different parent is an independent destination', async t => {
  const {page, state, requests} = await fixture(t);
  const body = '12345'.repeat(500000), a = attachment(1, body.length);
  state.items = [a]; state.data.set(a.file.download_url, () => ({body}));
  await page.evaluate(path => { sessionStorage.failReceipt = path; }, a.file.path);
  await start(page); await wait(page, 'injected receipt failure');
  assert.equal(await disk(page, a.file.path), body);
  await page.reload(); await page.locator('#export-button').click();
  await start(page); await wait(page, 'Export complete: 0 saved · 1 already saved');
  assert.deepEqual(requests, [a.file.download_url]);
  await page.evaluate(() => { sessionStorage.parentFolder = 'Another parent'; });
  await start(page); await wait(page, 'Export complete: 1 saved · 0 already saved');
  assert.deepEqual(requests, [a.file.download_url, a.file.download_url]);
});

test('a file redirect is not followed and a storage-session change stops an in-flight retry', async t => {
  const {page, state, requests, origin, context} = await fixture(t);
  const a = attachment(1, 1), b = attachment(2, 1); state.items = [a, b];
  state.data.set(a.file.download_url, () => ({status: 307, headers: {location: 'https://example.invalid/elsewhere'}}));
  await start(page); await wait(page, 'Export stopped');
  assert.deepEqual(requests, [a.file.download_url]);
  const other = await context.newPage(); await other.goto(origin);
  let release;
  state.data.set(a.file.download_url, () => new Promise(resolve => { release = () => resolve({body: 'x'}); }));
  const started = page.waitForRequest('**' + a.file.download_url);
  await start(page); await started;
  await other.evaluate(() => localStorage.removeItem('ferry_device_token'));
  await page.locator('#access-error').filter({hasText: 'saved connection changed'}).waitFor();
  release();
  assert.equal(await page.locator('#export-page').isVisible(), false);
  assert.deepEqual(requests, [a.file.download_url, a.file.download_url]);
  assert.equal(await disk(page, 'conversa.txt'), '');
});

test('insecure LAN shows alternatives without starting an export', async t => {
  const {page, queries, requests} = await fixture(t, {insecure: true});
  await page.locator('#export-help').filter({hasText: 'ferry-export'}).waitFor();
  assert.equal(await page.locator('#export-start').isDisabled(), true);
  assert.deepEqual(queries, []); assert.deepEqual(requests, []);
});
