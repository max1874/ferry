// Packaged Ferry / disposable browser profiles. The bridge peer below is a protocol
// fixture, not a language model. No real connector, session or credentials needed.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {randomBytes} = require('node:crypto');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

const ID = () => randomBytes(16).toString('hex');
const settingsPath = '/api/v1/settings/local-ai';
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
  assert.ok(!(await section.innerText()).includes('FERRY_AI_OPERATOR_DEVICE_IDS'));
  assert.doesNotMatch(await section.innerText(),/This device ID|\bpi-ferry\b|\bTelegram\b|\bPi\b/i);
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

async function enable(t) {
  const f = await startFixture(t, null, null, {enrollOperator:true, contextOptions:{hasTouch:true, reducedMotion:'reduce'}});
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
  const claim = async () => ok(await post('claim',{busy:false}),200);
  async function result({generation,job}, text, inline_keyboard) {
    assert.ok(job, 'expected a leased job');
    return ok(await post('result',{generation, id:job.id,lease:job.lease,text,...inline_keyboard && {inline_keyboard}}),200,201);
  }
  assert.equal((await claim()).job, null); assert.equal((await state()).online, true);
  const root = `/api/v1/timelines/${id}`;
  await page.locator('#ai-open').click(); await page.waitForURL(u => u.searchParams.get('timeline') === id);
  return {...f, origin,id,revision,root,state,claim,result,post,device,other};
}

test('Manage timelines protects Default and the bound Agent; disabling hides only Agent and clearing keeps its ID', async t => {
  const {page,peer,errors} = await startFixture(t,null,null,{enrollOperator:true,contextOptions:{hasTouch:true,colorScheme:'dark',reducedMotion:'reduce'}});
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
  await page.locator('#clear-history').click(); await page.locator('#timeline-confirmation').fill('Delete all');
  await page.locator('#timeline-confirm').click(); await row(page,first.text).waitFor({state:'detached'});
  assert.equal(ok(await api(root),200).message_count,0); assert.equal((await state()).timeline_id,id);
  await page.locator('#timeline-select').selectOption(ordinary.id); await page.waitForURL(u=>u.searchParams.get('timeline')===ordinary.id);
  await page.locator('#composer').waitFor(); await checkActions(page,false,false);
  await page.locator('#timeline-manage').click(); await page.locator('#timeline-remove').click();
  await page.locator('#timeline-confirmation').fill('Delete timeline'); await page.locator('#timeline-confirm').click();
  await page.waitForURL(u=>u.pathname==='/'&&!u.searchParams.has('timeline')); // Explicit ordinary-room removal returns to Default.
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
  const {page,peer,root,revision,origin,other,id,claim,result,previewRequests,errors} = await enable(t);
  // Ordinary rooms and deliberate plain-message writes (including old clients) are not AI submissions.
  await sendText(peer,'/status'); assert.equal((await claim()).job,null);
  ok(await call(origin,other,root+'/messages/text','POST',{text:'/stop'}),201); assert.equal((await claim()).job,null);
  assert.equal((await call(origin,other,root+'/interactions','POST',{id:ID(),revision,kind:'prompt',text:'not authorized'})).status,403);

  const cmd = await sendTurn(page,root,'/status'), status = await claim();
  assert.equal(status.job.id,cmd.id); assert.equal(status.job.kind,'command'); assert.equal(status.job.text,'/status');
  await result(status,'Fixture connector is idle.'); await row(page,'Fixture connector is idle.').waitFor();
  await page.setViewportSize({width:390,height:780});
  const turn = await sendTurn(page,root,'A short answer, please.'), prompt = await claim();
  assert.equal(prompt.job.id,turn.id); assert.equal(prompt.job.kind,'prompt');
  const answer = 'Try this: https://youtu.be/dQw4w9WgXcQ';
  const keys = [[{text:'Details',prompt:'private follow-up details'}, {text:'Shorter',prompt:'private follow-up shorter'}]];
  await result(prompt,answer,keys);
  const bubble = row(page,answer); await bubble.getByRole('button',{name:'Shorter',exact:true}).waitFor();
  assert.ok(await bubble.getByRole('button',{name:'Details',exact:true}).isVisible());
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),true);
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'agent-buttons-phone.png')});
  const before = ok(await call(origin,other,root+'/messages'),200).messages.find(m=>m.text===answer);
  assert.ok(before?.agent); assert.ok(!JSON.stringify(before).includes('private follow-up'));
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
  assert.deepEqual(previewRequests.map(r=>new URL(r.url()).pathname),[]); assert.deepEqual(errors,[]);
});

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
