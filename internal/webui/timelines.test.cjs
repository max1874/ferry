// Browser-only fixtures: no live server, persisted credentials or user files.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {clickMessageAction, clickChatAction, openChatView} = require('./test-actions.cjs');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const origin = 'http://ferry.test', api = '/api/v1/', catalog = `${api}timelines`;
const A = 'a'.repeat(32), B = 'b'.repeat(32), rev = 'c'.repeat(32), msg = 'e'.repeat(32);
const scope = id => id === 'default' ? api : `${catalog}/${id}/`;
const text = value => ({id:msg, sequence:1, kind:'text', sender_name:'Other device', text:value, created_at:'2026-11-02T00:00:00Z'});
const deferred = () => { let resolve; const promise = new Promise(r => resolve = r); return {promise,resolve}; };
async function fixture(t, {query='', capable=true, width=1280} = {}) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const ctx = await browser.newContext({viewport:{width,height:680}});
  const f = {calls:[], errors:[], rooms:new Map([['default','Default'],[A,'Work'],[B,'Travel']]), counts:new Map([[A,82],['default',57]])};
  await ctx.addInitScript(() => {
    const set = window.setInterval;
    window.setInterval = (fn,ms,...args) => ms === 1500 ? (window.addEventListener('test-poll',fn),0) : set(fn,ms,...args);
  });
  const recalled = new Set();
  const headers = capable ? {'X-Ferry-Timelines':'1'} : {};
  const device = {id:'me',name:'Test browser'};
  await ctx.route('**/*', async route => {
    const req = route.request(), u = new URL(req.url()), p = u.pathname, method = req.method();
    if (u.origin !== origin) { f.errors.push(u.href); return route.abort(); }
    if (!p.startsWith(api)) return route.fulfill({path:path.join(__dirname,'assets',p === '/' ? 'index.html' : p)});
    const call = {p,method,query:u.search,auth:req.headers().authorization, body:req.headers()['content-type']?.includes('application/json') ? req.postDataJSON() : undefined};
    f.calls.push(call);
    if (p === `${api}access`) return route.fulfill({json:{password_required:false}});
    if (p === `${api}access/join`) return route.fulfill({status:201,headers,json:{token:'fixture-token', device}});
    if (call.auth !== 'Bearer fixture-token') f.errors.push('Missing authorization: '+p);
    if (p === `${api}server/storage` && method === 'GET') return route.fulfill({status:404});
    if (p === `${api}session`) return route.fulfill({headers,json:{device}});
    const [,id,suffix] = p.match(/^\/api\/v1\/timelines\/(default|[a-f0-9]{32})(?:\/(.*))?$/) || [,'default',p.slice(api.length)];
    let result;
    if (f.intercept) result = await f.intercept(call,id,suffix);
    if (result) return route.fulfill(result);
    if (p === catalog && method === 'GET') return route.fulfill({json:{timelines:[...f.rooms].map(([id,name])=>({id,name}))}});
    if (p === catalog && method === 'POST') { const id = 'f'.repeat(32), name = call.body.name; f.rooms.set(id,name); return route.fulfill({status:201,json:{id,name}}); }
    if (!f.rooms.has(id)) return route.fulfill({status:404,json:{error:{code:'timeline_not_found',message:'Room removed'}}});
    if (!suffix && method === 'GET') return route.fulfill({json:{id,name:f.rooms.get(id),revision:rev,message_count:f.counts.get(id) || 0}});
    if (!suffix && method === 'PATCH' && id !== 'default') {
      const {name,expected_name} = call.body;
      if (expected_name !== f.rooms.get(id)) return route.fulfill({status:409,json:{error:{code:'timeline_changed',message:'Timeline name has changed'}}});
      f.rooms.set(id,name); return route.fulfill({json:{id,name}});
    }
    if (!suffix && method === 'DELETE' || suffix === 'clear') {
      if (!suffix) f.rooms.delete(id);
      const cleared = f.counts.get(id) || 0; f.counts.set(id,0);
      if (cleared) recalled.add(id); // The one fixture row visible to these clients.
      return route.fulfill({json:{id,cleared}});
    }
    if (suffix === 'messages' && method === 'GET') return route.fulfill({json:{
      messages:f.counts.get(id) && u.searchParams.get('after') === '0' ? [text('Only '+f.rooms.get(id))] : [],
      next_cursor:1,next_edit_cursor:0,next_favorite_cursor:0,favorite_changes:[],next_retraction_cursor:recalled.has(id) ? 1 : 0,
      retracted_ids:recalled.has(id) && u.searchParams.get('after_retraction') === '0' ? [msg] : [],
    }});
    if (suffix === 'settings/access') return route.fulfill({json:{password_required:false}});
    if (suffix === 'devices') return route.fulfill({json:{devices:[device]}});
    f.errors.push(method+' '+p); return route.fulfill({status:404,json:{error:{message:'Unexpected route'}}});
  });
  async function open(q) {
    const page = await ctx.newPage(); page.setDefaultTimeout(5000); page.on('pageerror',e => f.errors.push(e.message));
    await page.goto(origin+'/'+q); return page;
  }
  f.page = await open(query); f.open = open;
  t.after(() => assert.deepEqual(f.errors,[])); return f;
}
const poll = p => p.evaluate(() => dispatchEvent(new Event('test-poll')));
const waitText = (p, sel, s) => p.locator(sel).filter({hasText:s}).waitFor();
const phrase = 'Delete all', removePhrase = 'Delete timeline';
const fillProof = (p,s = phrase) => p.locator('#timeline-confirmation').fill(s);
const mutations = f => f.calls.filter(c => c.p.endsWith('/clear') || c.method === 'DELETE');
const select = p => p.locator('select#timeline-select');
const choose = (p,id) => select(p).selectOption(id);
const selected = p => select(p).evaluate(el => [el.value, el.selectedOptions[0]?.label]);

