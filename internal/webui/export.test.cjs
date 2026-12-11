// Browser behavior with real OPFS handles, atomic writables, IndexedDB and
// Web Locks. Substitute the OS picker and script the manifest/transport faults.
const {test:runTest} = require('node:test');
const test = (name, body) => runTest(name, {timeout:60000}, body);
const assert = require('node:assert/strict');
const path = require('node:path');
const {readFile} = require('node:fs/promises');
const {createServer} = require('node:http');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

require('./assets/file-limit.js');
const {maxBytes} = globalThis.FerryFileLimit;

const archive = 'a'.repeat(32), directory = `Ferry-${archive}`;
const marker = `Ferry export v1\n${archive}\n`;
const id = i => i.toString(16).padStart(32, '0');
function attachment(i, size) {
  const key = id(i), path = `files/${key}-same.bin`;
  return {id: key, sequence: i, entry: `附件\n${path}\r\n\n`, file: {name: 'same.bin', path, size, download_url: `/api/v1/files/${key}`}};
}
const message = (i, entry) => ({id: id(i), sequence: i, entry});
const start = page => page.locator('#export-start').click();
const prepare = page => page.locator('#export-prepare').click();
const transcript = 'conversation.txt';
const zipPost = '/api/v1/export/zip-link', zipPath = '/api/v1/export/downloads/' + 'z'.repeat(43);
const zipReply = (url = zipPath) => ({status: 201, json: {url, expires_at: new Date(Date.now() + 60000).toISOString()}});
const wait = (page, text) => page.locator('#export-status').filter({hasText: text}).waitFor();
const thumbnailPath = item => item.file.download_url + '/thumbnail';
const thumbnailReply = (body, overrides = {}) => ({status:200, contentType:'image/jpeg', body, ...overrides,
  headers:{'Cache-Control':'no-store', 'X-Ferry-Preview-Max-Age':'600',
    'X-Ferry-Preview-Expires-At':new Date(Date.now()+600000).toISOString(), ...overrides.headers}});
async function observed(promise, description) {
  let timer;
  try {
    return await Promise.race([promise, new Promise((_,reject) => {
      timer = setTimeout(() => reject(new Error('Timed out waiting for ' + description)), 10000);
    })]);
  } finally { clearTimeout(timer); }
}
async function jpegBytes(page) {
  return Buffer.from(await page.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = canvas.height = 64;
    const context = canvas.getContext('2d'); context.fillStyle = '#326d7a'; context.fillRect(0,0,64,64);
    return Array.from(atob(canvas.toDataURL('image/jpeg').split(',')[1]), c => c.charCodeAt(0));
  }));
}

