// Real Web UI, deterministic timeline pages and independently delivered PUT replies.
const {test} = require('node:test');
const {openMessageActions, clickMessageAction} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const msg = i => ({id: `m${i}`, sequence: i, kind: 'text', text: `Message ${i}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'});
const change = (id, favorite, sequence) => ({id, favorite, sequence});
const pageOf = (messages, next_cursor, favorite_changes, next_favorite_cursor, extra = {}) => ({json: {
  messages, next_cursor, favorite_changes, next_favorite_cursor, next_edit_cursor: 0, ...extra}});
const row = (p,id) => p.locator(`article[data-message-id="${id}"]`);
const hit = (p,id) => p.locator(`#favorites-results [data-message-id="${id}"]`);
const starName = on => on ? 'Remove from favorites' : 'Add to favorites';
const toggle = (p,id,on) => clickMessageAction(row(p,id), starName(on));
async function star(p,id,on) {
  const actions = await openMessageActions(row(p,id));
  const button = actions.getByRole('button', {name:starName(on), exact:true});
  await button.waitFor();
  return button;
}
const status = (p,text) => p.locator('#favorites-status').filter({hasText:text}).waitFor();
const poll = p => p.evaluate(() => window.dispatchEvent(new Event('test-poll')));
const deferred = () => { let resolve; const promise = new Promise(r => {resolve = r;}); return {resolve, promise}; };

async function fixture(t, api) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage(), polls = [], writes = [], unexpected = [], errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => {assert.deepEqual(errors, []); assert.deepEqual(unexpected, []);});
  await page.addInitScript(() => {
    const interval = window.setInterval;
    window.setInterval = (fn, ms, ...args) => {
      if (ms !== 1500) return interval(fn, ms, ...args);
      window.addEventListener('test-poll', fn); return 0;
    };
  });
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin === 'http://localhost') {
      if (p === '/api/v1/access') return route.fulfill({json:{password_required:false}});
      if (p === '/api/v1/access/join') return route.fulfill({json:{token:'test', device:{name:'PC'}}});
      if (p === '/api/v1/messages') {
        assert.equal(req.headers().authorization, 'Bearer test');
        polls.push(Object.fromEntries(url.searchParams));
        return route.fulfill(await api.list(polls.length));
      }
      const match = p.match(/^\/api\/v1\/messages\/(\w+)\/favorite$/);
      if (match && req.method() === 'PUT') {
        assert.equal(req.headers().authorization, 'Bearer test');
        const body = req.postDataJSON();
        assert.deepEqual(Object.keys(body), ['favorite']);
        writes.push([match[1], body.favorite]);
        return route.fulfill(await api.put(writes.length));
      }
      if (!p.startsWith('/api/')) return route.fulfill({path:path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
    }
    unexpected.push(req.url()); return route.abort();
  });
  await page.goto('http://localhost/'); await page.locator('#favorites-button').waitFor();
  return {page, polls, writes};
}

test('favorite-only pages drain; stars can arrive before creations, with live inert results and distinct catch-up/error/empty states', async t => {
  const first = deferred(), second = deferred();
  let feed;
  const {page, polls} = await fixture(t, {list: n => n === 1 ? first.promise : n === 2 ? second.promise : feed});
  await page.locator('#favorites-button').click(); await status(page, 'Catching up');
  const batch = Array.from({length:200}, (_,i) => change(`m${i+2}`, i === 0, i+1));
  const draining = page.waitForRequest(r => new URL(r.url()).searchParams.get('after_favorite') === '200');
  first.resolve(pageOf([msg(1)], 1, batch, 200)); await draining;
  await status(page, 'Catching up');
  const image = {...msg(2), kind:'file', file:{name:'<img src=x>.png', media_type:'image/png', size:10}};
  second.resolve(pageOf([image], 2, [change('m1', true, 201)], 201)); await status(page, '2 favorites');
  const snippets = page.locator('#favorites-results .result-snippet');
  assert.deepEqual(await snippets.allTextContents(), [image.file.name, 'Message 1']);
  feed = pageOf([], 2, [change('m2', false, 202)], 202, {edited_messages:[{...msg(1), text:'https://youtu.be/jNQXAC9IVRw', edit_sequence:1, edited_by:'Editor'}], next_edit_cursor:1});
  await poll(page); await hit(page,'m1').filter({hasText:'Edited by Editor'}).waitFor();
  assert.deepEqual(await snippets.allTextContents(), ['https://youtu.be/jNQXAC9IVRw']);
  assert.equal(await page.locator('#favorites-results img, #favorites-results a, #favorites-results ferry-link-preview').count(), 0);
  feed = pageOf([], 2, [change('m1',false,203),change('m2',true,201)], 203);
  await poll(page); await status(page, 'Invalid favorite changes');
  assert.equal(await snippets.count(), 1); // No partial merge or cursor advance.
  feed = {status:503, json:{error:{message:'Offline now'}}};
  await poll(page); await status(page, 'Could not sync favorites: Offline now');
  assert.equal(await snippets.count(), 1);
  feed = pageOf([], 2, [change('m1', true, 203)], 203, {retracted_ids:['m1'], next_retraction_cursor:1});
  await poll(page); await status(page, 'No favorites yet');
  assert.equal(await snippets.count(), 0);
  assert.deepEqual(polls.map(q => q.after_favorite), ['0','200','201','202','202','202']);
});

