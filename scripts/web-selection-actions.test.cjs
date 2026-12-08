// Selection parity exercises the real packaged server and the same controls
// on desktop and a narrow touch viewport. No existing data or credentials.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const {clickChatAction, clickMessageAction} = require('../internal/webui/test-actions.cjs');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');

const article = (page, id) => page.locator('#messages article[data-message-id="' + id + '"]');
async function api(page, pathname, method = 'GET', body) {
  return page.evaluate(async ({pathname, method, body}) => {
    const r = await fetch(pathname, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      'Content-Type':'application/json'}, ...(body === undefined ? {} : {body:JSON.stringify(body)})});
    return {status:r.status, body:await r.json()};
  }, {pathname, method, body});
}
async function post(page, text, sender = page) {
  const r = await api(sender, '/api/v1/messages/text', 'POST', {text});
  assert.equal(r.status, 201);
  await page.evaluate(() => pager.refresh());
  await article(page, r.body.id).waitFor();
  return r.body.id;
}
async function upload(page, file) {
  await page.locator('#file').setInputFiles(file);
  const pending = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname.endsWith('/messages/file'));
  await page.locator('#send').click();
  const response = await pending;
  assert.equal(response.status(),201);
  const message = await response.json();
  await article(page,message.id).waitFor();
  return message;
}
async function destination(page) {
  const r = await api(page, '/api/v1/timelines', 'POST', {name:'Selected destination'});
  assert.equal(r.status, 201);
  await page.evaluate(() => timelines.refresh(true));
  return r.body.id;
}
async function select(page, ids) {
  await clickChatAction(page, '#select-messages');
  for (const id of ids) await article(page, id).locator('.recall-choice').check();
}
async function menu(page, touch = false) {
  const button = page.locator('#selection-actions');
  if (await button.getAttribute('aria-expanded') !== 'true') await button[touch ? 'tap' : 'click']();
  const popup = page.locator('#selection-actions-menu');
  await popup.waitFor();
  return popup;
}
async function choose(page, name) {
  await (await menu(page)).getByRole('button', {name, exact:true}).click();
}
const checked = page => page.locator('#messages .recall-choice:checked').evaluateAll(choices => choices.map(c => c.closest('article').dataset.messageId));
const result = (page, pattern) => page.waitForFunction(source => new RegExp(source).test(document.getElementById('recall-result').textContent), pattern.source);
const deferred = () => { let resolve; const promise = new Promise(r => {resolve=r;}); return {promise, resolve}; };
async function readableFeedback(page) {
  await page.waitForFunction(() => {
    const note=document.querySelector('#selection-feedback').getBoundingClientRect();
    const composer=document.querySelector('#composer').getBoundingClientRect();
    const last=[...document.querySelectorAll('#messages article.message')].at(-1)?.getBoundingClientRect();
    return note.width>0 && note.height>0 && note.left>=0 && note.right<=innerWidth &&
      note.bottom<=composer.top+1 && (!last || last.bottom<=note.top+1);
  });
}

test('selected menu copies literal sources in conversation order and keeps Edit in the individual context menu', async t => {
  const {page, peer, errors} = await startFixture(t);
  await destination(page);
  const a = await post(page, '**First source**');
  const b = await post(page, '[Second source](https://example.com)', peer);
  await page.locator('#text').fill('Keep my unsent draft');
  await select(page, [b,a]);
  const popup = await menu(page);
  assert.deepEqual(await popup.locator('.message-action:visible').evaluateAll(es => es.map(e => e.getAttribute('aria-label'))),
    ['Copy','Forward','Add to favorites','Tags']);
  await page.evaluate(() => {
    document.execCommand = command => {
      if (command !== 'copy') return false;
      window.copiedSelection = [...document.querySelectorAll('textarea')].find(el => el.style.top === '-1000px')?.value;
      return true;
    };
  });
  await popup.getByRole('button', {name:'Copy', exact:true}).click();
  assert.equal(await page.evaluate(() => window.copiedSelection), '**First source**\n\n[Second source](https://example.com)');
  assert.equal(await page.locator('#text').inputValue(), 'Keep my unsent draft');
  assert.deepEqual(await checked(page), [a,b]);
  await article(page,b).locator('.recall-choice').uncheck();
  await page.locator('#selection-actions').press('ArrowDown');
  assert.equal(await page.locator('#selection-actions-menu .message-action').first().evaluate(el => document.activeElement === el), true);
  assert.equal(await page.locator('#selection-actions-menu').getByRole('button', {name:'Edit', exact:true}).count(), 0);
  await page.keyboard.press('Escape');
  await page.locator('#cancel-selection').click();
  await clickMessageAction(article(page,a), 'Edit');
  assert.equal(await article(page,a).locator('.message-editor textarea').inputValue(), '**First source**');
  assert.equal(await page.locator('#text').inputValue(), 'Keep my unsent draft');
  assert.equal(await page.locator('#cancel-selection').isHidden(), true);
  assert.deepEqual(errors, []);
});

