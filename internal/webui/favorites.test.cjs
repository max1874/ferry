// Real Web UI, deterministic timeline pages and independently delivered PUT replies.
const {test} = require('node:test');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {openMessageActions, clickMessageAction, clickChatAction, openChatView} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const msg = i => ({id: `m${i}`, sequence: i, kind: 'text', text: `Message ${i}`, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'});
const change = (id, favorite, sequence) => ({id, favorite, sequence});
const pageOf = (messages, next_cursor, favorite_changes, next_favorite_cursor, extra = {}) => ({json: {
  messages, next_cursor, favorite_changes, next_favorite_cursor, retracted_ids:[], edited_messages:[], next_edit_cursor:0, next_retraction_cursor:0, ...extra}});
const row = (p,id) => p.locator(`#messages article[data-message-id="${id}"]`);
const hit = (p,id) => p.locator(`#favorites-results [data-message-id="${id}"]`);
const starName = on => on ? 'Remove from favorites' : 'Add to favorites';
async function answerRemoval(page, accept, click) {
  const [message] = await Promise.all([decideConfirmation(page, accept), click()]);
  assert.match(message, /for all devices.*stay in the timeline/i);
}
function toggle(p,id,on,accept = true) {
  const click = () => clickMessageAction(row(p,id), starName(on));
  return on ? answerRemoval(p, accept, click) : click();
}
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
  if (api.before) await page.addInitScript(api.before);
  await page.context().route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (api.extra) {
      const reply = await api.extra(req, url);
      if (reply) return route.fulfill(reply);
    }
    if (url.origin === 'http://localhost') {
      if (req.method() === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
      if (p === '/api/v1/access') return route.fulfill({json:{password_required:false}});
      if (p === '/api/v1/access/join') return route.fulfill({headers:api.initial ? {'X-Ferry-History':'1'} : {},json:{token:'test', device:{name:'PC'}}});
      if (p === '/api/v1/messages') {
        assert.equal(req.headers().authorization, 'Bearer test');
        const history = url.searchParams.get('history');
        if (history === 'timeline') return route.fulfill(api.initial || {json:{messages:[],next_cursor:0}}); // Deliberate legacy probe by default.
        if (history === 'favorites') return route.fulfill(await api.favorites(url.searchParams));
        polls.push(Object.fromEntries(url.searchParams));
        return route.fulfill(await api.list(polls.length));
      }
      if (p === '/api/v1/messages/m251/link-preview') return route.fulfill({json:{description:'Repository notes'}});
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
  await page.goto('http://localhost/'); await page.locator('#chat-favorites').waitFor();
  return {page, polls, writes};
}

test('independent favorites snapshot and favorite-only feed drain; old results stay live on edit, unstar and recall', async t => {
  const first = deferred(), second = deferred();
  const image = {...msg(2), kind:'file', file:{name:'<img src=x>.png', media_type:'image/png', size:8*1024*1024+1}};
  const snapshot = (messages, stars, cursor) => pageOf(messages, 250, stars, cursor,
    {next_retraction_cursor:0, has_more:false, next_before:0});
  let feed, reads = 0;
  const {page, polls} = await fixture(t, {initial:snapshot([msg(250)], [], 0),
    favorites: () => ++reads === 1 ? snapshot([], [], 0) : snapshot([image], [change('m2',true,1)], 200),
    list: n => n === 1 ? first.promise : n === 2 ? second.promise : feed});
  await openChatView(page, 'favorites'); await status(page, 'No favorites yet');
  const batch = Array.from({length:200}, (_,i) => change(`m${i+2}`, i === 0, i+1));
  const draining = page.waitForRequest(r => new URL(r.url()).searchParams.get('after_favorite') === '200');
  await poll(page); first.resolve(pageOf([], 250, batch, 200, {next_retraction_cursor:0})); await draining;
  await status(page, 'Catching up');
  second.resolve(pageOf([msg(251)], 251, [change('m251', true, 201)], 201, {next_retraction_cursor:0})); await status(page, '2 favorites');
  assert.equal(await row(page, image.id).count(), 0);
  assert.equal(reads, 2);
  const content = page.locator('#favorites-results :is(.file-title, .message-text)');
  assert.deepEqual(await content.allTextContents(), ['Message 251', image.file.name]);
  feed = pageOf([], 251, [change('m2', false, 202)], 202, {next_retraction_cursor:0, edited_messages:[{...msg(251), text:'https://github.com/example/repo', edit_sequence:1, edited_by:'Editor'}], next_edit_cursor:1});
  await poll(page); await hit(page,'m251').filter({hasText:'Edited by Editor'}).waitFor();
  assert.deepEqual(await content.allTextContents(), ['https://github.com/example/repo']);
  await hit(page, 'm251').getByText('Repository notes', {exact:true}).waitFor();
  feed = pageOf([], 251, [change('m251',false,203),change('m2',true,201)], 203, {next_retraction_cursor:0, next_edit_cursor:1});
  await poll(page); await status(page, 'Invalid favorite changes');
  assert.equal(await content.count(), 1); // No partial merge or cursor advance.
  feed = {status:503, json:{error:{message:'Offline now'}}};
  await poll(page); await status(page, 'Could not sync favorites: Offline now');
  assert.equal(await content.count(), 1);
  feed = pageOf([], 251, [change('m251', true, 203)], 203, {next_edit_cursor:1, retracted_ids:['m251'], next_retraction_cursor:1});
  await poll(page); await status(page, 'No favorites yet');
  assert.equal(await content.count(), 0);
  assert.deepEqual(polls.map(q => q.after_favorite), ['0','200','201','202','202','202']);
});

for (const view of ['favorites','search']) test(`${view}: downward wheel prefetch appends offscreen without moving the reader`, async t => {
  const reads = [], held = deferred();
  function result(start, more) {
    const messages = Array.from({length:50}, (_,i)=>msg(start-i));
    return pageOf(messages, 200, messages.map(m=>change(m.id,true,m.sequence)), 200,
      {has_more:more, next_before:more ? messages.at(-1).sequence : 0});
  }
  function read(params) { reads.push(Number(params.get('before'))); return reads.length === 1 ? result(200,true) : held.promise; }
  const {page} = await fixture(t,{initial:pageOf([msg(200)],200,[],200,{has_more:true,next_before:200}),
    list:()=>pageOf([],200,[],200), favorites:read, extra:(_,u)=>u.pathname === '/api/v1/search' ? read(u.searchParams) : null});
  await row(page,'m200').waitFor(); await openChatView(page, view);
  if (view==='search') {await page.locator('#search-query').fill('Message'); await page.locator('#search-submit').click();}
  const list=page.locator(`#${view}-results`), articles=list.locator('article');
  await articles.nth(49).waitFor({state:'attached'});
  const position = await list.evaluate(el=>{
    // Stand just outside the prefetch band. Layout/position alone cannot fetch.
    window.scrollBy({top:el.getBoundingClientRect().bottom - innerHeight * 2.55,behavior:'instant'});
    return {x:el.getBoundingClientRect().left+30,y:innerHeight/2,delta:Math.ceil(innerHeight*0.55)};
  });
  assert.deepEqual(reads,[0]);
  const requested = page.waitForRequest(r=>new URL(r.url()).searchParams.get('before')==='151');
  await page.mouse.move(position.x,position.y); await page.mouse.wheel(0,position.delta); await requested;
  const visible = await articles.evaluateAll(els=>{const el=els.find(e=>e.getBoundingClientRect().top>=0); return {
    id:el.dataset.messageId, y:el.getBoundingClientRect().top, offset:scrollY, end:els.at(-1).getBoundingClientRect().bottom-innerHeight};});
  assert.ok(visible.end>0,'request started before bottom became visible'); assert.deepEqual(reads,[0,151]);
  assert.ok(!/loading/i.test(await page.locator(`#${view}-status`).textContent()));
  assert.equal(await articles.count(),50);
  held.resolve(result(150,false)); await articles.nth(99).waitFor({state:'attached'});
  const after=await list.locator(`[data-message-id="${visible.id}"]`).evaluate(el=>[scrollY,el.getBoundingClientRect().top]);
  assert.deepEqual(after,[visible.offset,visible.y]); assert.deepEqual(reads,[0,151]);
});

test('PUT never advances the poll cursor; newer per-ID state wins and a jump preserves drafts and queued files', async t => {
  const held = deferred(); let feed = pageOf([msg(1), msg(2)], 2, [], 0);
  const {page, polls, writes} = await fixture(t, {list: () => feed, put: n => [held.promise,
    {status:503, json:{error:{message:'Try again'}}}, {json:change('m2',false,5)}, {json:change('m1',false,0)}][n-1]});
  await toggle(page,'m1',false);
  assert.equal(await page.locator('#app-confirm-dialog').isVisible(), false, 'adding a favorite needs no confirmation');
  assert.equal(await (await star(page,'m1',false)).isDisabled(), true);
  feed = pageOf([], 2, [change('m2',true,2),change('m1',false,3)], 3);
  await poll(page); await star(page,'m2',true);
  held.resolve({json:change('m1',true,1)});
  const firstStar = await star(page,'m1',false);
  await row(page,'m1').locator('.favorite-action:not(:disabled)').waitFor();
  assert.equal(await firstStar.getAttribute('aria-pressed'), 'false');
  await toggle(page,'m2',true,false);
  assert.equal(await (await star(page,'m2',true)).getAttribute('aria-pressed'), 'true');
  assert.deepEqual(writes, [['m1',true]]);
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
  // Selection mode offers only its own controls; Favorites opens again once it ends.
  await clickChatAction(page, '#select-messages'); assert.ok(await page.locator('#chat-favorites').isHidden());
  await page.locator('#cancel-selection').click();
  await openChatView(page, 'favorites'); await hit(page,'m1').locator('.go-to-message').click();
  await page.locator('#messages article[data-message-id="m1"]:focus').waitFor();
  assert.equal(await page.locator('#text').inputValue(), 'unsent');
  assert.deepEqual(await page.locator('.file-name').allTextContents(), ['queued.bin']);
  assert.deepEqual(writes, [['m1',true],['m2',false],['m2',false],['m1',false]]);
});

test('recall defeats a pending PUT; session loss clears all stars, pending replies and the independent cursor', async t => {
  const late = deferred(), oldSession = deferred();
  let feed = pageOf([msg(1),msg(2),msg(3)], 3, [change('m3',true,7)], 7);
  const {page,polls,writes} = await fixture(t,{list:() => feed, put:n => [late.promise,oldSession.promise,{status:401,json:{}}][n-1]});
  await toggle(page,'m1',false);
  feed = pageOf([],3,[change('m1',true,8)],8,{retracted_ids:['m1'],next_retraction_cursor:1});
  await poll(page); await row(page,'m1').waitFor({state:'detached'});
  late.resolve({json:change('m1',true,9)});
  await openChatView(page, 'favorites'); await status(page,'1 favorite,');
  assert.equal(await hit(page,'m1').count(), 0);
  await page.locator('#timeline-button').click(); await toggle(page,'m2',false);
  const staleRemove = await (await star(page,'m3',true)).elementHandle();
  await toggle(page,'m3',true);
  await page.locator('#access-error').filter({hasText:'no longer connected'}).waitFor();
  feed = pageOf([msg(1),msg(2),msg(3)], 3, [], 0);
  await page.getByRole('button',{name:'Enter Ferry'}).click(); await star(page,'m2',false);
  // A late activation of the old Remove button must not toggle the new row with the same ID.
  await staleRemove.evaluate(button => button.click());
  oldSession.resolve({json:change('m2',true,10)});
  await openChatView(page, 'favorites'); await status(page,'No favorites yet');
  assert.deepEqual(writes, [['m1',true],['m2',true],['m3',false]]);
  assert.deepEqual(polls.map(q=>q.after_favorite), ['0','7','0']);
});

// The same mounted renderer has two independent admission lists: stars and
// server search hits. Both routes are exercised, including with live pref changes.
for (const view of ['favorites', 'search']) test(`${view}: only admitted originals get styled bubbles, real images and automatic previews`, async t => {
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');
  const id = i => i.toString(16).padStart(32, '0'), batch = id(90);
  const attachment = (i, size, batch_id) => ({...msg(i), id:id(i), kind:'file', batch_id,
    file:{name:`photo-${i}.png`, media_type:'image/png', size, download_url:`/api/v1/files/${id(i)}`}});
  const site = 'HTTPS://Example.ORG:443/Guide?Q=1', video = 'https://youtu.be/fixtureABCD';
  const a = attachment(1, png.length, batch), hidden = attachment(2, png.length, batch), b = attachment(3, png.length, batch);
  const broken = attachment(4, png.length), big = attachment(5, 8*1024*1024 + 1);
  const text = {...msg(6), text:`Keep ${site} and ${video}`, is_current_device:true};
  const admitted = [text, big, broken, b, a], thumbnail = 'https://i.ytimg.com/vi/fixtureABCD/hqdefault.jpg';
  let feed = pageOf([a], 1, [], 0), jpeg;
  const files = [], thumbnails = [], sites = [], tickets = [];
  const {page, writes} = await fixture(t, {list: () => feed, put: () => ({json:change(b.id,false,6)}), extra(req,url) {
    if (req.url() === thumbnail) {
      thumbnails.push(req.url());
      for (const key of ['authorization', 'cookie', 'referer']) assert.equal(req.headers()[key], undefined);
      return {body:jpeg, headers:{'content-type':'image/jpeg','access-control-allow-origin':'*'}};
    }
    if (url.origin !== 'http://localhost') return;
    if (url.pathname === '/api/v1/search') return {json:{messages:admitted,next_before:0,has_more:false}};
    if (url.pathname === '/api/v1/messages' && url.searchParams.get('limit') === '1') {
      assert.equal(url.searchParams.get('after'), '0'); return {json:{messages:[a]}};
    }
    if (url.pathname === `/api/v1/messages/${text.id}/link-preview`) {
      assert.equal(req.method(), 'POST'); assert.equal(req.headers().authorization, 'Bearer test');
      sites.push(req.postDataJSON()); return {json:req.postDataJSON().url === video ? {title:'Harbor tour'} : {title:'Synthetic guide',description:'Published details',image:null}};
    }
    if (url.pathname === `${big.file.download_url}/link` && req.method() === 'POST') {
      tickets.push(big.id);
      return tickets.length === 1 ? {status:503,json:{error:{message:'Offline'}}} : {json:{url:'/fixture-download'}};
    }
    if (url.pathname === '/fixture-download') return {body:png,headers:{'content-disposition':'attachment; filename="photo-5.png"'}};
    if (url.pathname.startsWith('/api/v1/files/') && req.method() === 'GET') {
      files.push(url.pathname); assert.equal(req.headers().authorization, 'Bearer test');
      return url.pathname === broken.file.download_url ? {status:503,body:'Busy'} : {contentType:'image/png',body:png};
    }
  }});
  jpeg = Buffer.from(await page.evaluate(() => document.createElement('canvas').toDataURL('image/jpeg').split(',')[1]), 'base64');
  const img = locator => locator.locator('figure:not(.is-loading) img');
  await img(row(page,a.id)).waitFor();
  const originalURL = await img(row(page,a.id)).getAttribute('src');
  const bytes = url => page.evaluate(async url => Array.from(new Uint8Array(await (await fetch(url)).arrayBuffer())), url);
  await page.locator('#text').fill('still a draft');
  await openChatView(page, view);
  const changes = admitted.map((m,i) => change(m.id,true,i+1));
  feed = pageOf([hidden,b,broken,big,text], 6, changes, changes.length);
  await poll(page);
  if (view === 'search') { await page.locator('#search-query').fill('fixture'); await page.locator('#search-submit').click(); }
  const list = page.locator(`#${view}-results`), hit = id => list.locator(`article[data-message-id="${id}"]`);
  const card = hit(text.id), group = list.locator('details.file-batch');
  await card.locator('.link-thumbnail').waitFor();
  assert.ok(await card.locator('.link-thumbnail').evaluate(img => img.complete && img.naturalWidth > 0));
  assert.equal(await card.locator('.message-text a').first().getAttribute('href'), site);
  await card.getByText('Synthetic guide', {exact:true}).waitFor();
  assert.equal(await card.getByRole('link', {name:'Harbor tour', exact:true}).getAttribute('href'), video);
  assert.deepEqual(await card.locator('a').allTextContents(), [site, video, 'Harbor tour']);
  assert.equal(await card.locator('.message-body :is(button:not(.youtube-play),input,iframe)').count(), 0);
  assert.equal(await card.getByRole('button', {name:'Play inline on YouTube'}).count(), 1);
  assert.deepEqual(sites, [{url:site},{url:video}]); assert.deepEqual(thumbnails, [thumbnail]);
  assert.deepEqual(await list.locator('article').evaluateAll(nodes => nodes.map(n => n.dataset.messageId)), admitted.map(m=>m.id));
  assert.equal(await hit(hidden.id).count(), 0);
  assert.equal(await list.locator('button :is(a,button,input,[role=button]), input[type=checkbox]').count(), 0);
  await group.locator('summary').getByText('2 files').waitFor();
  await img(hit(b.id)).waitFor(); await img(hit(a.id)).waitFor();
  assert.ok(await img(hit(a.id)).evaluate(img => img.complete && img.naturalWidth === 1 && img.getBoundingClientRect().width > 1 && getComputedStyle(img).objectFit === 'cover'));
  const resultURL = await img(hit(a.id)).getAttribute('src');
  assert.notEqual(resultURL, originalURL); assert.deepEqual(await bytes(originalURL), [...png]); assert.deepEqual(await bytes(resultURL), [...png]);
  await hit(broken.id).locator('.file-card').waitFor(); await hit(big.id).locator('.file-card').waitFor();
  assert.equal(await hit(big.id).locator('figure,.preview-image').count(), 0);
  assert.deepEqual(tickets, []); // Even the failed preview did not mint a download.
  await hit(big.id).locator('.file-card').click(); await hit(big.id).getByRole('status').filter({hasText:'Offline'}).waitFor();
  const saving = page.waitForEvent('download'); await hit(big.id).locator('.file-card').click();
  assert.equal((await saving).suggestedFilename(), big.file.name);
  assert.deepEqual(files.slice().sort(), [a,a,b,broken].map(m=>m.file.download_url).sort()); // No duplicate or unrelated hidden timeline GET.
  // Storage events from another tab update the mounted results, without a reload/requery.
  const pref = (id,value) => page.evaluate(({id,value}) => {
    const key = 'ferry.web.v1.' + id;
    localStorage.setItem(key,JSON.stringify(value)); dispatchEvent(new StorageEvent('storage',{key, storageArea:localStorage}));
  }, {id,value});
  await pref('text-size','large'); await pref('density','compact'); await pref('theme','dark');
  assert.deepEqual(await card.evaluate(el => [getComputedStyle(el).alignItems,getComputedStyle(el.querySelector('p')).fontSize,
    getComputedStyle(el.querySelector('.message-body')).backgroundColor,getComputedStyle(el.closest('.messages')).gap]), ['flex-end','19px','rgb(20, 20, 20)','6px']);
  await pref('links','address');
  assert.equal(await card.locator('.link-preview').count(), 0); assert.equal(await card.locator('.message-text a').count(), 2);
  await pref('auto-youtube-thumbnails',false); await pref('links','card');
  await card.scrollIntoViewIfNeeded(); await card.getByText('Synthetic guide',{exact:true}).waitFor();
  assert.equal(await card.locator('[data-provider=youtube], .message-body button').count(), 0);
  assert.deepEqual(thumbnails, [thumbnail]); assert.equal(sites.length, 2);
  await pref('group-files', false); assert.equal(await group.count(), 0);
  await pref('images','tap'); await hit(b.id).getByRole('button',{name:'Preview image'}).waitFor();
  const before = files.length;
  await hit(b.id).getByRole('button',{name:'Preview image'}).click(); await img(hit(b.id)).waitFor();
  assert.deepEqual(files.slice(before), [b.file.download_url]);
  await img(hit(b.id)).press('Enter'); await page.locator('.gallery-image').waitFor();
  await page.keyboard.press('Escape'); await pref('group-files',true);
  if (view === 'favorites') {
    const remove = () => hit(b.id).getByRole('button',{name:'Remove from favorites'}).click();
    await answerRemoval(page, false, remove);
    assert.deepEqual(writes, []); assert.equal(await group.locator('article').count(), 2);
    await answerRemoval(page, true, remove); await hit(b.id).waitFor({state:'detached'});
    assert.equal(await group.count(), 0); assert.deepEqual(writes, [[b.id,false]]);
  }
  await hit(a.id).getByRole('button',{name:'Go to message'}).click(); await page.locator(`#messages article[data-message-id="${a.id}"]:focus`).waitFor();
  assert.equal(await page.locator('#text').inputValue(), 'still a draft'); assert.equal(await list.locator('article').count(), 0);
  assert.equal(await page.locator('#messages .recall-choice:checked').count(), 0);
});

test('navigation aborts a hidden figure; unstar closes only its viewer, and locking defeats late bytes', async t => {
  const id = 'a'.repeat(32), image = {...msg(1),id,kind:'file',file:{name:'fixture.png',size:68,media_type:'image/png',download_url:`/api/v1/files/${id}`}};
  let feed = pageOf([image],1,[change(id,true,1)],1);
  const {page} = await fixture(t,{list:()=>feed,before:() => {
    const fetch = window.fetch, reads = [];
    window.addEventListener('finish-read', event => reads[event.detail]());
    window.fetch = (url, opts) => String(url).includes('/api/v1/files/') ? new Promise(resolve => {
      // Simulate a transport delivering bytes after its consumer was cancelled.
      const index = reads.length;
      opts.signal.addEventListener('abort', () => { document.body.dataset.abortedRead = index; });
      reads.push(() => resolve(new Response(Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII='),c=>c.charCodeAt(0)),{headers:{'content-type':'image/png'}})));
      document.body.dataset.reads = reads.length;
    }) : fetch(url,opts);
  }});
  const finish = i => page.evaluate(detail => window.dispatchEvent(new CustomEvent('finish-read',{detail})),i);
  await page.waitForFunction(()=>document.body.dataset.reads === '1');
  await openChatView(page, 'favorites'); await page.waitForFunction(()=>document.body.dataset.reads === '2' && document.body.dataset.abortedRead === '0');
  await finish(1); await hit(page,id).locator('figure:not(.is-loading) img').click();
  await page.locator('.gallery-image').waitFor();
  const src = await page.locator('.gallery-image').getAttribute('src');
  feed = pageOf([],1,[change(id,false,2)],2); await poll(page); await status(page,'No favorites');
  assert.equal(await page.locator('.viewer').count(), 0);
  assert.equal(await page.evaluate(src=>fetch(src).then(()=>true,()=>false),src),false);
  await finish(0);
  await page.locator('#timeline-button').click(); await page.waitForFunction(()=>document.body.dataset.reads === '3');
  await finish(2); await row(page,id).locator('figure:not(.is-loading) img').waitFor();
  await openChatView(page, 'favorites');
  feed = pageOf([],1,[change(id,true,3)],3); await poll(page); await page.waitForFunction(()=>document.body.dataset.reads === '4');
  await page.evaluate(()=>window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})));
  assert.ok(await page.evaluate(()=>document.body.dataset.abortedRead === '3' && document.querySelector('#app-shell').hidden));
  await finish(3);
  assert.equal(await page.locator('.message-image, .viewer, #favorites-results article').count(), 0);
});

test('a server without both extension fields remains usable and is not probed on every poll', async t => {
  const {page,polls,writes} = await fixture(t, {list:n => ({json:{messages:[msg(n)],next_cursor:n}})});
  await row(page,'m1').waitFor();
  await openMessageActions(row(page,'m1'));
  assert.equal(await row(page,'m1').locator('.favorite-action').isVisible(), false);
  await openChatView(page, 'favorites'); await status(page,'does not support favorites');
  await poll(page); await page.locator('#timeline-button').click(); await row(page,'m2').waitFor();
  assert.deepEqual(polls.map(q=>q.after_favorite), ['0',undefined]); assert.deepEqual(writes, []);
});

test('the chat bar Favorites shortcut is the only way to Favorites and moves focus into the view', async t => {
  const {page} = await fixture(t, {list:n => ({json:{messages:[msg(n)],next_cursor:n}})});
  await row(page,'m1').waitFor();
  const shortcut = page.getByRole('group', {name:'Timeline controls'}).getByRole('button', {name:'Favorites', exact:true});
  assert.equal(await shortcut.getAttribute('title'), 'Favorites'); assert.equal(await shortcut.getAttribute('aria-controls'), 'favorites-page');
  await shortcut.focus(); await page.keyboard.press('Enter'); await status(page,'does not support favorites');
  assert.equal(await page.locator('#favorites-button').count(), 0, 'Favorites is not a sidebar destination');
  assert.equal(await page.locator('#timeline-button').getAttribute('aria-current'), 'true');
  assert.equal(await page.locator('#conversation').isVisible(), false);
  // The shortcut left the screen with the chat; focus moves to the view's heading.
  assert.ok(await page.locator('#favorites-title').evaluate(el => el === document.activeElement));
  // Back to timeline returns to the timeline and to the shortcut that opened the view.
  const back = page.locator('#favorites-page').getByRole('button', {name:'Back to timeline', exact:true});
  await back.click(); await shortcut.waitFor();
  assert.equal(await page.locator('#conversation').isVisible(), true);
  assert.ok(await shortcut.evaluate(el => el === document.activeElement));
  assert.equal(await page.locator('#timeline-button').getAttribute('aria-current'), 'page');
});
