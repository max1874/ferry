// Packaged Ferry / disposable browser profiles. The bridge peer below is a protocol
// fixture, not a language model. No real connector, session or credentials needed.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {randomBytes} = require('node:crypto');
const path = require('node:path');
const {startFixture, sendText, enableLinkPreviews} = require('./web-test-fixture.cjs');
const {clickChatAction} = require('../internal/webui/test-actions.cjs');

require('./web-reply-quote-cases.cjs')({enable, call, ok});
require('./web-artifact-menu-cases.cjs')({enable, sendTurn, call, ok});
const ID = () => randomBytes(16).toString('hex');
const settingsPath = '/api/v1/settings/local-ai';
require('./web-turn-activity-cases.cjs')({enable, sendTurn});
async function call(origin, token, route, method = 'GET', body) {
  const response = await fetch(new URL(route, origin), {method, redirect:'error',
    headers: {Authorization:`Bearer ${token}`, ...(body && {'Content-Type':'application/json'})}, body:JSON.stringify(body)});
  const json = response.status === 204 ? null : await response.json();
  return {status:response.status, json};
}
function ok(reply, ...expected) {
  assert.ok(expected.includes(reply.status), `Expected ${expected.join('/')}, got ${reply.status} ${reply.json?.error?.code || ''}`);
  return reply.json;
}
const bearer = p => p.evaluate(() => localStorage.getItem('ferry_device_token'));
const row = (p, text) => p.locator('#messages article').filter({hasText:text});

test('Integrations: distinguish existing API tokens and provision, regenerate and revoke a generic AI token without server setup',async t=>{
  const {page,peer,errors}=await startFixture(t,null,null,{contextOptions:{reducedMotion:'reduce',colorScheme:'dark'}});
  const origin=page.url(), device=await bearer(page);
  const existing=ok(await call(origin,device,'/api/v1/settings/integrations','POST',{name:'Existing read API',scope:'read'}),201);
  const poll=(token)=>call(origin,token,'/api/v1/ai/claim','POST',{client_id:ID(),busy:false});
  await page.locator('#settings-button').click();
  const section=page.getByRole('region',{name:'Integrations',exact:true}); await section.waitFor();
  const example=section.getByRole('link',{name:'Example: pi-ferry',exact:true});
  assert.equal(await example.getAttribute('href'),'https://github.com/Xalalau/pi-ferry');
  assert.doesNotMatch((await section.innerText()).replace(await example.innerText(),''),/This device ID|\bpi-ferry\b|\bTelegram\b|\bPi\b/i);
  assert.ok(await section.getByText('API tokens',{exact:true}).isVisible());
  const toggle=section.getByLabel('AI compatibility',{exact:true}); assert.equal(await toggle.isChecked(),false);
  const apiManager=section.getByRole('button',{name:'Manage API tokens',exact:true}); await apiManager.click();
  const dialog=page.locator('#integration-dialog'); await dialog.getByText('Existing read API',{exact:true}).waitFor();
  await page.locator('#integration-close').click(); await toggle.check();
  const generate=section.getByRole('button',{name:'Generate AI token',exact:true}); await generate.waitFor();
  if(process.env.FERRY_SCREENSHOTS) {
    await section.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'settings-integrations-desktop.png')});
    await page.setViewportSize({width:390,height:780}); await section.scrollIntoViewIfNeeded();
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
    await section.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'settings-integrations-phone.png')});
  }
  await generate.click(); await page.locator('#integration-apply').click(); const input=page.locator('#integration-secret');
  await input.waitFor(); const issued=await input.inputValue(); assert.ok(/^ferry_int_[A-Za-z0-9_-]{43}$/.test(issued));
  assert.equal((await poll(existing.token)).status,403); assert.equal((await poll(issued)).status,200);
  const mine=ok(await call(origin,device,'/api/v1/settings/integrations'),200).tokens;
  const bridge=mine.find(r=>r.scope==='ai_bridge'); assert.ok(bridge?.timeline_id); assert.equal(bridge.name,'AI connector');
  assert.ok(!JSON.stringify(mine).includes(issued));
  assert.equal((await call(origin,await bearer(peer),`/api/v1/settings/integrations/${bridge.id}/regenerate`,'POST')).status,404);
  await page.locator('#integration-done').click();
  const rotate=dialog.getByRole('button',{name:/^Regenerate /}); await rotate.click(); await page.locator('#integration-apply').click();
  await input.waitFor(); const replacement=await input.inputValue(); assert.ok(replacement!==issued);
  assert.equal((await poll(issued)).status,401); assert.equal((await poll(replacement)).status,200);
  await page.locator('#integration-done').click(); await dialog.getByRole('button',{name:/^Revoke /}).click();
  await page.locator('#integration-apply').click(); await dialog.getByText(/Token revoked/i).waitFor();
  assert.equal((await poll(replacement)).status,401); assert.equal((await call(origin,existing.token,'/api/v1/timelines')).status,200);
  assert.deepEqual(errors,[]);
});