test('named scope at 320px: all authenticated content uses the exact namespace; globals and granted URLs are not nested', async t => {
  const {page,calls,errors} = await fixture(t,{query:`?timeline=${A}`,width:320});
  await waitText(page,'#messages','Only Work'); await page.locator('#settings-button').click(); await waitText(page,'#access-settings-status','No password');
  await page.locator('#device-button').click(); await waitText(page,'#device-list','Test browser');
  assert.ok(calls.some(c=>c.p === `${api}devices`)); assert.ok(calls.some(c=>c.p === `${api}settings/access`));
  const box = async s => page.locator(s).boundingBox();
  const rail = await box('#sidebar'), devices = await box('#device-button'), exp = await box('#export-button'), server = await box('.sidebar-server');
  assert.equal(rail.width,56); assert.ok(devices.y > exp.y+exp.height && devices.y < server.y);
  assert.deepEqual(await selected(page),[A,'Work']);
  await page.getByRole('button', {name:'Choose timeline: Work', exact:true}).waitFor();
  assert.equal(await page.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
  // Exercise the common boundary independently of presentation. Existing search,
  // group, preview, edit, gallery and export tests drive their respective callers.
  const paths = ['messages','messages/text','messages/file',`messages/${msg}`,`messages/${msg}/text`,`messages/${msg}/favorite`,
    `messages/${msg}/link-preview`,`files/${msg}`,`files/${msg}/link`,'search','export','export/zip-link','export/group-zip-link'];
  const ticket = '_'.repeat(43), globals = ['session','devices','settings/access','timelines',`timelines/${A}`,`timelines/${A}/clear`,
    `export/downloads/${ticket}`,`downloads/${ticket}`,`downloads/${ticket}/status`];
  // Run in the app's world (some Chromium drivers isolate page.evaluate).
  await page.addScriptTag({content:`(async () => {
    const paths = [], saved = window.fetch;
    window.fetch = async url => { paths.push(new URL(url).pathname+new URL(url).search); return new Response('{}'); };
    try { for (const s of ${JSON.stringify([...paths,...globals])}) await authenticatedFetch('/api/v1/'+s+'?keep=1'); }
    finally { window.fetch = saved; document.body.dataset.routes = JSON.stringify(paths); }
  })()`});
  await page.locator('body[data-routes]').waitFor();
  const urls = JSON.parse(await page.locator('body').getAttribute('data-routes'));
  assert.deepEqual(urls,[...paths.map(s=>scope(A)+s),...globals.map(s=>api+s)].map(p=>p+'?keep=1'));
  assert.ok(!errors.length && !calls.some(c=>c.p===api+'messages'));
});

const switcher = (p, name) => p.getByRole('button', {name:`Choose timeline: ${name}`, exact:true});
const menu = p => p.locator('dialog#timeline-menu');
const lock = p => p.evaluate(() => {
  const key = 'ferry.local-lock.v1'; localStorage.setItem(key,'bad-record'); dispatchEvent(new StorageEvent('storage',{storageArea:localStorage,key}));
});
const manage = p => p.locator('#timeline-chooser').getByRole('button', {name:'Manage timelines', exact:true});
const focused = async loc => assert.ok(await loc.evaluate(el => el.matches(':focus')), `Expected focus on ${loc}`);

test('both rails open the same manager; cancelling returns keyboard focus through each layer', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page;
  await waitText(p,'#messages','Only Work');
  const manager = manage(p), dialog = menu(p), add = dialog.locator('#timeline-new'), rename = dialog.locator('#timeline-rename'), remove = dialog.locator('#timeline-remove');
  const name = dialog.locator('#timeline-name');
  assert.equal(await manager.getAttribute('id'),'timeline-manage');
  for (const opener of [manager,p.locator('#timeline-switcher')]) {
    assert.equal(await opener.getAttribute('aria-controls'),'timeline-menu');
    assert.equal(await opener.getAttribute('aria-haspopup'),'dialog');
  }
  // Track the live manager and actions, not locators that might resolve to a second set.
  const controls = await dialog.evaluateHandle(el => [el,...['timeline-new','timeline-rename','timeline-remove','timeline-name'].map(id => el.querySelector('#'+id))]);
  const native = await select(p).elementHandle();
  const sameManager = async () => {
    assert.ok(await controls.evaluate(([el,...actions]) => el.matches(':modal') && actions.every(action =>
      el.contains(action) && document.querySelectorAll('#'+action.id).length === 1)));
    assert.ok(await native.evaluate(el => el === document.querySelector('#timeline-select') && el.closest('#timeline-chooser')));
    assert.equal(await p.getByRole('dialog',{name:'Manage timelines',exact:true}).getAttribute('id'),'timeline-menu');
  };
  await manager.press('Enter'); await sameManager(); assert.equal(await dialog.getByRole('combobox').count(),0);
  await p.keyboard.press('Escape'); await dialog.waitFor({state:'hidden'}); await focused(manager);
  await p.setViewportSize({width:320,height:680});
  const opener = switcher(p,'Work'), toggle = p.locator('#sidebar-toggle');
  await opener.waitFor(); assert.equal(await opener.getAttribute('id'), 'timeline-switcher');
  assert.equal(await opener.getAttribute('title'), 'Choose timeline: Work');
  assert.ok(await manager.isHidden()); assert.ok(await select(p).isHidden());
  await toggle.press('Tab'); await focused(opener);
  await p.keyboard.press('Enter');
  await dialog.waitFor(); await sameManager();
  assert.equal(await dialog.getByRole('combobox',{name:'Timeline',exact:true}).count(),1);
  await focused(select(p)); assert.deepEqual(await selected(p),[A,'Work']);
  assert.equal(await toggle.getAttribute('aria-expanded'),'false'); assert.ok(await p.locator('#sidebar-shade').isHidden());
  await p.keyboard.press('Tab'); await focused(add); await p.keyboard.press('Enter');
  await focused(name); assert.equal(await p.locator('dialog:modal').count(),1);
  const bounds = await dialog.boundingBox(); assert.ok(bounds.x >= 0 && bounds.x+bounds.width <= 320);
  await name.fill('Never create this'); await p.keyboard.press('Escape');
  await name.waitFor({state:'hidden'}); await focused(add); assert.equal(await name.inputValue(),'');
  await p.keyboard.press('Tab'); await focused(rename); await p.keyboard.press('Enter');
  await focused(name); assert.equal(await name.inputValue(),'Work');
  await name.fill('Not committed');
  for (const width of [1280,320]) {
    await p.setViewportSize({width,height:680}); await p.locator(`#sidebar-toggle[aria-expanded="${width === 1280}"]`).waitFor();
    await sameManager(); await focused(name); assert.equal(await name.inputValue(),'Not committed');
  }
  await p.keyboard.press('Escape'); await focused(rename);
  await p.keyboard.press('Tab'); await focused(remove); await p.keyboard.press('Space');
  await waitText(p,'#timeline-confirm-summary','“Work” — 82 messages');
  await fillProof(p,removePhrase); assert.ok(await p.locator('#timeline-confirm').isEnabled());
  await p.locator('#timeline-cancel').press('Enter'); await focused(remove);
  assert.equal(await p.locator('#timeline-confirmation').inputValue(),'');
  await p.keyboard.press('Tab');
  const close = dialog.getByRole('button', {name:'Close', exact:true}); await focused(close);
  assert.equal(await close.getAttribute('id'), 'timeline-menu-close');
  await p.keyboard.press('Enter'); await dialog.waitFor({state:'hidden'}); await focused(opener);
  await p.keyboard.press('Space'); await focused(select(p));
  await p.keyboard.press('Escape'); await dialog.waitFor({state:'hidden'}); await focused(opener);
  assert.equal(await toggle.getAttribute('aria-expanded'),'false');
  await p.keyboard.press('Enter'); await focused(select(p));
  await p.setViewportSize({width:1280,height:680});
  await p.locator('#sidebar-toggle[aria-expanded="true"]').waitFor();
  await sameManager(); await focused(add); assert.equal(await dialog.getByRole('combobox').count(),0);
  await p.keyboard.press('Escape'); await dialog.waitFor({state:'hidden'}); await focused(manager);
  assert.ok(await opener.isHidden()); assert.ok(await select(p).isVisible()); assert.deepEqual(await selected(p),[A,'Work']);
  assert.equal(new URL(p.url()).search,'?timeline='+A);
  assert.deepEqual(f.calls.filter(c => c.method !== 'GET').map(c => c.p), [api+'access/join']);
});

