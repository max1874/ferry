// Synthetic app/API origin. Only the browser-managed ZIP GET reaches a loopback server.
const {test} = require('node:test');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {clickChatAction} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const path = require('node:path');
const {createServer} = require('node:http');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const id = n => n.toString(16).padStart(32,'0'), batch = id(900);
const file = (n, name = `file-${n}.txt`) => ({id:id(n), sequence:n, kind:'file', batch_id:batch, sender_name:'Peer', sender_kind:'mac', created_at:'2026-11-01T12:00:00Z',
  file:{name, size:20, media_type:'text/plain', download_url:`/api/v1/files/${id(n)}`}});
// All three belong to one send, but searching for “file” only matches 3 and 1.
const trio = () => [file(1), file(2,'notes.txt'), file(3)];
const laterNotes = count => Array.from({length:count}, (_,i) => ({...file(i+4,`note-${i+4}.txt`),batch_id:''}));
const change = (n, favorite, sequence) => ({id:id(n), favorite, sequence});
const ticket = {url:'/api/v1/export/downloads/' + 'T'.repeat(43), expires_at:'2030-01-01T00:00:00Z'};
const zipBytes = Buffer.from('504b0506000000000000000000000000000000000000', 'hex');
const defer = () => { let resolve; const promise = new Promise(r => {resolve = r;}); return {resolve,promise}; };
async function fixture(t, {touch = false, files = trio(), stars = [1,3]} = {}) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const page = await browser.newPage({hasTouch:touch, isMobile:touch, viewport:{width:touch ? 390 : 960,height:800}});
  const api = {feed:files.map(n => typeof n === 'number' ? file(n) : n), changes:stars.map((n,i) => change(n,true,i+1)), recalled:[],
    deletes:[], puts:[], posts:[], gets:[], errors:[], rev:stars.length,
    del:n => ({json:{retracted_id:id(n)}}), put:(n,on) => ({json:change(n,on,++api.rev)}), zip:() => ({status:201,json:ticket})};
  const server = createServer((req,res) => {
    if (req.method !== 'GET' || req.url !== ticket.url) { api.errors.push(req.url); return res.writeHead(404).end(); }
    api.gets.push(req.headers.authorization || 'no authorization');
    res.writeHead(200, {'content-type':'application/zip','content-disposition':'attachment; filename="group.zip"'}).end(zipBytes);
  });
  await new Promise(resolve => server.listen(0,'127.0.0.1',resolve)); t.after(() => server.close());
  const origin = `http://127.0.0.1:${server.address().port}`;
  page.setDefaultTimeout(5000); page.on('pageerror', e => api.errors.push(e.message));
  await page.addInitScript(() => {
    const interval = window.setInterval;
    window.setInterval = (fn,ms,...args) => ms === 1500 ? (window.addEventListener('test-poll',fn),0) : interval(fn,ms,...args);
  });
  await page.context().route('**/*', async route => {
    const r = route.request(), u = new URL(r.url()), p = u.pathname, method = r.method();
    const json = body => route.fulfill({json:body});
    if (u.origin === origin) {
      if (p === '/api/v1/access') return json({password_required:false});
      if (p === '/api/v1/access/join') return route.fulfill({headers:{'X-Ferry-History':'1'}, json:{token:'synthetic',device:{id:'me',name:'Fixture'}}});
      if (!p.startsWith('/api/')) return route.fulfill({path:path.join(__dirname,'assets',p === '/' ? 'index.html' : p)});
      if (p === ticket.url) return route.continue();
      assert.equal(r.headers().authorization, 'Bearer synthetic');
      if (method === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
      if (method === 'GET' && (p === '/api/v1/messages' || p === '/api/v1/search')) {
        const q = u.searchParams, history = q.get('history'), searching = p === '/api/v1/search';
        const live = api.feed.filter(m => !api.recalled.includes(m.id));
        const states = new Map(api.changes.filter(c => !api.recalled.includes(c.id)).map(c => [c.id,c]));
        if (history || searching) {
          const before = Number(q.get('before')), limit = Number(q.get('limit') ?? 50);
          assert.equal(limit,50);
          if (!searching) assert.ok(['timeline','favorites'].includes(history));
          const hits = live.filter(m => (!before || m.sequence < before) && (history !== 'favorites' || states.get(m.id)?.favorite) &&
            (!searching || m.file.name.includes(q.get('q')))).sort((a,b) => b.sequence-a.sequence);
          const messages = hits.slice(0,limit), has_more = hits.length > limit;
          const marks = {next_cursor:api.feed.at(-1)?.sequence || 0, next_edit_cursor:0, next_retraction_cursor:api.recalled.length, next_favorite_cursor:api.rev};
          return json({...(history ? marks : {}), messages, has_more, next_before:has_more ? messages.at(-1).sequence : 0,
            favorite_changes:messages.map(m => states.get(m.id)).filter(Boolean)});
        }
        // Unlike a history snapshot, each forward stream advances only through its returned records.
        const limit = Number(q.get('limit') ?? 100), after = Number(q.get('after')), recall = Number(q.get('after_retraction'));
        const afterStar = Number(q.get('after_favorite'));
        const messages = live.filter(m => m.sequence > after).slice(0,limit), retracted_ids = api.recalled.slice(recall,recall+limit);
        const favorite_changes = [...states.values()].filter(c => c.sequence > afterStar).sort((a,b) => a.sequence-b.sequence).slice(0,limit);
        return json({messages, next_cursor:messages.at(-1)?.sequence ?? after, retracted_ids, next_retraction_cursor:recall+retracted_ids.length,
          edited_messages:[], next_edit_cursor:0, favorite_changes, next_favorite_cursor:favorite_changes.at(-1)?.sequence ?? afterStar});
      }
      if (method === 'POST' && p === '/api/v1/export/group-zip-link') {
        assert.match(r.headers()['content-type'], /^application\/json/); api.posts.push(r.postDataJSON()); return route.fulfill(await api.zip());
      }
      const m = p.match(/^\/api\/v1\/messages\/([a-f0-9]{32})(\/favorite)?$/);
      if (m) {
        const n = parseInt(m[1],16);
        if (m[2] && method === 'PUT') {
          const {favorite} = r.postDataJSON(); api.puts.push([n,favorite]); const reply = await api.put(n,favorite);
          if (!reply.status || reply.status === 200) api.changes.push(reply.json);
          return route.fulfill(reply);
        }
        if (!m[2] && method === 'DELETE') {
          api.deletes.push(n); const reply = await api.del(n);
          if (reply.json?.retracted_id === m[1] && !api.recalled.includes(m[1])) api.recalled.push(m[1]);
          return route.fulfill(reply);
        }
      }
    }
    api.errors.push(`${method} ${u.href}`); return route.abort();
  });
  await page.goto(origin); await page.locator('#messages.supports-favorites').waitFor({state:'attached'});
  t.after(() => assert.deepEqual(api.errors, []));
  const poll = () => page.evaluate(() => dispatchEvent(new Event('test-poll')));
  async function visit(view) {
    await page.locator(`#${view}-button`).click();
    if (view === 'search') { await page.locator('#search-query').fill('file'); await page.locator('#search-submit').click(); }
    return page.locator(`#${view === 'timeline' ? 'messages' : view+'-results'} .file-batch`);
  }
  return {page,api,poll,visit};
}
const actions = page => page.getByRole('group',{name:'Group actions'});
async function act(page, group, name) {
  await group.locator('summary').press('Shift+F10'); await actions(page).getByRole('button',{name,exact:true}).click();
}
const feedback = (page,text) => page.locator('.group-feedback').filter({hasText:text}).waitFor();
const recallNotice = n => new RegExp(`\\b${n} ${n === 1 ? 'file' : 'files'} in this group from all devices\\b.*outside Ferry will remain`, 'i');
async function answer(page, accept, count) {
  assert.match(await decideConfirmation(page, accept), count);
}