test('a mixed selection forwards text, a file and a photo in order, keeping independent copies after source deletion', async t => {
  const {page, errors} = await startFixture(t);
  const target = await destination(page);
  const text = '**Keep the original source**';
  const a = await post(page,text);
  const file = {name:'checklist.txt',mimeType:'text/plain',buffer:Buffer.from('Original file bytes\n')};
  const photo = {name:'photo.png',mimeType:'image/png',buffer:Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAIAAAASFvFNAAAAFUlEQVR4nGNUyahgYGBgYGBgYoABABIwAQik+6jsAAAAAElFTkSuQmCC','base64')};
  const b = await upload(page,file), d = await upload(page,photo);
  const agent = 'f'.repeat(32);
  await page.route('**/api/v1/timelines',async route => {
    if(route.request().method()!=='GET')return route.continue();
    const response=await route.fetch(), body=await response.json();
    body.timelines.push({id:agent,name:'Agent',protected:true});
    return route.fulfill({response,json:body});
  });
  await page.evaluate(()=>timelines.refresh(true));
  await page.locator('#text').fill('Keep this mixed draft.');
  await select(page,[d.id,a,b.id]);
  const popup=await menu(page);
  assert.equal(await popup.getByRole('button',{name:'Copy',exact:true}).count(),0);
  assert.equal(await popup.getByRole('button',{name:'Forward',exact:true}).count(),1);
  assert.equal(await popup.getByRole('button',{name:'Edit',exact:true}).count(),0);
  const writes=[];
  await page.route('**/api/v1/timelines/'+target+'/messages/forward',route=>{
    writes.push(route.request().postDataJSON());return route.continue();
  });
  await choose(page,'Forward');
  assert.deepEqual(await page.locator('#forward-timeline option').evaluateAll(options=>options.map(option=>option.value)),[target]);
  assert.equal((await page.locator('#forward-dialog').innerText()).includes(text),false);
  await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.deepEqual(writes,[a,b.id,d.id].map(id=>({source_timeline_id:'default',source_message_id:id,source_edit_sequence:0})));
  assert.deepEqual(await checked(page),[]);
  assert.equal(await page.locator('#text').inputValue(),'Keep this mixed draft.');
  const destinationMessages=(await api(page,'/api/v1/timelines/'+target+'/messages?history=timeline&limit=50')).body.messages.reverse();
  assert.deepEqual(destinationMessages.map(message=>message.kind),['text','file','file']);
  assert.equal(destinationMessages[0].text,text);
  for(const [copy,original] of [[destinationMessages[1],b],[destinationMessages[2],d]]) {
    assert.notEqual(copy.id,original.id);
    assert.notEqual(copy.file.download_url,original.file.download_url);
    assert.deepEqual([copy.file.name,copy.file.media_type,copy.file.size],[original.file.name,original.file.media_type,original.file.size]);
  }
  for(const id of [a,b.id,d.id])assert.equal((await api(page,'/api/v1/messages/'+id,'DELETE')).status,200);
  for(const [copy,original] of [[destinationMessages[1],file],[destinationMessages[2],photo]]) {
    const downloaded=await page.evaluate(async pathname=>{
      const response=await fetch(pathname,{headers:{Authorization:'Bearer '+localStorage.getItem('ferry_device_token')}});
      return {status:response.status,bytes:Array.from(new Uint8Array(await response.arrayBuffer()))};
    },copy.file.download_url.replace('/api/v1/','/api/v1/timelines/'+target+'/'));
    assert.equal(downloaded.status,200);
    assert.deepEqual(Buffer.from(downloaded.bytes),original.buffer);
  }
  assert.deepEqual(errors,[]);
});

test('favorite retry retains its removal direction and resends only unconfirmed originals', async t => {
  const {page, errors} = await startFixture(t,null,null,{contextOptions:{viewport:{width:320,height:640},hasTouch:true,isMobile:true}});
  const ids = [];
  for (const text of ['Favorite one','Favorite two','Favorite three']) ids.push(await post(page,text));
  await select(page,ids);
  await choose(page,'Add to favorites');
  await result(page,/Updated favorites for 3 of 3 messages/);
  assert.deepEqual(await checked(page),ids);
  const writes = []; let reject = true;
  await page.route(url => /\/messages\/[a-f0-9]{32}\/favorite$/.test(url.pathname), async route => {
    if (route.request().method() !== 'PUT') return route.continue();
    const id = new URL(route.request().url()).pathname.split('/').at(-2);
    writes.push([id,route.request().postDataJSON().favorite]);
    if (id === ids[1] && reject) { reject = false; return route.fulfill({status:500,json:{error:{code:'fixture',message:'Try this message again'}}}); }
    return route.continue();
  });
  await choose(page,'Remove from favorites');
  assert.match(await decideConfirmation(page), /3 selected messages/);
  await result(page,/1 not confirmed\. 1 not sent\./);
  await readableFeedback(page);
  if(process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'selection-feedback-mobile.png')});
  // A failed write stops the batch: the third message is never sent.
  assert.deepEqual(writes,ids.slice(0,2).map(id => [id,false]));
  assert.deepEqual(await checked(page),ids);
  await choose(page,'Retry favorites');
  assert.match(await decideConfirmation(page), /2 selected messages/);
  await result(page,/Updated favorites for 2 of 2 messages/);
  assert.deepEqual(writes,[...ids.slice(0,2).map(id => [id,false]),[ids[1],false],[ids[2],false]]);
  for (const id of ids) assert.equal(await page.evaluate(id => !!favorites.version(id)?.favorite,id), false);
  assert.deepEqual(errors, []);
});