async function enable(t, media = false, onExternal = null) {
  const f = await startFixture(t, onExternal, null, {contextOptions:{hasTouch:true, reducedMotion:'reduce'}});
  const {page, peer} = f, origin = page.url(), device = await bearer(page), other = await bearer(peer);
  const state = () => call(origin, device, settingsPath).then(r => ok(r,200));
  assert.equal((await state()).enabled, false);
  await page.locator('#settings-button').click();
  await page.getByLabel('AI compatibility',{exact:true}).check();
  await page.locator('#ai-open').waitFor();
  const {timeline_id:id, revision} = await state();
  assert.match(id, /^[0-9a-f]{32}$/);
  await page.getByRole('button',{name:'Generate AI token',exact:true}).click();
  await page.locator('#integration-apply').click();
  await page.locator('#integration-secret').waitFor(); const bridge = await page.locator('#integration-secret').inputValue();
  // Never include a bearer in a test failure or screenshot.
  assert.ok(/^ferry_int_[A-Za-z0-9_-]{43}$/.test(bridge));
  await page.locator('#integration-done').click(); await page.locator('#integration-close').click();
  const client_id = ID(), post = (endpoint,body) => call(origin,bridge,`/api/v1/ai/${endpoint}`,'POST',{...body,client_id});
  const claim = async () => ok(await post('claim',{busy:false, controls_version:2, ...(media && {media_version:1})}),200);
  async function readAttachment({generation,job}, file_id) {
    const r = await fetch(new URL('/api/v1/ai/attachment', origin), {method:'POST', redirect:'error',
      headers:{Authorization:`Bearer ${bridge}`, 'Content-Type':'application/json'},
      body:JSON.stringify({client_id,generation,id:job.id,lease:job.lease,file_id})});
    assert.equal(r.status,200); return Buffer.from(await r.arrayBuffer());
  }
  async function artifactResult({generation,job}, files, inline_keyboard) {
    const form = new FormData(); form.append('result',JSON.stringify({client_id,generation,id:job.id,lease:job.lease,text:'',inline_keyboard}));
    for (const {name,bytes,type} of files) form.append('file',new Blob([bytes],{type}),name);
    const r = await fetch(new URL('/api/v1/ai/result',origin),{method:'POST',redirect:'error',headers:{Authorization:`Bearer ${bridge}`},body:form});
    assert.equal(r.status,200); return r.json();
  }
  async function result({generation,job}, text, inline_keyboard) {
    assert.ok(job, 'expected a leased job');
    return ok(await post('result',{generation, id:job.id,lease:job.lease,text,...inline_keyboard && {inline_keyboard}}),200,201);
  }
  assert.equal((await claim()).job, null); assert.equal((await state()).online, true);
  const root = `/api/v1/timelines/${id}`;
  await page.locator('#ai-open').click(); await page.waitForURL(u => u.searchParams.get('timeline') === id);
  // The new page ignores picked or dropped files until its timeline is ready, as
  // its disabled draft controls show; a person cannot pick files before then.
  await page.locator('#composer-controls:enabled').waitFor({state:'attached'});
  return {...f, origin,id,revision,root,state,claim,result,post,readAttachment,artifactResult,device,other};
}