test('group background, keyboard and stationary touch target the entire group; closed disclosure and tile actions stay independent', async t => {
  const {page,visit} = await fixture(t,{touch:true});
  const group = await visit('timeline'), header = group.locator('summary');
  await header.click(); await page.locator('details.file-batch:not([open])').waitFor();
  const before = await group.boundingBox(); await header.press('ContextMenu'); await actions(page).waitFor();
  assert.equal(await group.evaluate(el => getComputedStyle(el).outlineWidth), '3px');
  assert.deepEqual(await group.boundingBox(),before);
  assert.deepEqual(await actions(page).getByRole('button').evaluateAll(els => els.map(el => el.title)),['Save group','Favorite group','Delete group']);
  await page.keyboard.press('Escape'); assert.ok(await header.evaluate(el => el === document.activeElement));
  await header.click(); await page.locator('details.file-batch[open]').waitFor();
  await group.click({position:{x:2,y:60},button:'right'}); await actions(page).waitFor();
  await page.keyboard.press('Escape'); await group.locator('.file-card').first().click({button:'right'});
  await page.getByRole('group',{name:'Message actions'}).getByRole('button',{name:'Save file'}).waitFor();
  assert.equal(await actions(page).count(),0); await page.keyboard.press('Escape');
  const box = await header.boundingBox(), cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:box.x+20,y:box.y+20}]});
  await actions(page).waitFor(); await cdp.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
  assert.ok(await actions(page).isVisible()); assert.equal(await header.getAttribute('aria-expanded'),'true');
});