for (const width of [1280,320]) test(`${width}px: cancel restores the native selection and draft; choosing again opens the room without moving another tab`, async t => {
  const f = await fixture(t,{width}), p = f.page; await waitText(p,'#messages','Only Default');
  const peer = await f.open(''); await waitText(peer,'#messages','Only Default');
  await p.bringToFront(); await p.locator('#text').fill('Only in Default'); await p.locator('#file').setInputFiles({name:'only-here.txt',mimeType:'text/plain',buffer:Buffer.from('local')});
  const compact = width === 320;
  if (compact) {
    await switcher(p,'Default').press('Enter'); await focused(select(p));
    for (const id of ['timeline-rename','timeline-remove']) {
      const action = menu(p).locator('#'+id); assert.ok(await action.isVisible()); assert.ok(await action.isDisabled());
    }
  }
  const cancel = decideConfirmation(p,false);
  await choose(p,A); assert.match(await cancel,/discard unsent/i);
  if (compact) { assert.ok(await menu(p).isVisible()); await focused(select(p)); }
  assert.deepEqual(await selected(p),['default','Default']); assert.equal(new URL(p.url()).search,'');
  assert.equal(await p.locator('#text').inputValue(),'Only in Default'); assert.equal(await p.locator('#attachment-queue li').count(),1);
  assert.ok(!f.calls.some(c => c.p === scope(A)+'messages'));
  const accept = decideConfirmation(p);
  if (compact) await p.keyboard.press('w'); // Native select type-ahead chooses Work, without an Open step.
  else await choose(p,A);
  assert.match(await accept,/discard unsent/i); await waitText(p,'#messages','Only Work'); assert.equal(new URL(p.url()).search,'?timeline='+A);
  if (compact) {
    await switcher(p,'Work').waitFor(); assert.equal(await p.locator('#sidebar-toggle').getAttribute('aria-expanded'),'false');
    await waitText(p,'#composer-timeline','Timeline: Work'); assert.ok(await select(p).isHidden());
  }
  assert.equal(await p.locator('#text').inputValue(),''); assert.equal(await p.locator('#attachment-queue li').count(),0);
  assert.equal(await p.locator('#status').textContent(),''); assert.deepEqual(await selected(p),[A,'Work']);
  assert.deepEqual(await selected(peer),['default','Default']);
  assert.ok(f.calls.some(c => c.p===scope(A)+'messages' && new URLSearchParams(c.query).get('after') === '0'));
  assert.ok(!f.calls.some(c=>c.p.endsWith('/messages/file') || c.p.endsWith('/messages/text')));
});

test('inline Add: cancel writes nothing, create errors stay in the manager, retry opens the new room', async t => {
  const f = await fixture(t), p = f.page; await waitText(p,'#messages','Only Default');
  const chooser = p.locator('#sidebar #timeline-chooser'), dialog = menu(p);
  assert.equal(await chooser.getByRole('combobox',{name:'Timeline',exact:true}).getAttribute('id'),'timeline-select');
  assert.deepEqual(await chooser.locator('button:not(select button)').evaluateAll(els => els.map(el => el.id)),['timeline-manage']);
  assert.equal(await p.locator('#timeline-picker').count(),0);
  await manage(p).click(); assert.equal(await dialog.getByRole('combobox').count(),0);
  const start = dialog.locator('#timeline-new'), name = dialog.locator('#timeline-name'), add = dialog.locator('#timeline-add');
  for (const [id,label] of [['timeline-new','Add timeline'],['timeline-rename','Rename timeline'],['timeline-remove','Remove timeline']]) {
    const action = dialog.getByRole('button',{name:label,exact:true});
    assert.equal(await action.getAttribute('id'),id); assert.equal(await action.innerText(),label);
    assert.equal(await action.isDisabled(),id !== 'timeline-new');
  }
  const creates = () => f.calls.filter(c => c.p === catalog && c.method === 'POST').map(c => c.body);
  await start.click(); await focused(name); assert.equal(await add.innerText(),'Add and open');
  await name.fill('Not shared'); await dialog.getByRole('button',{name:'Cancel',exact:true}).click();
  await name.waitFor({state:'hidden'}); await focused(start); assert.deepEqual(creates(),[]); assert.deepEqual(await selected(p),['default','Default']);
  await start.click(); assert.equal(await name.inputValue(),'');
  await name.fill('   '); assert.ok(await add.isDisabled());
  f.intercept = c => c.p === catalog && c.method === 'POST' ? {status:409,json:{error:{message:'Name already in use'}}} : null;
  await name.fill('Work'); await add.click(); await dialog.getByRole('status').filter({hasText:'Name already in use'}).waitFor();
  assert.deepEqual(await selected(p),['default','Default']); assert.equal(new URL(p.url()).search,'');
  assert.doesNotMatch(await p.locator('#timeline-switch-status').textContent(),/Name already in use/);
  f.intercept = null; await name.fill('Created'); await name.press('Enter');
  const created = 'f'.repeat(32); await p.waitForURL(origin+'/?timeline='+created); await p.locator('#composer').waitFor();
  assert.deepEqual(await selected(p),[created,'Created']); assert.deepEqual(creates(),[{name:'Work'},{name:'Created'}]);
});