test('PUT never advances the poll cursor; newer per-ID state wins and a jump preserves checked rows and drafts', async t => {
  const held = deferred(); let feed = pageOf([msg(1), msg(2)], 2, [], 0);
  const {page, polls, writes} = await fixture(t, {list: () => feed, put: n => [held.promise,
    {status:503, json:{error:{message:'Try again'}}}, {json:change('m2',false,5)}, {json:change('m1',false,0)}][n-1]});
  await toggle(page,'m1',false);
  assert.equal(await (await star(page,'m1',false)).isDisabled(), true);
  feed = pageOf([], 2, [change('m2',true,2),change('m1',false,3)], 3);
  await poll(page); await star(page,'m2',true);
  held.resolve({json:change('m1',true,1)});
  const firstStar = await star(page,'m1',false);
  await row(page,'m1').locator('.favorite-action:not(:disabled)').waitFor();
  assert.equal(await firstStar.getAttribute('aria-pressed'), 'false');
  await toggle(page,'m2',true); await row(page,'m2').locator('.favorite-error').filter({hasText:'Try again'}).waitFor();
  await toggle(page,'m2',true); await star(page,'m2',false);
  feed = pageOf([], 2, [change('m1',true,4),change('m2',false,5)], 5);
  await poll(page); await star(page,'m1',true);
  assert.deepEqual(polls.map(p => p.after_favorite), ['0','0','3']);
  await toggle(page,'m1',true); await star(page,'m1',true);
  await row(page,'m1').locator('.favorite-action:not(:disabled)').waitFor();
  assert.equal(await row(page,'m1').locator('.favorite-error').count(), 0); // Valid but older false/0 ACK.
  assert.equal(await row(page,'m1').getByRole('button',{name:starName(true)}).getAttribute('aria-pressed'), 'true');
  await page.keyboard.press('Escape');
  await page.locator('#text').fill('unsent');
  await page.locator('#file').setInputFiles({name:'queued.bin', mimeType:'text/plain', buffer:Buffer.from('bytes')});
  await page.locator('#select-messages').click(); await row(page,'m2').getByRole('checkbox').check();
  await page.locator('#favorites-button').click(); await hit(page,'m1').locator('.go-to-message').click();
  await page.locator('#messages article[data-message-id="m1"]:focus').waitFor();
  assert.equal(await row(page,'m2').getByRole('checkbox').isChecked(), true);
  assert.equal(await page.locator('#text').inputValue(), 'unsent');
  assert.deepEqual(await page.locator('.file-name').allTextContents(), ['queued.bin']);
  assert.deepEqual(writes, [['m1',true],['m2',false],['m2',false],['m1',false]]);
});

test('recall defeats a pending PUT; session loss clears all stars, pending replies and the independent cursor', async t => {
  const late = deferred(), oldSession = deferred();
  let feed = pageOf([msg(1),msg(2),msg(3)], 3, [change('m3',true,7)], 7);
  const {page,polls} = await fixture(t,{list:() => feed, put:n => [late.promise,oldSession.promise,{status:401,json:{}}][n-1]});
  await toggle(page,'m1',false);
  feed = pageOf([],3,[change('m1',true,8)],8,{retracted_ids:['m1'],next_retraction_cursor:1});
  await poll(page); await row(page,'m1').waitFor({state:'detached'});
  late.resolve({json:change('m1',true,9)});
  await page.locator('#favorites-button').click(); await status(page,'1 favorite,');
  assert.equal(await hit(page,'m1').count(), 0);
  await page.locator('#timeline-button').click(); await toggle(page,'m2',false); await toggle(page,'m3',true);
  await page.locator('#access-error').filter({hasText:'no longer connected'}).waitFor();
  feed = pageOf([msg(1),msg(2),msg(3)], 3, [], 0);
  await page.getByRole('button',{name:'Enter Ferry'}).click(); await star(page,'m2',false);
  oldSession.resolve({json:change('m2',true,10)});
  await page.locator('#favorites-button').click(); await status(page,'No favorites yet');
  assert.deepEqual(polls.map(q=>q.after_favorite), ['0','7','0']);
});

test('a server without both extension fields remains usable and is not probed on every poll', async t => {
  const {page,polls,writes} = await fixture(t, {list:n => ({json:{messages:[msg(n)],next_cursor:n}})});
  await row(page,'m1').waitFor();
  await openMessageActions(row(page,'m1'));
  assert.equal(await row(page,'m1').locator('.favorite-action').isVisible(), false);
  await page.locator('#favorites-button').click(); await status(page,'does not support favorites');
  await poll(page); await page.locator('#timeline-button').click(); await row(page,'m2').waitFor();
  assert.deepEqual(polls.map(q=>q.after_favorite), ['0',undefined]); assert.deepEqual(writes, []);
});