async function fixture(t, {insecure = false, redeem} = {}) {
  // Browser-managed downloads can bypass route interception. Give the test
  // download manager a real loopback HTTP endpoint, on a non-secure origin.
  const server = redeem && createServer(redeem);
  if (server) {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    t.after(() => server.close());
  }
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM,
    // A C-only Linux locale cannot represent the Unicode filename on disk.
    env: server && process.platform === 'linux' ? {...process.env, LC_ALL: 'C.UTF-8'} : undefined,
    args: server ? ['--host-resolver-rules=MAP ferry.test 127.0.0.1', '--no-proxy-server'] : []});
  t.after(() => browser.close());
  const context = await browser.newContext();
  context.setDefaultTimeout(10000); context.setDefaultNavigationTimeout(10000);
  const origin = server ? `http://ferry.test:${server.address().port}` : insecure ? 'http://192.0.2.5' : 'http://localhost';
  const page = await context.newPage(), errors = [], requests = [], queries = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => assert.deepEqual(errors, []));
  const state = {archive, items: [], rev: 'rev_1', data: new Map(), pageSize: 25};
  await context.addInitScript(() => {
    if (!isSecureContext) return;
    window.showDirectoryPicker = async () => {
      if (sessionStorage.denyFolder) throw new DOMException('Folder denied', 'NotAllowedError');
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
      if (['conversation.txt', 'conversa.txt'].includes(this.name)) document.body.dataset.transcriptWrites = String(1 + Number(document.body.dataset.transcriptWrites || 0));
      return out;
    };
  });
  await context.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin !== origin) { requests.push(req.url()); return route.abort(); }
    if (server && (p.startsWith('/api/v1/downloads/') || p.startsWith('/api/v1/export/downloads/'))) return route.continue();
    if (p === zipPost) {
      assert.equal(req.method(), 'POST');
      assert.equal(req.headers().authorization, 'Bearer test');
      assert.equal(req.headers()['content-type'], undefined);
      assert.equal(req.postData(), null);
      requests.push(p);
      return route.fulfill(await state.data.get(p)());
    }
    if (req.method() === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
    if (p === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (p === '/api/v1/access/join' || p === '/api/v1/session') return route.fulfill({
      headers:{'X-Ferry-Image-Previews':'1'}, json:{token:'test', device:{id:'export-fixture', name:'PC'}}});
    if (p === '/api/v1/image-previews/validate') {
      assert.equal(req.method(), 'POST'); assert.equal(req.headers().authorization, 'Bearer test');
      const {ids} = req.postDataJSON();
      assert.ok(Array.isArray(ids) && ids.length <= 256);
      return route.fulfill({json:{valid_ids:ids.filter(id => state.items.some(item => item.id === id && item.file))}});
    }
    if (p === '/api/v1/messages') return route.fulfill({json: {messages: [], next_cursor: 0}});
    if (p === '/api/v1/export' || p.startsWith('/api/v1/files/')) {
      assert.equal(req.headers().authorization, 'Bearer test');
      if (p !== '/api/v1/export') {
        assert.equal(req.method(), p.endsWith('/link') ? 'POST' : 'GET');
        requests.push(p);
        return route.fulfill(await state.data.get(p)());
      }
      const q = Object.fromEntries(url.searchParams);
      queries.push(q);
      assert.equal(q.limit, '25');
      if (q.revision !== undefined && q.revision !== state.rev) return route.fulfill({status: 409, json: {}});
      const remaining = state.items.filter(item => item.sequence > Number(q.after));
      const items = remaining.slice(0, state.pageSize);
      return route.fulfill({json: {archive_id: state.archive, revision: state.rev, items,
        next_cursor: items.at(-1)?.sequence ?? Number(q.after), has_more: items.length < remaining.length}});
    }
    return route.fulfill({path: path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
  });
  await page.goto(origin);
  await page.locator('#export-button').click();
  // Back to timeline leaves Export like the other pages, and returns focus to what opened it.
  const back = page.locator('#export-page .page-bar .back-to-chat');
  assert.equal((await back.innerText()).trim(), 'Back to timeline');
  assert.equal(await page.evaluate(() => {
    const box = s => document.querySelector(s).getBoundingClientRect(), b = box('#export-page .back-to-chat');
    return ['#export-page .devices-head p', '#export-page .devices-head h1'].some(s => {
      const t = box(s); return b.left < t.right && t.left < b.right && b.top < t.bottom && t.top < b.bottom;
    });
  }), false, 'Back to timeline must not cover the Export heading');
  await back.click(); await page.locator('#export-page').waitFor({state: 'hidden'});
  assert.equal(await page.evaluate(() => document.activeElement.id), 'export-button');
  await page.locator('#export-button').click(); await page.locator('#export-page').waitFor();
  assert.deepEqual(queries, []); assert.deepEqual(requests, []);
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
  assert.equal(await disk(page, transcript), '');
  assert.deepEqual(queries, [{after: '0', limit: '25'}, {after: '2', limit: '25', revision: state.rev}]);
  await start(page);
  await wait(page, 'Export complete: 1 saved · 1 already saved');
  assert.equal(await disk(page, empty.file.path), '');
  assert.equal(await disk(page, transcript), state.items.map(i => i.entry).join(''));
  await page.reload(); await page.locator('#export-button').click();
  await start(page); await wait(page, 'Export complete: 0 saved · 2 already saved');
  assert.equal(await page.locator('body').getAttribute('data-transcript-writes'), null);
  state.items = [message(1, 'Edited.\n'), empty, later]; state.rev = 'new-revision';
  await start(page); await wait(page, 'Export complete: 1 saved · 1 already saved');
  assert.deepEqual(requests, [a, empty, empty, later].map(item => item.file.download_url));
  assert.equal(await disk(page, transcript), state.items.map(i => i.entry).join(''));
  assert.equal(await disk(page, later.file.path), 'z');
  assert.equal(await disk(page, a.file.path), 'one'); // Recall doesn't erase a saved copy.
  state.items = []; state.rev = 'all-recalled';
  await start(page); await wait(page, 'Export complete: 0 saved · 0 already saved');
  assert.equal(await disk(page, transcript), '');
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
    assert.equal(await disk(page, transcript), 'Known good');
    assert.equal(await disk(page, a.file.path), '');
  }
  state.data.set(a.file.download_url, () => { state.rev = 'changed'; return {body: 'abcd'}; });
  await start(page); await wait(page, 'timeline changed');
  assert.equal(await disk(page, transcript), 'Known good');
  assert.equal(await disk(page, a.file.path), 'abcd');
  await disk(page, transcript, 'Personal notes');
  await start(page); await wait(page, `Conflict at ${transcript}`);
  assert.equal(await disk(page, transcript), 'Personal notes');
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

test('two histories share a parent, never a marked archive directory', async t => {
  const {page, state} = await fixture(t);
  state.items = [message(1, 'First history')];
  await start(page); await wait(page, 'Export complete');
  state.archive = 'b'.repeat(32); state.items = [message(2, 'Second history')];
  await page.evaluate(name => { sessionStorage.parentFolder = name; }, directory);
  await start(page); await wait(page, 'not an existing Ferry export');
  assert.equal(await disk(page, transcript), 'First history');
  const entries = await page.evaluate(async name => {
    const dir = await (await navigator.storage.getDirectory()).getDirectoryHandle(name);
    return Array.fromAsync(dir.keys());
  }, directory);
  assert.deepEqual(entries.sort(), ['.ferry-export-v1', 'conversation.txt', 'files']);
  await page.evaluate(() => { delete sessionStorage.parentFolder; });
  await start(page); await wait(page, 'Export complete');
  const second = await page.evaluate(async name => {
    const dir = await (await navigator.storage.getDirectory()).getDirectoryHandle(name);
    return (await (await dir.getFileHandle('conversation.txt')).getFile()).text();
  }, `Ferry-${state.archive}`);
  assert.equal(second, 'Second history'); assert.equal(await disk(page, transcript), 'First history');
});

test('an explicit cancel releases the lock; another tab cannot start or queue a duplicate run', async t => {
  const {page, state, requests, queries, context, origin} = await fixture(t);
  const a = attachment(1, 1), b = attachment(2, 2); state.items = [a, b];
  let release;
  state.data.set(a.file.download_url, () => new Promise(resolve => { release = () => resolve({body: 'a'}); }));
  const other = await context.newPage(); await other.goto(origin); await other.locator('#export-button').click();
  const started = page.waitForRequest('**' + a.file.download_url);
  await start(page); await started;
  const folder = page.getByRole('region', {name: 'Folder export'});
  await folder.getByRole('button', {name: 'Cancel export'}).waitFor();
  await folder.getByRole('status').filter({hasText: 'Processing'}).waitFor();
  assert.deepEqual(await page.locator('#export-queue small').allTextContents(), ['Checking', 'Queued']);
  await start(other); await wait(other, 'Another Ferry tab is exporting');
  assert.equal(queries.length, 1);
  await page.locator('#export-cancel').click(); await wait(page, 'Export cancelled'); release();
  assert.equal(await disk(page, transcript), '');
  assert.deepEqual(requests, [a.file.download_url]);
  state.data.set(a.file.download_url, () => ({body: 'a'})); state.data.set(b.file.download_url, () => ({status: 401, body: ''}));
  await start(other); await other.getByText('This device is no longer connected.').waitFor();
  assert.equal(await other.locator('#export-page').isVisible(), false);
  assert.equal(await disk(page, transcript), '');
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
  assert.equal(await disk(page, transcript), '');
});

test('the English transcript leaves unowned and receipted legacy files alone; attachment receipts still work', async t => {
  const {page, state, requests} = await fixture(t);
  const a = attachment(1, 3);
  state.items = [a]; state.data.set(a.file.download_url, () => ({body: 'one'}));
  await disk(page, '.ferry-export-v1', marker);
  await disk(page, 'conversa.txt', 'unowned');
  await start(page); await wait(page, `${directory}/${transcript}`);
  assert.equal(await disk(page, 'conversa.txt'), 'unowned');
  assert.equal(await disk(page, transcript), a.entry);

  // Seed the previously shipped layout: identical bytes and committed proof,
  // but at its old file handle and receipt key. Don't change any attachment.
  await disk(page, 'conversa.txt', a.entry);
  await page.evaluate(async directory => {
    const dir = await (await navigator.storage.getDirectory()).getDirectoryHandle(directory);
    const handle = await dir.getFileHandle('conversa.txt'), file = await handle.getFile();
    const db = await new Promise((resolve, reject) => {
      const req = indexedDB.open('ferry-web-export'); req.onsuccess = () => resolve(req.result); req.onerror = () => reject(req.error);
    });
    const tx = db.transaction('receipts', 'readwrite'), store = tx.objectStore('receipts');
    const records = store.openCursor();
    records.onsuccess = () => {
      const cursor = records.result;
      if (!cursor) return;
      if (cursor.key[1] !== 'conversation.txt') return cursor.continue();
      store.put({...cursor.value, handle, modified: file.lastModified}, [cursor.key[0], 'conversa.txt']);
      cursor.delete();
    };
    await new Promise((resolve, reject) => { tx.oncomplete = resolve; tx.onabort = () => reject(tx.error); });
    db.close();
  }, directory);
  await disk(page, transcript, 'personal file');
  await page.reload(); await page.locator('#export-button').click();
  state.items.push(message(2, 'updated\n')); state.rev = 'later';
  await start(page); await wait(page, `Conflict at ${transcript}`);
  assert.equal(await disk(page, transcript), 'personal file');
  assert.equal(await disk(page, 'conversa.txt'), a.entry);
  await page.evaluate(async ({directory, transcript}) => {
    const dir = await (await navigator.storage.getDirectory()).getDirectoryHandle(directory);
    await dir.removeEntry(transcript); // Owner moves their personal file out of the way.
  }, {directory, transcript});
  await start(page); await wait(page, `${directory}/${transcript}`);
  assert.equal(await disk(page, transcript), a.entry + 'updated\n');
  assert.equal(await disk(page, 'conversa.txt'), a.entry);
  assert.deepEqual(requests, [a.file.download_url]);
});

async function checkDownload(page, button, name, bytes) {
  const [downloaded] = await Promise.all([page.waitForEvent('download'), button.click()]);
  assert.equal(await downloaded.failure(), null);
  assert.deepEqual(await readFile(await downloaded.path()), bytes);
  assert.equal(downloaded.suggestedFilename(), name, `Unexpected filename for ${downloaded.url()}`);
}

test('plain HTTP: prepared manifest downloads actual UTF-8 and original file bytes one click at a time', async t => {
  const ticket = '/api/v1/downloads/' + 'A'.repeat(43), name = 'épreuve 📎.bin';
  const bytes = Buffer.from([0, 0xff, 0x42, 0x0d, 0x0a, 0x80]), redemptions = [];
  const {page, state, queries, requests} = await fixture(t, {redeem(req, res) {
    redemptions.push([req.method, req.url, req.headers.authorization]);
    res.writeHead(200, {'Content-Type': 'application/octet-stream', 'Content-Disposition': `attachment; filename*=UTF-8''${encodeURIComponent(name)}`});
    res.end(bytes);
  }});
  await page.locator('#export-help').filter({hasText: 'ferry-export'}).waitFor();
  assert.equal(await page.locator('#export-start').isDisabled(), true);
  assert.deepEqual(queries, []); assert.deepEqual(requests, []);
  const a = attachment(2, bytes.length); a.file.name = name;
  const large = attachment(3, maxBytes);
  state.items = [message(1, 'São Paulo 👋\r\n\n'), a, large]; state.pageSize = 2;
  const post = a.file.download_url + '/link';
  state.data.set(post, () => ({status: 201, json: {url: ticket}}));
  await prepare(page); await wait(page, '2 attachments');
  assert.deepEqual(queries.map(q => [q.after, q.revision]), [['0', undefined], ['2', state.rev], ['3', state.rev]]);
  const files = page.locator('#export-files .export-item');
  for (const item of [a, large]) await page.getByRole('button', {name: `Download ${item.file.name}`, exact: true}).waitFor();
  assert.deepEqual(requests, []);
  await checkDownload(page, page.locator('#export-transcript'), transcript, Buffer.from(state.items.map(i => i.entry).join('')));
  assert.deepEqual(requests, []);
  await checkDownload(page, files.first(), a.file.name, bytes);
  assert.deepEqual(requests, [post]); assert.deepEqual(redemptions, [['GET', ticket, undefined]]);
  await wait(page, 'Check your browser');
  state.rev = 'recalled';
  await files.last().press('Enter'); await wait(page, 'timeline changed');
  assert.ok(await page.locator('#export-prepare').evaluate(e => e.matches(':focus-visible')));
  assert.deepEqual(requests, [post]); assert.equal(await files.count(), 0);
  state.items = []; await prepare(page); await wait(page, '0 attachments');
  assert.ok(!await page.locator('#export-pager').isVisible());
  await checkDownload(page, page.locator('#export-transcript'), transcript, Buffer.alloc(0));

  // With no transient activation left, hand the browser an ordinary link
  // instead of attempting another automatic download.
  await page.addInitScript(() => Object.defineProperty(navigator, 'userActivation', {value: {isActive: false}}));
  await page.reload(); await page.locator('#export-button').click();
  state.items = [a]; await prepare(page); await wait(page, '1 attachment');
  await files.first().click(); await wait(page, 'Ready:');
  assert.equal(redemptions.length, 1);
  await checkDownload(page, page.locator('#export-status a'), name, bytes);
  await page.locator('#export-cancel').click();
  assert.equal(await page.locator('#export-status a').count(), 0);
});

test('ordinary HTTP ZIP handoff: one request and one download even on a double click', async t => {
  const gets = [], downloads = [];
  const {page, state, requests, queries} = await fixture(t, {redeem(req, res) {
    gets.push([req.method, req.url, req.headers.authorization, req.headers.referer]);
    res.writeHead(200, {'Content-Disposition': `attachment; filename="${directory}.zip"`}); res.end('handoff');
  }});
  const zip = page.getByRole('button', {name: 'Download all (.zip)', exact: true});
  assert.equal(await page.evaluate(() => window.isSecureContext), false);
  assert.equal(await page.locator('#export-folder').isVisible(), false);
  state.data.set(zipPost, () => zipReply());
  page.on('download', d => downloads.push(d));
  await zip.hover(); await zip.focus();
  assert.deepEqual(requests, []); assert.deepEqual(gets, []); assert.deepEqual(downloads, []);
  const [d] = await Promise.all([page.waitForEvent('download'), zip.dblclick()]);
  assert.equal(d.suggestedFilename(), `${directory}.zip`);
  assert.equal(await readFile(await d.path(), 'utf8'), 'handoff');
  await page.locator('#export-zip-status').filter({hasText: 'ZIP requested.'}).waitFor();
  assert.equal(await page.locator('#export-zip-status a').count(), 0);
  assert.deepEqual(requests, [zipPost]); assert.deepEqual(queries, []);
  assert.deepEqual(gets, [['GET', zipPath, undefined, undefined]]); assert.equal(downloads.length, 1);
  await zip.focus();
  const [keyboard] = await Promise.all([page.waitForEvent('download'), page.keyboard.down('Enter')]);
  assert.equal(await keyboard.failure(), null);
  await page.keyboard.down('Enter'); await page.keyboard.up('Enter'); // Holding the key is one action.
  assert.deepEqual(requests, [zipPost, zipPost]); assert.equal(gets.length, 2); assert.equal(downloads.length, 2);
});

test('narrow screen: ZIP waits for preparation and file handoff, then replaces an idle list and its pending thumbnail', async t => {
  const gets = [], downloads = [];
  const {page, state, requests} = await fixture(t, {redeem(req, res) {
    gets.push([req.url, req.headers.authorization]);
    res.writeHead(200, {'Content-Disposition': 'attachment; filename="snapshot.zip"'}); res.end('snapshot');
  }});
  await page.setViewportSize({width: 320, height: 812});
  page.on('download', d => downloads.push(d.suggestedFilename()));
  const [file, image] = [attachment(1, 1), attachment(2, 123)]; image.file.name = 'preview.png';
  state.items = [file, image]; state.data.set(zipPost, () => zipReply());
  const zip = page.getByRole('button', {name: 'Download all (.zip)', exact: true});
  let resume;
  let notify;
  const waiting = new Promise(resolve => { notify = resolve; });
  await page.route('**/api/v1/export?after=0&*', async route => {
    await new Promise(done => { resume = done; notify(); });
    await route.fulfill({json: {archive_id: archive, revision: state.rev, items: state.items, next_cursor: 2, has_more: false}});
  }, {times: 1});
  await prepare(page); await observed(waiting, 'held manifest request');
  assert.ok(await zip.isDisabled()); await zip.dispatchEvent('click'); assert.deepEqual(requests, []);
  resume(); await wait(page, '2 attachments'); assert.ok(await zip.isEnabled());

  // Do not interrupt a deliberate individual request, even on a synthetic duplicate click.
  const post = file.file.download_url + '/link';
  const handoff = new Promise(resolve => state.data.set(post, () => new Promise(done => { resume = done; resolve(); })));
  await page.getByRole('button', {name: 'Download same.bin', exact: true}).click(); await observed(handoff, 'individual download handoff');
  assert.ok(await zip.isDisabled()); await zip.dispatchEvent('click'); assert.deepEqual(requests, [post]);
  resume({status: 503, json: {}}); await wait(page, 'Could not request'); assert.ok(await zip.isEnabled());

  let completePreview;
  const preview = new Promise(resolve => state.data.set(thumbnailPath(image), () => new Promise(done => { completePreview = done; resolve(); })));
  await page.getByRole('button', {name: 'Download preview.png', exact: true}).hover(); await observed(preview, 'thumbnail request before ZIP handoff');
  assert.deepEqual(downloads, []);
  const aborted = page.waitForEvent('requestfailed', r => r.url().endsWith(thumbnailPath(image)));
  await checkDownload(page, zip, 'snapshot.zip', Buffer.from('snapshot'));
  completePreview({status: 401, json: {}}); await aborted;
  await page.locator('#export-zip-status').filter({hasText: 'ZIP requested.'}).waitFor();
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  assert.equal(await page.locator('#export-files .export-item').count(), 0); assert.ok(await page.locator('#export-prepare').isEnabled());
  assert.deepEqual(requests, [post, thumbnailPath(image), zipPost]);
  assert.deepEqual(downloads, ['snapshot.zip']); assert.deepEqual(gets, [[zipPath, undefined]]);
});

test('cancelled ZIP navigation offers only the same ticket for an explicit manual handoff', async t => {
  const gets = [];
  const {page, state, requests, queries} = await fixture(t, {redeem(req, res) {
    gets.push([req.url, req.headers.authorization]);
    res.writeHead(200, {'Content-Disposition': 'attachment; filename="manual.zip"'}); res.end('manual');
  }});
  state.data.set(zipPost, () => zipReply());
  await page.addScriptTag({content: `document.addEventListener('click', e => {
    if (!e.isTrusted && e.target.pathname?.startsWith('/api/v1/export/downloads/')) e.preventDefault();
  })`});
  const link = page.locator('#export-zip-status a');
  await page.locator('#export-zip').click(); await link.waitFor();
  assert.equal(new URL(await link.getAttribute('href')).pathname, zipPath);
  assert.deepEqual(gets, []);
  await checkDownload(page, link, 'manual.zip', Buffer.from('manual'));
  assert.equal(await link.count(), 0);
  assert.deepEqual(requests, [zipPost]); assert.deepEqual(queries, []);
  assert.deepEqual(gets, [[zipPath, undefined]]);
});

test('ZIP fails closed on old servers, unsafe tickets or session loss; no separate downloads are started', async t => {
  const {page, state, requests, queries, origin} = await fixture(t);
  const status = page.locator('#export-zip-status');
  const replies = [{status: 404, body: 'Not Found'}, {status: 201, json: {url: zipPath, expires_at: 'not a timestamp'}}, ...[origin + zipPath, '//elsewhere.invalid' + zipPath, zipPath + '?key=any',
    zipPath + '#fragment', zipPath + '\n', zipPath.slice(0, -1), zipPath.replace('/export/', '/'), '/bad/..' + zipPath].map(zipReply)];
  await page.addScriptTag({content: `document.addEventListener('click', e => {
    if (e.target.tagName === 'A') { document.body.dataset.unexpectedLink = 'yes'; e.preventDefault(); }
  })`});
  for (const reply of replies) {
    state.data.set(zipPost, () => reply);
    await page.locator('#export-zip').click(); await status.filter({hasText: 'Separate files'}).waitFor();
    assert.ok(!await page.locator('#export-prepare').isDisabled());
    assert.equal(await status.locator('a').count(), 0);
  }
  state.data.set(zipPost, () => ({status: 401, json: {}}));
  await page.locator('#export-zip').click(); await page.getByText('This device is no longer connected.').waitFor();
  assert.equal(await status.textContent(), ''); assert.equal(await page.locator('#export-page').isVisible(), false);
  assert.equal(await page.locator('body').getAttribute('data-unexpected-link'), null);
  assert.deepEqual(queries, []); assert.deepEqual(requests, Array(replies.length + 1).fill(zipPost));
});

test('leaving Export or locking while ZIP JSON is pending cannot hand off a stale ticket', async t => {
  const {page, state, requests, queries} = await fixture(t);
  state.data.set(zipPost, () => zipReply());
  await page.addScriptTag({content: `const readJSON = Response.prototype.json;
    Response.prototype.json = async function() {
      const body = await readJSON.call(this);
      if (this.url.endsWith('/export/zip-link')) await new Promise(resolve => {
        window.releaseZIP = resolve; document.body.dataset.waiting = 'yes';
      });
      return body;
    };
    document.addEventListener('click', e => {
      if (e.target.tagName === 'A') { document.body.dataset.unexpectedLink = 'yes'; e.preventDefault(); }
    });`});
  for (const action of ['switch', 'lock']) {
    await page.locator('#export-zip').evaluate(b => { b.click(); b.click(); });
    await page.locator('body[data-waiting=yes]').waitFor();
    if (action === 'switch') {
      await page.locator('#timeline-button').click(); await page.locator('#export-button').click();
    } else {
      await page.evaluate(() => {
        localStorage.setItem('ferry.local-lock.v1', 'locked');
        dispatchEvent(new StorageEvent('storage', {storageArea: localStorage, key: 'ferry.local-lock.v1'}));
        // The upstream lock applies on the next opening. A suspended document
        // cancels its requests before the next opening presents the gate.
        dispatchEvent(new PageTransitionEvent('pagehide'));
        dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}));
      });
      await page.locator('#local-gate').waitFor();
    }
    await page.addScriptTag({content: `window.releaseZIP(); delete document.body.dataset.waiting;`});
    assert.equal(await page.locator('#export-zip-status').textContent(), '');
    assert.equal(await page.locator('body').getAttribute('data-unexpected-link'), null);
  }
  assert.deepEqual(requests, [zipPost, zipPost]); assert.deepEqual(queries, []);
});

