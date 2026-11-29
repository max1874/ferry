// FERRY_BIN=/path/to/source-build node --test scripts/web-devices.test.cjs
// Same driver/Chromium and optional FERRY_SCREENSHOTS settings as web-chat.test.cjs.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {startFixture} = require('./web-test-fixture.cjs');

// The age a row shows, in seconds ("just now" is under five).
const shownAge = async row => {
  const text = await row.locator('.device-meta').innerText();
  const match = / · Last seen (?:(just now)|(\d+) seconds? ago)$/.exec(text);
  assert.ok(match, `Unexpected meta: ${text}`);
  return match[1] ? 0 : Number(match[2]);
};

test('Devices shows when each other device was last seen, ticks and refreshes in place', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {independentPeer: true});
  const joined = await fetch(new URL('/api/v1/access/join', page.url()), {method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({device_name: 'Idle tablet', password: ''})});
  assert.equal(joined.status, 201);
  const reads = [];
  page.on('request', request => { if (new URL(request.url()).pathname === '/api/v1/devices') reads.push(Date.now()); });
  await page.bringToFront();
  await page.locator('#device-button').click();
  const rows = page.locator('#device-list .device-row'), self = rows.nth(0), open = rows.nth(1), idle = rows.nth(2);
  await idle.waitFor();
  assert.equal(await self.locator('.device-meta').innerText(), 'This device');
  assert.match(await idle.locator('.device-meta').innerText(), /^Connected .+ · Last seen just now$/, 'Joining is its first contact');
  // The idle device's age grows on its own; the open peer keeps polling, so a refresh keeps it recent.
  const revoke = idle.getByRole('button', {name: 'Revoke'}); await revoke.focus();
  const first = reads.length;
  for (let waited = 0; reads.length === first && waited < 15000; waited += 250) await delay(250);
  assert.ok(reads.length > first, 'The list is read again while Devices is shown');
  await page.waitForFunction(el => /Last seen 1\d seconds ago$/.test(el.textContent), await idle.locator('.device-meta').elementHandle(), {timeout: 5000});
  assert.ok(await shownAge(open) < await shownAge(idle), 'The open peer looks more recent than the idle device');
  assert.ok(await shownAge(open) <= 11, 'A polling device never looks idle');
  assert.ok(await revoke.evaluate(button => button.isConnected && document.activeElement === button), 'A refresh keeps focus on Revoke');
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'devices-last-seen.png')});
  // Revoke asks first: Cancel keeps the device, confirming removes it.
  const dialog = page.locator('#app-confirm-dialog');
  const before = await rows.count();
  await revoke.click(); await dialog.waitFor();
  assert.match(await page.locator('#app-confirm-title').innerText(), /^Revoke “.+”\?$/);
  assert.equal(await page.locator('#app-confirm-accept').innerText(), 'Revoke device');
  await page.locator('#app-confirm-cancel').click(); await dialog.waitFor({state: 'hidden'});
  await delay(300); assert.equal(await rows.count(), before, 'Cancel revokes nothing');
  await idle.getByRole('button', {name: 'Revoke'}).click(); await dialog.waitFor();
  await page.locator('#app-confirm-accept').click(); await idle.waitFor({state: 'detached'});
  assert.equal(await rows.count(), before - 1);
  // Leaving Devices stops reading it.
  await page.locator('#timeline-button').click(); await page.locator('#composer').waitFor();
  const left = reads.length; await delay(11000);
  assert.equal(reads.length, left, 'No device reads after leaving Devices');
  await peer.close();
  assert.deepEqual(errors, []);
});