async function assertRoomLabels(p, name) {
  assert.deepEqual(await selected(p),[A,name]);
  assert.equal(await select(p).getAttribute('title'),name);
  assert.equal(await p.locator('#timeline-switcher').getAttribute('aria-label'),`Choose timeline: ${name}`);
  for (const sel of ['#composer-timeline',...['search','favorites','export'].map(id=>`#${id}-page .devices-head > p`)]) {
    assert.equal(await p.locator(sel).textContent(),`Timeline: ${name}`,sel);
  }
}

const patches = f => f.calls.filter(c=>c.method === 'PATCH').map(({p,body})=>[p,body]);

// Deliver the real fixture response but hold its already-parsed body. Aborting
// fetch alone cannot prevent this callback from returning after a rename/lock.
async function holdNextJSON(p, pathname) {
  await p.addScriptTag({content:`{
    const json = Response.prototype.json;
    Response.prototype.json = async function () {
      if (new URL(this.url).pathname !== ${JSON.stringify(pathname)}) return json.call(this);
      Response.prototype.json = json;
      const data = await json.call(this);
      document.body.dataset.heldBody = 'true';
      await new Promise(resolve => window.addEventListener('release-json',resolve,{once:true}));
      delete document.body.dataset.heldBody;
      return data;
    };
  }`});
  const waiting = p.locator('body[data-held-body]');
  return {
    started: () => waiting.waitFor({state:'attached'}),
    async release() { await p.evaluate(() => dispatchEvent(new Event('release-json'))); await waiting.waitFor({state:'detached'}); },
  };
}

test('rename updates the current room in place only after its ACK, preserving unpublished text, edit and file', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page;
  const row = p.locator(`#messages article[data-message-id="${msg}"]`); await row.waitFor();
  await p.locator('#text').fill('Keep this draft');
  await p.locator('#file').setInputFiles({name:'unsent.txt',mimeType:'text/plain',buffer:Buffer.from('local')});
  await clickMessageAction(row,'Edit'); await row.locator('.edit-text').fill('Not published');
  const staleCatalog = await holdNextJSON(p,catalog);
  await select(p).focus(); await staleCatalog.started();
  await manage(p).click(); await menu(p).locator('#timeline-rename').click();
  const name = menu(p).locator('#timeline-name'), submit = menu(p).locator('#timeline-add');
  assert.equal(await name.inputValue(),'Work'); assert.ok(await submit.isDisabled());
  assert.equal(await submit.innerText(),'Save name'); await name.fill('  Port calls  ');
  const ack = deferred(), started = p.waitForRequest(r=>r.method() === 'PATCH');
  f.intercept = c => c.method === 'PATCH' ? ack.promise : null;
  await submit.click(); await started; assert.ok(await submit.isDisabled()); await assertRoomLabels(p,'Work');
  assert.deepEqual(patches(f),[[catalog+'/'+A,{name:'Port calls',expected_name:'Work'}]]);
  f.rooms.set(A,'Port calls'); ack.resolve({json:{id:A,name:'Port calls'}});
  await waitText(p,'#timeline-current','Current timeline: Port calls');
  await staleCatalog.release(); await assertRoomLabels(p,'Port calls');
  assert.equal(new URL(p.url()).search,'?timeline='+A); assert.ok(await p.locator('#app-confirm-dialog').isHidden());
  assert.equal(await p.locator('#text').inputValue(),'Keep this draft');
  assert.equal(await p.locator('#attachment-queue .file-name').textContent(),'unsent.txt');
  assert.equal(await row.locator('.edit-text').inputValue(),'Not published');
  assert.deepEqual(f.calls.filter(c=>c.method !== 'GET').map(c=>[c.method,c.p]),[['POST',api+'access/join'],['PATCH',catalog+'/'+A]]);
});

test('rename failures and a concurrent change never publish the requested label or overwrite the peer', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await p.locator('#text').fill('Unsent on failure'); await manage(p).click(); await menu(p).locator('#timeline-rename').click();
  const name = menu(p).locator('#timeline-name'), submit = menu(p).locator('#timeline-add'), status = menu(p).getByRole('status');
  await name.fill('Coast');
  for (const [reply,reason] of [
    [{status:503,json:{error:{message:'Rename unavailable'}}}, 'Rename unavailable'],
    [{json:{id:B,name:'Coast'}}, 'Invalid timeline response'],
    [{json:{id:A,name:'Wrong name'}}, 'Invalid timeline response'],
  ]) {
    f.intercept = c => c.method === 'PATCH' ? reply : null;
    const answered = p.waitForResponse(r=>r.request().method() === 'PATCH');
    await submit.click(); await answered; await status.filter({hasText:reason}).waitFor();
    await assertRoomLabels(p,'Work'); assert.equal(await name.inputValue(),'Coast');
  }
  // Change the catalog after the editor captured its baseline. A second submit
  // must not silently rebase the precondition to the peer's current name.
  f.intercept = null; f.rooms.set(A,'Peer name'); await submit.click();
  await status.filter({hasText:'Peer name'}).waitFor(); await assertRoomLabels(p,'Peer name');
  assert.equal(await name.inputValue(),'Coast'); assert.ok(await submit.isDisabled());
  await name.press('Enter'); assert.equal(f.rooms.get(A),'Peer name');
  assert.equal(await p.locator('#text').inputValue(),'Unsent on failure'); assert.equal(new URL(p.url()).search,'?timeline='+A);
  assert.deepEqual(patches(f),Array(4).fill([catalog+'/'+A,{name:'Coast',expected_name:'Work'}]));
  await menu(p).getByRole('button',{name:'Cancel',exact:true}).click(); await menu(p).locator('#timeline-rename').click();
  assert.equal(await name.inputValue(),'Peer name'); await name.fill('Reviewed'); await submit.click();
  await waitText(p,'#timeline-current','Current timeline: Reviewed'); await assertRoomLabels(p,'Reviewed');
  assert.deepEqual(patches(f).at(-1),[catalog+'/'+A,{name:'Reviewed',expected_name:'Peer name'}]);
});

