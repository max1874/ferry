// Search uses the real Web UI with a controlled same-origin server and polling clock.
const {test} = require('node:test');
const {clickMessageAction, openChatView} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const msg = (sequence, text = `Text ${sequence}`) => ({id: `m${sequence}`, sequence, kind: 'text', text,
  sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'});
const edited = (m, text, version) => ({...m, text, edit_sequence: version, edited_by: 'Editor'});
const file = {...msg(72), kind: 'file', file: {name: '<img src=x>.png', size: 9 * 1024 * 1024, media_type: 'image/png'}};
const hits = (messages, more = false) => ({json: {messages, favorite_changes: [], has_more: more, next_before: more ? messages.at(-1).sequence : 0}});
const feed = (messages, cursor, changes = {}) => ({messages, next_cursor: cursor, next_edit_cursor: 0, next_retraction_cursor: 0, next_favorite_cursor: 0, favorite_changes: [], retracted_ids:[], edited_messages:[], ...changes});
const status = (p, text) => p.locator('#search-status').filter({hasText: text}).waitFor();
const results = '#search-results .message-result';
const open = (p, id) => p.locator(`${results}[data-message-id="${id}"] .go-to-message`).click();
const submit = p => p.locator('#search-submit').click();
const poll = p => p.evaluate(() => window.dispatchEvent(new Event('test-poll')));

async function fixture(t, holdRequests = false) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage();
  const state = {feed: feed([msg(250)], 250), search: () => hits([]), locate: () => ({json: {messages: []}})};
  const searches = [], lookups = [], polls = [], unexpected = [], errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => { assert.deepEqual(errors, []); assert.deepEqual(unexpected, []); });
  await page.addInitScript(holdRequests => {
    const orig = window.setInterval;
    window.setInterval = (fn, ms, ...args) => {
      if (ms !== 1500) return orig(fn, ms, ...args);
      window.addEventListener('test-poll', fn);
      return 0;
    };
    if (!holdRequests) return;
    // Deliver a response even after abort, to test ownership independently of the transport.
    const fetch = window.fetch;
    window.fetch = (url, opts) => {
      const query = new URL(url, location.href).searchParams;
      if (query.get('q') === 'held' || (query.get('after') === '4' && query.get('limit') === '1' && query.get('live_only') === '1')) {
        delete document.body.dataset.aborted;
        opts.signal.addEventListener('abort', () => { document.body.dataset.aborted = 'yes'; }, {once: true});
        return new Promise(resolve => window.addEventListener('test-release', ({detail: {body, status}}) => {
          resolve(new Response(JSON.stringify(body), {status}));
        }, {once: true}));
      }
      return fetch(url, opts);
    };
  }, holdRequests);
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin === 'http://localhost') {
      if (req.method() === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
      if (p === '/api/v1/access') return route.fulfill({json: {password_required: false}});
      if (p === '/api/v1/access/join') return route.fulfill({headers:{'X-Ferry-History':'1'}, json: {token: 'test', device: {name: 'PC'}}});
      if (p === '/api/v1/messages/m71/link-preview') return route.fulfill({json:{title:'Repository handbook'}});
      const q = Object.fromEntries(url.searchParams);
      if (p === '/api/v1/search' || p === '/api/v1/messages') {
        assert.equal(req.method(), 'GET');
        assert.equal(req.headers().authorization, 'Bearer test');
        if (p === '/api/v1/search') { searches.push(q); return route.fulfill(await state.search(q)); }
        if (q.limit === '1') { lookups.push(q); return route.fulfill(await state.locate(q)); }
        polls.push(q);
        if (q.history === 'timeline') return route.fulfill({json: {...state.feed, messages:[msg(250)], has_more:true, next_before:250}});
        return route.fulfill({json: state.feed});
      }
      if (!p.startsWith('/api/')) return route.fulfill({path: path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
    }
    unexpected.push(req.url()); return route.abort();
  });
  await page.goto('http://localhost/');
  await page.locator('article[data-message-id="m250"]').waitFor();
  return {page, state, searches, lookups, polls};
}

