// FERRY_BIN points to the locally built server. The connector fixture publishes
// one leased final result; no model, external requests or synthetic activity.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {randomBytes} = require('node:crypto');
const {readFile} = require('node:fs/promises');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');

const id = () => randomBytes(16).toString('hex');
test('only attributed final text gets rich display; chat, search, favorites and export share the original', async t => {
  const {page, peer, errors, previewRequests} = await startFixture(t);
  const origin = new URL(page.url()).origin;
  async function api(route, token, method = 'GET', body) {
    const r = await fetch(origin + '/api/v1' + route, {method, redirect:'error', headers:{Authorization:`Bearer ${token}`,
      ...(body && {'Content-Type':'application/json'})}, body:JSON.stringify(body)});
    assert.ok(r.ok, `${method} ${route}: ${r.status}`); return r.json();
  }
  const owner = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  const settings = '/settings/local-ai', before = await api(settings, owner);
  const {timeline_id, revision} = await api(settings, owner, 'PUT', {enabled:true, revision:before.revision});
  const root = '/timelines/' + timeline_id, client_id = id();
  const {token} = await api('/settings/integrations', owner, 'POST', {name:'Text fixture', scope:'ai_bridge', timeline_id});
  const claim = () => api('/ai/claim', token, 'POST', {client_id, busy:false});
  assert.equal((await claim()).job, null);
  const prompt = '# Prompt\n**Not rich**';
  await sendText(peer, prompt);
  assert.equal(await peer.locator('#messages p.message-text').textContent(), prompt); // Default
  const receipt = await api(root + '/interactions', owner, 'POST', {id:id(), revision, kind:'prompt', text:prompt});
  const {job, generation} = await claim(); assert.equal(job.id, receipt.id);
  const url = 'https://youtu.be/dQw4w9WgXcQ', long = 'a'.repeat(510);
  const code = '<img src="https://outside.invalid/never">\n' + long;
  const raw = ['## Result','', '- **Published** report_v2.md', '> See ' + url, '```html',
    code,'```','Find **Needle** here.'].join('\n');
  const {message_id} = await api('/ai/result', token, 'POST', {client_id, generation, id:job.id, lease:job.lease, text:raw,
    inline_keyboard:[[{text:'More',prompt:'not part of the answer'}]]});
  await api(`${root}/messages/${message_id}/favorite`, owner, 'PUT', {favorite:true});
  await peer.addInitScript(() => {
    // Exercise the actual copy button/selection, without touching the host clipboard.
    document.execCommand = cmd => { if (cmd !== 'copy' || document.body.dataset.denyCopy) return false;
      document.body.dataset.copied = document.activeElement.value; return true; };
  });
  await peer.goto(`${origin}/?timeline=${timeline_id}`); await peer.bringToFront();
  const row = peer.locator(`#messages article[data-message-id="${message_id}"]`);
  async function checkRich(bubble) {
    await bubble.getByRole('heading',{name:'Result',level:2}).waitFor();
    assert.equal(await bubble.locator('li strong').textContent(), 'Published');
    assert.equal(await bubble.locator('pre code').textContent(), code);
    assert.equal(await bubble.locator('blockquote a').getAttribute('href'), url);
    assert.equal(await bubble.locator('.message-body :is(img,video,audio,iframe,ferry-link-preview)').count(), 0);
  }
  await checkRich(row); await row.getByRole('button', {name:'More', exact:true}).waitFor();
  assert.equal(await peer.locator('#messages p.message-text').textContent(), prompt); // Same managed timeline
  await clickMessageAction(row, 'Copy'); assert.equal(await peer.locator('body').getAttribute('data-copied'), raw);
  await peer.locator('body').evaluate(el => { el.dataset.denyCopy = '1'; });
  await clickMessageAction(row, /^(Copy|Copied)$/);
  assert.equal(await peer.evaluate(() => getSelection().toString()), raw);
  await peer.locator('#text').focus(); await checkRich(row); // Native manual copy fallback releases the raw selection.
  await clickMessageAction(row, 'Edit'); assert.equal(await row.locator('.edit-text').inputValue(), raw);
  await row.locator('.edit-cancel').click();
  await peer.locator('#search-button').click(); await peer.locator('#search-query').fill('**Needle**');
  await peer.locator('#search-submit').click();
  const hit = peer.locator('#search-results article'); await checkRich(hit);
  assert.match(await hit.locator('.match-context').textContent(), /\*\*Needle\*\*/);
  assert.equal(await hit.locator('.reply-keyboard').count(), 0);
  await peer.locator('#favorites-button').click();
  const favorite = peer.locator('#favorites-results article'); await checkRich(favorite);
  await peer.setViewportSize({width:360, height:760});
  assert.ok(await favorite.locator('.agent-rich *').evaluateAll(nodes => nodes.every(n => n.getBoundingClientRect().right <= innerWidth)));
  await peer.setViewportSize({width:1280, height:840});
  await peer.locator('#export-button').click(); await peer.locator('#export-prepare').click();
  const [download] = await Promise.all([peer.waitForEvent('download'), peer.locator('#export-transcript').click()]);
  assert.ok((await readFile(await download.path(),'utf8')).includes(raw));
  await peer.locator('#timeline-button').click(); await clickMessageAction(row, 'Edit');
  const edit = 'Now **revised**.'; await row.locator('.edit-text').fill(edit); await row.locator('.edit-save').click();
  await row.locator('.edit-text').waitFor({state:'detached'}); assert.equal(await row.locator('strong').textContent(), 'revised');
  await peer.locator('body').evaluate(el => { delete el.dataset.denyCopy; });
  await clickMessageAction(row, /^(Copy|Copied|Text selected; press your copy shortcut)$/);
  assert.equal(await peer.locator('body').getAttribute('data-copied'), edit);
  assert.equal((await claim()).job, null); assert.deepEqual(previewRequests, []); assert.deepEqual(errors, []);
});
