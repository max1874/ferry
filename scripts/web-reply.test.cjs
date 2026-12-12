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
async function actionLabels(menu) {
  return menu.getByRole('button').evaluateAll(buttons => buttons.map(button => button.getAttribute('aria-label') || button.textContent.trim()));
}
async function chooseReply(row, expectedActions) {
  await row.locator('.message-body').click({button: 'right'});
  if (expectedActions) assert.deepEqual(await actionLabels(row.locator('.message-actions')), expectedActions);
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
  await chooseReply(row, ['Reply', 'Copy', 'Add to favorites', 'Tags', 'Edit', 'Select messages', 'Delete']);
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
  await chooseReply(named, ['Reply', 'Copy', 'Forward', 'Add to favorites', 'Tags', 'Edit', 'Select messages', 'Delete']);
  await panel.waitFor();
  await page.locator('#timeline-select').selectOption('default');
  await page.getByRole('button', {name: 'Discard and leave', exact: true}).click();
  // Default may be explicit in the URL so a saved named-room preference
  // cannot override this deliberate destination on the next document load.
  await page.waitForURL(u => [null, 'default'].includes(u.searchParams.get('timeline')));
  assert.equal(await page.locator('#timeline-select').inputValue(), 'default');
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

test('reply to a file group: group menu → preview → quote in both alignments → jump; a member reply stays single; the group dissolving makes it unavailable', async t => {
  const {page, peer, errors} = await startFixture(t);
  const peerName = ok(await api(peer, '/api/v1/session'), 200).device.name;
  const batch = 'ab'.repeat(16);
  const files = [];
  for (const name of ['Harbor a.txt', 'Harbor b.txt', 'Harbor c.txt']) files.push(await peer.evaluate(async ({name, batch}) => {
    const form = new FormData(); form.append('file', new Blob([`${name}\n`], {type: 'text/plain'}), name);
    const r = await fetch('/api/v1/messages/file', {method: 'POST', body: form,
      headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`, 'X-Ferry-Batch-ID': batch}});
    return r.json();
  }, {name, batch}));
  const group = page.locator('#messages details.file-batch'), panel = page.locator('#reply-quote'), draft = page.locator('#text');
  await group.locator('article.message').nth(2).waitFor();
  const calls = posts(page);

  // The group's own menu offers Reply; the preview names the group, not one file.
  await group.locator('summary').click({button: 'right'});
  const menu = page.getByRole('group', {name: 'Group actions'});
  assert.deepEqual(await actionLabels(menu), ['Reply', 'Save group', 'Favorite group', 'Tags', 'Select messages', 'Delete group']);
  await menu.getByRole('button', {name: 'Reply', exact: true}).click();
  await panel.waitFor();
  assert.equal(await page.locator('#reply-source').innerText(), `Replying to ${peerName}`);
  assert.equal(await page.locator('#reply-excerpt').innerText(), '3 files · Harbor a.txt');
  assert.ok(await menu.count() === 0, 'the group menu closes');
  assert.equal(await draft.evaluate(el => document.activeElement === el), true);
  await draft.fill('About all three');
  await page.locator('#send').click();
  const reply = article(page, 'About all three');
  await reply.waitFor(); await panel.waitFor({state: 'hidden'});
  assert.deepEqual(JSON.parse(calls.at(-1).body), {text: 'About all three', reply_to: files[0].id, reply_to_group: true});
  const quote = reply.locator('button.reply-ref');
  assert.equal(await quote.locator('.reply-ref-sender').innerText(), peerName);
  assert.equal(await quote.locator('.reply-ref-excerpt').innerText(), '3 files · Harbor a.txt');
  assert.match(await quote.getAttribute('aria-label'), /^Go to original group from /);
  assert.ok(await reply.evaluate(el => el.classList.contains('is-current-device')));

  // A file tile's own menu still replies to that file alone.
  const second = page.locator(`#messages article[data-message-id="${files[1].id}"]`);
  await chooseReply(second, ['Reply', 'Save file', 'Add to favorites', 'Tags', 'Select messages', 'Delete']);
  assert.equal(await page.locator('#reply-excerpt').innerText(), 'Harbor b.txt · text/plain');
  await draft.fill('Only b'); await page.locator('#send').click();
  const single = article(page, 'Only b'); await single.waitFor();
  assert.deepEqual(JSON.parse(calls.at(-1).body), {text: 'Only b', reply_to: files[1].id});
  assert.equal(await single.locator('.reply-ref-excerpt').innerText(), 'Harbor b.txt · text/plain');

  // The peer sees the same group quote left-aligned.
  const peerReply = article(peer, 'About all three');
  await peerReply.locator('button.reply-ref').waitFor();
  assert.equal(await peerReply.locator('.reply-ref-excerpt').innerText(), '3 files · Harbor a.txt');
  assert.ok(!(await peerReply.evaluate(el => el.classList.contains('is-current-device'))));
  await peer.emulateMedia({colorScheme: 'dark'});
  await peerReply.scrollIntoViewIfNeeded();
  await screenshot(peer, 'reply-group-peer-dark.png');

  // Selecting the quote jumps to the group and highlights the whole group.
  await page.setViewportSize({width: 390, height: 780});
  await page.evaluate(() => scrollTo(0, document.documentElement.scrollHeight));
  await quote.click();
  await page.waitForFunction(id => document.activeElement?.dataset?.messageId === id, files[0].id);
  assert.ok(await group.evaluate(el => el.classList.contains('jump-highlight') && el.open));
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await reply.scrollIntoViewIfNeeded();
  await screenshot(page, 'reply-group-phone-light.png');

  // A recalled member shrinks the group; below two files the quote is unavailable, also after a reload.
  ok(await api(peer, `/api/v1/messages/${files[2].id}`, 'DELETE'), 200);
  await reply.locator('.reply-ref-excerpt', {hasText: '2 files · Harbor a.txt'}).waitFor();
  ok(await api(peer, `/api/v1/messages/${files[1].id}`, 'DELETE'), 200);
  await reply.locator('.reply-ref.is-unavailable').waitFor();
  assert.equal(await single.locator('.reply-ref').innerText(), 'Original message unavailable');
  await page.reload(); await page.locator('#composer').waitFor();
  await article(page, 'About all three').locator('.reply-ref.is-unavailable').waitFor();
  assert.equal(await article(page, 'About all three').locator('.reply-ref').innerText(), 'Original message unavailable');
  assert.deepEqual(errors, []);
});