test('Manage timelines protects Default and the bound Agent; disabling hides only Agent and clearing keeps its ID', async t => {
  const {page,peer,errors} = await startFixture(t,null,null,{contextOptions:{hasTouch:true,colorScheme:'dark',reducedMotion:'reduce'}});
  const origin = page.url(), device = await bearer(page), api = (route,method,body) => call(origin,device,route,method,body);
  const catalog = '/api/v1/timelines', state = async () => ok(await api(settingsPath),200);
  const list = async () => ok(await api(catalog),200).timelines;
  async function checkActions(p,compact,disabled) {
    await p.locator(compact ? '#timeline-switcher' : '#timeline-manage').click();
    const menu=p.getByRole('dialog',{name:'Manage timelines',exact:true}); await menu.waitFor();
    for (const name of ['Remove timeline','Rename timeline']) {
      const control=menu.getByRole('button',{name,exact:true}); assert.ok(await control.isVisible());
      assert.equal(await control.isDisabled(),disabled, `${name}: ${p.url()}`);
    }
    if(compact && disabled && process.env.FERRY_SCREENSHOTS) await p.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'protected-agent-manager-phone.png')});
    await menu.getByRole('button',{name:'Close',exact:true}).click();
  }
  await checkActions(page,false,true);
  const ordinary = ok(await api(catalog,'POST',{name:'Agent'}),201);
  await page.locator('#settings-button').click(); const toggle=page.getByLabel('AI compatibility',{exact:true});
  async function setEnabled(value) {
    const ack = page.waitForResponse(r=>r.request().method()==='PUT'&&new URL(r.url()).pathname===settingsPath);
    await toggle.setChecked(value); assert.ok((await ack).ok());
  }
  await setEnabled(true); const bound=await state(), id=bound.timeline_id, root=`${catalog}/${id}`;
  assert.equal(bound.timeline_name,'Agent (2)'); assert.notEqual(id,ordinary.id);
  const first=ok(await api(root+'/messages/text','POST',{text:'Save this until I explicitly clear history.'}),201);
  await peer.goto(new URL(`/?timeline=${id}`,origin).href); await row(peer,first.text).waitFor();
  await checkActions(peer,false,true); await peer.setViewportSize({width:390,height:780}); await checkActions(peer,true,true);
  await peer.locator('#text').fill('Do not move my Agent draft to Default'); await page.bringToFront(); await setEnabled(false);
  assert.ok(!(await list()).some(r=>r.id===id)); assert.ok((await list()).some(r=>r.id===ordinary.id));
  await page.locator('#ai-open').waitFor({state:'hidden'});
  await page.locator(`#timeline-select option[value="${id}"]`).waitFor({state:'detached'});
  assert.equal(await page.locator(`#timeline-select option[value="${ordinary.id}"]`).count(),1);
  await peer.bringToFront(); await peer.locator('#timeline-problem').waitFor({timeout:25000});
  assert.equal(new URL(peer.url()).searchParams.get('timeline'),id);
  assert.equal(await peer.locator('#timeline-drafts textarea').inputValue(),'Do not move my Agent draft to Default');
  const fresh=await peer.context().newPage(); await fresh.goto(new URL(`/?timeline=${id}`,origin).href);
  await fresh.locator('#timeline-problem').waitFor(); await fresh.locator('#timeline-default').waitFor();
  assert.ok(await fresh.locator('#composer').isHidden()); await fresh.close();
  await page.bringToFront(); await setEnabled(true); assert.equal((await state()).timeline_id,id);
  await page.locator('#ai-open').click(); await row(page,first.text).waitFor();
  await clickChatAction(page, '#clear-history'); await page.locator('#timeline-confirmation').fill('Delete all');
  await page.locator('#timeline-confirm').click(); await row(page,first.text).waitFor({state:'detached'});
  assert.equal(ok(await api(root),200).message_count,0); assert.equal((await state()).timeline_id,id);
  await page.locator('#timeline-select').selectOption(ordinary.id); await page.waitForURL(u=>u.searchParams.get('timeline')===ordinary.id);
  await page.locator('#composer').waitFor(); await checkActions(page,false,false);
  await page.locator('#timeline-manage').click(); await page.locator('#timeline-remove').click();
  await page.locator('#timeline-confirmation').fill('Delete timeline'); await page.locator('#timeline-confirm').click();
  await page.waitForURL(u=>u.pathname==='/'&&u.searchParams.get('timeline')==='default'); // Explicit ordinary-room removal returns to Default.
  await page.locator('#composer-controls:enabled').waitFor({state:'attached'});
  assert.equal(await page.locator('#timeline-select').inputValue(),'default');
  assert.ok(!(await list()).some(r=>r.id===ordinary.id)); assert.equal((await state()).timeline_id,id);
  assert.deepEqual(errors,[]);
});