test('preview candidates use bounded JPEG thumbnails; unsupported and oversized originals use only metadata', async t => {
  const {page, state, requests} = await fixture(t, {insecure: true});
  const bytes = await readFile(path.join(__dirname, 'assets/ferry-icon-64.png')), jpeg = await jpegBytes(page);
  const names = ['README', 'notes.txt', '<script>.svg', 'huge.jpg', 'empty.png', 'pier.PNG'];
  state.items = names.map((name, i) => {
    const item = attachment(i + 1, [123, 45, 10, 8 * 1024 * 1024 + 1, 0, bytes.length][i]);
    item.file.name = name; return item;
  });
  const preview = thumbnailPath(state.items.at(-1));
  state.data.set(preview, () => thumbnailReply(jpeg));
  state.data.set(state.items.at(-1).file.download_url, () => { throw new Error('Hover must not request original bytes'); });
  const downloads = []; page.on('download', d => downloads.push(d));
  await prepare(page); await wait(page, '6 attachments');
  const files = page.locator('#export-files .export-item');
  assert.ok(await page.locator('#export-transcript small').isVisible());
  assert.equal(await files.nth(4).locator('small').textContent(), 'Image · 0 B');
  for (const file of await files.all()) {
    assert.ok(await file.locator('small').isVisible());
    assert.equal(await file.locator('svg[aria-hidden=true]').count(), 1);
  }
  for (const file of (await files.all()).slice(0, -1)) await file.hover();
  await files.last().focus();
  await files.last().dispatchEvent('pointermove', {pointerType: 'touch', movementX: 2});
  assert.equal(await files.last().getAttribute('aria-busy'), null);
  assert.equal(await page.locator('#export-files img').count(), 0); assert.deepEqual(requests, []);
  await files.last().hover();
  const image = files.last().locator('img'); await image.waitFor();
  assert.equal(await image.evaluate(img => img.naturalWidth), 64);
  const url = await image.getAttribute('src');
  await page.addScriptTag({content: `const revoke = URL.revokeObjectURL; URL.revokeObjectURL = s => {
    if (s === ${JSON.stringify(url)}) document.body.dataset.revoked = 'yes'; revoke(s);
  };`});
  await files.first().hover(); await image.waitFor({state: 'detached'});
  assert.ok(await files.last().evaluate(b => b.matches(':focus')));
  assert.ok(await files.last().locator('small').isVisible());
  assert.equal(await page.locator('body').getAttribute('data-revoked'), 'yes');
  assert.deepEqual(requests, [preview]); assert.deepEqual(downloads, []);
});