test('a failed catalog refresh reports inline; a later refresh updates labels without switching rooms', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  f.intercept = c => c.p === catalog && c.method === 'GET' ? {status:503,json:{error:{message:'Catalog unavailable'}}} : null;
  const status = p.locator('#timeline-switch-status'), travel = select(p).locator(`option[value="${B}"]`);
  await select(p).focus(); await status.filter({hasText:'Catalog unavailable'}).waitFor();
  assert.ok(await menu(p).isHidden()); assert.deepEqual(await selected(p),[A,'Work']);
  assert.equal(await travel.evaluate(el => el.label),'Travel'); assert.ok(await p.locator('#composer').isVisible());
  await p.locator('#text').fill('Keep on external rename'); f.intercept = null; f.rooms.delete(B); f.rooms.set(A,'Pier 4');
  await select(p).focus(); await travel.waitFor({state:'detached'});
  assert.equal(await status.textContent(),''); await assertRoomLabels(p,'Pier 4'); await waitText(p,'#messages','Only Work');
  await manage(p).click(); await waitText(p,'#timeline-current','Pier 4'); await menu(p).locator('#timeline-rename').click();
  assert.equal(await menu(p).locator('#timeline-name').inputValue(),'Pier 4');
  assert.equal(await p.locator('#text').inputValue(),'Keep on external rename'); assert.equal(new URL(p.url()).search,'?timeline='+A);
  assert.deepEqual(patches(f),[]);
});

test('clear reviews full server count, exact case and spacing, no Enter submission; cancel/late detail and conflict cannot authorize a write', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  const clear = () => clickChatAction(p, '#clear-history'), confirm = p.locator('#timeline-confirm');
  const held = deferred(); f.intercept = call => call.p === catalog+'/'+A ? held.promise : null;
  await clear(); await p.locator('#timeline-cancel').click(); await p.locator('#chat-more:focus').waitFor(); held.resolve({json:{id:A,name:'Work',revision:rev,message_count:5}});
  assert.equal(await p.locator('#timeline-confirmation').inputValue(),''); assert.equal(await confirm.isDisabled(),true);
  f.intercept = null; await clear(); await waitText(p,'#timeline-confirm-summary','82 messages');
  assert.match(await p.locator('#timeline-confirm-summary').innerText(), /Work.+timeline itself stays/);
  assert.equal(await p.locator('label[for="timeline-confirmation"] strong').innerText(), phrase);
  for (const bad of [removePhrase,'delete all','Delete All',' Delete all','Delete all ','Delete  all']) { await fillProof(p,bad); assert.ok(await confirm.isDisabled()); await p.keyboard.press('Enter'); }
  await fillProof(p); assert.equal(await confirm.isEnabled(),true); await p.keyboard.press('Enter'); await confirm.press('Enter');
  await p.keyboard.press('Escape'); await p.locator('#chat-more:focus').waitFor(); assert.deepEqual(mutations(f),[]);
  await clear(); await waitText(p,'#timeline-confirm-summary','82 messages'); assert.equal(await p.locator('#timeline-confirmation').inputValue(),'');
  f.intercept = c => c.p.endsWith('/clear') ? {status:409,json:{error:{message:'Revision changed'}}} : null;
  await fillProof(p); await confirm.click(); await waitText(p,'#timeline-confirm-status','Revision changed'); assert.ok(await confirm.isDisabled());
  assert.deepEqual(mutations(f).map(c=>[c.p,c.method,c.body]),[[catalog+'/'+A+'/clear','POST',{confirmation:phrase,revision:rev}]]);
  await p.locator('#timeline-cancel').click(); f.intercept = null;
  await p.locator('#text').fill('unsent stays here'); await clear(); await fillProof(p); await confirm.click();
  await waitText(p,'#recall-result','Cleared 82'); await p.locator('#messages article').waitFor({state:'detached'});
  assert.equal(await p.locator('#text').inputValue(),'unsent stays here');
  assert.equal(mutations(f).length,2); assert.deepEqual(await selected(p),[A,'Work']);
});