async function sendTurn(page, root, text) {
  await page.locator('#text').fill(text);
  const receipt = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === root+'/interactions');
  await page.locator('#send').click();
  const resp = await receipt; assert.ok(resp.ok(), `Interaction rejected: ${resp.status()}`);
  return resp.json();
}

test('Agent on desktop and phone Web: explicit turns, command, inline keyboard, one-shot click, literal Default', async t => {
  // The owner explicitly enables cards for this journey, including the Agent timeline.
  const external = [];
  const {page,peer,root,revision,origin,other,id,claim,result,previewRequests,errors} = await enable(t, false,
    route => { external.push(route.request().url()); return route.fulfill({status:404}); });
  for (const client of [page, peer]) await enableLinkPreviews(client);
  // Ordinary rooms and deliberate plain-message writes (including old clients) are not AI submissions.
  await sendText(peer,'/status'); assert.equal((await claim()).job,null);
  ok(await call(origin,other,root+'/messages/text','POST',{text:'/stop'}),201); assert.equal((await claim()).job,null);

  const cmd = await sendTurn(page,root,'/status'), status = await claim();
  assert.equal(status.job.id,cmd.id); assert.equal(status.job.kind,'command'); assert.equal(status.job.text,'/status');
  await result(status,'Fixture connector is idle.'); await row(page,'Fixture connector is idle.').waitFor();
  await page.setViewportSize({width:390,height:780});
  const turn = await sendTurn(page,root,'A short answer, please.'), prompt = await claim();
  assert.equal(prompt.job.id,turn.id); assert.equal(prompt.job.kind,'prompt');
  const answer = 'Try this: https://youtu.be/dQw4w9WgXcQ';
  const keys = [[{text:'Details',prompt:'private follow-up details'}, {text:'Shorter',prompt:'private follow-up shorter'}]];
  const lookup = page.waitForRequest(r => r.method()==='POST' && new URL(r.url()).pathname.endsWith('/link-preview'));
  await result(prompt,answer,keys);
  const bubble = row(page,answer); await bubble.getByRole('button',{name:'Shorter',exact:true}).waitFor();
  assert.ok(await bubble.getByRole('button',{name:'Details',exact:true}).isVisible());
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),true);
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'agent-buttons-phone.png')});
  const before = ok(await call(origin,other,root+'/messages'),200).messages.find(m=>m.text===answer);
  assert.ok(before?.agent); assert.ok(!JSON.stringify(before).includes('private follow-up'));
  const previewPath = `${root}/messages/${before.id}/link-preview`;
  assert.equal(new URL((await lookup).url()).pathname, previewPath, 'The answer link asks for its card through the Agent timeline');
  const {callback_data} = before.reply_markup.inline_keyboard[0][1];
  const ack = page.waitForResponse(r => r.request().method()==='POST' && new URL(r.url()).pathname===root+'/interactions');
  await bubble.getByRole('button',{name:'Shorter',exact:true}).tap(); assert.ok((await ack).ok());
  const clicked = await claim(); assert.equal(clicked.job.text,keys[0][1].prompt);
  await result(clicked,'Concise answer.'); await row(page,'Concise answer.').waitFor();
  // A different request ID with the original capability cannot enqueue twice.
  const replay = await call(origin,await bearer(page),root+'/interactions','POST',{id:ID(),revision,kind:'action',callback_data});
  assert.ok([404,409,410].includes(replay.status)); assert.equal((await claim()).job,null);
  await peer.goto(new URL(`/?timeline=${id}`,origin).href); await row(peer,'Concise answer.').waitFor();
  assert.equal(await row(peer,answer).getByRole('button',{name:'Shorter'}).count(),0);
  assert.ok(previewRequests.every(r=>new URL(r.url()).pathname===previewPath), 'Only the answer link is looked up');
  assert.ok(external.every(u=>u==='https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg'), external.join(' '));
  assert.deepEqual(errors,[]);
});

