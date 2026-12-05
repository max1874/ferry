// FERRY_BIN points to the locally built server. The connector fixture publishes
// one leased final result; no model, external requests or synthetic activity.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {randomBytes} = require('node:crypto');
const {readFile} = require('node:fs/promises');
const {startFixture, sendText, enableLinkPreviews} = require('./web-test-fixture.cjs');
const {clickMessageAction, openChatView} = require('../internal/webui/test-actions.cjs');

const id = () => randomBytes(16).toString('hex');
test('ordinary messages, prompts and Agent answers share Markdown while editing, copying and export keep source', async t => {
  // The answer's link follows the link setting like any timeline. The fixture answers for the publisher:
  // the packaged server never fetches a page here, and the thumbnail host says no.
  const external = [], title = 'Harbor crossing';
  const {page, peer, errors, previewRequests} = await startFixture(t,
    route => { external.push(route.request().url()); return route.fulfill({status:404}); },
    route => route.fulfill({json:{title}}));
  for (const client of [page, peer]) await enableLinkPreviews(client);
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
  const prompt = '# Prompt\n**Formatted prompt**';
  await peer.locator('#text').fill(prompt);
  assert.equal(await peer.locator('#text').inputValue(), prompt); // Creation stays literal.
  await sendText(peer, prompt);
  assert.equal(await peer.locator('#messages .message-text h1').textContent(), 'Prompt');
  assert.equal(await peer.locator('#messages .message-text strong').textContent(), 'Formatted prompt');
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
    // The answer embeds nothing of its own; its link gets the one card the link setting asks for.
    await bubble.locator('ferry-link-preview[data-provider=youtube]').getByRole('link', {name:title, exact:true}).waitFor();
    assert.equal(await bubble.locator('ferry-link-preview').count(), 1);
    assert.equal(await bubble.locator('.message-body :is(img,video,audio,iframe)').count(), 0);
  }
  await checkRich(row); await row.getByRole('button', {name:'More', exact:true}).waitFor();
  const promptRow = peer.locator('#messages article').filter({has:peer.getByRole('heading', {name:'Prompt', exact:true})});
  assert.equal(await promptRow.locator('.message-text strong').textContent(), 'Formatted prompt');
  await clickMessageAction(row, 'Copy'); assert.equal(await peer.locator('body').getAttribute('data-copied'), raw);
  await peer.locator('body').evaluate(el => { el.dataset.denyCopy = '1'; });
  await clickMessageAction(row, /^(Copy|Copied)$/);
  assert.equal(await peer.evaluate(() => getSelection().toString()), raw);
  await peer.locator('#text').focus(); await checkRich(row); // Native manual copy fallback releases the raw selection.
  await clickMessageAction(row, 'Edit'); assert.equal(await row.locator('.edit-text').inputValue(), raw);
  await row.locator('.edit-cancel').click();
  await openChatView(peer, 'search'); await peer.locator('#search-query').fill('**Needle**');
  await peer.locator('#search-submit').click();
  const hit = peer.locator('#search-results article'); await checkRich(hit);
  assert.match(await hit.locator('.match-context').textContent(), /\*\*Needle\*\*/);
  assert.equal(await hit.locator('.reply-keyboard').count(), 0);
  await openChatView(peer, 'favorites');
  const favorite = peer.locator('#favorites-results article'); await checkRich(favorite);
  await peer.setViewportSize({width:360, height:760});
  assert.ok(await favorite.locator('.message-body, .message-markdown > *, .markdown-table').evaluateAll(nodes =>
    nodes.every(n => n.getBoundingClientRect().right <= innerWidth)));
  assert.ok(await favorite.locator('pre').evaluate(node => node.scrollWidth > node.clientWidth), 'long literal code scrolls within the bubble');
  await peer.setViewportSize({width:1280, height:840});
  await peer.locator('#export-button').click(); await peer.locator('#export-prepare').click();
  const [download] = await Promise.all([peer.waitForEvent('download'), peer.locator('#export-transcript').click()]);
  assert.ok((await readFile(await download.path(),'utf8')).includes(raw));
  await peer.locator('#timeline-button').click(); await checkRich(row);
  // One lookup served chat, Search and Favorites, through the Agent timeline's own route.
  assert.deepEqual(previewRequests.map(r => `${r.method()} ${new URL(r.url()).pathname}`), [`POST /api/v1${root}/messages/${message_id}/link-preview`]);
  assert.deepEqual(previewRequests.map(r => r.postDataJSON()), [{url}]);
  assert.deepEqual(external, [`https://i.ytimg.com/vi/${url.split('/').pop()}/hqdefault.jpg`]);
  // Address only applies here as everywhere: the card goes, the link stays, nothing more is asked.
  await peer.locator('#settings-button').click(); await peer.locator('#link-previews:enabled').uncheck();
  await peer.locator('#link-previews-status').filter({hasText:'Off for every device on this server.'}).waitFor();
  await peer.locator('#timeline-button').click(); await row.getByRole('heading',{name:'Result',level:2}).waitFor();
  assert.equal(await row.locator('ferry-link-preview').count(), 0);
  assert.equal(await row.locator('blockquote a').getAttribute('href'), url);
  await clickMessageAction(row, 'Edit');
  const edit = 'Now **revised**.'; await row.locator('.edit-text').fill(edit); await row.locator('.edit-save').click();
  await row.locator('.edit-text').waitFor({state:'detached'}); assert.equal(await row.locator('strong').textContent(), 'revised');
  await peer.locator('body').evaluate(el => { delete el.dataset.denyCopy; });
  await clickMessageAction(row, /^(Copy|Copied|Text selected; press your copy shortcut)$/);
  assert.equal(await peer.locator('body').getAttribute('data-copied'), edit);
  assert.equal((await claim()).job, null); assert.equal(previewRequests.length, 1); assert.equal(external.length, 1); assert.deepEqual(errors, []);
});