for (const view of ['timeline','favorites','search']) test(`${view}: one authorized ZIP ticket for this view only, immutable across later arrivals`, async t => {
  const {page,api,visit,poll} = await fixture(t,{files:[...trio(), ...laterNotes(48)]}); const group = await visit(view);
  if (view === 'timeline') {
    // The oldest member mounts last; actions must still follow creation order.
    await group.locator('summary strong').filter({hasText:'2 files'}).waitFor();
    await page.getByRole('button',{name:'Load older messages'}).click();
    await group.locator('summary strong').filter({hasText:'3 files'}).waitFor();
  }
  const held = defer(); api.zip = () => held.promise;
  await act(page, group, 'Save group'); await feedback(page,'Requesting group ZIP');
  api.feed.push(file(52)); api.changes.push(change(52,true,++api.rev)); await poll();
  await page.locator(`#messages article[data-message-id="${id(52)}"]`).waitFor({state:'attached'});
  const download = page.waitForEvent('download'); held.resolve({status:201,json:ticket});
  const archive = await download; assert.equal(archive.suggestedFilename(),'group.zip'); assert.deepEqual(await readFile(await archive.path()),zipBytes);
  await feedback(page,'ZIP requested'); assert.deepEqual(api.gets,['no authorization']);
  assert.equal(api.posts.length,1); assert.equal(api.posts[0].batch_id,batch);
  assert.deepEqual(api.posts[0].message_ids, (view === 'timeline' ? [1,2,3] : [3,1]).map(id));
});

test('ZIP errors and invalid links are visible; a lost original suppresses a late ticket, not a best-effort subset', async t => {
  const {page,api,visit,poll} = await fixture(t); const group = await visit('favorites');
  api.zip = () => ({status:503,json:{error:{message:'Ticket busy'}}});
  await act(page,group,'Save group'); await feedback(page,'Ticket busy');
  api.zip = () => ({status:201,json:{...ticket,url:'//untrusted.example/zip'}});
  await act(page,group,'Save group'); await feedback(page,'Invalid ZIP ticket');
  const held = defer(); api.zip = () => held.promise; await act(page,group,'Save group'); await feedback(page,'Requesting');
  api.changes.push(change(3,false,++api.rev)); await poll(); await group.waitFor({state:'detached'});
  held.resolve({status:201,json:ticket}); await feedback(page,'view changed'); assert.deepEqual(api.gets,[]);
});