test('chat bar: Favorites, Search, then More options with Select messages, Auto-cleanup and Clear history; keyboard, Escape and outside presses', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  const bar = p.getByRole('group',{name:'Timeline controls'}), more = bar.getByRole('button',{name:'More options',exact:true});
  const menu = p.getByRole('menu',{name:'More options'}), focusedID = () => p.evaluate(() => document.activeElement?.id);
  const ids = () => bar.getByRole('button').evaluateAll(es => es.map(e => e.id));
  assert.deepEqual(await bar.getByRole('button').evaluateAll(es => es.map(e => [e.id, e.getAttribute('aria-label'), e.title, e.textContent.trim()])),
    [['timeline-filter','Filter by type: all','Filter by type: all','All'],['chat-favorites','Favorites','Favorites',''],['chat-search','Search','Search',''],['chat-more','More options','More options','']]);
  assert.equal(await p.locator('#sidebar #search-button, #sidebar #favorites-button').count(), 0, 'Search and Favorites live only in the chat bar');
  const x = await Promise.all(['#timeline-filter','#chat-favorites','#chat-search','#chat-more'].map(async s => (await p.locator(s).boundingBox()).x));
  assert.deepEqual([...x].sort((a,b) => a-b), x, 'Filter, then Favorites, Search and More options');
  assert.deepEqual(await more.evaluate(e => ['aria-haspopup','aria-expanded','aria-controls'].map(a => e.getAttribute(a))), ['menu','false','chat-more-menu']);
  assert.ok(await menu.isHidden());

  await more.focus(); await p.keyboard.press('Enter'); await menu.waitFor();
  assert.equal(await more.getAttribute('aria-expanded'),'true'); assert.equal(await focusedID(),'select-messages');
  assert.deepEqual(await menu.getByRole('menuitem').allInnerTexts(), ['Select messages','Auto-cleanup','Clear history']);
  assert.deepEqual(await menu.getByRole('menuitem').evaluateAll(es => es.map(e => e.querySelector('svg.action-icon') !== null)), [true,true,true]);
  const box = await menu.boundingBox(), vp = p.viewportSize();
  assert.ok(box.x >= 0 && box.x+box.width <= vp.width && box.y >= (await bar.boundingBox()).y, 'Menu opens below the bar, on screen');
  for (const [key, id] of [['ArrowDown','auto-cleanup'],['ArrowDown','clear-history'],['ArrowDown','select-messages'],['ArrowUp','clear-history'],['Home','select-messages'],['End','clear-history']]) {
    await p.keyboard.press(key); assert.equal(await focusedID(), id, key);
  }
  await p.keyboard.press('Escape'); await menu.waitFor({state:'hidden'});
  assert.equal(await focusedID(),'chat-more'); assert.equal(await more.getAttribute('aria-expanded'),'false');
  assert.equal(await p.locator('#conversation').isVisible(), true, 'Escape closes only the menu');
  await p.keyboard.press('ArrowUp'); await menu.waitFor(); assert.equal(await focusedID(),'clear-history');
  await p.mouse.click(vp.width - 4, 400); await menu.waitFor({state:'hidden'}); // Not focusable: focus returns.
  assert.equal(await focusedID(),'chat-more');
  await more.click(); await menu.waitFor(); await p.locator('#text').click(); await menu.waitFor({state:'hidden'});
  assert.equal(await focusedID(),'text', 'An outside control keeps the focus it took');
  await more.click(); await p.keyboard.press('Tab'); await menu.waitFor({state:'hidden'});
  assert.ok(!['chat-more','select-messages','auto-cleanup','clear-history'].includes(await focusedID()));
  await more.click(); await more.click(); await menu.waitFor({state:'hidden'}); assert.equal(await focusedID(),'chat-more');

  // Editing disables Select messages and Clear history as before; Auto-cleanup doesn't touch the draft.
  await clickMessageAction(p.locator('#messages article'),'Edit'); await p.locator('.edit-text').waitFor();
  await more.click(); await menu.waitFor();
  assert.ok(await p.locator('#select-messages').isDisabled()); assert.ok(await p.locator('#clear-history').isDisabled());
  assert.equal(await focusedID(),'auto-cleanup'); await p.keyboard.press('ArrowDown'); assert.equal(await focusedID(),'auto-cleanup');
  await p.keyboard.press('Escape'); await menu.waitFor({state:'hidden'}); assert.equal(await focusedID(),'chat-more');
  await p.locator('.edit-cancel').click();

  await clickChatAction(p,'#select-messages'); await menu.waitFor({state:'hidden'});
  assert.deepEqual(await ids(), ['cancel-selection','recall-selected']); assert.equal(await focusedID(),'cancel-selection');
  await p.keyboard.press('Escape'); assert.equal(await focusedID(),'chat-more');
  assert.deepEqual(await ids(), ['timeline-filter','chat-favorites','chat-search','chat-more']);

  // A category hides both items, so More options is not offered; Favorites and Search don't apply to its results.
  f.intercept = c => c.p.endsWith('/search') ? {json:{messages:[],favorite_changes:[],has_more:false,next_before:0}} : null;
  { await p.locator('#timeline-filter').click(); await p.locator('#timeline-filter-menu [data-value="media"]').click(); await p.keyboard.press('Escape'); } await waitText(p,'#timeline-filter-status','No matching');
  assert.deepEqual(await ids(), ['timeline-filter', 'timeline-filter-reset']);
  { await p.locator('#timeline-filter').click(); await p.locator('#timeline-filter-menu [data-value=""]').click(); await p.keyboard.press('Escape'); } await more.waitFor();
  assert.deepEqual(await ids(), ['timeline-filter','chat-favorites','chat-search','chat-more']);
  assert.deepEqual(mutations(f),[]);
});

test('peer clear leaves an unpublished edit available for local copy only, separate from the composer', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page;
  const row = p.locator('#messages article'); await row.waitFor();
  await p.locator('#text').fill('different unsent draft');
  await clickMessageAction(row,'Edit'); await row.locator('.edit-text').fill('my unpublished\ncorrection');

  const peer = await f.open(`?timeline=${A}`); await waitText(peer,'#messages','Only Work');
  await clickChatAction(peer, '#clear-history'); await fillProof(peer); await peer.locator('#timeline-confirm').click();
  await waitText(peer,'#recall-result','Cleared 82');
  await p.bringToFront(); await poll(p); await row.waitFor({state:'detached'});
  const recovery = p.getByLabel('Unsent edit of a recalled message'); await recovery.waitFor();
  await recovery.press('Control+a');
  assert.deepEqual(await recovery.evaluate(el=>[el.readOnly,el.value.slice(el.selectionStart,el.selectionEnd),el.form]),[true,'my unpublished\ncorrection',null]);
  assert.equal(await p.locator('#text').inputValue(),'different unsent draft');
  assert.equal(await peer.locator('#timeline-drafts textarea').count(),0);

  // Even with an empty composer, leaving this recovered edit needs a decision.
  await p.locator('#text').fill('');
  const cancel = decideConfirmation(p,false); await choose(p,'default'); assert.match(await cancel,/discard unsent/i);
  assert.equal(await recovery.inputValue(),'my unpublished\ncorrection'); assert.deepEqual(await selected(p),[A,'Work']);
  const accept = decideConfirmation(p); await choose(p,'default'); assert.match(await accept,/discard unsent/i);
  await waitText(p,'#messages','Only Default');
  assert.equal(await p.locator('#text').inputValue(),''); assert.equal(await p.locator('#timeline-drafts textarea').count(),0);
  assert.deepEqual(f.calls.filter(c=>['POST','PUT'].includes(c.method)).map(c=>c.p),[api+'access/join',catalog+'/'+A+'/clear']);
});

