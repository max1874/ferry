// Real isolated server/API and Chromium. Serve these current assets directly so
// the focused regression can also run with an unchanged previously built server.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {readdirSync} = require('node:fs');
const {randomBytes} = require('node:crypto');
const {startFixture} = require('./web-test-fixture.cjs');
const assets = path.join(__dirname, '../internal/webui/assets');
const overlaid = new Set(['/', ...readdirSync(assets).map(name => '/' + name)]);
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return {promise, resolve}; };
async function fixture(t) {
  const f = await startFixture(t);
  for (const p of [f.page, f.peer]) {
    p.setDefaultTimeout(6000);
    const origin = new URL(p.url()).origin;
    await p.context().route(u => u.origin === origin && overlaid.has(u.pathname), route => {
      const name = new URL(route.request().url()).pathname;
      return route.fulfill({path:path.join(assets, name === '/' ? 'index.html' : name)});
    });
    await p.bringToFront(); await p.reload();
    try { await p.locator('#composer-controls:enabled').waitFor({state:'attached'}); }
    catch (error) { t.diagnostic(JSON.stringify({errors:f.errors, notices:await p.locator('#access-error, #timeline-problem-status, #status, #composer-draft-status').allTextContents()})); throw error; }
  }
  await f.page.bringToFront();
  return f;
}
async function api(page, pathname, method = 'GET', body) {
  return page.evaluate(async ({pathname, method, body}) => {
    const response = await fetch(pathname, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      ...(body === undefined ? {} : {'Content-Type':'application/json'})}, ...(body === undefined ? {} : {body:JSON.stringify(body)})});
    return {status:response.status, body:response.status === 204 ? null : await response.json()};
  }, {pathname, method, body});
}
const ok = (result, status) => { assert.equal(result.status, status); return result.body; };
async function ready(page) { await page.locator('#composer-controls:enabled').waitFor({state:'attached'}); }
async function switchTo(page, id) {
  await page.locator('#timeline-select').selectOption(id);
  await page.waitForURL(u => (u.searchParams.get('timeline') || 'default') === id);
  await ready(page);
}
const text = page => page.locator('#text');
const sent = (page, value) => page.locator('#messages .message-text').filter({hasText:value});
const writes = page => {
  const calls = [];
  page.on('request', request => { if (request.method() === 'POST' && /\/(messages\/(?:text|file)|interactions)$/.test(new URL(request.url()).pathname)) calls.push(new URL(request.url()).pathname); });
  return calls;
};

test('composer drafts: reopen, per-timeline restore, explicit empty, rejected/uncertain sends and late ACK typing', async t => {
  const {page, errors} = await fixture(t), input = text(page);
  const room = ok(await api(page, '/api/v1/timelines', 'POST', {name:'Saved drafts'}), 201);
  const calls = writes(page), original = '  Default draft\n\nCafé 🚢\n';
  await input.fill(original); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), original);
  await switchTo(page, room.id); assert.equal(await input.inputValue(), '');
  await input.fill('Named timeline draft'); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'Named timeline draft');
  await switchTo(page, 'default'); assert.equal(await input.inputValue(), original);
  assert.deepEqual(calls, [], 'restore and timeline switches never send text');
  await input.fill(''); await page.reload(); await ready(page); assert.equal(await input.inputValue(), '');

  await input.fill('Keep until a confirmed send');
  const endpoint = '**/api/v1/messages/text';
  await page.route(endpoint, route => route.fulfill({status:503, json:{error:{message:'Deliberate send failure'}}}));
  await page.locator('#send').click(); await page.locator('#status').filter({hasText:'Deliberate send failure'}).waitFor();
  await page.unroute(endpoint); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'Keep until a confirmed send');
  await page.route(endpoint, route => route.abort('failed'));
  await page.locator('#send').click(); await page.locator('#status.error').waitFor();
  await page.unroute(endpoint); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'Keep until a confirmed send');

  const started = deferred(), release = deferred(); t.after(() => release.resolve());
  await page.route(endpoint, async route => { started.resolve(); await release.promise; await route.continue(); });
  await page.locator('#send').click(); await started.promise;
  await input.fill('New text typed while the previous send waits'); release.resolve();
  await sent(page, 'Keep until a confirmed send').waitFor();
  await page.waitForFunction(() => !sendingText);
  assert.equal(await input.inputValue(), 'New text typed while the previous send waits');
  await page.unroute(endpoint); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'New text typed while the previous send waits');
  await page.locator('#send').click(); await sent(page, 'New text typed while the previous send waits').waitFor();
  await page.waitForFunction(() => document.getElementById('text').value === '');
  await page.reload(); await ready(page); assert.equal(await input.inputValue(), '');
  await switchTo(page, room.id); assert.equal(await input.inputValue(), 'Named timeline draft');
  assert.deepEqual(errors, []);
});