test('mixed search group stars only the missing hit, including an unloaded original; Favorites removal confirms once and excludes unstarred siblings', async t => {
  const {page,api,visit} = await fixture(t,{files:[...trio(), ...laterNotes(50)],stars:[1]});
  const original = page.locator(`#messages article[data-message-id="${id(3)}"]`);
  const search = await visit('search'); await act(page,search,'Favorite group'); await feedback(page,'Updated 1 of 1');
  assert.deepEqual(api.puts,[[3,true]]); assert.equal(await original.count(),0);
  const chat = await visit('timeline'); await page.getByRole('button',{name:'Load older messages'}).click();
  await original.waitFor({state:'attached'});
  const fav = await visit('favorites');
  await Promise.all([answer(page,false,/\b2 files from favorites for all devices/i),act(page,fav,'Unfavorite group')]);
  assert.deepEqual(api.puts,[[3,true]]); await Promise.all([answer(page,true,/stay in the timeline/),act(page,fav,'Unfavorite group')]);
  await feedback(page,'Updated 2 of 2'); assert.deepEqual(api.puts,[[3,true],[3,false],[1,false]]);
  assert.deepEqual(await chat.locator('article').evaluateAll(els => els.map(el => el.dataset.messageId)), [1,2,3].map(id));
  assert.deepEqual(api.deletes,[]);
});

test('filtered group deletion: cancel, bad ACK, failure-only retry after dissolution, no hidden or later files', async t => {
  const {page,api,visit,poll} = await fixture(t); const group = await visit('search');
  await Promise.all([answer(page,false,recallNotice(2)),act(page,group,'Delete group')]); assert.deepEqual(api.deletes,[]);
  const held = defer(); api.del = n => n === 3 ? held.promise : {json:{retracted_id:id(999)}};
  await Promise.all([answer(page,true,recallNotice(2)),act(page,group,'Delete group')]);
  api.feed.push(file(4)); await poll(); await page.locator(`#messages article[data-message-id="${id(4)}"]`).waitFor({state:'attached'});
  held.resolve({json:{retracted_id:id(3)}}); await feedback(page,'1 not confirmed');
  assert.deepEqual(api.deletes,[3,1]); await feedback(page,'file-1.txt: The server did not confirm this recall');
  api.del = n => ({json:{retracted_id:id(n)}});
  await Promise.all([answer(page,true,recallNotice(1)),page.getByRole('button',{name:'Retry failed deletions'}).click()]);
  await feedback(page,'Recalled 1 of 1'); assert.deepEqual(api.deletes,[3,1,1]);
  assert.deepEqual(await page.locator('#messages article').evaluateAll(els => els.map(el => el.dataset.messageId)), [id(2),id(4)]);
});

test('same count, different favorites: changing membership before acceptance requires a fresh decision', async t => {
  const {page,api,visit,poll} = await fixture(t,{files:[1,2,3],stars:[1,2]}); const group = await visit('favorites');
  await act(page,group,'Delete group'); const dialog = page.locator('#app-confirm-dialog'); await dialog.waitFor();
  assert.match(await page.locator('#app-confirm-message').innerText(), recallNotice(2));
  api.changes.push(change(1,false,++api.rev),change(3,true,++api.rev)); await poll();
  await group.locator(`[data-message-id="${id(3)}"]`).waitFor();
  assert.deepEqual(await group.locator('article').evaluateAll(els => els.map(el => el.dataset.messageId)), [3,2].map(id));
  await page.locator('#app-confirm-accept').click(); await feedback(page,'group changed'); assert.deepEqual(api.deletes,[]);
  await Promise.all([answer(page,true,recallNotice(2)),act(page,group,'Delete group')]);
  await feedback(page,'Recalled 2 of 2'); assert.deepEqual(api.deletes,[3,2]);
});

