// Keyboard editing against a current packaged server, with isolated synthetic messages.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {mkdir} = require('node:fs/promises');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const input = page => page.locator('#text');
const editor = page => page.locator('.edit-text');
const row = (page, id) => page.locator('#messages article[data-message-id="' + id + '"]');
const settled = page => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
async function api(page, route, method = 'GET', body) {
  return page.evaluate(async ({route, method, body}) => {
    const response = await fetch(route, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      ...(body ? {'Content-Type':'application/json'} : {})}, ...(body ? {body:JSON.stringify(body)} : {})});
    return {status:response.status, body:await response.json()};
  }, {route, method, body});
}
function ok(response, status = 200) { assert.equal(response.status, status, JSON.stringify(response.body)); return response.body; }
async function up(page) { await input(page).focus(); await input(page).press('ArrowUp'); await editor(page).waitFor(); }
async function shots(page, name) {
  if (!process.env.FERRY_SCREENSHOTS) return;
  await mkdir(process.env.FERRY_SCREENSHOTS, {recursive:true});
  await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, name + '.png')});
}

test('Up finds the latest own text outside the mounted page, scopes it to this timeline, and Ctrl+Enter saves once', async t => {
  const {page, peer, errors} = await startFixture(t);
  const room = ok(await api(page, '/api/v1/timelines', 'POST', {name:'Editing shortcuts'}), 201);
  const root = '/api/v1/timelines/' + room.id;
  const own = ok(await api(page, root + '/messages/text', 'POST', {text:'Trip checklist\nCamera\nTickets\nCharger\nWater\nNotebook\nKeys'}), 201);
  ok(await api(page, '/api/v1/messages/text', 'POST', {text:'Newer in Default: never select this'}), 201);
  for (let i = 0; i < 55; i++) ok(await api(peer, root + '/messages/text', 'POST', {text:'Other device note ' + i}), 201);
  const file = await page.evaluate(async root => {
    const form = new FormData(); form.append('file', new Blob(['fixture'], {type:'text/plain'}), 'newer-file.txt');
    const response = await fetch(root + '/messages/file', {method:'POST', body:form,
      headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')}});
    return {status:response.status, body:await response.json()};
  }, root);
  ok(file, 201);
  await page.goto(new URL('/?timeline=' + room.id, page.url()).href);
  await row(page,file.body.id).waitFor();
  assert.equal(await row(page,own.id).count(), 0, 'the own text begins outside the latest 50 rows');
  const reads = [], writes = [];
  page.on('request', request => {
    const url = new URL(request.url());
    if (request.method() === 'GET' && url.searchParams.get('history') === 'timeline') reads.push(url);
    if (request.method() === 'PUT' && url.pathname.endsWith('/text')) writes.push(request);
  });
  await up(page);
  assert.equal(await editor(page).inputValue(), own.text);
  assert.equal(await editor(page).evaluate(el => el === document.activeElement), true);
  assert.equal(await editor(page).getAttribute('rows'), '7');
  assert.ok(reads.some(url => url.searchParams.has('before')), 'shortcut reads beyond the latest page');
  assert.ok(reads.every(url => url.pathname === root + '/messages'), 'lookup never crosses timelines');
  const size = await editor(page).evaluate(el => ({height:el.clientHeight, line:parseFloat(getComputedStyle(el).lineHeight)}));
  assert.ok(size.height >= size.line * 7, 'default field has seven visible rows');
  await shots(page, 'editing-desktop');
  await page.setViewportSize({width:390,height:844});
  await editor(page).scrollIntoViewIfNeeded();
  assert.ok(await editor(page).evaluate(el => el.getBoundingClientRect().right <= innerWidth));
  await page.locator('.edit-save').scrollIntoViewIfNeeded();
  assert.equal(await page.locator('.edit-save').isVisible(), true);
  await shots(page, 'editing-mobile-web');
  await page.setViewportSize({width:1280,height:840});
  const changed = own.text + '\nSunscreen';
  await editor(page).fill(changed);
  await editor(page).dispatchEvent('keydown', {key:'Enter',ctrlKey:true,isComposing:true,bubbles:true});
  await editor(page).dispatchEvent('keydown', {key:'Enter',ctrlKey:true,repeat:true,bubbles:true});
  await settled(page);
  assert.equal(writes.length, 0, 'IME completion and a held key do not save');
  let reached, release;
  const started = new Promise(resolve => { reached = resolve; });
  const held = new Promise(resolve => { release = resolve; });
  await page.route('**' + root + '/messages/' + own.id + '/text', async route => { reached(); await held; await route.continue(); });
  await editor(page).press('Control+Enter');
  await started;
  await editor(page).dispatchEvent('keydown', {key:'Enter',ctrlKey:true,bubbles:true});
  release();
  await editor(page).waitFor({state:'detached'});
  assert.equal(writes.length, 1, 'a pending save cannot submit twice');
  assert.equal(writes[0].postDataJSON().text, changed);
  assert.equal(await row(page,own.id).locator('.message-body > .message-text').innerText(), changed);
  assert.equal(await input(page).evaluate(el => el === document.activeElement), true, 'keyboard editing returns focus to its composer');
  const history = ok(await api(page, root + '/messages/' + own.id + '/text-history'));
  assert.equal(history.revisions.length, 2);
  await up(page);
  await editor(page).fill('Cancelled edit');
  await editor(page).press('Escape');
  assert.equal(await input(page).inputValue(), '');
  assert.equal(writes.length, 1);
  assert.deepEqual(errors, []);
});

test('Up respects typing, modifiers, IME and key repeat; a late lookup cannot steal a new draft or focus', async t => {
  const {page, errors} = await startFixture(t);
  await sendText(page, 'Keyboard source');
  const routePath = '**/api/v1/messages?history=timeline&limit=50';
  const snapshot = ok(await api(page, '/api/v1/messages?history=timeline&limit=50'));
  let reads = 0;
  page.on('request', r => { if (new URL(r.url()).searchParams.get('history') === 'timeline') reads++; });
  await input(page).fill(' ');
  await input(page).press('ArrowUp');
  await input(page).fill('');
  for (const event of [
    {key:'ArrowUp',ctrlKey:true}, {key:'ArrowUp',altKey:true}, {key:'ArrowUp',metaKey:true}, {key:'ArrowUp',shiftKey:true},
    {key:'ArrowUp',isComposing:true}, {key:'ArrowUp',keyCode:229}, {key:'ArrowUp',repeat:true},
  ]) await input(page).dispatchEvent('keydown', {...event,bubbles:true});
  await settled(page);
  assert.equal(reads, 0);
  assert.equal(await editor(page).count(), 0);
  let reached, release;
  const started = new Promise(resolve => { reached = resolve; });
  const held = new Promise(resolve => { release = resolve; });
  await page.route(routePath, async route => { reached(); await held; await route.fulfill({json:snapshot}).catch(()=>{}); });
  await input(page).press('ArrowUp');
  await started;
  const failed = page.waitForEvent('requestfailed', request => request.url().includes('history=timeline'));
  await input(page).fill('My new unsent draft');
  await failed;
  release();
  await settled(page);
  assert.equal(await editor(page).count(), 0);
  assert.equal(await input(page).inputValue(), 'My new unsent draft');
  assert.equal(await input(page).evaluate(el => el === document.activeElement), true);
  await page.unroute(routePath);
  await input(page).fill('');
  await up(page);
  assert.equal(await editor(page).inputValue(), 'Keyboard source', 'a cancelled read does not block the next explicit shortcut');
  assert.deepEqual(errors, []);
});

test('Ctrl+Enter preserves conflict review and invalid drafts; an empty-own timeline has no fallback to another device', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(peer, 'Only the other device');
  await page.locator('#messages .message-text').filter({hasText:'Only the other device'}).waitFor();
  await input(page).focus(); await input(page).press('ArrowUp');
  await page.locator('#recall-result').filter({hasText:'No editable message from this device'}).waitFor();
  assert.equal(await editor(page).count(), 0);
  await sendText(page, 'My conflict source');
  await up(page);
  const id = await page.locator('article:has(.message-editor)').getAttribute('data-message-id');
  const writes = [];
  page.on('request', request => { if (request.method() === 'PUT' && new URL(request.url()).pathname.endsWith('/text')) writes.push(request); });
  await editor(page).press('Control+Enter');
  await editor(page).fill('   '); await editor(page).press('Control+Enter');
  await settled(page);
  assert.equal(writes.length, 0, 'unchanged and whitespace-only drafts cannot save');
  await editor(page).fill('My revised draft');
  ok(await api(peer, '/api/v1/messages/' + id + '/text', 'PUT', {text:'A newer posted version',expected_edit_sequence:0}));
  await page.locator('.edit-rebase').waitFor();
  await editor(page).press('Control+Enter');
  await settled(page);
  assert.equal(writes.length, 0, 'shortcut cannot bypass explicit conflict review');
  assert.equal(await editor(page).inputValue(), 'My revised draft');
  await page.locator('.edit-rebase').click();
  await editor(page).press('Control+Enter');
  await editor(page).waitFor({state:'detached'});
  assert.equal(writes.length, 1);
  assert.equal(await row(page,id).locator('.message-body > .message-text').innerText(), 'My revised draft');
  assert.deepEqual(errors, []);
});