test('Agent composer: completion, busy rejection and explicit /queue via Send and Enter', async t => {
  const {page,root,claim,result,errors} = await enable(t);
  const input = page.locator('#text'), menu = page.locator('#interaction-menu'), send = page.locator('#send');
  const posts = [];
  page.on('request', r => { if (r.method() === 'POST' && new URL(r.url()).pathname === root+'/interactions') posts.push(r.postDataJSON()); });
  async function snapshot(name) {
    if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,`agent-composer-${name}.png`)});
  }
  // Real single-choice rows, as offered by a model menu. A choice still owns its opaque action.
  await sendTurn(page,root,'/model'); const models = await claim();
  assert.equal(models.job.kind,'command');
  await result(models,'Choose a model', ['Local fast','Local balanced','Local large','Local long context','Other models'].map(text=>[{text,prompt:text}]));
  const choices = row(page,'Choose a model').locator('.reply-keyboard button');
  await choices.last().waitFor();
  for (const [width,height,mode] of [[1280,840,'desktop'],[320,568,'phone-small'],[390,780,'phone']]) {
    await page.emulateMedia({colorScheme:mode==='phone-small'?'dark':'light'});
    await page.setViewportSize({width,height}); await input.fill(''); await input.fill('/'); await menu.waitFor();
    const layout = await menu.evaluate(el=>({height:el.offsetHeight, columns:getComputedStyle(el).gridTemplateColumns.split(' ').length,
      offscreen:el.getBoundingClientRect().left<0 || el.getBoundingClientRect().right>innerWidth}));
    assert.ok(layout.height<=height/4 && layout.columns>=2 && !layout.offscreen, JSON.stringify(layout));
    // Single choices pack: the second shares the first row whenever both fit the bubble
    // (on the 320px phone the sender gutter leaves too little room for both).
    const pack = await choices.evaluateAll(items=>{const box=el=>el.getBoundingClientRect(), keyboard=items[0].closest('.reply-keyboard');
      return {fits:box(items[0]).width+parseFloat(getComputedStyle(keyboard).columnGap)+box(items[1]).width<=box(keyboard).width, together:items[0].offsetTop===items[1].offsetTop};});
    assert.equal(pack.together,pack.fits,JSON.stringify(pack)); if (mode!=='phone-small') assert.ok(pack.together,mode);
    assert.equal(await menu.evaluate(el=>el.scrollTop),0);
    await snapshot(mode); await input.press('ArrowDown'); await page.keyboard.press('ArrowDown');
    assert.equal(await menu.locator('button').nth(layout.columns).evaluate(b=>b===document.activeElement),true);
    await page.keyboard.press('End');
    assert.equal(await menu.locator('button').last().evaluate(b=>b===document.activeElement),true);
    await page.keyboard.press('Escape'); assert.ok(await menu.isHidden()); assert.equal(await input.inputValue(),'/');
    assert.equal(await input.evaluate(el=>el===document.activeElement),true);
  }
  // Keyboard activation of a suggestion is not Send, even for an exact command.
  await input.fill('/qu'); await input.press('ArrowDown'); await page.keyboard.press('Enter');
  assert.equal(await input.inputValue(),'/queue'); assert.ok(await menu.isHidden()); assert.equal(posts.length,1);
  const sent = page.waitForResponse(r=>r.request().method()==='POST' && new URL(r.url()).pathname===root+'/interactions');
  await send.click(); assert.ok((await sent).ok()); const clicked = await claim(); assert.equal(clicked.job.text,'/queue'); assert.equal(clicked.job.kind,'command');
  await result(clicked,'No waiting turns.'); await row(page,'No waiting turns.').waitFor();
  await sendTurn(page,root,'A waiting turn');
  const reject = page.waitForResponse(r=>r.request().method()==='POST' && new URL(r.url()).pathname===root+'/interactions');
  await input.fill('/new'); await send.click(); const rejection = await reject; assert.equal(rejection.status(),409);
  assert.equal((await rejection.json()).error.code,'ai_session_busy');
  await feedback(page,'Not submitted:'); assert.match(await page.locator('#interaction-feedback').textContent(),/wait|queue/i);
  assert.equal(await input.inputValue(),'/new');
  await input.fill('/queue'); assert.ok(await menu.isHidden()); assert.equal(await page.locator('#interaction-feedback').textContent(),'');
  await page.waitForFunction(()=>!document.querySelector('#send').disabled);
  await row(page,'A waiting turn').waitFor(); await page.evaluate(()=>window.scrollTo(0,document.body.scrollHeight));
  const tail = await row(page,'A waiting turn').boundingBox();
  assert.ok(tail.y + tail.height <= (await page.locator('#composer-shell').boundingBox()).y, 'last message is reachable above the composer');
  await snapshot('queue'); assert.equal(posts.length,4);
  const ack = page.waitForResponse(r=>r.request().method()==='POST' && new URL(r.url()).pathname===root+'/interactions');
  await input.press('Enter'); assert.ok((await ack).ok()); const entered = await claim();
  assert.equal(entered.job.kind,'command'); assert.equal(entered.job.text,'/queue');
  assert.deepEqual(posts.map(p=>p.text),['/model','/queue','A waiting turn','/new','/queue']); assert.deepEqual(errors,[]);
});