test('composer drafts: Agent remains local until explicit Send, lock gates restore, and device identities stay separate', async t => {
  const {page, peer, errors} = await fixture(t), input = text(page), calls = writes(page);
  await input.fill('Default stays on this device');
  const settings = ok(await api(page, '/api/v1/settings/local-ai'), 200);
  const agent = ok(await api(page, '/api/v1/settings/local-ai', 'PUT', {enabled:true, revision:settings.revision}), 200);
  const bridge = ok(await api(page, '/api/v1/settings/integrations', 'POST', {name:'Draft fixture', scope:'ai_bridge', timeline_id:agent.timeline_id}), 201);
  // Fixture credentials are never included in assertion messages or screenshots.
  const claim = await fetch(new URL('/api/v1/ai/claim', page.url()), {method:'POST', headers:{Authorization:'Bearer ' + bridge.token, 'Content-Type':'application/json'},
    body:JSON.stringify({client_id:randomBytes(16).toString('hex'), busy:false, controls_version:2})});
  assert.equal(claim.status, 200); assert.equal((await claim.json()).job, null);
  await page.reload(); await ready(page); await switchTo(page, agent.timeline_id);
  await input.fill('Agent draft awaiting my Send'); await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'Agent draft awaiting my Send'); assert.deepEqual(calls, []);
  await switchTo(page, 'default'); assert.equal(await input.inputValue(), 'Default stays on this device');
  await switchTo(page, agent.timeline_id); assert.equal(await input.inputValue(), 'Agent draft awaiting my Send');

  await page.locator('#settings-button').click(); await page.locator('#lock-new').fill('fixture-local-lock'); await page.locator('#lock-save').click();
  await page.locator('#lock-status').filter({hasText:'Local password saved.'}).waitFor();
  await page.reload(); await page.locator('#local-gate').waitFor();
  assert.equal(await input.inputValue(), '', 'stored text is not restored before unlock and session validation');
  assert.equal(await page.locator('#app-shell').isVisible(), false); assert.deepEqual(calls, []);
  await page.locator('#unlock-password').fill('fixture-local-lock'); await page.locator('#unlock-form button').click(); await ready(page);
  assert.equal(await input.inputValue(), 'Agent draft awaiting my Send'); assert.deepEqual(calls, []);
  await page.locator('#send').click(); await page.waitForFunction(() => document.getElementById('text').value === '');
  assert.deepEqual(calls, [`/api/v1/timelines/${agent.timeline_id}/interactions`]);

  // Another device on this origin never sees either local composer draft.
  await peer.reload(); await ready(peer); assert.equal(await text(peer).inputValue(), '');
  await switchTo(peer, agent.timeline_id); assert.equal(await text(peer).inputValue(), '');
  assert.deepEqual(errors, []);
});

test('composer drafts: quota failure is visible, blocks switching, and retries without serializing attachments', async t => {
  const {page, errors} = await fixture(t), input = text(page);
  const room = ok(await api(page, '/api/v1/timelines', 'POST', {name:'Another timeline'}), 201);
  // Install in the application's realm; evaluate may use an isolated world.
  // Session storage shares the fixture switch across those execution contexts.
  await page.addInitScript(() => {
    const set = Storage.prototype.setItem;
    Storage.prototype.setItem = function(key, value) {
      if (sessionStorage.getItem('__ferryDraftQuotaFixture') === '1' && key.startsWith('ferry_composer_draft_v1:'))
        throw new DOMException('Fixture quota', 'QuotaExceededError');
      return set.call(this, key, value);
    };
  });
  await page.evaluate(() => sessionStorage.setItem('__ferryDraftQuotaFixture', '1'));
  await page.reload(); await ready(page);
  await input.fill('Full draft retained after quota failure');
  await page.locator('#composer-draft-status').filter({hasText:'could not be saved'}).waitFor();
  await page.locator('#timeline-select').selectOption(room.id);
  await page.locator('#timeline-switch-status').filter({hasText:'could not be saved'}).waitFor();
  assert.equal(new URL(page.url()).searchParams.get('timeline'), null);
  assert.equal(await input.inputValue(), 'Full draft retained after quota failure');
  await page.evaluate(() => sessionStorage.removeItem('__ferryDraftQuotaFixture'));
  await switchTo(page, room.id); await switchTo(page, 'default');
  assert.equal(await input.inputValue(), 'Full draft retained after quota failure');
  await page.locator('#file').setInputFiles({name:'private-attachment.txt', mimeType:'text/plain', buffer:Buffer.from('Files are not serialized')});
  page.once('dialog', dialog => dialog.accept());
  await page.reload(); await ready(page);
  assert.equal(await input.inputValue(), 'Full draft retained after quota failure');
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 0);
  assert.equal(await page.evaluate(() => Object.entries(localStorage).filter(([key]) => key.startsWith('ferry_composer_draft_v1:')).some(([,value]) => value.includes('private-attachment'))), false);
  assert.deepEqual(errors, []);
});
