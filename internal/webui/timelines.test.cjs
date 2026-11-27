// Browser-only fixtures: no live server, persisted credentials or user files.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {clickMessageAction} = require('./test-actions.cjs');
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
    if (p === `${api}session`) return route.fulfill({headers,json:{device}});
    if (p === catalog && method === 'GET') return route.fulfill({json:{timelines:[...f.rooms].map(([id,name])=>({id,name}))}});
    if (p === catalog && method === 'POST') { const id = 'f'.repeat(32), name = call.body.name; f.rooms.set(id,name); return route.fulfill({status:201,json:{id,name}}); }
    const [,id,suffix] = p.match(/^\/api\/v1\/timelines\/(default|[a-f0-9]{32})(?:\/(.*))?$/) || [,'default',p.slice(api.length)];
    let result;
    if (f.intercept) result = await f.intercept(call,id,suffix);
    if (result) return route.fulfill(result);
    if (!f.rooms.has(id)) return route.fulfill({status:404,json:{error:{code:'timeline_not_found',message:'Room removed'}}});
    if (!suffix && method === 'GET') return route.fulfill({json:{id,name:f.rooms.get(id),revision:rev,message_count:f.counts.get(id) || 0}});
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
const fillProof = (p,s) => p.locator('#timeline-confirmation').fill(s);
const mutations = f => f.calls.filter(c => c.p.endsWith('/clear') || c.method === 'DELETE');
async function choose(page, id) {
  await page.locator('#timeline-chooser').click(); await page.locator('#timeline-select').selectOption(id);
  await page.locator('#timeline-open').click();
}