test('laying out a download row under a stationary pointer is not a request to preview it', async t => {
  const {page, state, requests} = await fixture(t, {insecure: true});
  await page.setViewportSize({width: 1280, height: 1440});
  const png = await readFile(path.join(__dirname, 'assets/ferry-icon-64.png')), jpeg = await jpegBytes(page);
  const item = attachment(1, png.length); item.file.name = 'pier.png'; state.items = [item];
  state.data.set(thumbnailPath(item), () => thumbnailReply(jpeg));
  const prepare = page.locator('#export-prepare'), button = page.locator('#export-files .export-item');
  await prepare.press('Enter'); await button.waitFor();
  const box = await button.boundingBox(), x = box.x + box.width / 2, y = box.y + box.height / 2;
  await page.locator('#export-cancel').press('Enter'); await page.mouse.move(x, y);
  await prepare.press('Enter'); await button.waitFor();
  // Confirm actual hit testing, not just coincident coordinates calculated before a reflow.
  await page.waitForFunction(() => document.querySelector('#export-files .export-item')?.matches(':hover'));
  assert.ok(await button.locator('small').isVisible());
  assert.equal(await button.locator('img').count(), 0);
  assert.deepEqual(requests, []);
  await page.mouse.move(x + 4, y); await button.locator('img').waitFor();
  assert.deepEqual(requests, [thumbnailPath(item)]);
});

