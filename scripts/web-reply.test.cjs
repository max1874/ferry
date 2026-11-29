// Reply with quote in ordinary timelines against the packaged server (FERRY_BIN).
// node --test scripts/web-reply.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const {openChatView} = require('../internal/webui/test-actions.cjs');

const article = (p, text, root = '#messages') => p.locator(`${root} article.message`).filter({has: p.locator('.message-text', {hasText: text})});
async function screenshot(p, filename) {
  if (process.env.FERRY_SCREENSHOTS) await p.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}
async function api(p, pathname, method = 'GET', body) {
  return p.evaluate(async ({pathname, method, body}) => {
    const r = await fetch(pathname, {method, redirect: 'error', headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`,
      'Content-Type': 'application/json'}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: r.status, json: r.status === 204 ? null : await r.json()};
  }, {pathname, method, body});
}
const ok = (r, status) => { assert.equal(r.status, status, JSON.stringify(r.json)); return r.json; };
function posts(p) {
  const calls = [];
  p.on('request', r => { if (r.method() === 'POST' && new URL(r.url()).pathname.startsWith('/api/v1/')) calls.push({path: new URL(r.url()).pathname, body: r.postData()}); });
  return calls;
}
async function chooseReply(row) {
  await row.locator('.message-body').click({button: 'right'});
  const action = row.getByRole('button', {name: 'Reply', exact: true});
  await action.click();
}

test('reply: context menu, composer preview and cancel, structured quote in both alignments, Search, and timeline switch', async t => {
  const {page, peer, errors} = await startFixture(t);
  const peerName = ok(await api(peer, '/api/v1/session'), 200).device.name;
  const original = ok(await api(peer, '/api/v1/messages/text', 'POST', {text: 'Original from the peer\nwith a second line\nand a third line that should be clamped away'}), 201);
  const panel = page.locator('#reply-quote'), draft = page.locator('#text');
  const row = article(page, 'Original from the peer');
  await row.waitFor();
  const calls = posts(page);

  // Choosing Reply neither sends nor clears the draft.
  await draft.fill('draft stays');
  await chooseReply(row);
  await panel.waitFor();
  assert.equal(await page.locator('#reply-source').innerText(), `Replying to ${peerName}`);
  assert.match(await page.locator('#reply-excerpt').innerText(), /^Original from the peer/);
  assert.equal(await draft.inputValue(), 'draft stays');
  assert.equal(await draft.evaluate(el => document.activeElement === el), true);
  assert.ok(await page.locator('#attach').isDisabled(), 'files are not combined with a reply');
  assert.deepEqual(calls, []);
  await page.getByRole('button', {name: 'Cancel reply', exact: true}).click();
  await panel.waitFor({state: 'hidden'});
  assert.equal(await draft.inputValue(), 'draft stays');
  assert.deepEqual(calls, []);

  // Send posts the reply with reply_to; the bubble shows a quote, not boilerplate.
  await chooseReply(row);
  await draft.fill('Consegue ver meu quote?');
  await page.locator('#send').click();
  const reply = article(page, 'Consegue ver meu quote?');
  await reply.waitFor();
  await panel.waitFor({state: 'hidden'});
  assert.equal(await draft.inputValue(), '');
  assert.equal(calls.length, 1);
  assert.deepEqual(JSON.parse(calls[0].body), {text: 'Consegue ver meu quote?', reply_to: original.id});
  const quote = reply.locator('button.reply-ref');
  assert.equal(await quote.locator('.reply-ref-sender').innerText(), peerName);
  assert.match(await quote.locator('.reply-ref-excerpt').innerText(), /^Original from the peer/);
  assert.equal(await reply.locator('.message-text').innerText(), 'Consegue ver meu quote?');
  assert.doesNotMatch(await reply.innerText(), /Operator reply|Quoted shared message|reference text/);
  const lines = await quote.locator('.reply-ref-excerpt').evaluate(el => Math.round(el.getBoundingClientRect().height / parseFloat(getComputedStyle(el).lineHeight)));
  assert.equal(lines, 2, 'the excerpt is clamped to two lines');
  assert.ok(await reply.evaluate(el => el.classList.contains('is-current-device')));
  await screenshot(page, 'reply-desktop-light.png');

  // The peer sees the same reply left-aligned.
  const peerReply = article(peer, 'Consegue ver meu quote?');
  await peerReply.locator('button.reply-ref').waitFor();
  assert.ok(!(await peerReply.evaluate(el => el.classList.contains('is-current-device'))));
  await peer.emulateMedia({colorScheme: 'dark'});
  await screenshot(peer, 'reply-desktop-dark-peer.png');

  // Phone width, both themes: no horizontal overflow.
  await page.setViewportSize({width: 390, height: 780});
  await chooseReply(article(page, 'Consegue ver meu quote?'));
  await panel.waitFor();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await screenshot(page, 'reply-phone-light.png');
  await page.emulateMedia({colorScheme: 'dark'});
  await screenshot(page, 'reply-phone-dark.png');
  await page.getByRole('button', {name: 'Cancel reply', exact: true}).click();
  await page.setViewportSize({width: 1280, height: 840});

  // Search renders the quote too, and it jumps to the original.
  await openChatView(page, 'search');
  await page.locator('#search-query').fill('Consegue'); await page.locator('#search-submit').click();
  const hit = page.locator('#search-results article.message').filter({hasText: 'Consegue ver meu quote?'});
  await hit.locator('button.reply-ref').click();
  await page.locator('#messages').waitFor();
  await page.waitForFunction(id => document.activeElement?.dataset?.messageId === id, original.id);
  assert.ok(await row.evaluate(el => el.classList.contains('jump-highlight')));

  // A named timeline offers Reply too; leaving it clears the pending reply.
  const room = ok(await api(page, '/api/v1/timelines', 'POST', {name: 'Reply room'}), 201);
  const roomID = room.id || room.timeline?.id;
  assert.match(roomID, /^[0-9a-f]{32}$/);
  await page.goto(new URL(`/?timeline=${roomID}`, page.url()).href);
  ok(await api(peer, `/api/v1/timelines/${roomID}/messages/text`, 'POST', {text: 'Named room original'}), 201);
  const named = article(page, 'Named room original');
  await named.waitFor();
  await chooseReply(named);
  await panel.waitFor();
  await page.locator('#timeline-select').selectOption('default');
  await page.getByRole('button', {name: 'Discard and leave', exact: true}).click();
  await page.waitForURL(u => !u.search.includes('timeline='));
  await article(page, 'Consegue ver meu quote?').waitFor();
  assert.ok(await panel.isHidden());
  assert.deepEqual(errors, []);
});

test('reply: jump to an original older than the loaded page; recalled original becomes unavailable', async t => {
  const {page, peer, errors} = await startFixture(t);
  const far = ok(await api(peer, '/api/v1/messages/text', 'POST', {text: 'Far away original'}), 201);
  for (let i = 0; i < 60; i++) ok(await api(peer, '/api/v1/messages/text', 'POST', {text: `filler ${i}`}), 201);
  const pdf = await peer.evaluate(async () => {
    const form = new FormData(); form.append('file', new Blob(['%PDF-1.4'], {type: 'application/pdf'}), 'notes.pdf');
    const r = await fetch('/api/v1/messages/file', {method: 'POST', headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}, body: form});
    return r.json();
  });
  ok(await api(peer, '/api/v1/messages/text', 'POST', {text: 'Reply to the far one', reply_to: far.id}), 201);
  ok(await api(peer, '/api/v1/messages/text', 'POST', {text: 'Reply to the file', reply_to: pdf.id}), 201);
  await page.reload(); await page.locator('#composer').waitFor();
  const reply = article(page, 'Reply to the far one');
  await reply.waitFor();
  assert.equal(await article(page, 'Far away original').count(), 0, 'the original is outside the loaded page');
  assert.equal(await article(page, 'Reply to the file').locator('.reply-ref-excerpt').innerText(), 'notes.pdf · application/pdf');

  await reply.locator('button.reply-ref').press('Enter');
  const original = article(page, 'Far away original');
  await original.waitFor();
  await page.waitForFunction(id => document.activeElement?.dataset?.messageId === id, far.id);
  assert.ok(await original.evaluate(el => el.classList.contains('jump-highlight')));
  assert.ok(await original.isVisible());

  // Recall: the mounted quote turns neutral and no longer jumps.
  ok(await api(peer, `/api/v1/messages/${far.id}`, 'DELETE'), 200);
  await reply.locator('.reply-ref.is-unavailable').waitFor();
  assert.equal(await reply.locator('.reply-ref').innerText(), 'Original message unavailable');
  assert.equal(await reply.locator('button.reply-ref').count(), 0);
  // After a reload the server reports it as unavailable too.
  await page.reload(); await page.locator('#composer').waitFor();
  await article(page, 'Reply to the far one').locator('.reply-ref.is-unavailable').waitFor();
  await screenshot(page, 'reply-unavailable.png');
  assert.deepEqual(errors, []);
});