test('selected Tags reports mixed state, applies and removes the exact selection without clearing it', async t => {
  const {page, errors} = await startFixture(t);
  const a = await post(page,'Tag first'), b = await post(page,'Tag second');
  const tag = await api(page,'/api/v1/tags','POST',{name:'Selection tag',color:'blue',scope:'all'});
  assert.equal(tag.status,201);
  assert.equal((await api(page,'/api/v1/messages/tags','POST',{message_ids:[a],add:[tag.body.id],remove:[]})).status,200);
  await page.evaluate(() => pager.refresh());
  await select(page,[a,b]);
  await choose(page,'Tags');
  const item = page.locator('#selection-actions-menu .tag-menu-item').filter({hasText:'Selection tag'});
  await item.waitFor();
  assert.equal(await item.getAttribute('data-state'),'mixed');
  const change = page.waitForResponse(r => r.request().method()==='POST' && /\/messages\/tags$/.test(new URL(r.url()).pathname));
  await item.getByRole('button',{name:'Apply Selection tag',exact:true}).click();
  const response = await change;
  assert.deepEqual(response.request().postDataJSON().message_ids,[a,b]);
  await page.waitForFunction(() => document.querySelector('#selection-actions-menu .tag-menu-item')?.getAttribute('data-state')==='true');
  assert.deepEqual(await checked(page),[a,b]);
  await item.getByRole('button',{name:'Remove Selection tag',exact:true}).click();
  await page.waitForFunction(() => document.querySelector('#selection-actions-menu .tag-menu-item')?.getAttribute('data-state')==='false');
  assert.deepEqual(await checked(page),[a,b]);
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('#selection-actions-menu').isVisible(),true);
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('#selection-actions-menu').isHidden(),true);
  assert.equal(await page.locator('#selection-actions').evaluate(el => document.activeElement===el),true);
  assert.deepEqual(errors, []);
});