test('invalid thumbnail size, dimensions, MIME, expiry, image bytes or redirect retain the named original', async t => {
  const {page, state, requests} = await fixture(t);
  const png = await readFile(path.join(__dirname, 'assets/ferry-icon-64.png')), jpeg = await jpegBytes(page);
  const frame = jpeg.indexOf(Buffer.from([0xff,0xc0])); assert.ok(frame >= 0);
  const huge = Buffer.from(jpeg); huge.writeUInt16BE(513,frame+7);
  const corrupt = jpeg.subarray(0,frame+19); // Valid SOF dimensions, but no decodable image scan.
  const replies = [
    thumbnailReply(Buffer.alloc(384*1024+1)),
    thumbnailReply(huge),
    thumbnailReply(png,{contentType:'image/png'}),
    thumbnailReply(jpeg,{headers:{'X-Ferry-Preview-Max-Age':'0'}}),
    thumbnailReply(corrupt),
    {status:302,headers:{location:'https://elsewhere.invalid/image'}},
  ];
  for (const reply of replies) {
    const item = attachment(state.items.length+1,png.length); item.file.name = `fault-${item.sequence}.png`;
    state.items.push(item); state.data.set(thumbnailPath(item), () => reply);
    state.data.set(item.file.download_url, () => { throw new Error('An invalid thumbnail cannot request the original'); });
  }
  await prepare(page); await wait(page, '6 attachments');
  await page.addScriptTag({content: `const create = URL.createObjectURL, revoke = URL.revokeObjectURL;
    URL.createObjectURL = blob => { document.body.dataset.created = String(1 + Number(document.body.dataset.created || 0)); return create(blob); };
    URL.revokeObjectURL = url => { document.body.dataset.released = url; revoke(url); };`});
  for (const item of state.items) {
    const button = page.getByRole('button', {name:`Download ${item.file.name}`,exact:true});
    const issued = page.waitForRequest(r => new URL(r.url()).pathname === thumbnailPath(item));
    await Promise.all([issued,button.hover()]); // Fetch rejects redirects without exposing a response.
    await button.and(page.locator(':not([aria-busy])')).waitFor();
    assert.ok(await button.locator('small').isVisible()); assert.equal(await button.locator('img').count(),0);
    assert.equal(await button.isEnabled(),true,'an unavailable derivative must leave its original download available');
  }
  assert.deepEqual(requests,state.items.map(thumbnailPath));
  assert.equal(await page.locator('body').getAttribute('data-created'),'1'); // Only the corrupt JPEG reached the decoder.
  assert.match(await page.locator('body').getAttribute('data-released'),/^blob:/);
});

