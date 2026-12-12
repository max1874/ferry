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
    if (p === `${api}settings/time-zone` && method === 'GET') return route.fulfill({json:{time_zone:'UTC'}});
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
    if (suffix === 'settings/link-previews') return route.fulfill({json:{enabled:false}});
    if (suffix === 'settings/file-limit') return route.fulfill({json:{max_file_bytes:536870912}});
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

const menu = p => p.locator('dialog#timeline-menu');
const manage = p => p.locator('#timeline-chooser').getByRole('button', {name:'Manage timelines', exact:true});
const focused = async loc => assert.ok(await loc.evaluate(el => el.matches(':focus')), `Expected focus on ${loc}`);

test('a confirmed forward clears the Delete retry label when it changes the selection', async t => {
  const f = await fixture(t), p = f.page;
  await waitText(p, '#messages', 'Only Default');
  f.intercept = c => {
    if (c.method === 'DELETE' && c.p === api + 'messages/' + msg) {
      return {status: 500, json: {error: {message: 'Delete unavailable'}}};
    }
    if (c.method === 'POST' && c.p === scope(A) + 'messages/text') {
      return {status: 201, json: {...text(c.body.text), id: 'f'.repeat(32)}};
    }
    return null;
  };
  await clickChatAction(p, '#select-messages');
  await p.locator('#messages').getByRole('checkbox').check();
  const recall = p.locator('#recall-selected');
  const confirmation = decideConfirmation(p);
  await recall.click();
  await confirmation;
  await waitText(p, '#recall-result', '1 failed.');
  assert.equal(await recall.innerText(), 'Retry');
  await p.locator('#selection-actions').click();
  await p.locator('#selection-actions-menu').getByRole('button', {name: 'Forward', exact: true}).click();
  await p.locator('#forward-timeline').selectOption(A);
  await p.locator('#forward-send').click();
  await waitText(p, '#recall-result', 'Forwarded to Work.');
  assert.equal(await p.locator('#messages').getByRole('checkbox').isChecked(), false);
  assert.equal(await recall.innerText(), 'Delete');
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
  const cancel = decideConfirmation(p,false); await p.locator('#timeline-default').click(); assert.match(await cancel,/discard other unsent/i);
  assert.ok(await p.locator('#timeline-problem').isVisible());
  assert.equal(await select(p).inputValue(),''); assert.ok(await p.locator('#timeline-remove').isDisabled());
  assert.equal(f.calls.filter(c=>c.p.endsWith('messages/file')).length,1); assert.ok(!f.calls.some(c=>c.p === api+'messages'));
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


test('startup restores the last confirmed timeline without changing another tab or loading Default content', async t => {
  const f = await fixture(t, {query:'?timeline=' + A}), first = f.page;
  await waitText(first, '#messages', 'Only Work');
  const before = f.calls.length;
  const restarted = await f.open('');
  await waitText(restarted, '#messages', 'Only Work');
  assert.deepEqual(await selected(restarted), [A, 'Work']);
  assert.ok(!f.calls.slice(before).some(c => c.p === api + 'messages'));
  await restarted.goto(origin + '/?timeline=default');
  await waitText(restarted, '#messages', 'Only Default');
  assert.deepEqual(await selected(first), [A, 'Work'], 'A preference never reroutes a live tab');
  const next = await f.open('');
  await waitText(next, '#messages', 'Only Default');
});

test('missing saved timeline falls back, while explicit missing links still require a choice', async t => {
  const f = await fixture(t, {query:'?timeline=' + A}), p = f.page;
  await waitText(p, '#messages', 'Only Work');
  f.rooms.delete(A);
  await p.goto(origin);
  await waitText(p, '#messages', 'Only Default');
  assert.equal(await p.evaluate(() => localStorage.getItem('ferry_last_timeline_v1:me')), 'default');
  await p.goto(origin + '/?timeline=' + A);
  await waitText(p, '#timeline-problem-status', 'no longer available');
  assert.ok(await p.locator('#composer').isHidden());
});