test('a recall does not keep a copy merely because the editor was open', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  const version = (n,value) => ({...text(value),edit_sequence:n});
  let edit = version(1,'not a draft\r\noriginal');
  f.intercept = (c,id,suffix) => suffix === 'messages' ? {json:{messages:[],next_cursor:1,
    next_edit_cursor:edit?.edit_sequence || 2,edited_messages:edit ? [edit] : [],
    next_retraction_cursor:edit ? 0 : 1,retracted_ids:edit ? [] : [msg],next_favorite_cursor:0,favorite_changes:[]}} : null;
  await poll(p); await waitText(p,'#messages','not a draft'); await clickMessageAction(p.locator('#messages article'),'Edit');
  edit = version(2,'changed by a peer'); await poll(p); await waitText(p,'.edit-latest','changed by a peer');
  edit = null; await poll(p); await p.locator('#messages article').waitFor({state:'detached'});
  assert.equal(await p.locator('#timeline-drafts textarea').count(),0);
});

test('clear ACK continues every feed past outstanding recalls and never removes a post-clear send', {timeout:20000}, async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  const ack = deferred(), reading = deferred(), oldRead = deferred(), root = scope(A), newRow = {...text('sent while clear ACK was pending'),id:B,sequence:32};
  const after = c => ['after','after_retraction','after_edit','after_favorite'].map(k=>Number(new URLSearchParams(c.query).get(k)));
  const page = (m,r,e,s,fields={}) => ({json:{messages:[],retracted_ids:[],edited_messages:[],favorite_changes:[],
    next_cursor:m,next_retraction_cursor:r,next_edit_cursor:e,next_favorite_cursor:s,...fields}});
  const recalls = start => Array.from({length:200},(_,i)=>(i+start).toString(16).padStart(32,'0'));
  let blocked = false, localSend;
  f.counts.set(A,1);
  const baseline = f.calls.length;
  f.intercept = (c,id,suffix) => {
    if (suffix === 'clear') return ack.promise;
    if (suffix === 'messages/text') { localSend = {...text(c.body.text),id:rev,sequence:33}; return {status:201,json:localSend}; }
    if (suffix !== 'messages') return;
    const [,r] = after(c);
    if (r === 0) return page(1,6,10,15,{edited_messages:[{...text('before clear'),edit_sequence:10}],
      favorite_changes:[{id:msg,sequence:15,favorite:true}]});
    if (r === 6) return page(32,206,10,16,{messages:[newRow],retracted_ids:recalls(1),favorite_changes:[{id:B,sequence:16,favorite:true}]});
    if (r === 206 && !blocked) { blocked = true; reading.resolve(); return oldRead.promise; }
    if (r === 206) return page(32,406,10,16,{retracted_ids:recalls(201)});
    if (r === 406) return page(32,407,10,16,{retracted_ids:[msg]});
    return page(33,407,10,16,{messages:[localSend]});
  };
  await poll(p); await waitText(p,'#messages','before clear'); await p.locator('#text').fill('send this only on click');
  await clickChatAction(p, '#clear-history'); await fillProof(p); await p.locator('#timeline-confirm').click();
  // A peer published AFTER the server committed the clear, BEFORE this ACK.
  // Hold the next feed request: the ACK must neither wait for it nor rewind it.
  await poll(p); await reading.promise; await waitText(p,'#messages',newRow.text);
  ack.resolve({json:{id:A,cleared:1}}); await waitText(p,'#recall-result','Cleared 1');
  await p.locator(`#messages [data-message-id="${msg}"]`).waitFor({state:'detached'});
  oldRead.resolve({status:401,json:{}}); // Superseded; no right to disconnect this tab.
  assert.deepEqual(await p.locator('#messages .message-text').allTextContents(),[newRow.text]);
  await openChatView(p, 'favorites'); await waitText(p,'#favorites-status','1 favorite,');
  assert.deepEqual(await p.locator('#favorites-results .message-text').allTextContents(),[newRow.text]);
  await p.locator('#timeline-button').click(); await p.locator('#send').click(); await waitText(p,'#messages','send this only on click');
  assert.deepEqual(f.calls.filter(c=>c.p.endsWith('/messages/text')).map(c=>[c.p,c.body]),[[root+'messages/text',{text:'send this only on click'}]]);
  assert.deepEqual(f.calls.slice(baseline).filter(c=>c.p === root+'messages').map(after),[
    [1,0,0,0],[1,6,10,15],[32,206,10,16],[32,206,10,16],[32,406,10,16],[32,407,10,16],
  ]);
});

test('Remove reviews fresh detail on every attempt and stays visible but disabled in the Default manager', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await manage(p).click(); const remove = menu(p).locator('#timeline-remove'); await remove.click();
  await waitText(p,'#timeline-confirm-summary','82 messages');
  assert.equal(await p.locator('#timeline-confirm-phrase').innerText(),removePhrase);
  for (const bad of [phrase,'delete timeline','Delete timeline ','Delete  timeline']) {
    await fillProof(p,bad); assert.ok(await p.locator('#timeline-confirm').isDisabled());
  }
  await fillProof(p,removePhrase); await p.locator('#timeline-cancel').click();
  assert.deepEqual(mutations(f),[]); assert.deepEqual(await selected(p),[A,'Work']);
  const revision = 'd'.repeat(32);
  f.intercept = c => c.method === 'GET' && c.p === catalog+'/'+A ? {json:{id:A,name:'Work',revision,message_count:83}} : null;
  await focused(remove); await remove.click(); await waitText(p,'#timeline-confirm-summary','83 messages'); await waitText(p,'#timeline-confirm-summary','permanently removes');
  assert.equal(await p.locator('#timeline-confirmation').inputValue(),''); await fillProof(p,removePhrase); await p.locator('#timeline-confirm').click();
  await waitText(p,'#messages','Only Default'); assert.deepEqual(mutations(f).map(c=>[c.p,c.method,c.body]),[[catalog+'/'+A,'DELETE',{confirmation:removePhrase,revision}]]);
  assert.deepEqual(await selected(p),['default','Default']); await manage(p).click();
  assert.ok(await remove.isVisible()); assert.ok(await remove.isDisabled());
});