// Real File inputs, DOM Send and the packaged loopback server. Only the bridge
// peer (and explicitly injected transport faults) are fixtures.
const selected = (name, bytes) => ({name,mimeType:'application/octet-stream',buffer:Buffer.from(bytes)});
async function drop(page, name) {
  await page.locator('#conversation').evaluate((el,name) => {
    const dt = new DataTransfer(); dt.items.add(new File(['local draft'],name));
    el.dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:dt}));
  },name);
}
const names = page => page.locator('#attachment-queue .file-name').allTextContents();
async function feedback(page, text) {
  try { await page.waitForFunction(text=>document.querySelector('#interaction-feedback').textContent.includes(text),text,{timeout:5000}); }
  catch { assert.fail(`Expected “${text}”; saw “${await page.locator('#interaction-feedback').textContent()}”`); }
}
function writes(page) {
  const log = [];
  page.on('request',r => { if(r.method() === 'POST') log.push(new URL(r.url()).pathname); });
  return log;
}

test('a live Agent reply and a changed menu do not move a reader away from older messages', async t => {
  const {page,root,origin,device,other,revision,claim,result,post,errors} = await enable(t);
  // The reader does not send a turn while scrolled away. A second tab of the same enrolled device does.
  for (let i=0;i<65;i++) ok(await call(origin,other,root+'/messages/text','POST',{text:`Reading anchor ${i}`}),201);
  await page.reload(); const chat = page.locator('#messages article.message');
  await chat.nth(49).waitFor({state:'attached'});
  const anchor = row(page,'Reading anchor 35');
  await anchor.evaluate(el=>el.scrollIntoView({block:'center'}));
  const y = () => anchor.evaluate(el=>el.getBoundingClientRect().top);
  const first = await y(); assert.ok(await page.evaluate(()=>document.body.scrollHeight-scrollY-innerHeight>innerHeight));
  await claim();
  ok(await call(origin,device,root+'/interactions','POST',{id:ID(),revision,kind:'prompt',text:'Change the menu.'}),200,201,202);
  const run = await claim(), reply = await result(run,'Newest reply.',[[{text:'More',prompt:'more please'}]]);
  const newest = row(page,'Newest reply.'); await newest.getByRole('button',{name:'More',exact:true}).waitFor({state:'attached'});
  assert.ok(Math.abs(await y()-first)<=2,'Receiving a reply moved the visible message');
  ok(await post('menu',{generation:run.generation,message_id:reply.message_id,expected_edit_sequence:0,inline_keyboard:[[{text:'Less',prompt:'less please'}]]}),200);
  await newest.getByRole('button',{name:'Less',exact:true}).waitFor({state:'attached'});
  assert.ok(Math.abs(await y()-first)<=2,'Updating an offscreen menu moved the visible message');
  assert.deepEqual(errors,[]);
});