test('explicit local search: validate terms, render message bodies safely and page the submitted query even after input changes', async t => {
  const {page, state, searches} = await fixture(t);
  await openChatView(page, 'search');
  const query = page.locator('#search-query'), kind = page.locator('#search-kind');
  assert.equal(await query.evaluate(el => document.activeElement === el), true);
  await submit(page); await status(page, 'Enter text or choose a type');
  await query.fill('猫'.repeat(86)); await submit(page); await status(page, '256 UTF-8 bytes');
  assert.deepEqual(searches, []);
  const term = 'Σ猫 &  100%+#?';
  const lateMatch = 'outside the snippet '.repeat(30) + term.replace('Σ', 'ς') + ' https://github.com/example/repo';
  const first = [file, edited(msg(71), lateMatch, 2), ...Array.from({length: 48}, (_, i) => msg(70-i))];
  let next = {status: 503, json: {error: {message: 'Search busy'}}};
  state.search = q => q.before === '0' ? hits(first, true) : next;
  await query.fill(term); await submit(page); await status(page, '50 shown');
  assert.equal(await page.locator(`${results} .file-title`).textContent(), file.file.name);
  assert.match(await page.locator(`${results} .match-context`).textContent(), /^Match: ….*猫 &  100%\+#\?/);
  assert.match(await page.locator(`${results} .message-head`).nth(1).textContent(), /Peer.*Edited by Editor/);
  assert.equal(await page.locator(`${results} .message-text`).first().textContent(), lateMatch);
  await page.locator('#search-results .message-text a').scrollIntoViewIfNeeded();
  await page.locator('#search-results').getByText('Repository handbook',{exact:true}).waitFor();
  assert.equal(await page.locator('#search-results img').count(), 0);
  await query.fill('next query'); await kind.selectOption('document');
  await page.locator('#search-more').click(); await status(page, 'Search busy');
  assert.equal(await page.locator(results).count(), 50);
  next = {json: {messages: [msg(22)], favorite_changes: [], has_more: true, next_before: 42}};
  await page.locator('#search-more').click(); await status(page, 'Invalid search cursor');
  assert.equal(await page.locator(results).count(), 50);
  next = hits([msg(22)]);
  await page.locator('#search-more').click(); await status(page, '51 shown');
  assert.equal(await page.locator('#search-more').isVisible(), false);
  assert.deepEqual(searches, ['0', '23', '23', '23'].map(before => ({q: term, kind: 'all', before, limit: '50'})));
  assert.deepEqual(await page.locator(results).evaluateAll(els => els.map(el => el.dataset.messageId)), [...first, msg(22)].map(m => m.id));
  state.search = () => hits([]);
  await query.fill('');
  for (const filter of ['media', 'document', 'link', 'music', 'voice', 'gif']) {
    await kind.selectOption(filter); await submit(page); await status(page, 'No matching messages');
    assert.deepEqual(searches.at(-1), {q: '', kind: filter, before: '0', limit: '50'});
    assert.equal(await page.locator(results).count(), 0);
  }
});

test('Search offers the timeline filter categories and narrows a text query by any of them', async t => {
  const {page, state, searches} = await fixture(t);
  const options = sel => page.locator(`${sel} option`).evaluateAll(os => os.map(o => [o.value, o.textContent]));
  await page.locator('#timeline-filter').click();
  const filter = await page.locator('#timeline-filter-menu [role="menuitemcheckbox"]').evaluateAll(es => es.map(e => [e.dataset.value || 'all', e.textContent]));
  assert.deepEqual(filter.map(([value]) => value), ['all', 'media', 'document', 'link', 'music', 'voice', 'gif']);
  await page.keyboard.press('Escape');
  // The bar shortcut opens Search and focuses the query; Timeline stays marked as its section.
  await page.getByRole('group', {name: 'Timeline controls'}).getByRole('button', {name: 'Search', exact: true}).click();
  await page.locator('#search-query:focus').waitFor();
  assert.equal(await page.locator('#search-button').count(), 0, 'Search is not a sidebar destination');
  assert.equal(await page.locator('#timeline-button').getAttribute('aria-current'), 'true');
  assert.equal(await page.locator('#conversation').isVisible(), false);
  assert.deepEqual(await options('#search-kind'), filter, 'Same wire values, labels and order as the filter');
  await page.locator('#search-page').getByRole('button', {name: 'Back to timeline', exact: true}).click();
  await page.locator('#conversation').waitFor();
  assert.ok(await page.locator('#chat-search').evaluate(el => el === document.activeElement), 'Focus returns to the Search shortcut');
  await openChatView(page, 'search');
  state.search = () => hits([]);
  const query = page.locator('#search-query'), kind = page.locator('#search-kind');
  await submit(page); await status(page, 'Enter text or choose a type other than All.');
  assert.deepEqual(searches, []);
  for (const [value, label] of filter) {
    await query.fill('crossing'); await kind.selectOption(value); await submit(page); await status(page, 'No matching messages');
    assert.deepEqual(searches.at(-1), {q: 'crossing', kind: value, before: '0', limit: '50'});
    assert.equal(await page.locator('#search-heading').textContent(), `Results: ${label} · “crossing”`);
  }
  await kind.evaluate(s => { s.options[1].value = 'image'; s.value = 'image'; }); // A value outside the list is never sent.
  await submit(page); await status(page, 'Choose a message type from the list.');
  assert.equal(searches.length, filter.length);
});

test('an unloaded old hit opens its current original in order without losing drafts or advancing poll cursors', async t => {
  const {page, state, lookups, polls} = await fixture(t);
  await page.locator('#text').fill('unsent text');
  await page.locator('#file').setInputFiles({name: 'queued.bin', mimeType: 'text/plain', buffer: Buffer.from('draft')});
  await clickMessageAction(page.locator('article[data-message-id="m250"]'), 'Edit'); await page.locator('.edit-text').fill('unsaved edit');
  const old = msg(12, 'old search hit'), current = edited(old, 'now corrected', 9);
  state.search = () => hits([old]);
  state.locate = () => ({status: 503, json: {error: {message: 'Read failed'}}});
  await openChatView(page, 'search'); await page.locator('#search-query').fill('hit'); await submit(page);
  await open(page, old.id); await status(page, 'Read failed');
  assert.equal(await page.locator('#messages article[data-message-id="m12"]').count(), 0);
  state.locate = () => ({json: {messages: [current]}});
  await open(page, old.id);
  const target = page.locator('#messages article[data-message-id="m12"]:focus');
  await target.waitFor();
  assert.equal(await target.locator('.message-text').textContent(), current.text);
  assert.equal(await target.evaluate(el => el.getBoundingClientRect().top >= 0 && el.getBoundingClientRect().top < innerHeight), true);
  assert.equal(await page.locator('#timeline-button').getAttribute('aria-current'), 'page');
  assert.deepEqual(lookups, Array(2).fill({after: '11', limit: '1', live_only: '1'}));
  assert.equal(await page.locator('#text').inputValue(), 'unsent text');
  assert.deepEqual(await page.locator('.file-name').allTextContents(), ['queued.bin']);
  assert.equal(await page.locator('.edit-text').inputValue(), 'unsaved edit');
  state.feed = feed([old, msg(251)], 251);
  await poll(page); await page.locator('article[data-message-id="m251"]').waitFor();
  assert.deepEqual(await page.locator('#messages .message-text').allTextContents(), [current.text, 'Text 250', 'Text 251']);
  assert.deepEqual([polls[1].after, polls[1].after_edit, polls[1].after_retraction], ['250', '0', '0']);
});

test('recalls and edits invalidate hits, including stale pages received after the poll; a missing original never opens its neighbor', async t => {
  const {page, state} = await fixture(t);
  const a = msg(10), b = msg(9), c = msg(8);
  state.search = q => q.before === '0' ? hits([a, b], true) : hits([c, msg(7)]);
  await openChatView(page, 'search'); await page.locator('#search-kind').selectOption('link'); await submit(page);
  await status(page, '2 shown');
  state.feed = feed([], 250, {edited_messages: [edited(a, 'changed', 1)], next_edit_cursor: 1,
    retracted_ids: [b.id, c.id], next_retraction_cursor: 2});
  await poll(page); await status(page, 'timeline changed');
  assert.equal(await page.locator(results).count(), 0);
  await page.locator('#search-more').click(); await status(page, '1 shown');
  state.locate = () => ({json: {messages: [msg(11)]}});
  await open(page, 'm7'); await status(page, 'no longer available');
  assert.equal(await page.locator(results).count(), 0);
  assert.equal(await page.locator('#conversation').isVisible(), false);
  assert.deepEqual(await page.locator('article.message .message-text').allTextContents(), ['Text 250']);
});

test('an observed edit invalidates an old hit even while its original lookup is pending', async t => {
  const {page, state} = await fixture(t, true), old = msg(5,'match');
  state.search = () => hits([old]);
  await openChatView(page, 'search'); await page.locator('#search-query').fill('match'); await submit(page);
  await open(page, old.id); await status(page,'Finding the message');
  state.feed = feed([],250,{edited_messages:[edited(old,'unrelated',2)], next_edit_cursor:2});
  await poll(page); await page.locator(results).waitFor({state:'detached'});
  await page.evaluate(body => window.dispatchEvent(new CustomEvent('test-release',{detail:{body,status:200}})), {messages:[old]});
  await status(page,'no longer available');
  assert.equal(await page.locator('#conversation').isVisible(), false);
  assert.equal(await page.locator('#messages article[data-message-id="m5"]').count(), 0);
});

test('replacing a search, leaving during a jump and losing the session cancel the old work', async t => {
  const {page, state} = await fixture(t, true);
  const release = (status, body) => page.evaluate(detail => window.dispatchEvent(new CustomEvent('test-release', {detail})), {status, body});
  const query = page.locator('#search-query');
  state.search = () => hits([msg(5)]);
  await openChatView(page, 'search'); await query.fill('held'); await submit(page);
  await query.fill('fresh'); await submit(page); await status(page, '1 shown');
  assert.equal(await page.locator('body').getAttribute('data-aborted'), 'yes');
  await release(401, {});
  await open(page, 'm5'); await status(page, 'Finding the message');
  await page.locator('#export-button').click();
  assert.equal(await page.locator('body').getAttribute('data-aborted'), 'yes');
  await release(200, {messages: [msg(5)]});
  assert.equal(await page.locator('#export-page').isVisible(), true);
  assert.equal(await page.locator('article[data-message-id="m5"]').count(), 0);
  await openChatView(page, 'search');
  assert.equal(await query.inputValue(), 'fresh');
  assert.equal(await page.locator(results).count(), 0);
  state.search = () => ({status: 401, json: {}});
  await submit(page); await page.locator('#access-error').filter({hasText: 'no longer connected'}).waitFor();
  assert.equal(await page.locator('#search-page').isVisible(), false);
  await page.getByRole('button', {name: 'Enter Ferry'}).click();
  await openChatView(page, 'search');
  assert.equal(await query.inputValue(), '');
  assert.equal(await page.locator('#search-kind').inputValue(), 'all');
  assert.equal(await page.locator(results).count(), 0);
});
