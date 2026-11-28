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

async function enable(t) {
  const f = await startFixture(t, null, null, {enrollOperator:true, contextOptions:{hasTouch:true, reducedMotion:'reduce'}});
  const {page, peer} = f, origin = page.url(), device = await bearer(page), other = await bearer(peer);
  const state = () => call(origin, device, settingsPath).then(r => ok(r,200));
  assert.equal((await state()).enabled, false);
  await page.locator('#settings-button').click();
  await page.getByRole('switch', {name:'Enable local AI'}).check();
  await page.locator('#ai-open').waitFor();
  const {timeline_id:id, revision} = await state();
  assert.match(id, /^[0-9a-f]{32}$/);
  await page.locator('#manage-integrations').click(); await page.locator('#integration-new').click();
  await page.locator('#integration-name').fill('Disposable connector');
  await page.locator('#integration-scope').selectOption('ai_bridge'); await page.locator('#integration-apply').click();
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
