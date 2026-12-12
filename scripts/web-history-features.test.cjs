// Selected packaged-server history regressions from source scripts/web-chat.test.cjs.
// Requires the packaged-server fixture and an installed Playwright-compatible Chromium driver/browser.
const { test } = require('node:test');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const {clickMessageAction, openMessageActions, clickChatAction, openChatView, openView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const { readFile } = require('node:fs/promises');
const path = require('node:path');

const row = (page, text) => page.locator('article.message').filter({hasText: text});

test('filtered group actions save, favorite and recall just those originals across browsers', async t => {
  const {page, peer, errors} = await startFixture(t);
  const names = ['map.bin', 'private-notes.bin', 'map.bin'];
  const payloads = [Buffer.from([0, 255, 128, 41]), Buffer.from('not in results'), Buffer.alloc(0)];
  await sendText(peer, 'Keep this text outside the group');
  await peer.locator('#file').setInputFiles(names.map((name,i) => ({name, mimeType:'application/octet-stream', buffer:payloads[i]})));
  await peer.locator('#send').click(); await peer.locator('#messages .file-batch article').nth(2).waitFor();
  await page.bringToFront(); await page.locator('#messages .file-batch article').nth(2).waitFor();
  const all = await page.locator('#messages .file-batch article').evaluateAll(els => els.map(e => e.dataset.messageId));
  const selected = [all[0], all[2]], groupMenu = page.getByRole('group', {name:'Group actions', exact:true});
  const apply = async (view, name) => {
    const group = page.locator(`#${view}-results .file-batch`);
    await group.locator('summary').click({button:'right'}); await groupMenu.waitFor();
    assert.ok(await group.evaluate(e => e.classList.contains('context-target')));
    assert.deepEqual(await groupMenu.getByRole('button').evaluateAll(buttons => buttons.map(button => button.getAttribute('aria-label'))),
      ['Save group', view === 'favorites' ? 'Unfavorite group' : 'Favorite group', 'Tags', 'Select messages', 'Delete group']);
    await groupMenu.getByRole('button', {name, exact:true}).click();
  };
  await openChatView(page, 'search'); await page.locator('#search-query').fill('map.bin');
  await page.locator('#search-submit').click(); await page.locator('#search-results .file-batch article').nth(1).waitFor();
  const requests = [], downloads = [];
  page.on('request', req => { if (req.method() !== 'GET') requests.push(req); });
  page.on('download', d => downloads.push(d));
  const saved = page.waitForEvent('download'); await apply('search', 'Save group');
  const members = await readZIPMembers(await saved);
  assert.deepEqual(members, selected.map((id,i) => [`files/${id}-map.bin`, 0, payloads[i*2].toString('base64')]));
  assert.equal(downloads.length, 1); assert.equal(requests.length, 1);
  assert.equal(new URL(requests[0].url()).pathname, '/api/v1/export/group-zip-link');
  assert.deepEqual([...requests[0].postDataJSON().message_ids].sort(), [...selected].sort());
  await apply('search', 'Favorite group');
  await openChatView(peer, 'favorites'); await peer.locator('#favorites-results .file-batch article').nth(1).waitFor();
  assert.deepEqual(await peer.locator('#favorites-results article').evaluateAll(els => els.map(e => e.dataset.messageId).sort()), [...selected].sort());
  await page.bringToFront(); await openChatView(page, 'favorites'); await page.locator('#favorites-results .file-batch article').nth(1).waitFor();
  const countBefore = requests.length;
  await Promise.all([decideConfirmation(page, false), apply('favorites','Unfavorite group')]);
  await Promise.all([decideConfirmation(page, false), apply('favorites','Delete group')]);
  assert.equal(requests.length, countBefore); assert.equal(await page.locator('#favorites-results article').count(),2);
  const [prompt] = await Promise.all([decideConfirmation(page), apply('favorites','Delete group')]);
  await peer.locator('#favorites-status').filter({hasText:'No favorites'}).waitFor(); assert.match(prompt,/\b2\b/);
  assert.deepEqual(requests.filter(r => r.method() === 'DELETE').map(r => new URL(r.url()).pathname.split('/').pop()).sort(), [...selected].sort());
  await peer.locator('#timeline-button').click(); const kept = peer.locator(`#messages article[data-message-id="${all[1]}"]`);
  await kept.waitFor(); const original = peer.waitForEvent('download'); await kept.locator('.file-card').click();
  assert.deepEqual(await readFile(await (await original).path()),payloads[1]);
  await peer.locator('#messages .message-text').filter({hasText:'Keep this text outside the group'}).waitFor();
  assert.deepEqual(errors, []);
});

test('Search and Favorites show the original bytes in a filtered photo mosaic, not the rest of the send', async t => {
  const {page, peer, errors} = await startFixture(t);
  // Synthesize the images locally; the third member is neither a hit nor a star.
  const photos = await peer.evaluate(() => ['match-blue.png', 'unrelated.png', 'match-red.png'].map((name,i) => {
    const c = document.createElement('canvas'); c.width = 12 + i; c.height = 9;
    const ctx = c.getContext('2d'); ctx.fillStyle = ['blue','green','red'][i]; ctx.fillRect(0,0,c.width,c.height);
    return {name, data:c.toDataURL().split(',')[1]};
  }));
  await peer.locator('#photo').setInputFiles(photos.map(({name,data})=>({name,mimeType:'image/png',buffer:Buffer.from(data,'base64')})));
  await peer.locator('#send').click();
  // The same send has opposite edges on the two devices, even in a narrow chat.
  for (const [client, outgoing] of [[peer, true], [page, false]]) {
    const batch = client.locator('#messages > .file-batch[open]');
    await batch.locator('article.message').nth(2).waitFor();
    for (const width of [320, 1280]) {
      // The context menu intentionally closes on resize. setViewportSize can
      // resolve before that event; finish resizing before testing keyboard actions.
      await client.evaluate(() => window.addEventListener('resize', () => { document.body.dataset.resizedTo = innerWidth; }, {once:true}));
      await client.setViewportSize({width, height: 840});
      await client.waitForFunction(w => Number(document.body.dataset.resizedTo) === w, width);
      const bounds = await batch.evaluate(el => {
        const b = el.getBoundingClientRect(), chat = el.parentElement.getBoundingClientRect();
        // In the chat a sender's rows leave a gutter on their own side for the sender's photo.
        return {left: b.left - chat.left, right: chat.right - b.right, own: el.classList.contains('is-current-device'),
          gutter: parseFloat(getComputedStyle(el).getPropertyValue('--sender-gutter')) || 0};
      });
      assert.equal(bounds.own, outgoing);
      assert.ok(Math.abs((outgoing ? bounds.right : bounds.left) - bounds.gutter) <= 1, `Wrong batch edge at ${width}px: ${JSON.stringify(bounds)}`);
      assert.ok((outgoing ? bounds.left : bounds.right) > 4, 'The two sides must remain distinguishable');
    }
  }
  const photo = (root,name) => root.locator('article.message').filter({has:page.locator(`.message-image img[alt="${name}"]`)});
  const chat = page.locator('#messages'), ids = [];
  for (const {name} of [photos[2],photos[0]]) {
    const original = photo(chat,name); await original.locator('figure:not(.is-loading)').waitFor();
    ids.push(await original.getAttribute('data-message-id'));
    await clickMessageAction(original,'Add to favorites');
    await original.locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  }
  await page.locator('#text').fill('unsent');
  for (const view of ['favorites','search']) {
    await openView(page, view);
    if (view === 'search') { await page.locator('#search-query').fill('match-'); await page.locator('#search-submit').click(); }
    const list = page.locator(`#${view}-results`), mosaic = list.locator('.file-batch[open] .batch-photos');
    await mosaic.locator('figure:not(.is-loading)').nth(1).waitFor();
    assert.deepEqual(await list.locator('article').evaluateAll(els => els.map(el=>el.dataset.messageId)), ids);
    assert.deepEqual(await mosaic.locator('img').evaluateAll(imgs => imgs.map(img => [img.alt,img.naturalWidth,getComputedStyle(img).objectFit])),
      [2,0].map(i=>[photos[i].name,12+i,'cover']));
    // Use the actual viewer Save, not fetch(blob:…), which the server's CSP disallows.
    await photo(list,photos[2].name).locator('img').click();
    const visibleGalleryImage = async name => page.waitForFunction(expected => {
      const image = document.querySelector('.gallery-image:not([hidden])');
      return image?.alt === expected && image.naturalWidth > 0 && image.getClientRects().length > 0;
    }, name);
    await visibleGalleryImage(photos[2].name);
    await page.locator('.gallery-next').click(); await visibleGalleryImage(photos[0].name);
    await page.locator('.gallery-next').click(); await visibleGalleryImage(photos[2].name);
    await page.locator('.gallery-prev').click(); await visibleGalleryImage(photos[0].name);
    await page.locator('.gallery-prev').click(); await visibleGalleryImage(photos[2].name);
    const saving = page.waitForEvent('download'); await page.locator('.viewer-save').click();
    assert.deepEqual(await readFile(await (await saving).path()), Buffer.from(photos[2].data,'base64'));
    await page.keyboard.press('Escape');
    await photo(list,photos[0].name).getByRole('button',{name:'Go to message'}).click();
    await page.locator(`#messages article[data-message-id="${ids[1]}"]:focus`).waitFor();
    assert.equal(await page.locator('#text').inputValue(),'unsent');
  }
  assert.deepEqual(errors, []);
});

test('full-history search finds an old original and a filename without losing the draft', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(peer, 'São Paulo — oldest reference');
  await peer.locator('#file').setInputFiles({name: 'São Paulo.txt', mimeType: 'text/plain', buffer: Buffer.from('other content')});
  await peer.locator('#send').click();
  await row(peer, 'São Paulo.txt').waitFor();
  // Move the original behind both a full timeline page and a full search page.
  await peer.evaluate(async () => {
    const headers = {'Content-Type': 'application/json', Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`};
    for (let i = 0; i < 201; i++) {
      const text = i < 50 ? `São Paulo note ${i}` : `unrelated newer item ${i}`;
      const resp = await fetch('/api/v1/messages/text', {method: 'POST', headers, body: JSON.stringify({text})});
      if (!resp.ok) throw Error(`Could not seed history: ${resp.status}`);
    }
  });
  await page.locator('#text').fill('keep draft');
  await openChatView(page, 'search');
  const query = page.locator('#search-query'), hits = page.locator('#search-results .message-result');
  await query.fill('sÃO PAULO'); await query.press('Enter');
  await hits.nth(49).waitFor();
  assert.equal(await hits.count(), 50);
  await page.locator('#search-more').click();
  await hits.filter({hasText: 'oldest reference'}).waitFor();
  assert.equal(await hits.count(), 52);
  await page.locator('#search-kind').selectOption('document'); await query.press('Enter');
  await hits.filter({hasText: 'São Paulo.txt'}).waitFor();
  assert.equal(await hits.count(), 1);
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'history-search.png')});
  const originalID = await hits.getAttribute('data-message-id');
  await hits.getByRole('button', {name: 'Go to message'}).click();
  // The search result and the original can coexist during navigation. Verify
  // focus and viewport position on the original, never on its search copy.
  const target = page.locator(`#messages article[data-message-id="${originalID}"]:focus`);
  await target.waitFor(); assert.ok((await target.innerText()).includes('São Paulo.txt'));
  await page.waitForFunction(id => {
    const box = document.querySelector(`#messages article[data-message-id="${id}"]:focus`)?.getBoundingClientRect();
    return box && box.top >= 0 && box.top < innerHeight && box.height > 0;
  }, originalID);
  assert.equal(await page.locator('#text').inputValue(), 'keep draft');
  assert.deepEqual(errors, []);
});

test('favorites synchronize across joined browsers and removing a star keeps the original attachment', async t => {
  const {page, peer, errors} = await startFixture(t);
  await peer.locator('#file').setInputFiles({name: 'keep-me.txt', mimeType: 'text/plain', buffer: Buffer.from('original bytes')});
  await peer.locator('#send').click();
  const file = row(page, 'keep-me.txt');
  await clickMessageAction(file, 'Add to favorites');
  await openMessageActions(row(peer, 'keep-me.txt'));
  await row(peer, 'keep-me.txt').getByRole('button', {name: 'Remove from favorites', exact: true}).waitFor();
  await page.locator('#text').fill('draft stays here');
  await openChatView(page, 'favorites');
  await page.locator('#favorites-results').getByText('keep-me.txt', {exact: true}).waitFor();
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'shared-favorites.png')});
  await peer.bringToFront(); await peer.reload();
  await Promise.all([decideConfirmation(peer), clickMessageAction(row(peer, 'keep-me.txt'), 'Remove from favorites')]);
  await page.bringToFront();
  await page.locator('#favorites-results').getByText('keep-me.txt', {exact: true}).waitFor({state: 'detached'});
  await page.locator('#timeline-button').click();
  await openMessageActions(file);
  await file.getByRole('button', {name: 'Add to favorites', exact: true}).waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('#text').inputValue(), 'draft stays here');
  const saving = page.waitForEvent('download'); await file.getByRole('button', {name: /keep-me\.txt/}).click();
  assert.equal(await readFile(await (await saving).path(), 'utf8'), 'original bytes');
  assert.deepEqual(errors, []);
});