test('a changing or oversized transcript is never offered partially; attachments page independently', async t => {
  const {page, state, requests, queries} = await fixture(t, {insecure: true});
  await page.setViewportSize({width: 320, height: 640});
  const text = 'x'.repeat(65536);
  state.items = Array.from({length: 513}, (_, i) => message(i + 1, text));
  for (let i = 0; i < 51; i++) state.items.push(attachment(i + 514, 0));
  await page.route('**/api/v1/export?after=25&*', r => r.fulfill({status: 409, json: {}}), {times: 1});
  await prepare(page); await wait(page, 'timeline changed');
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  await prepare(page); await wait(page, '51 attachments');
  assert.equal(await page.locator('#export-transcript').isDisabled(), true);
  assert.match(await page.locator('#export-transcript').textContent(), /exceeds 32 MiB/);
  const pager = page.getByRole('navigation', {name: 'Attachment pages'});
  const prev = pager.getByRole('button', {name: 'Previous'}), next = pager.getByRole('button', {name: 'Next'});
  const pageNumber = pager.getByRole('status'), reads = queries.length;
  const bounds = await pager.boundingBox();
  for (const control of [prev, pageNumber, next]) {
    const box = await control.boundingBox();
    assert.ok(box.x >= bounds.x && box.x + box.width <= bounds.x + bounds.width + 1 && box.x + box.width <= 320);
    if (control !== pageNumber) assert.ok(box.width >= 44 && box.height >= 44);
  }
  async function verify(number) {
    assert.equal(await pageNumber.textContent(), `Page ${number} of 3`);
    assert.equal(await prev.isDisabled(), number === 1); assert.equal(await next.isDisabled(), number === 3);
    const offset = (number - 1) * 25;
    const labels = await page.locator('#export-files .export-item').evaluateAll(bs => bs.map(b => b.getAttribute('aria-labelledby')));
    assert.deepEqual(labels, state.items.slice(513 + offset, 513 + offset + 25).map(item => `export-name-${item.id}`));
  }
  await verify(1); await next.press('Enter'); await verify(2);
  assert.ok(await next.evaluate(b => b.matches(':focus-visible')));
  await next.press('Space'); await verify(3);
  assert.ok(await pageNumber.evaluate(n => n.matches(':focus-visible')));
  await page.keyboard.press('Shift+Tab'); assert.ok(await prev.evaluate(b => b.matches(':focus-visible')));
  await page.keyboard.press('Enter'); await verify(2); await prev.press('Enter'); await verify(1);
  assert.equal(queries.length, reads); assert.deepEqual(requests, []);
  await page.locator('#export-cancel').press('Enter'); state.items = state.items.slice(-25);
  await prepare(page); await wait(page, '25 attachments');
  assert.ok(!await pager.isVisible()); assert.equal(await page.locator('#export-files .export-item').count(), 25);
});