test('named scope at 320px: all authenticated content uses the exact namespace; globals and granted URLs are not nested', async t => {
  const {page,calls,errors} = await fixture(t,{query:`?timeline=${A}`,width:320});
  await waitText(page,'#messages','Only Work'); await page.locator('#settings-button').click(); await waitText(page,'#access-settings-status','No password');
  await page.locator('#device-button').click(); await waitText(page,'#device-list','Test browser');
  assert.ok(calls.some(c=>c.p === `${api}devices`)); assert.ok(calls.some(c=>c.p === `${api}settings/access`));
  const box = async s => page.locator(s).boundingBox();
  const rail = await box('#sidebar'), devices = await box('#device-button'), exp = await box('#export-button'), server = await box('.sidebar-server');
  assert.equal(rail.width,56); assert.ok(devices.y > exp.y+exp.height && devices.y < server.y);
  await page.locator('#timeline-chooser').click(); await page.locator('#timeline-select:not(:disabled)').waitFor();
  const bounds = await box('#timeline-picker'); assert.ok(bounds.x >= 0 && bounds.x+bounds.width <= 320);
  await page.keyboard.press('Escape'); assert.ok(await page.locator('#timeline-chooser').evaluate(el=>el === document.activeElement));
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

test('a guarded switch discards nothing on cancel, resets cursors/queue/progress on acceptance and does not move another tab', async t => {
  const f = await fixture(t), p = f.page; await waitText(p,'#messages','Only Default');
  const peer = await f.open(''); await waitText(peer,'#messages','Only Default');
  await p.locator('#text').fill('Only in Default'); await p.locator('#file').setInputFiles({name:'only-here.txt',mimeType:'text/plain',buffer:Buffer.from('local')});
  p.once('dialog',d=>d.dismiss()); await choose(p,A);
  assert.equal(await p.locator('#text').inputValue(),'Only in Default'); assert.equal(await p.locator('#attachment-queue li').count(),1);
  p.once('dialog',d=>d.accept()); await p.locator('#timeline-open').click();
  await waitText(p,'#messages','Only Work'); assert.equal(new URL(p.url()).search,'?timeline='+A);
  assert.equal(await p.locator('#text').inputValue(),''); assert.equal(await p.locator('#attachment-queue li').count(),0);
  assert.equal(await p.locator('#status').textContent(),''); assert.equal(await peer.locator('#timeline-chooser-name').textContent(),'Default');
  assert.ok(f.calls.some(c => c.p===scope(A)+'messages' && new URLSearchParams(c.query).get('after') === '0'));
  assert.ok(!f.calls.some(c=>c.p.endsWith('/messages/file') || c.p.endsWith('/messages/text')));
  await p.locator('#timeline-chooser').click(); await p.locator('#timeline-name').fill('Created'); await p.locator('#timeline-add').click();
  await waitText(p,'#timeline-chooser-name','Created'); assert.deepEqual(f.calls.find(c=>c.p === catalog && c.method === 'POST').body,{name:'Created'});
});

test('clear reviews full server count, exact case and spacing, no Enter submission; cancel/late detail and conflict cannot authorize a write', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  const clear = p.locator('#clear-history'), confirm = p.locator('#timeline-confirm');
  const held = deferred(); f.intercept = call => call.p === catalog+'/'+A ? held.promise : null;
  await clear.click(); await p.locator('#timeline-cancel').click(); held.resolve({json:{id:A,name:'Work',revision:rev,message_count:5}});
  assert.equal(await p.locator('#timeline-confirmation').inputValue(),''); assert.equal(await confirm.isDisabled(),true);
  f.intercept = null; await clear.click(); await waitText(p,'#timeline-confirm-summary','82 messages');
  assert.match(await p.locator('#timeline-confirm-summary').innerText(), /Work.+timeline itself stays/);
  for (const bad of ['deletar tudo','Deletar Tudo',' Deletar tudo','Deletar tudo ']) { await fillProof(p,bad); assert.ok(await confirm.isDisabled()); await p.keyboard.press('Enter'); }
  await fillProof(p,'Deletar tudo'); assert.equal(await confirm.isEnabled(),true); await p.keyboard.press('Enter'); await confirm.press('Enter');
  await p.keyboard.press('Escape'); assert.deepEqual(mutations(f),[]);
  await clear.click(); await waitText(p,'#timeline-confirm-summary','82 messages'); assert.equal(await p.locator('#timeline-confirmation').inputValue(),'');
  f.intercept = c => c.p.endsWith('/clear') ? {status:409,json:{error:{message:'Revision changed'}}} : null;
  await fillProof(p,'Deletar tudo'); await confirm.click(); await waitText(p,'#timeline-confirm-status','Revision changed'); assert.ok(await confirm.isDisabled());
  assert.deepEqual(mutations(f).map(c=>[c.p,c.method,c.body]),[[catalog+'/'+A+'/clear','POST',{confirmation:'Deletar tudo',revision:rev}]]);
  await p.locator('#timeline-cancel').click(); f.intercept = null;
  await p.locator('#text').fill('unsent stays here'); await clear.click(); await fillProof(p,'Deletar tudo'); await confirm.click();
  await waitText(p,'#recall-result','Cleared 82'); await p.locator('#messages article').waitFor({state:'detached'});
  assert.equal(await p.locator('#text').inputValue(),'unsent stays here');
  assert.equal(mutations(f).length,2); assert.equal(await p.locator('#timeline-chooser-name').innerText(),'Work');
});

test('peer clear leaves an unpublished edit available for local copy only, separate from the composer', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page;
  const row = p.locator('#messages article'); await row.waitFor();
  await p.locator('#text').fill('different unsent draft');
  await clickMessageAction(row,'Edit'); await row.locator('.edit-text').fill('my unpublished\ncorrection');

  const peer = await f.open(`?timeline=${A}`); await waitText(peer,'#messages','Only Work');
  await peer.locator('#clear-history').click(); await fillProof(peer,'Deletar tudo'); await peer.locator('#timeline-confirm').click();
  await waitText(peer,'#recall-result','Cleared 82');
  await p.bringToFront(); await poll(p); await row.waitFor({state:'detached'});
  const recovery = p.getByLabel('Unsent edit of a recalled message'); await recovery.waitFor();
  await recovery.press('Control+a');
  assert.deepEqual(await recovery.evaluate(el=>[el.readOnly,el.value.slice(el.selectionStart,el.selectionEnd),el.form]),[true,'my unpublished\ncorrection',null]);
  assert.equal(await p.locator('#text').inputValue(),'different unsent draft');
  assert.equal(await peer.locator('#timeline-drafts textarea').count(),0);

  // Even with an empty composer, leaving this recovered edit needs a decision.
  await p.locator('#text').fill(''); p.once('dialog',d=>d.dismiss()); await choose(p,'default');
  assert.equal(await recovery.inputValue(),'my unpublished\ncorrection');
  p.once('dialog',d=>d.accept()); await p.locator('#timeline-open').click(); await waitText(p,'#messages','Only Default');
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
  await p.locator('#clear-history').click(); await fillProof(p,'Deletar tudo'); await p.locator('#timeline-confirm').click();
  // A peer published AFTER the server committed the clear, BEFORE this ACK.
  // Hold the next feed request: the ACK must neither wait for it nor rewind it.
  await poll(p); await reading.promise; await waitText(p,'#messages',newRow.text);
  ack.resolve({json:{id:A,cleared:1}}); await waitText(p,'#recall-result','Cleared 1');
  await p.locator(`#messages [data-message-id="${msg}"]`).waitFor({state:'detached'});
  oldRead.resolve({status:401,json:{}}); // Superseded; no right to disconnect this tab.
  assert.deepEqual(await p.locator('#messages .message-text').allTextContents(),[newRow.text]);
  await p.locator('#favorites-button').click(); await waitText(p,'#favorites-status','1 favorite,');
  assert.deepEqual(await p.locator('#favorites-results .message-text').allTextContents(),[newRow.text]);
  await p.locator('#timeline-button').click(); await p.locator('#send').click(); await waitText(p,'#messages','send this only on click');
  assert.deepEqual(f.calls.filter(c=>c.p.endsWith('/messages/text')).map(c=>[c.p,c.body]),[[root+'messages/text',{text:'send this only on click'}]]);
  assert.deepEqual(f.calls.slice(baseline).filter(c=>c.p === root+'messages').map(after),[
    [1,0,0,0],[1,6,10,15],[32,206,10,16],[32,206,10,16],[32,406,10,16],[32,407,10,16],
  ]);
});