test('a peer unstar or recall withdraws that Favorites row from a confirmed queue; a new star never joins it', async t => {
  const {page,api,visit,poll} = await fixture(t,{files:[1,2,3,4],stars:[1,2]}); const group = await visit('favorites');
  await group.locator('summary strong').filter({hasText:'2 files'}).waitFor();
  // A newly starred newer member belongs first, regardless of when its result mounted.
  api.changes.push(change(3,true,++api.rev)); await poll();
  await group.locator('summary strong').filter({hasText:'3 files'}).waitFor();
  const held = defer(); api.del = async n => { await held.promise; return {json:{retracted_id:id(n)}}; };
  await Promise.all([page.waitForRequest(r => r.method() === 'DELETE'), answer(page,true,recallNotice(3)), act(page,group,'Delete group')]);
  api.changes.push(change(1,false,++api.rev),change(4,true,++api.rev)); api.recalled.push(id(2)); await poll();
  await page.locator(`#favorites-results [data-message-id="${id(4)}"]`).waitFor();
  held.resolve(); await feedback(page,'Recalled'); assert.deepEqual(api.deletes,[3]); await feedback(page,'2 no longer in this view');
});

test('a revoked session stops group writes; a superseded search cannot hand off an old ZIP', async t => {
  const {page,api,visit} = await fixture(t,{stars:[]}); const search = await visit('search'); const held = defer(); api.zip = () => held.promise;
  await act(page,search,'Save group'); await feedback(page,'Requesting'); await page.locator('#search-query').fill('notes');
  await page.locator('#search-submit').click(); await page.locator('#search-status').filter({hasText:'1 shown'}).waitFor(); held.resolve({status:201,json:ticket});
  api.put = () => ({status:401,json:{}}); const timeline = await visit('timeline'); await act(page,timeline,'Favorite group');
  await page.locator('#access-error').filter({hasText:'no longer connected'}).waitFor(); assert.deepEqual(api.gets,[]); assert.deepEqual(api.puts,[[1,true]]);
});

test('a blocked Favorites ZIP link is withdrawn when one of its originals is unstarred', async t => {
  const {page,api,visit,poll} = await fixture(t); const group = await visit('favorites');
  await page.evaluate(() => document.addEventListener('click',e => { if (!e.isTrusted && e.target.matches('a[download]')) e.preventDefault(); },true));
  await act(page,group,'Save group'); const manual = page.getByRole('link',{name:'Download this ZIP'}); await manual.waitFor();
  api.changes.push(change(3,false,++api.rev)); await poll(); await feedback(page,'Group changed');
  assert.equal(await manual.count(),0); assert.deepEqual(api.gets,[]);
});

test('session loss during confirmation cannot authorize even the first DELETE', async t => {
  const {page,api,visit} = await fixture(t); const group = await visit('timeline');
  await act(page,group,'Delete group');
  const dialog = page.locator('#app-confirm-dialog'); await dialog.waitFor();
  assert.match(await page.locator('#app-confirm-message').innerText(), recallNotice(3));
  assert.deepEqual(api.deletes,[]);
  await page.evaluate(() => {
    localStorage.setItem('ferry_device_token','replacement');
    dispatchEvent(new StorageEvent('storage',{key:'ferry_device_token',storageArea:localStorage}));
  });
  await page.locator('#access-error').filter({hasText:'saved connection changed'}).waitFor();
  await dialog.waitFor({state:'hidden'});
  await page.locator('#app-confirm-accept').evaluate(b => b.click());
  assert.deepEqual(api.deletes,[]);
});