test('a page change discards the thumbnail and manual link, not the complete transcript', async t => {
  const {page, state, requests, queries} = await fixture(t, {insecure: true});
  const png = await readFile(path.join(__dirname, 'assets/ferry-icon-64.png')), jpeg = await jpegBytes(page);
  for (let i = 1; i <= 26; i++) state.items.push(message(2 * i - 1, `Crossing ${i}\n`), attachment(2 * i, png.length));
  const chosen = state.items.at(-1); chosen.file.name = 'far-bank.png';
  const original = chosen.file.download_url, post = original + '/link';
  state.data.set(original + '/thumbnail', () => thumbnailReply(jpeg));
  let release;
  const issued = new Promise(resolve => state.data.set(post, () => new Promise(done => { release = done; resolve(); })));
  await prepare(page); await wait(page, '26 attachments');
  const next = page.locator('#export-next'), prev = page.locator('#export-prev');
  await next.press('Enter');
  const row = page.getByRole('button', {name: 'Download far-bank.png', exact: true});
  assert.deepEqual(requests, []);
  await checkDownload(page, page.locator('#export-transcript'), transcript, Buffer.from(state.items.map(i => i.entry).join('')));
  // Instrument the app's globals, not the driver's isolated evaluation world.
  await page.addScriptTag({content: `(() => {
    Object.defineProperty(navigator, 'userActivation', {value: {isActive: false}});
    const revoke = URL.revokeObjectURL;
    URL.revokeObjectURL = url => { document.body.dataset.revoked = url; revoke(url); };
  })();`});
  await row.press('Enter'); await observed(issued, 'expected request handler');
  await prev.dispatchEvent('click'); // Paging must not hide a file mid-handoff.
  assert.equal(await page.locator('#export-page-number').textContent(), 'Page 2 of 2');
  release({status: 201, json: {url: '/api/v1/downloads/' + 'A'.repeat(43)}});
  await wait(page, 'Ready:'); const link = await page.locator('#export-status a').elementHandle();
  const button = await row.elementHandle(), reads = queries.length;
  await row.hover(); await row.locator('img').waitFor();
  const thumbnail = await row.locator('img').getAttribute('src');
  await prev.evaluate(b => b.click()); // Keep the pointer stationary over the image.
  assert.equal(await page.locator('body').getAttribute('data-revoked'), thumbnail);
  assert.equal(await page.locator('#export-status a').count(), 0);
  await wait(page, '26 attachments');
  assert.equal(await link.evaluate(a => a.dispatchEvent(new MouseEvent('click', {cancelable: true}))), false);
  await button.evaluate(b => { b.click(); b.dispatchEvent(new PointerEvent('pointermove', {pointerType: 'mouse', movementX: 1})); });
  await next.press('Enter'); await row.waitFor(); // Returning creates a new row, not the previous handoff.
  assert.equal(await page.locator('#export-files img, #export-status a').count(), 0);
  assert.equal(queries.length, reads); assert.deepEqual(requests, [post, original + '/thumbnail']);
});