test('media: picker and drop stay local; explicit Send leases exactly the ordered bytes and optional literal caption', async t => {
  const {page,peer,root,claim,result,readAttachment,errors} = await enable(t,true);
  const log = writes(page), sent = [];
  page.on('request',r => { if(r.method()==='POST' && new URL(r.url()).pathname===root+'/interactions') sent.push(r.postDataJSON()); });
  const files = [selected('same.bin',[4,0,255]),selected('same.bin',[9,8])], caption = '/status';
  const chooser = page.waitForEvent('filechooser'); await page.locator('#attach').click(); await page.locator('#choose-files').click();
  await (await chooser).setFiles(files);
  await page.locator('#text').fill(caption); await drop(page,'tail.txt');
  assert.deepEqual(await names(page),['same.bin','same.bin','tail.txt']); assert.deepEqual(log,[]); assert.equal((await claim()).job,null);
  await page.locator('#send').click(); await page.locator('#attachment-queue li').first().waitFor({state:'detached'});
  assert.deepEqual(log,[...Array(3).fill(root+'/messages/file'),root+'/interactions']);
  assert.deepEqual(await names(page),[]); assert.equal(await page.locator('#text').inputValue(),'');
  const first = await claim(), ids = first.job.attachments.map(a=>a.id);
  assert.equal(first.job.text,caption); assert.equal(first.job.kind,'prompt'); assert.equal(new Set(ids).size,3);
  assert.deepEqual(sent,[{id:first.job.id,revision:first.generation,kind:'prompt',text:caption,file_ids:ids}]);
  for (const [i,bytes] of [files[0].buffer,files[1].buffer,Buffer.from('local draft')].entries()) assert.deepEqual(await readAttachment(first,ids[i]),bytes);
  await result(first,'Group received.');
  // A second Send is independent, even with no caption and the same file.
  await page.locator('#file').setInputFiles(files[0]); await page.locator('#send').click(); await page.locator('#attachment-queue li').first().waitFor({state:'detached'});
  const second = await claim(); assert.notEqual(first.job.id,second.job.id); assert.equal(sent[1].text,'');
  assert.equal(second.job.attachments.length,1); assert.deepEqual(await readAttachment(second,sent[1].file_ids[0]),files[0].buffer);
  await result(second,'Single received.'); assert.equal((await claim()).job,null);
  // An ordinary timeline sends the text as its own message after the files, never as a turn.
  const ordinary = writes(peer); await peer.locator('#text').fill('after it on Default'); await peer.locator('#file').setInputFiles(files[0]);
  await peer.locator('#send').click(); await peer.locator('#messages .file-title').filter({hasText:'same.bin'}).waitFor();
  await peer.locator('#messages .message-text').filter({hasText:'after it on Default'}).waitFor();
  assert.equal(await peer.locator('#text').inputValue(),''); assert.deepEqual(ordinary,['/api/v1/messages/file','/api/v1/messages/text']);
  assert.equal((await claim()).job,null); assert.deepEqual(errors,[]);
});

test('media: legacy connector explicitly refuses; no covert upload, bare caption or job', async t => {
  const {page,claim,errors} = await enable(t); const log = writes(page);
  await page.locator('#text').fill('private caption'); await drop(page,'private.txt');
  await page.locator('#interaction-state').filter({hasText:'does not support file turns'}).waitFor();
  assert.ok(await page.locator('#send').isDisabled()); await page.locator('#text').press('Enter');
  await page.locator('#composer').evaluate(form => form.requestSubmit());
  assert.deepEqual(await names(page),['private.txt']); assert.equal(await page.locator('#text').inputValue(),'private caption');
  assert.deepEqual(log,[]); assert.equal((await claim()).job,null); assert.deepEqual(errors,[]);
});

