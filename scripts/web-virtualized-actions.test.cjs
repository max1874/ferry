// Packaged-server regression for ownership across a real virtualized photo batch.
// Every original remains part of the initiating view even while its DOM article
// is detached. No external network or pre-existing store/profile is involved.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, readZIPMembers} = require('./web-test-fixture.cjs');

async function api(page, path, method = 'GET', body) {
  return page.evaluate(async ({path, method, body}) => {
    const response = await fetch(path, {
      method, headers: {Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
        ...(body === undefined ? {} : {'Content-Type':'application/json'})},
      ...(body === undefined ? {} : {body:JSON.stringify(body)}),
    });
    if (!response.ok) throw Error(method + ' ' + path + ': ' + response.status);
    return response.status === 204 ? null : response.json();
  }, {path, method, body});
}
async function groupMenu(page, group) {
  await group.locator(':scope > summary').click({button:'right'});
  const menu = page.getByRole('group', {name:'Group actions', exact:true});
  await menu.waitFor();
  return menu;
}
async function suspended(page, batch, minimum = 1) {
  await page.waitForFunction(({batch, minimum}) =>
    document.querySelectorAll('#messages .file-batch[data-batch-id="' + batch + '"] [data-timeline-spacer]').length >= minimum,
  {batch, minimum});
}
async function settle(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

test('virtualized photo groups keep tag unions, exact ZIP/deletion scopes and a prepared reply through scrolling', {timeout:120000}, async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {
    contextOptions:{viewport:{width:1100,height:600}, reducedMotion:'reduce'},
  });
  const count = 96, clientBatch = 'ca'.repeat(16);
  // A few hundred bytes per PNG; enough real members to exceed three viewports
  // even in Ferry's multi-column mosaic, without a large media fixture.
  const seeded = await peer.evaluate(async ({count, batch}) => {
    const headers = {Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')};
    const canvas = document.createElement('canvas'); canvas.width = 32; canvas.height = 24;
    const ctx = canvas.getContext('2d'); ctx.fillStyle = '#2864c8'; ctx.fillRect(0,0,32,24);
    const blob = await new Promise(resolve => canvas.toBlob(resolve,'image/png'));
    const base64 = btoa(String.fromCharCode(...new Uint8Array(await blob.arrayBuffer())));
    const files = [];
    for (let i = 0; i < count; i++) {
      const name = 'virtual-photo-' + String(i).padStart(3,'0') + '.png';
      const form = new FormData(); form.append('file',blob,name);
      const response = await fetch('/api/v1/messages/file', {
        method:'POST',headers:{...headers,'X-Ferry-Batch-ID':batch},body:form,
      });
      if (response.status !== 201) throw Error('Photo fixture failed: ' + response.status);
      files.push(await response.json());
    }
    const tail = await fetch('/api/v1/messages/text', {
      method:'POST', headers:{...headers,'Content-Type':'application/json'},body:JSON.stringify({text:'After the virtualized photo group'}),
    });
    if (tail.status !== 201) throw Error('Tail fixture failed: ' + tail.status);
    return {files,base64,tail:await tail.json()};
  }, {count,batch:clientBatch});
  const batch = seeded.files[0].batch_id;
  assert.match(batch,/^[a-f0-9]{32}$/);
  assert.ok(seeded.files.every(file => file.batch_id === batch), 'the server publishes one canonical batch ID');
  const ids = seeded.files.map(file => file.id);
  await page.waitForFunction(ids => ids.every(id => rendered.has(id)), ids);
  const group = page.locator('#messages > .file-batch[data-batch-id="' + batch + '"]');
  await group.locator(':scope > summary > strong', {hasText:count + ' files'}).waitFor();

  // Read from the middle. Both ends are real, admitted originals represented by
  // spacers, so a DOM-only tag union or membership check would be incomplete.
  await page.evaluate(id => {
    const node = document.querySelector('#messages [data-message-id="' + id + '"]');
    node.scrollIntoView({block:'center',behavior:'instant'});
  }, ids[Math.floor(count / 2)]);
  await suspended(page,batch,12);
  await page.waitForFunction(([first,last]) => !rendered.get(first).article.isConnected && !rendered.get(last).article.isConnected,
    [ids[0],ids.at(-1)]);
  assert.equal(await group.locator('.batch-photos > *').count(),count);

  const alpha = await api(peer,'/api/v1/tags','POST',{name:'Alpha',color:'blue',scope:'all'});
  const zulu = await api(peer,'/api/v1/tags','POST',{name:'Zulu',color:'red',scope:'all'});
  await api(peer,'/api/v1/messages/tags','POST',{message_ids:[ids[0]],add:[alpha.id]});
  await api(peer,'/api/v1/messages/tags','POST',{message_ids:[ids.at(-1)],add:[zulu.id]});
  const header = group.locator(':scope > summary > .message-tags');
  await page.waitForFunction(batch => document.querySelector('#messages .file-batch[data-batch-id="' + batch + '"] > summary > .message-tags')?.title === 'Tags: Alpha, Zulu', batch);
  const catalog = await api(peer,'/api/v1/tags');
  await api(peer,'/api/v1/tags/' + alpha.id,'PATCH',{expected_revision:catalog.revision,name:'Harbor',color:'purple'});
  await page.waitForFunction(batch => document.querySelector('#messages .file-batch[data-batch-id="' + batch + '"] > summary > .message-tags')?.title === 'Tags: Harbor, Zulu', batch);
  assert.equal(await header.getAttribute('title'),'Tags: Harbor, Zulu');
  assert.equal(await page.evaluate(id => rendered.get(id).article.querySelector('.message-tags').title,ids[0]),'Tags: Harbor');
  assert.equal(await page.evaluate(id => rendered.get(id).article.isConnected,ids[0]),false,
    'catalog repaint must update the detached original without remounting it');

  let menu = await groupMenu(page,group);
  await menu.getByRole('button',{name:'Tags',exact:true}).click();
  const tagMenu = menu.getByRole('group',{name:'Tags',exact:true});
  const harbor = tagMenu.getByRole('button',{name:'Harbor',exact:true});
  assert.equal(await harbor.getAttribute('aria-pressed'),'mixed');
  const tagging = page.waitForResponse(response => response.request().method() === 'POST' &&
    new URL(response.url()).pathname.endsWith('/messages/tags'));
  await harbor.click();
  const tagResponse = await tagging;
  assert.equal(tagResponse.status(),200);
  assert.deepEqual(tagResponse.request().postDataJSON(),{message_ids:ids,add:[alpha.id]},
    'a group tag action must include every admitted member, including previously detached ones');
  await page.waitForFunction(() => document.querySelector('.tag-menu-item .tag-menu-name') &&
    [...document.querySelectorAll('.tag-menu-item')].some(item => item.querySelector('.tag-menu-name')?.textContent === 'Harbor' && item.getAttribute('aria-pressed') === 'true'));
  await page.keyboard.press('Escape'); await page.keyboard.press('Escape');
  await suspended(page,batch,12);

  // Hold only the local ticket response. The menu closes and the distant
  // articles detach before Save validates ownership again and hands off ZIP.
  let releaseZIP;
  const gate = new Promise(resolve => { releaseZIP = resolve; });
  const zipMatch = url => url.pathname.endsWith('/export/group-zip-link');
  const ticket = page.waitForRequest(request => request.method() === 'POST' && zipMatch(new URL(request.url())));
  let ticketIDs;
  await page.route(zipMatch,async route => {
    ticketIDs = route.request().postDataJSON().message_ids;
    const response = await route.fetch();
    await gate; await route.fulfill({response});
  });
  const downloading = page.waitForEvent('download');
  try {
    menu = await groupMenu(page,group);
    await menu.getByRole('button',{name:'Save group',exact:true}).click();
    await ticket;
    await suspended(page,batch,12);
    releaseZIP();
    const members = await readZIPMembers(await downloading);
    assert.deepEqual(ticketIDs,ids);
    assert.deepEqual(members,seeded.files.map(file => ['files/' + file.id + '-' + file.file.name,0,seeded.base64]),
      'the ZIP contains every exact original, in group order');
  } finally {
    releaseZIP();
    await page.unroute(zipMatch);
  }

  // A pending destructive decision still describes the same group after its
  // menu closes and the window shrinks; Cancel sends no DELETE request.
  const deletions = [];
  page.on('request',request => { if (request.method() === 'DELETE') deletions.push(request.url()); });
  menu = await groupMenu(page,group);
  await menu.getByRole('button',{name:'Delete group',exact:true}).click();
  const confirmation = page.locator('#app-confirm-dialog');
  await confirmation.waitFor();
  await suspended(page,batch,12); await settle(page);
  assert.equal(await confirmation.isVisible(),true);
  assert.match(await page.locator('#app-confirm-message').innerText(),new RegExp('\\b' + count + '\\b'));
  await page.locator('#app-confirm-cancel').click();
  assert.deepEqual(deletions,[]);

  // The reply draft owns its source separately from the scroll window.
  menu = await groupMenu(page,group);
  await menu.getByRole('button',{name:'Reply',exact:true}).click();
  await page.locator('#reply-quote').waitFor();
  await page.locator('#text').fill('Reply after scrolling through the photo group');
  await page.evaluate(() => window.scrollTo({top:document.documentElement.scrollHeight,behavior:'instant'}));
  await suspended(page,batch,12); await settle(page);
  assert.equal(await page.locator('#reply-excerpt').innerText(),count + ' files · ' + seeded.files[0].file.name);
  assert.equal(await page.evaluate(id => rendered.get(id).article.isConnected,ids[0]),true,
    'the selected reply source stays pinned while other offscreen members are released');
  assert.equal(await page.locator('#send').isEnabled(),true);
  const sent = page.waitForResponse(response => response.request().method() === 'POST' &&
    new URL(response.url()).pathname.endsWith('/messages/text'));
  await page.locator('#send').click();
  const reply = await sent;
  assert.equal(reply.status(),201);
  assert.deepEqual(reply.request().postDataJSON(),{
    text:'Reply after scrolling through the photo group',reply_to:ids[0],reply_to_group:true,
  });
  const posted = await reply.json();
  await page.waitForFunction(id => rendered.has(id),posted.id);
  const result = page.locator('#messages article[data-message-id="' + posted.id + '"]');
  await result.locator('.reply-ref-excerpt',{hasText:count + ' files'}).waitFor();
  const original = await api(peer,'/api/v1/messages?after=' + (seeded.files[0].sequence - 1) + '&limit=1&live_only=1');
  assert.equal(original.messages[0]?.id,ids[0]);
  assert.deepEqual(errors,[]);
});