test('permanent removal is distinct, never available for Default and requires a fresh detail', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await p.locator('#timeline-chooser').click(); await p.locator('#timeline-remove').click(); await waitText(p,'#timeline-confirm-summary','permanently removes');
  await fillProof(p,'Deletar tudo'); await p.locator('#timeline-confirm').click();
  await waitText(p,'#messages','Only Default'); assert.deepEqual(mutations(f).map(c=>[c.p,c.method,c.body]),[[catalog+'/'+A,'DELETE',{confirmation:'Deletar tudo',revision:rev}]]);
  await p.locator('#timeline-chooser').click(); await p.locator('#timeline-select:not(:disabled)').waitFor(); assert.ok(await p.locator('#timeline-remove').isHidden());
});

test('peer removal during upload freezes the queue, recovers drafts and requires deliberate navigation (no replay)', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  await p.locator('#text').fill('recover this');
  await p.locator('#file').setInputFiles(['one','two'].map(name=>({name,mimeType:'text/plain',buffer:Buffer.from(name)})));
  const held = deferred(); f.intercept = c => c.p === scope(A)+'messages/file' ? held.promise : null;
  await p.locator('#send').click(); await waitText(p,'#status','Sending 1 of 2');
  await choose(p,B); await waitText(p,'#timeline-picker-status','finish'); assert.equal(new URL(p.url()).search,'?timeline='+A);
  f.rooms.delete(A); await poll(p); await waitText(p,'#timeline-problem-status','no longer available');
  held.resolve({status:201,json:{}}); assert.equal(await p.locator('#timeline-drafts textarea').inputValue(),'recover this');
  assert.deepEqual(await p.locator('#timeline-drafts a').allTextContents(),['Save queued file: one','Save queued file: two']);
  assert.equal(await p.locator('#messages article').count(),0); assert.ok(await p.locator('#composer').isHidden());
  p.once('dialog',d=>d.dismiss()); await p.locator('#timeline-default').click(); assert.ok(await p.locator('#timeline-problem').isVisible());
  assert.equal(f.calls.filter(c=>c.p.endsWith('messages/file')).length,1); assert.ok(!f.calls.some(c=>c.p === api+'messages'));
});

