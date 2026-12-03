// FERRY_BIN=/path/to/combined-build node --test scripts/web-history-profiles.test.cjs
// Uses an isolated packaged server and browser through the shared fixture.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {openView} = require('../internal/webui/test-actions.cjs');

async function api(page, path, method = 'GET', body) {
  return page.evaluate(async ({path, method, body}) => {
    const response = await fetch(path, {method,
      headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`, ...(body && {'Content-Type': 'application/json'})},
      ...(body && {body: JSON.stringify(body)})});
    if (!response.ok) throw new Error(`${method} ${path}: ${response.status}`);
    return response.json();
  }, {path, method, body});
}

async function setName(page, id, value) {
  await openView(page, 'settings');
  const saved = page.waitForResponse(response => response.url().endsWith(`/devices/${id}/name`) &&
    response.request().method() === 'PUT' && response.request().postDataJSON().name === value && response.ok());
  await page.locator('#profile-name').fill(value);
  await saved;
  assert.equal(await page.locator('#sidebar-name').innerText(), value);
}

const rowSelector = (surface, id) => `${surface} article.message[data-message-id="${id}"]`;
async function expectProfile(page, surface, message, name) {
  const selector = rowSelector(surface, message.id) + ' .sender';
  await page.waitForFunction(({selector, name}) => document.querySelector(selector)?.textContent.startsWith(name + ' · '), {selector, name});
  assert.equal(await page.locator(selector).innerText(), `${name} · ${message.sender_name}`,
    'The shared name updates without replacing the connection name');
}
async function search(page) {
  await openView(page, 'search');
  await page.locator('#search-query').fill('profile regression');
  await page.locator('#search-submit').click();
}

// A cached favorite can be absent from messageData entirely. Exercise real
// profile writes and feed/search responses, never mutate the app's model.
test('current sender profiles follow cached Favorites and mounted Search/filter rows', {timeout: 90000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const ownDevice = (await api(page, '/api/v1/session')).device;
  const peerDevice = (await api(peer, '/api/v1/session')).device;
  await setName(page, ownDevice.id, 'Original owner');
  await setName(peer, peerDevice.id, 'Original peer');
  const own = await api(page, '/api/v1/messages/text', 'POST', {text: 'profile regression owner https://example.test/owner'});
  const remote = await api(peer, '/api/v1/messages/text', 'POST', {text: 'profile regression peer https://example.test/peer'});
  for (const message of [own, remote]) await api(page, `/api/v1/messages/${message.id}/favorite`, 'PUT', {favorite: true});
  await peer.evaluate(async () => {
    const headers = {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`, 'Content-Type': 'application/json'};
    for (let i = 0; i < 60; i++) {
      const response = await fetch('/api/v1/messages/text', {method: 'POST', headers, body: JSON.stringify({text: `Recent filler ${i}`})});
      if (!response.ok) throw new Error(`Could not seed recent history: ${response.status}`);
      await response.body.cancel();
    }
  });
  await page.reload();
  await page.waitForFunction(() => document.querySelectorAll('#messages article.message').length === 50);
  assert.equal(await page.locator(rowSelector('#messages', own.id)).count(), 0, 'The favorite is outside the latest fifty originals');
  assert.equal(await page.locator(rowSelector('#messages', remote.id)).count(), 0);
  const recentID = await page.locator('#messages article.message').first().getAttribute('data-message-id');
  let favoriteReads = 0;
  page.on('request', request => {
    const url = new URL(request.url());
    if (url.searchParams.get('history') === 'favorites' || url.pathname === '/api/v1/favorites') favoriteReads++;
  });
  await openView(page, 'favorites');
  await expectProfile(page, '#favorites-results', own, 'Original owner');
  await expectProfile(page, '#favorites-results', remote, 'Original peer');
  const initialReads = favoriteReads;
  assert.ok(initialReads > 0);

  await setName(page, ownDevice.id, 'Updated owner');
  await openView(page, 'favorites');
  await expectProfile(page, '#favorites-results', own, 'Updated owner');
  assert.equal(favoriteReads, initialReads, 'Returning to Favorites redraws its cached original without fetching it again');
  assert.equal(await page.locator(rowSelector('#messages', own.id)).count(), 0);

  await setName(peer, peerDevice.id, 'Peer in favorites');
  await openView(peer, 'timeline');
  await sendText(peer, 'Profile feed witness one');
  await expectProfile(page, '#favorites-results', remote, 'Peer in favorites');

  await search(page);
  await expectProfile(page, '#search-results', own, 'Updated owner');
  await expectProfile(page, '#search-results', remote, 'Peer in favorites');
  const searchRow = await page.locator(rowSelector('#search-results', remote.id)).elementHandle();
  await setName(peer, peerDevice.id, 'Peer in search');
  await openView(peer, 'timeline');
  await sendText(peer, 'Profile feed witness two');
  await expectProfile(page, '#search-results', remote, 'Peer in search');
  assert.equal(await searchRow.evaluate(element => element.isConnected), true, 'A profile update keeps the existing search result mounted');

  // Share and remove a real cropped photo; neither change should leave the
  // result's old avatar or affect its text/search membership.
  await openView(peer, 'settings');
  const png = await peer.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = 160; canvas.height = 120;
    const context = canvas.getContext('2d'); context.fillStyle = '#236fbb'; context.fillRect(0, 0, 160, 120);
    return canvas.toDataURL('image/png').split(',')[1];
  });
  await peer.locator('#profile-photo').setInputFiles({name: 'profile.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64')});
  await peer.locator('#photo-editor').waitFor();
  const photoSaved = peer.waitForResponse(response => response.url().endsWith(`/devices/${peerDevice.id}/photo`) &&
    response.request().method() === 'PUT' && response.ok());
  await peer.locator('#crop-save').click(); await photoSaved;
  await openView(peer, 'timeline'); await sendText(peer, 'Profile photo witness');
  const avatar = rowSelector('#search-results', remote.id) + ' .sender-photo';
  await page.waitForFunction(selector => {
    const image = document.querySelector(selector); return image?.complete && image.naturalWidth > 0;
  }, avatar);
  await openView(peer, 'settings');
  const photoRemoved = peer.waitForResponse(response => response.url().endsWith(`/devices/${peerDevice.id}/photo`) &&
    response.request().method() === 'DELETE' && response.ok());
  await peer.locator('#remove-profile-photo').click(); await photoRemoved;
  await openView(peer, 'timeline'); await sendText(peer, 'Profile photo removal witness');
  await page.waitForFunction(selector => !document.querySelector(selector), avatar);
  assert.equal(await searchRow.evaluate(element => element.isConnected), true);

  await openView(page, 'timeline');
  await page.locator('#timeline-filter').click();
  await page.locator('#timeline-filter-menu').getByRole('menuitemradio', {name: 'Links', exact: true}).click();
  await expectProfile(page, '#timeline-filter-results', remote, 'Peer in search');
  const filteredRow = await page.locator(rowSelector('#timeline-filter-results', remote.id)).elementHandle();
  await setName(peer, peerDevice.id, 'Peer in filter');
  await openView(peer, 'timeline'); await sendText(peer, 'Profile feed witness three');
  await expectProfile(page, '#timeline-filter-results', remote, 'Peer in filter');
  assert.equal(await filteredRow.evaluate(element => element.isConnected), true, 'The filter does not lose its admitted original');

  // A profile-only write emits no new message. A subsequent Search page is
  // current evidence and must update earlier chat rows before they are shown.
  await setName(peer, peerDevice.id, 'Peer from a search page');
  await page.locator('#timeline-filter').click();
  await page.locator('#timeline-filter-menu').getByRole('menuitemradio', {name: 'All', exact: true}).click();
  const recentSender = page.locator(rowSelector('#messages', recentID) + ' .sender');
  assert.match(await recentSender.innerText(), /^Peer in filter · /);
  await search(page);
  await expectProfile(page, '#search-results', remote, 'Peer from a search page');
  assert.match(await recentSender.innerText(), /^Peer from a search page · /, 'A current result page updates earlier mounted chat rows');
  await openView(page, 'favorites');
  await expectProfile(page, '#favorites-results', remote, 'Peer from a search page');
  await expectProfile(page, '#favorites-results', own, 'Updated owner');
  assert.equal(favoriteReads, initialReads, 'Cached result bodies use the newest known profile when redrawn');
  assert.deepEqual(errors, []);
});
