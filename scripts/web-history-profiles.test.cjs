// FERRY_BIN=/path/to/combined-build node --test scripts/web-history-profiles.test.cjs
// Uses an isolated packaged server and browser through the shared fixture.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture} = require('./web-test-fixture.cjs');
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
// Shared profile presentation retains the original source device in accessible metadata.
async function expectSource(page, surface, message) {
  const row = rowSelector(surface, message.id);
  await page.locator(row).waitFor();
  const title = message.sender_display_name ? message.sender_display_name + ' · ' + message.sender_name : message.sender_name;
  assert.equal(await page.locator(row + ' .sender').innerText(), title);
  assert.equal(await page.locator(row + ' .message-source-icon').getAttribute('title'), title);
  assert.equal(await page.locator(row + ' .sender-photo').count(), 0);
}
async function search(page) {
  await openView(page, 'search');
  await page.locator('#search-query').fill('profile regression');
  await page.locator('#search-submit').click();
}

test('Favorites and Search retain source identity beside the shared profile name', {timeout: 90000}, async t => {
  const {page, peer, errors} = await startFixture(t);
  const ownDevice = (await api(page, '/api/v1/session')).device;
  const peerDevice = (await api(peer, '/api/v1/session')).device;
  await setName(page, ownDevice.id, 'Shared owner');
  await setName(peer, peerDevice.id, 'Shared peer');
  const own = await api(page, '/api/v1/messages/text', 'POST', {text: 'profile regression owner'});
  const remote = await api(peer, '/api/v1/messages/text', 'POST', {text: 'profile regression peer'});
  for (const message of [own, remote]) await api(page, `/api/v1/messages/${message.id}/favorite`, 'PUT', {favorite: true});
  await openView(page, 'timeline');
  for (const message of [own, remote]) await expectSource(page, '#messages', message);
  await openView(page, 'favorites');
  for (const message of [own, remote]) await expectSource(page, '#favorites-results', message);
  await search(page);
  for (const message of [own, remote]) await expectSource(page, '#search-results', message);
  assert.deepEqual(errors, []);
});
