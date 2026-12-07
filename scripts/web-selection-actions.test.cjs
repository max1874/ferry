// Selection parity exercises the real packaged server and the same controls
// on desktop and a narrow touch viewport. No existing data or credentials.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const {clickChatAction} = require('../internal/webui/test-actions.cjs');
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

test('selected menu copies literal sources in conversation order, includes received text, and edits only one', async t => {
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
  await page.locator('#selection-actions-menu').getByRole('button', {name:'Edit', exact:true}).click();
  assert.equal(await article(page,a).locator('.message-editor textarea').inputValue(), '**First source**');
  assert.equal(await page.locator('#text').inputValue(), 'Keep my unsent draft');
  assert.equal(await page.locator('#cancel-selection').isHidden(), true);
  assert.deepEqual(errors, []);
});

test('a mixed text/file selection does not silently copy or forward a subset', async t => {
  const {page, errors} = await startFixture(t);
  await destination(page);
  const a = await post(page, 'Text beside a file');
  await page.locator('#file').setInputFiles({name:'selection.txt',mimeType:'text/plain',buffer:Buffer.from('original')});
  await page.locator('#send').click();
  const file = page.locator('#messages article').filter({has:page.locator('.file-card')});
  await file.waitFor();
  const id = await file.getAttribute('data-message-id');
  await select(page,[a,id]);
  const popup = await menu(page);
  assert.equal(await popup.getByRole('button',{name:'Copy',exact:true}).count(), 0);
  assert.equal(await popup.getByRole('button',{name:'Forward',exact:true}).count(), 0);
  assert.equal(await popup.getByRole('button',{name:'Edit',exact:true}).count(), 0);
  assert.equal(await page.locator('#recall-selected').isEnabled(), true);
  assert.deepEqual(errors, []);
});

test('favorite retry retains its removal direction and sends only the failed original', async t => {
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
  await result(page,/1 not confirmed/);
  await readableFeedback(page);
  if(process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,'selection-feedback-mobile.png')});
  assert.deepEqual(writes,ids.map(id => [id,false]));
  assert.deepEqual(await checked(page),ids);
  await choose(page,'Retry favorites');
  assert.match(await decideConfirmation(page), /1 selected message/);
  await result(page,/Updated favorites for 1 of 1 messages/);
  assert.deepEqual(writes,[...ids.map(id => [id,false]),[ids[1],false]]);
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
  await page.route('**/api/v1/timelines/' + target + '/messages/text',async route => {
    writes.push(route.request().postDataJSON().text);
    if(writes.length===1) {
      const response=await route.fetch(); held.resolve(); await release.promise;
      return route.fulfill({response});
    }
    return route.continue();
  });
  await choose(page,'Forward');
  assert.equal(await page.locator('#forward-title').textContent(),'Forward 3 messages');
  await page.locator('#forward-send').click();
  await held.promise;
  await page.locator('#forward-cancel').click();
  release.resolve();
  await page.waitForFunction(() => !document.querySelector('#forward-send').disabled);
  assert.deepEqual(writes,[texts[0]]);
  assert.deepEqual(await checked(page),ids.slice(1));
  assert.match(await page.locator('#forward-status').innerText(),/Stopped/);
  assert.equal(await page.locator('#forward-timeline').isDisabled(),true);
  await page.locator('#forward-send').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.deepEqual(writes,texts);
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
  await page.route('**/api/v1/timelines/' + target + '/messages/text',async route => {
    writes.push(route.request().postDataJSON().text);
    if(writes.length===2) return route.abort('failed');
    return route.continue();
  });
  await select(page,ids); await choose(page,'Forward');
  await page.locator('#forward-send').click();
  await page.waitForFunction(() => /Outcome unknown/.test(document.querySelector('#forward-status').textContent));
  assert.deepEqual(writes,['Before ambiguity','Ambiguous source']);
  assert.deepEqual(await checked(page),ids.slice(1));
  assert.equal(await page.locator('#forward-send').isDisabled(),true);
  await page.locator('#forward-form').evaluate(form => form.dispatchEvent(new Event('submit',{cancelable:true})));
  assert.deepEqual(writes,['Before ambiguity','Ambiguous source']);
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