test('media: definite partial rejection resumes only on Send; lost interaction ACK checks the same receipt without replay', async t => {
  const {page,root,origin,device,claim,errors} = await enable(t,true), log = writes(page);
  const limit = ok(await call(origin,device,'/api/v1/settings/image-limit'),200);
  ok(await call(origin,device,'/api/v1/settings/image-limit','PUT',{max_image_bytes:1024 ** 2,expected_max_image_bytes:limit.max_image_bytes}),200);
  let attempts = 0, receipt;
  await page.route('**'+root+'/messages/file',route => ++attempts===2 ? route.fulfill({status:400,json:{error:{code:'invalid_request',message:'Fixture upload rejected'}}}) : route.continue());
  await page.route('**'+root+'/interactions',async route => {
    const response = await route.fetch({maxRedirects:0}); assert.ok(response.ok()); receipt = await response.json(); await route.abort();
  });
  const largePhoto = name => ({name,mimeType:'image/png',buffer:Buffer.alloc(1024 ** 2 + 1)});
  const files = [largePhoto('one.png'),largePhoto('two.png'),selected('three.bin',[3])];
  await page.locator('#file').setInputFiles(files); await page.locator('#text').fill('keep until receipt'); await page.locator('#send').click();
  await feedback(page,'1 of 3 uploads confirmed'); assert.deepEqual(await names(page),files.map(f=>f.name));
  assert.match(await page.locator('#status').innerText(),/1 photo sent as a file/);
  assert.equal((await claim()).job,null); assert.deepEqual(log,Array(2).fill(root+'/messages/file'));
  await page.locator('#send').click(); await feedback(page,'Outcome unknown'); assert.ok(await page.locator('#send').isDisabled());
  assert.match(await page.locator('#status').innerText(),/2 photos sent as files/);
  await drop(page,'do-not-add.txt'); await page.locator('#composer').evaluate(form=>form.requestSubmit());
  assert.deepEqual(await names(page),files.map(f=>f.name)); assert.equal(await page.locator('#text').inputValue(),'keep until receipt');
  await page.locator('#text').fill('a different draft'); const job = (await claim()).job; assert.equal(job.id,receipt.id);
  assert.deepEqual(job.attachments.map(a=>a.name),files.map(f=>f.name));
  const check = page.waitForRequest(r=>r.method()==='GET' && new URL(r.url()).pathname===root+'/interactions/'+receipt.id);
  await page.locator('#interaction-check').click(); await check; await page.locator('#turn-toggle').click();
  await page.locator('#turn-status').filter({hasText:'Working'}).waitFor();
  assert.equal(await page.locator('#text').inputValue(),'a different draft'); assert.deepEqual(await names(page),[]);
  assert.deepEqual(log,[...Array(4).fill(root+'/messages/file'),root+'/interactions']); assert.deepEqual(errors,[]);
});

test('media: ambiguous upload keeps the complete draft locked, never guesses an ID or submits a subset', async t => {
  const {page,root,origin,device,claim,errors} = await enable(t,true), log = writes(page);
  const files = ['first','uncertain','tail'].map(name=>selected(name,name)); let n = 0;
  await page.route('**'+root+'/messages/file',async route => {
    if (++n!==2) return route.continue();
    const ack = await route.fetch({maxRedirects:0}); assert.equal(ack.status(),201);
    await route.fulfill({status:201,json:{id:'not a file receipt'}}); // Bytes really arrived; the browser cannot identify them.
  });
  await page.locator('#file').setInputFiles(files); await page.locator('#text').fill('never send alone'); await page.locator('#send').click();
  await feedback(page,'Upload outcome unknown for “uncertain”'); assert.ok(await page.locator('#interaction-check').isHidden());
  assert.deepEqual(ok(await call(origin,device,root+'/messages'),200).messages.map(m=>m.file.name),['first','uncertain']);
  assert.ok(await page.locator('#send').isDisabled()); assert.ok(await page.locator('.remove-file').first().isDisabled());
  await page.locator('#composer').evaluate(form=>form.requestSubmit()); await drop(page,'do-not-add');
  await page.locator('#interaction-new').click(); await page.locator('#app-confirm-cancel').click();
  assert.deepEqual(await names(page),files.map(f=>f.name)); assert.equal(await page.locator('#text').inputValue(),'never send alone');
  await page.locator('#interaction-new').click(); await page.locator('#app-confirm-accept').click(); await feedback(page,'File draft discarded.');
  assert.deepEqual(await names(page),[]); assert.equal(await page.locator('#text').inputValue(),'');
  assert.deepEqual(log,Array(2).fill(root+'/messages/file')); assert.equal((await claim()).job,null); assert.deepEqual(errors,[]);
});