test('peer removal during upload freezes the queue, recovers drafts and requires deliberate navigation (no replay)', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await p.locator('#text').fill('recover this');
  await p.locator('#file').setInputFiles(['one','two'].map(name=>({name,mimeType:'text/plain',buffer:Buffer.from(name)})));
  const held = deferred(); f.intercept = c => c.p === scope(A)+'messages/file' ? held.promise : null;
  await p.locator('#send').click(); await waitText(p,'#send-progress-label','Sending 1 of 2');
  await choose(p,B); await waitText(p,'#timeline-switch-status','finish');
  assert.deepEqual(await selected(p),[A,'Work']); assert.equal(new URL(p.url()).search,'?timeline='+A);
  assert.ok(await menu(p).isHidden()); assert.ok(!f.calls.some(c=>c.p === scope(B)+'messages'));
  f.rooms.delete(A); await poll(p); await waitText(p,'#timeline-problem-status','no longer available');
  held.resolve({status:201,json:{}}); assert.equal(await p.locator('#timeline-drafts textarea').inputValue(),'recover this');
  assert.deepEqual(await p.locator('#timeline-drafts a').allTextContents(),['Save queued file: one','Save queued file: two']);
  assert.equal(await p.locator('#messages article').count(),0); assert.ok(await p.locator('#composer').isHidden());
  const cancel = decideConfirmation(p,false); await p.locator('#timeline-default').click(); assert.match(await cancel,/discard unsent/i);
  assert.ok(await p.locator('#timeline-problem').isVisible());
  assert.equal(await select(p).inputValue(),''); assert.ok(await p.locator('#timeline-remove').isDisabled());
  assert.equal(f.calls.filter(c=>c.p.endsWith('messages/file')).length,1); assert.ok(!f.calls.some(c=>c.p === api+'messages'));
});

test('a late rename ACK after local lock cannot restore the manager or publish labels', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await manage(p).click(); await menu(p).locator('#timeline-rename').click();
  const ack = await holdNextJSON(p,catalog+'/'+A);
  await menu(p).locator('#timeline-name').fill('Late'); await menu(p).locator('#timeline-add').click(); await ack.started();
  assert.equal(f.rooms.get(A),'Late'); // The server accepted the write before this client locked.
  await lock(p); await p.locator('#local-gate').waitFor(); await ack.release();
  assert.equal(await menu(p).getAttribute('open'),null); assert.equal(await p.locator('#timeline-name').inputValue(),'');
  assert.equal(await p.locator('#timeline-picker-status').textContent(),''); assert.equal(await p.locator('#composer-timeline').textContent(),'');
  assert.equal(await select(p).locator('option').count(),0); assert.equal(await p.locator('#app-shell').isVisible(),false);
  assert.deepEqual(patches(f),[[catalog+'/'+A,{name:'Late',expected_name:'Work'}]]);
});

test('locking closes the confirmation, erases the phrase and does not submit', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work'); await clickChatAction(p, '#clear-history');
  await fillProof(p); await lock(p);
  await p.locator('#local-gate').waitFor(); assert.equal(await p.locator('#timeline-confirmation').inputValue(),''); assert.equal(await p.locator('#timeline-confirm-dialog').getAttribute('open'),null);
  assert.deepEqual(mutations(f),[]);
});

test('a removed deep link makes no content request; opening Default requires an explicit choice', async t => {
  const f = await fixture(t,{query:'?timeline='+'9'.repeat(32)}), p = f.page;
  await waitText(p,'#timeline-problem-status','no longer available'); assert.ok(await p.locator('#composer').isHidden());
  await poll(p); assert.ok(!f.calls.some(c=>c.p.includes('/messages')));
  assert.equal(await select(p).inputValue(),'');
  await manage(p).click();
  for (const id of ['timeline-rename','timeline-remove']) {
    const action = menu(p).locator('#'+id); assert.ok(await action.isVisible()); assert.ok(await action.isDisabled());
  }
  await menu(p).locator('#timeline-menu-close').click();
  await choose(p,'default'); await waitText(p,'#messages','Only Default'); assert.deepEqual(await selected(p),['default','Default']);
});

test('malformed detail never arms a deletion; losing the device session disarms an already typed confirmation', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  f.intercept = c => c.p === catalog+'/'+A ? {json:{id:A,name:'Work',message_count:82,revision:[rev]}} : null;
  await clickChatAction(p, '#clear-history'); await waitText(p,'#timeline-confirm-status','Invalid timeline detail');
  assert.ok(await p.locator('#timeline-confirmation').isDisabled()); await p.locator('#timeline-cancel').click();
  f.intercept = null; await clickChatAction(p, '#clear-history'); await fillProof(p);
  f.intercept = c => c.p === scope(A)+'messages' ? {status:401,json:{}} : null;
  await poll(p); await waitText(p,'#access-error','no longer connected'); assert.equal(await p.locator('#timeline-confirmation').inputValue(),'');
  assert.ok(await p.locator('#timeline-confirm-dialog').isHidden()); assert.deepEqual(mutations(f),[]);
});

test('old server stays quiet in Default, missing named deep links fail closed (including absent capability and invalid selectors)', async t => {
  const f = await fixture(t,{capable:false}), p = f.page; await waitText(p,'#messages','Only Default');
  assert.ok(await p.locator('#clear-history').isHidden()); assert.ok(await p.locator('#timeline-chooser').isHidden());
  await p.setViewportSize({width:320,height:680}); await p.locator('#sidebar-toggle[aria-expanded="false"]').waitFor();
  assert.ok(await p.locator('#timeline-switcher').isHidden()); assert.ok(await p.locator('#timeline-menu').isHidden());
  const baseline = f.calls.filter(c=>c.p === api+'messages').length;
  for (const q of [`?timeline=${A}`,'?timeline=',`?timeline=${A}&timeline=default`]) {
    await p.goto(origin+'/'+q); await p.locator('#timeline-problem').waitFor(); assert.ok(await p.locator('#composer').isHidden()); await poll(p);
  }
  assert.equal(f.calls.filter(c=>c.p === api+'messages').length,baseline); assert.ok(!f.calls.some(c=>c.p.startsWith(catalog))); assert.deepEqual(mutations(f),[]);
});