test('locking closes the confirmation, erases the phrase and does not submit', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work'); await p.locator('#clear-history').click();
  await fillProof(p,'Deletar tudo'); await p.evaluate(() => {
    const key = 'ferry.local-lock.v1'; localStorage.setItem(key,'bad-record'); dispatchEvent(new StorageEvent('storage',{storageArea:localStorage,key}));
  });
  await p.locator('#local-gate').waitFor(); assert.equal(await p.locator('#timeline-confirmation').inputValue(),''); assert.equal(await p.locator('#timeline-confirm-dialog').getAttribute('open'),null);
  assert.deepEqual(mutations(f),[]);
});

test('a removed deep link makes no content request; opening Default requires an explicit choice', async t => {
  const f = await fixture(t,{query:'?timeline='+'9'.repeat(32)}), p = f.page;
  await waitText(p,'#timeline-problem-status','no longer available'); assert.ok(await p.locator('#composer').isHidden());
  await poll(p); assert.ok(!f.calls.some(c=>c.p.includes('/messages')));
  await p.locator('#timeline-chooser').click(); await p.locator('#timeline-select:not(:disabled)').waitFor();
  assert.equal(await p.locator('#timeline-select').inputValue(),''); assert.ok(await p.locator('#timeline-open').isDisabled());
  await p.locator('#timeline-select').selectOption('default'); await p.locator('#timeline-open').click(); await waitText(p,'#messages','Only Default');
});

test('malformed detail never arms a deletion; losing the device session disarms an already typed confirmation', async t => {
  const f = await fixture(t,{query:`?timeline=${A}`}), p = f.page; await waitText(p,'#messages','Only Work');
  f.intercept = c => c.p === catalog+'/'+A ? {json:{id:A,name:'Work',message_count:82,revision:[rev]}} : null;
  await p.locator('#clear-history').click(); await waitText(p,'#timeline-confirm-status','Invalid timeline detail');
  assert.ok(await p.locator('#timeline-confirmation').isDisabled()); await p.locator('#timeline-cancel').click();
  f.intercept = null; await p.locator('#clear-history').click(); await fillProof(p,'Deletar tudo');
  f.intercept = c => c.p === scope(A)+'messages' ? {status:401,json:{}} : null;
  await poll(p); await waitText(p,'#access-error','no longer connected'); assert.equal(await p.locator('#timeline-confirmation').inputValue(),'');
  assert.ok(await p.locator('#timeline-confirm-dialog').isHidden()); assert.deepEqual(mutations(f),[]);
});

test('old server stays quiet in Default, missing named deep links fail closed (including absent capability and invalid selectors)', async t => {
  const f = await fixture(t,{capable:false}), p = f.page; await waitText(p,'#messages','Only Default');
  assert.ok(await p.locator('#clear-history').isHidden()); assert.ok(await p.locator('#timeline-chooser').isHidden());
  const baseline = f.calls.filter(c=>c.p === api+'messages').length;
  for (const q of [`?timeline=${A}`,'?timeline=',`?timeline=${A}&timeline=default`]) {
    await p.goto(origin+'/'+q); await p.locator('#timeline-problem').waitFor(); assert.ok(await p.locator('#composer').isHidden()); await poll(p);
  }
  assert.equal(f.calls.filter(c=>c.p === api+'messages').length,baseline); assert.ok(!f.calls.some(c=>c.p.startsWith(catalog))); assert.deepEqual(mutations(f),[]);
});