test('batch Forward stops after the in-flight receipt and continuing never repeats it', async t => {
  const {page, errors} = await startFixture(t);
  const target = await destination(page), ids=[];
  const texts=['Forward first','Forward second','Forward third'];
  for (const text of texts) ids.push(await post(page,text));
  await page.locator('#text').fill('Keep this forward draft');
  await select(page,[ids[2],ids[0],ids[1]]);
  const held=deferred(), release=deferred(), writes=[];
  t.after(() => release.resolve());
  await page.route('**/api/v1/timelines/' + target + '/messages/forward',async route => {
    writes.push(route.request().postDataJSON().source_message_id);
    if(writes.length===1) {
      const response=await route.fetch(); held.resolve(); await release.promise;
      return route.fulfill({response});
    }
    return route.continue();
  });
  await choose(page,'Forward');
  assert.equal(await page.locator('#forward-title').textContent(),'Forward 3 messages');
  const pickerText = await page.locator('#forward-dialog').innerText();
  for (const text of texts) assert.equal(pickerText.includes(text),false);
  await page.locator('#forward-send').click();
  await held.promise;
  await page.locator('#forward-cancel').click();
  release.resolve();
  await page.waitForFunction(() => !document.querySelector('#forward-send').disabled);
  assert.deepEqual(writes,[ids[0]]);
  assert.deepEqual(await checked(page),ids.slice(1));
  assert.match(await page.locator('#forward-status').innerText(),/Stopped/);
  assert.equal(await page.locator('#forward-timeline').isDisabled(),true);
  await page.locator('#forward-send').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.deepEqual(writes,ids);
  const posted=await api(page,'/api/v1/timelines/' + target + '/messages?history=timeline&limit=50');
  assert.deepEqual(posted.body.messages.map(m=>m.text).reverse(),texts);
  assert.equal(await page.locator('#text').inputValue(),'Keep this forward draft');
  assert.deepEqual(errors, []);
});

test('an ambiguous Forward stops the batch and cannot be retried by its send control', async t => {
  const {page, errors} = await startFixture(t);
  const target = await destination(page), ids=[];
  for (const text of ['Before ambiguity','Ambiguous source','Never submitted']) ids.push(await post(page,text));
  const writes=[];
  await page.route('**/api/v1/timelines/' + target + '/messages/forward',async route => {
    writes.push(route.request().postDataJSON().source_message_id);
    if(writes.length===2) return route.abort('failed');
    return route.continue();
  });
  await select(page,ids); await choose(page,'Forward');
  await page.locator('#forward-send').click();
  await page.waitForFunction(() => /Outcome unknown/.test(document.querySelector('#forward-status').textContent));
  assert.deepEqual(writes,ids.slice(0,2));
  assert.deepEqual(await checked(page),ids.slice(1));
  assert.equal(await page.locator('#forward-send').isDisabled(),true);
  await page.locator('#forward-form').evaluate(form => form.dispatchEvent(new Event('submit',{cancelable:true})));
  assert.deepEqual(writes,ids.slice(0,2));
  await page.locator('#forward-cancel').click();
  await result(page,/outcome.*unknown/);
  assert.equal(await page.locator('#text').inputValue(),'');
  assert.deepEqual(errors, []);
});

test('320px touch selection keeps count, cancel, Delete and a scrollable action menu reachable', async t => {
  const {page, errors} = await startFixture(t,null,null,{contextOptions:{viewport:{width:320,height:568},hasTouch:true,isMobile:true}});
  await destination(page);
  const a=await post(page,'Mobile first'),b=await post(page,'Mobile second');
  await select(page,[a,b]);
  const popup=await menu(page,true);
  const box=await popup.boundingBox();
  assert.ok(box.x>=0 && box.x+box.width<=320,JSON.stringify(box));
  assert.ok(box.y>=0 && box.y+box.height<=568,JSON.stringify(box));
  for(const id of ['selection-count','cancel-selection','selection-actions','recall-selected']) {
    const b=await page.locator('#'+id).boundingBox();
    assert.ok(b && b.x>=0 && b.x+b.width<=320,id+': '+JSON.stringify(b));
  }
  assert.ok((await popup.getByRole('button',{name:'Copy',exact:true}).boundingBox()).height>=44);
  assert.equal(await popup.getByRole('button',{name:'Edit',exact:true}).count(),0);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth<=innerWidth),true);
  if(process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'selection-actions-mobile.png')});
  await popup.getByRole('button',{name:'Copy',exact:true}).tap();
  if(await page.locator('.selection-copy-dialog').isVisible()) await page.locator('.selection-copy-dialog').getByRole('button',{name:'Close'}).tap();
  if(await page.locator('#selection-feedback').isVisible()) await readableFeedback(page);
  await page.locator('#cancel-selection').tap();
  assert.equal(await page.locator('#selection-actions').isHidden(),true);
  assert.deepEqual(errors,[]);
});