test('leaving an item or page, closing, locking or replacing the identity aborts a pending preview', async t => {
  const {page, state, requests} = await fixture(t);
  const a = attachment(1, 123); a.file.name = 'held.jpg';
  state.items = [a, ...Array.from({length: 25}, (_, i) => attachment(i + 2, 1))];
  const downloads = []; page.on('download', d => downloads.push(d));
  for (const action of ['leave', 'page', 'close', 'identity', 'lock']) {
    await prepare(page); await wait(page, '26 attachments');
    let release;
    const issued = new Promise(resolve => state.data.set(thumbnailPath(a), () => {
      resolve(); return new Promise(done => { release = () => done({status: 401, json: {}}); });
    }));
    const aborted = page.waitForEvent('requestfailed', r => r.url().endsWith(thumbnailPath(a)));
    await page.locator('#export-files .export-item').first().hover(); await observed(issued, 'expected request handler');
    if (action === 'leave') await page.locator('#export-transcript').hover();
    if (action === 'page') await page.locator('#export-next').evaluate(b => b.click());
    if (action === 'close') await page.locator('#export-cancel').evaluate(b => b.click());
    if (action === 'identity' || action === 'lock') await page.evaluate(action => {
      const key = action === 'identity' ? 'ferry_device_token' : 'ferry.local-lock.v1';
      if (action === 'identity') localStorage.removeItem(key); else localStorage.setItem(key, 'locked');
      dispatchEvent(new StorageEvent('storage', {key, storageArea: localStorage}));
      if (action === 'lock') {
        dispatchEvent(new PageTransitionEvent('pagehide'));
        dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}));
      }
    }, action);
    release(); await aborted;
    assert.equal(await page.locator('#export-files img').count(), 0);
    if (action === 'leave' || action === 'page') await page.locator('#export-cancel').click();
    if (action === 'identity') {
      await page.locator('#access-error').filter({hasText: 'saved connection changed'}).waitFor();
      await page.reload(); await page.locator('#export-button').click();
    }
    if (action === 'lock') await page.locator('#local-gate').waitFor();
  }
  assert.deepEqual(requests, Array(5).fill(thumbnailPath(a))); assert.deepEqual(downloads, []);
});

test('folder permission failure offers explicit downloads; malformed manifest or ticket never navigates', async t => {
  const {page, state, requests, queries} = await fixture(t);
  await page.evaluate(() => { sessionStorage.denyFolder = 'yes'; });
  await start(page); await wait(page, 'Folder denied');
  assert.deepEqual(queries, []);
  const a = attachment(1, maxBytes + 1); state.items = [a];
  await prepare(page); await wait(page, 'Invalid export manifest');
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  a.file.size = 0;
  await prepare(page); await wait(page, '1 attachment');
  state.data.set(a.file.download_url + '/link', () => ({status: 201, json: {url: 'https://example.invalid/leak'}}));
  await page.locator('#export-files .export-item').click(); await wait(page, 'Invalid download link');
  assert.deepEqual(requests, [a.file.download_url + '/link']);
  state.data.set(a.file.download_url + '/link', () => ({status: 401, json: {}}));
  await page.locator('#export-files .export-item').click(); await page.getByText('This device is no longer connected.').waitFor();
  assert.equal(await page.locator('#export-files .export-item').count(), 0);
});

test('cancel, navigation and local lock discard pending preparation or ticket without handing off a download', async t => {
  const {page, state, requests} = await fixture(t, {insecure: true});
  const a = attachment(1, 1); state.items = [a];
  const downloads = []; page.on('download', d => downloads.push(d.suggestedFilename()));
  let release;
  const pending = new Promise(resolve => { release = resolve; });
  await page.route('**/api/v1/export?*', async route => { await pending; await route.abort(); }, {times: 1});
  const reading = page.waitForRequest('**/api/v1/export?*');
  await prepare(page); await reading;
  await page.locator('#export-cancel').click(); await wait(page, 'Download list closed'); release();
  await prepare(page); await wait(page, '1 attachment');
  await page.locator('#timeline-button').click(); await page.locator('#export-button').click();
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  await prepare(page); await wait(page, '1 attachment');
  const post = a.file.download_url + '/link';
  let reply;
  state.data.set(post, () => new Promise(resolve => { reply = resolve; }));
  const issued = page.waitForRequest('**' + post);
  await page.locator('#export-files .export-item').click(); await observed(issued, 'expected request handler');
  await page.evaluate(() => {
    localStorage.setItem('ferry.local-lock.v1', 'locked');
    dispatchEvent(new StorageEvent('storage', {storageArea: localStorage, key: 'ferry.local-lock.v1'}));
        // The upstream lock applies on the next opening. A suspended document
        // cancels its requests before the next opening presents the gate.
        dispatchEvent(new PageTransitionEvent('pagehide'));
        dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}));
  });
  await page.locator('#local-gate').waitFor();
  reply({status: 201, json: {url: '/api/v1/downloads/' + 'C'.repeat(43)}});
  assert.equal(await page.locator('#export-files .export-item').count(), 0);
  assert.deepEqual(downloads, []); assert.deepEqual(requests, [post]);
});