test('collapsed checkboxes track live individuals and do not change another group or count themselves', async t => {
  const other = n => ({...file(n),batch_id:id(901)});
  const {page,api,poll} = await fixture(t,{files:[1,2,other(3),other(4)]});
  const [one,two] = await page.locator('#messages .file-batch').all();
  const first = one.locator('.batch-choice'), second = two.locator('.batch-choice');
  await clickChatAction(page, '#select-messages'); await first.check(); await two.locator('article input').first().check();
  assert.ok(await second.evaluate(el => el.indeterminate));
  await one.locator('summary strong').click(); api.feed.push(file(5)); await poll();
  await one.locator('summary strong').filter({hasText:'3 files'}).waitFor();
  assert.ok(await first.evaluate(el => !el.checked && el.indeterminate));
  assert.equal(await page.locator('#selection-count').innerText(),'3 selected');
  const cdp = await page.context().newCDPSession(page), ax = await cdp.send('Accessibility.getFullAXTree');
  assert.ok(ax.nodes.some(n => !n.ignored && n.role.value === 'checkbox' && n.name.value === 'Select all 3 files in this group' &&
    n.properties.some(p => p.name === 'checked' && p.value.value === 'mixed')));
  api.recalled.push(id(5)); await poll(); await one.locator('summary strong').filter({hasText:'2 files'}).waitFor();
  assert.ok(await first.isChecked()); await first.uncheck(); assert.equal(await page.locator('#selection-count').innerText(),'1 selected');
  assert.ok(await second.evaluate(el => el.indeterminate)); await page.locator('#cancel-selection').click();
  assert.equal(await page.locator('#messages input:checked').count(),0);
});

for (const view of ['timeline','favorites','search']) test(`${view}: deep in history, blocked ZIP and retry remain onscreen even after group dissolution`, async t => {
  // One group near the bottom in each view's order. Only the first 20 filenames match Search.
  const files = Array.from({length:50},(_,i) => ({...file(i+1,i < 20 ? `file-${i+1}.txt` : `note-${i+1}.txt`),
    batch_id:(view === 'timeline' ? i >= 48 : i < 2) ? batch : ''}));
  const {page,api,visit} = await fixture(t,{files,stars:files.map(m => m.sequence)}); const group = await visit(view);
  await group.evaluate(el => el.scrollIntoView({block:'center',behavior:'instant'}));
  const painted = loc => loc.evaluate(el => {
    const r = el.getBoundingClientRect(); return r.bottom <= innerHeight && r.top >= 0 && el.contains(document.elementFromPoint(r.x+r.width/2,r.y+r.height/2));
  });
  await page.evaluate(() => document.addEventListener('click',e => { if (!e.isTrusted && e.target.matches('a[download]')) e.preventDefault(); },true));
  await act(page,group,'Save group'); const manual = page.getByRole('link',{name:'Download this ZIP'}); await manual.waitFor();
  assert.ok(await painted(manual)); assert.deepEqual(api.gets,[]);
  const saving = page.waitForEvent('download'); await manual.click(); assert.deepEqual(await readFile(await (await saving).path()),zipBytes);
  await page.getByRole('button',{name:'Dismiss',exact:true}).click();
  let count = 0; api.del = n => ++count === 1 ? {status:500,json:{error:{message:'File busy'}}} : {json:{retracted_id:id(n)}};
  await Promise.all([answer(page,true,recallNotice(2)),act(page,group,'Delete group')]); await feedback(page,'File busy');
  assert.equal(await group.count(),0); assert.ok(await painted(page.getByRole('button',{name:'Retry failed deletions'})));
  assert.ok(await page.evaluate(() => scrollY > innerHeight));
});

test('oversize ZIP fails upfront without truncation; delete still confirms all 201 originals', async t => {
  const {page,api,visit} = await fixture(t,{files:Array.from({length:201},(_,i)=>i+1)}); const group = await visit('timeline');
  assert.deepEqual(await group.locator('article').evaluateAll(els => els.map(el => Number(el.dataset.sequence))), Array.from({length:50},(_,i)=>i+152));
  for (const count of [100,150,200,201]) {
    await page.locator('#conversation').getByRole('button',{name:'Load older messages'}).click();
    await group.locator('summary strong').filter({hasText:`${count} files`}).waitFor();
  }
  await act(page,group,'Save group'); await feedback(page,'up to 200 files'); assert.deepEqual(api.posts,[]);
  await Promise.all([answer(page,false,recallNotice(201)),act(page,group,'Delete group')]); assert.deepEqual(api.deletes,[]);
});