test('a favorite acknowledgement stays confirmed when a newer peer change already won', async t => {
  const {page,peer,errors}=await startFixture(t);
  const a=await post(page,'Favorite race first'),b=await post(page,'Favorite race second');
  const writes=[];
  await page.route(url => /\/messages\/[a-f0-9]{32}\/favorite$/.test(url.pathname),async route => {
    if(route.request().method()!=='PUT') return route.continue();
    const id=new URL(route.request().url()).pathname.split('/').at(-2);
    writes.push(id);
    if(id===a) {
      const response=await route.fetch();
      assert.equal(response.status(),200);
      const newer=await api(peer,'/api/v1/messages/'+a+'/favorite','PUT',{favorite:false});
      assert.equal(newer.status,200);
      await page.evaluate(() => pager.refresh());
      await page.waitForFunction(({id,sequence}) => favorites.version(id)?.sequence>=sequence && favorites.version(id)?.favorite===false,{id,sequence:newer.body.sequence});
      return route.fulfill({response});
    }
    return route.continue();
  });
  await select(page,[a,b]); await choose(page,'Add to favorites');
  await result(page,/Updated favorites for 2 of 2 messages/);
  assert.deepEqual(writes,[a,b]);
  assert.equal(await page.evaluate(id => favorites.version(id)?.favorite,a),false);
  assert.equal(await page.evaluate(id => favorites.version(id)?.favorite,b),true);
  assert.equal(await (await menu(page)).getByRole('button',{name:'Retry favorites',exact:true}).count(),0);
  assert.deepEqual(errors,[]);
});

test('file context forwarding keeps an ambiguous copy paused without repeating its write',async t=>{
  const {page,errors}=await startFixture(t);
  const target=await destination(page);
  const source=await upload(page,{name:'original.bin',mimeType:'application/octet-stream',buffer:Buffer.from([0,128,255,10])});
  await page.locator('#text').fill('Keep this file draft.');
  let writes=0;
  await page.route('**/api/v1/timelines/'+target+'/messages/forward',async route=>{
    writes++;
    const response=await route.fetch();
    assert.equal(response.status(),201);
    return route.abort('failed');
  });
  await clickMessageAction(article(page,source.id),'Forward');
  await page.locator('#forward-send:enabled').click();
  await page.waitForFunction(()=>/Outcome unknown/.test(document.querySelector('#forward-status').textContent));
  assert.equal(await page.locator('#forward-send').isDisabled(),true);
  await page.locator('#forward-form').evaluate(form=>form.dispatchEvent(new Event('submit',{cancelable:true})));
  assert.equal(writes,1);
  await page.locator('#forward-cancel').click();
  assert.equal(await page.locator('#text').inputValue(),'Keep this file draft.');
  assert.equal(await article(page,source.id).count(),1);
  const copies=(await api(page,'/api/v1/timelines/'+target+'/messages?history=timeline&limit=50')).body.messages;
  assert.equal(copies.length,1);assert.equal(copies[0].kind,'file');
  assert.notEqual(copies[0].id,source.id);
  assert.deepEqual(errors,[]);
});

test('a server without the forwarding capability keeps text forwarding and omits files',async t=>{
  const {page,errors}=await startFixture(t);
  const target=await destination(page), text='Compatible text forwarding';
  const a=await post(page,text);
  const b=await upload(page,{name:'unsupported.txt',mimeType:'text/plain',buffer:Buffer.from('File source')});
  await page.route('**/api/v1/session',async route=>{
    const response=await route.fetch(), headers={...response.headers()};
    delete headers['x-ferry-message-forward'];
    return route.fulfill({response,headers});
  });
  await page.reload();
  await article(page,b.id).waitFor();
  await select(page,[a,b.id]);
  assert.equal(await (await menu(page)).getByRole('button',{name:'Forward',exact:true}).count(),0);
  await page.keyboard.press('Escape');
  await article(page,b.id).locator('.recall-choice').uncheck();
  const legacy=[];
  await page.route('**/api/v1/timelines/'+target+'/messages/text',route=>{
    legacy.push(route.request().postDataJSON());return route.continue();
  });
  await choose(page,'Forward');
  await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.deepEqual(legacy,[{text}]);
  const copied=(await api(page,'/api/v1/timelines/'+target+'/messages?history=timeline&limit=50')).body.messages;
  assert.deepEqual(copied.map(message=>message.text),[text]);
  assert.deepEqual(errors,[]);
});
