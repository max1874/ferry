// Shared sender photos against the packaged server (FERRY_BIN): the local profile photo is
// uploaded as this device's photo, and the chat timeline shows each run's photo and name.
// node --test scripts/web-sender-photos.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

const options = {contextOptions: {reducedMotion: 'reduce', locale: 'en-US', colorScheme: 'light'}};
async function screenshot(p, filename) {
  if (process.env.FERRY_SCREENSHOTS) await p.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}
async function api(p, pathname, method = 'GET') {
  return p.evaluate(async ({pathname, method}) => {
    const r = await fetch(pathname, {method, redirect: 'error', headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
    return {status: r.status, json: r.headers.get('Content-Type')?.includes('json') ? await r.json() : null};
  }, {pathname, method});
}
const session = async p => (await api(p, '/api/v1/session')).json.device;
// What each top-level timeline row shows, in order.
const runs = p => p.evaluate(() => [...document.querySelectorAll('#messages > .sender-row')].map(node => ({
  text: node.querySelector('.message-text')?.textContent ?? node.querySelector('.file-batch, summary')?.textContent ?? '',
  start: node.classList.contains('run-start'),
  marks: node.querySelectorAll('.sender-mark').length,
  label: node.querySelector('.sender-mark .sender-label')?.textContent ?? null,
  photo: !!node.querySelector('.sender-avatar.has-photo img[src^="blob:"]'),
  initial: node.querySelector('.sender-initial')?.textContent ?? null,
  mine: node.classList.contains('is-current-device'),
})));
// Poll from Node: the page's CSP forbids evaluating a predicate string.
async function waitRuns(p, predicate) {
  let rows;
  for (const deadline = Date.now() + 10000; Date.now() < deadline; await p.waitForTimeout(50)) {
    rows = await runs(p);
    if (predicate(rows)) return rows;
  }
  assert.fail(`timeline runs never matched: ${JSON.stringify(rows)}`);
}
// A valid 128×128 PNG, like the photo editor saves.
async function setLocalPhoto(p, color) {
  await p.evaluate(color => {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 128;
    const g = canvas.getContext('2d');
    g.fillStyle = color; g.fillRect(0, 0, 128, 128);
    g.fillStyle = '#fff'; g.beginPath(); g.arc(64, 52, 24, 0, 7); g.fill(); g.fillRect(28, 86, 72, 42);
    localStorage.setItem('ferry.web.v1.profile-photo', JSON.stringify(canvas.toDataURL('image/png')));
  }, color);
}

test('sender photos and names mark the start of each run', async t => {
  const {page: a, peer: b, errors} = await startFixture(t, null, null, options);
  const devA = await session(a), devB = await session(b);
  const photoCalls = [];
  b.on('request', r => { if (new URL(r.url()).pathname === `/api/v1/devices/${devA.id}/photo`) photoCalls.push(r.method()); });

  // The local photo becomes the shared photo when the session starts.
  await setLocalPhoto(a, '#2f6fd6');
  await a.reload(); await a.locator('#composer').waitFor();
  await a.waitForFunction(async id => {
    const r = await fetch('/api/v1/devices', {headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
    return (await r.json()).devices.some(d => d.id === id && /^[0-9a-f]{16}$/.test(d.photo || ''));
  }, devA.id);
  const firstRevision = (await api(b, '/api/v1/devices')).json.devices.find(d => d.id === devA.id).photo;
  // A reload with the same local photo does not upload again.
  const puts = [];
  a.on('request', r => { if (r.method() !== 'GET' && /\/photo$/.test(new URL(r.url()).pathname)) puts.push(r.method()); });
  const compared = a.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === `/api/v1/devices/${devA.id}/photo`);
  await a.reload(); await a.locator('#composer').waitFor();
  await compared; await a.waitForTimeout(300); // Absence of an upload: give a wrong PUT time to start.
  assert.deepEqual(puts, []);

  await sendText(a, 'A one'); await sendText(a, 'A two'); await sendText(a, 'A three');
  await sendText(b, 'B one'); await sendText(b, 'B two');
  await sendText(a, 'A four');
  await waitRuns(b, rows => rows.length === 6 && rows[0].photo && rows[5].photo);
  await waitRuns(a, rows => rows.length === 6 && rows[0].photo && rows[5].photo);

  let seen = await runs(b);
  assert.deepEqual(seen.map(r => [r.text, r.start, r.marks, r.mine]), [
    ['A one', true, 1, false], ['A two', false, 0, false], ['A three', false, 0, false],
    ['B one', true, 1, true], ['B two', false, 0, true], ['A four', true, 1, false]]);
  assert.equal(seen[0].label, devA.name);
  assert.equal(seen[3].label, devB.name);
  assert.equal(seen[3].photo, false); // B has no photo: the initial is the fallback.
  assert.equal(seen[3].initial, devB.name.trim()[0].toUpperCase());
  // One request per revision, not per row.
  assert.equal(photoCalls.filter(m => m === 'GET').length, 1);

  // Geometry: B sees A's photo in the left gutter outside the bubble; A sees its own on the right.
  // The circle's centre sits on the name's line, clear of the bubble, the metadata line and the row above.
  const geometry = p => p.evaluate(() => [...document.querySelectorAll('#messages > .run-start')].map(node => {
    const avatar = node.querySelector('.sender-avatar').getBoundingClientRect();
    const label = node.querySelector('.sender-label').getBoundingClientRect();
    const bubble = node.querySelector('.message-body').getBoundingClientRect();
    const head = node.querySelector('.message-head').getBoundingClientRect();
    const previous = node.previousElementSibling?.getBoundingClientRect();
    return {mine: node.classList.contains('is-current-device'), avatarRight: avatar.right, avatarLeft: avatar.left,
      avatarTop: avatar.top, avatarCentre: (avatar.top + avatar.bottom) / 2, labelCentre: (label.top + label.bottom) / 2,
      bubbleLeft: bubble.left, bubbleRight: bubble.right, labelBottom: label.bottom, headTop: head.top, headLeft: head.left,
      headRight: head.right, labelRight: label.right, labelLeft: label.left, previousBottom: previous?.bottom ?? null};
  }));
  const checkGeometry = async (p, who) => {
    const rows = await geometry(p);
    assert.ok(rows.length >= 3, `${who}: run starts ${rows.length}`);
    for (const g of rows) {
      const at = `${who} ${JSON.stringify(g)}`;
      if (g.mine) assert.ok(g.avatarLeft >= g.bubbleRight && g.avatarLeft >= g.headRight && g.avatarLeft >= g.labelRight, `own avatar right of row ${at}`);
      else assert.ok(g.avatarRight <= g.bubbleLeft && g.avatarRight <= g.headLeft && g.avatarRight <= g.labelLeft, `peer avatar left of row ${at}`);
      assert.ok(g.labelBottom <= g.headTop + 0.5, `name above the first row ${at}`);
      assert.ok(Math.abs(g.avatarCentre - g.labelCentre) <= 2, `avatar centred on the name line ${at}`);
      if (g.previousBottom !== null) assert.ok(g.avatarTop >= g.previousBottom, `avatar below the previous row ${at}`);
    }
  };
  for (const [p, who] of [[a, 'own'], [b, 'peer']]) await checkGeometry(p, who);
  seen = await runs(a);
  assert.equal(seen[0].mine, true);
  assert.equal(seen[0].label, devA.name);
  await screenshot(b, 'sender-photos-peer-desktop-light.png');
  await screenshot(a, 'sender-photos-own-desktop-light.png');

  // Recalling a run's first message moves the photo and name to the next row.
  const first = await b.locator('#messages article.message', {hasText: 'A one'}).getAttribute('data-message-id');
  assert.equal((await api(b, `/api/v1/messages/${first}`, 'DELETE')).status, 200);
  await waitRuns(b, rows => rows.length === 5 && rows[0].text === 'A two' && rows[0].start && rows[0].photo);
  await waitRuns(a, rows => rows.length === 5 && rows[0].text === 'A two' && rows[0].start && rows[0].photo);

  // A new photo from A reaches B on the next read; B releases the old object URL.
  await setLocalPhoto(a, '#c2410c');
  await a.reload(); await a.locator('#composer').waitFor();
  await a.waitForFunction(async ({id, old}) => {
    const r = await fetch('/api/v1/devices', {headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
    const photo = (await r.json()).devices.find(d => d.id === id)?.photo;
    return photo && photo !== old;
  }, {id: devA.id, old: firstRevision});
  await sendText(a, 'A five');
  await waitRuns(b, rows => rows.length === 6 && rows.filter(r => r.photo).length === 2);
  assert.equal(photoCalls.filter(m => m === 'GET').length, 2);

  // Dark mode and a 390px phone.
  for (const [p, who] of [[b, 'peer'], [a, 'own']]) {
    await p.emulateMedia({colorScheme: 'dark'});
    await p.setViewportSize({width: 390, height: 844});
    await waitRuns(p, rows => rows.length === 6 && rows.filter(r => r.photo).length === 2);
    const overflow = await p.evaluate(() => {
      const list = document.querySelector('#messages').getBoundingClientRect();
      return [...document.querySelectorAll('#messages .sender-mark')].some(mark => {
        const box = mark.querySelector('.sender-avatar').getBoundingClientRect();
        return box.left < list.left - 0.5 || box.right > list.right + 0.5 || box.left < 0 || box.right > innerWidth;
      });
    });
    assert.equal(overflow, false, `${who}: an avatar left the timeline at 390px`);
    await checkGeometry(p, `${who} 390px`);
    await screenshot(p, `sender-photos-${who}-phone-dark.png`);
    await p.emulateMedia({colorScheme: 'light'});
    await p.setViewportSize({width: 1280, height: 840});
  }

  // Removing the photo in Settings removes it from the server; rows fall back to the initial.
  await a.locator('#profile-button').click();
  await a.locator('#remove-photo').click();
  await a.waitForFunction(async id => {
    const r = await fetch('/api/v1/devices', {headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
    return (await r.json()).devices.some(d => d.id === id && !d.photo);
  }, devA.id);
  assert.equal((await api(b, `/api/v1/devices/${devA.id}/photo`)).status, 404);
  await b.reload(); await b.locator('#composer').waitFor();
  await waitRuns(b, rows => rows.length === 6 && rows.every(r => !r.photo) && rows.filter(r => r.start).length === 3);

  // Saving a photo again and revoking A: B's old rows keep the fallback and show no error.
  await setLocalPhoto(a, '#15803d');
  await a.reload(); await a.locator('#composer').waitFor();
  await a.waitForFunction(async id => {
    const r = await fetch('/api/v1/devices', {headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`}});
    return (await r.json()).devices.some(d => d.id === id && d.photo);
  }, devA.id);
  assert.equal((await api(b, `/api/v1/devices/${devA.id}`, 'DELETE')).status, 204);
  await b.reload(); await b.locator('#composer').waitFor();
  await waitRuns(b, rows => rows.length === 6 && rows.every(r => !r.photo));
  seen = await runs(b);
  assert.deepEqual(seen.map(r => r.start), [true, false, true, false, true, false]);
  assert.equal(seen[0].label, devA.name);
  assert.equal(await b.locator('#status, .error:visible').filter({hasText: /photo/i}).count(), 0);
  await screenshot(b, 'sender-photos-revoked-fallback.png');
  assert.deepEqual(errors, []);
});

test('an Agent result run shows the robot and the name Agent; a device run does not', async t => {
  const {page, errors} = await startFixture(t, null, null, options);
  const origin = new URL(page.url()).origin;
  const hex = () => require('node:crypto').randomBytes(16).toString('hex');
  async function call(route, token, method = 'GET', body) {
    const r = await fetch(origin + '/api/v1' + route, {method, redirect: 'error', headers: {Authorization: `Bearer ${token}`,
      ...(body && {'Content-Type': 'application/json'})}, body: JSON.stringify(body)});
    assert.ok(r.ok, `${method} ${route}: ${r.status}`); return r.json();
  }
  const owner = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  const before = await call('/settings/local-ai', owner);
  const {timeline_id, revision} = await call('/settings/local-ai', owner, 'PUT', {enabled: true, revision: before.revision});
  const {token} = await call('/settings/integrations', owner, 'POST', {name: 'Robot fixture', scope: 'ai_bridge', timeline_id});
  const client_id = hex();
  assert.equal((await call('/ai/claim', token, 'POST', {client_id, busy: false})).job, null);
  const receipt = await call(`/timelines/${timeline_id}/interactions`, owner, 'POST', {id: hex(), revision, kind: 'prompt', text: 'Hello robot'});
  const {job, generation} = await call('/ai/claim', token, 'POST', {client_id, busy: false});
  assert.equal(job.id, receipt.id);
  await call('/ai/result', token, 'POST', {client_id, generation, id: job.id, lease: job.lease, text: 'Robot answer'});
  await page.goto(`${origin}/?timeline=${timeline_id}`);
  const rows = await waitRuns(page, rows => rows.length === 2);
  assert.deepEqual(rows.map(r => [r.text, r.start, r.mine]), [['Hello robot', true, true], ['Robot answer', true, false]]);
  assert.equal(rows[1].label, 'Agent');
  const robots = await page.evaluate(() => [...document.querySelectorAll('#messages > .run-start')].map(node =>
    !!node.querySelector('.sender-avatar.is-agent > svg.agent-icon')));
  assert.deepEqual(robots, [false, true]);
  await screenshot(page, 'sender-photos-agent-light.png');
  await page.emulateMedia({colorScheme: 'dark'});
  await page.locator('html[data-theme="dark"]').waitFor({state: 'attached'});
  await screenshot(page, 'sender-photos-agent-dark.png');
  assert.deepEqual(errors, []);
});

test('the profile name is shared: runs and Devices show it, clearing and revoking fall back to the device name', async t => {
  const {page: a, peer: b, errors} = await startFixture(t, null, null, options);
  const devA = await session(a), devB = await session(b);
  const displayName = async (p, id) => (await api(p, '/api/v1/devices')).json.devices.find(d => d.id === id)?.display_name ?? null;
  const waitName = async (p, id, expected) => {
    for (const deadline = Date.now() + 10000; Date.now() < deadline; await p.waitForTimeout(50)) {
      if (await displayName(p, id) === expected) return;
    }
    assert.fail(`display name never became ${expected}`);
  };

  // Session start uploads the local name; the stored sender stays the device name.
  await a.evaluate(() => localStorage.setItem('ferry.web.v1.profile-name', JSON.stringify('  Ana  ')));
  await a.reload(); await a.locator('#composer').waitFor();
  await waitName(b, devA.id, 'Ana');
  await sendText(a, 'A one'); await sendText(b, 'B one');
  let seen = await waitRuns(b, rows => rows.length === 2 && rows[0].label === 'Ana');
  assert.equal(seen[1].label, devB.name);
  assert.equal(seen[0].initial, 'A');
  seen = await waitRuns(a, rows => rows.length === 2 && rows[0].label === 'Ana');
  assert.equal(seen[0].mine, true);
  const stored = (await api(b, '/api/v1/timelines/default/messages?live_only=1')).json.messages[0];
  assert.equal(stored.sender_name, devA.name);
  assert.equal(stored.sender_display_name, 'Ana');
  await screenshot(b, 'sender-names-peer.png');

  // Devices shows the shared name and the device name together.
  await b.locator('#device-button').click();
  const row = b.locator('#device-list .device-row', {hasText: 'Ana'});
  await row.waitFor();
  assert.equal(await row.locator('.device-display-name').innerText(), 'Ana');
  assert.equal(await row.locator('.device-connection-name').innerText(), devA.name);
  assert.equal(await b.locator('#device-list .device-display-name').count(), 1); // B has no shared name.
  assert.equal(await b.locator('#device-list .device-row').count(), 2);
  await screenshot(b, 'sender-names-devices.png');
  await b.locator('#timeline-button').click(); await b.locator('#composer').waitFor();

  // Renaming in Settings updates the server and this device's own run at once.
  await a.locator('#profile-button').click();
  await a.locator('#profile-name').fill('Ana Maria'); await a.locator('#profile-name').press('Tab');
  await waitName(b, devA.id, 'Ana Maria');
  await a.locator('#timeline-button').click();
  await waitRuns(a, rows => rows[0].label === 'Ana Maria');

  // Clearing it removes it from the server; runs fall back to the device name.
  await a.locator('#profile-button').click();
  await a.locator('#profile-name').fill(''); await a.locator('#profile-name').press('Tab');
  await waitName(b, devA.id, null);
  await a.locator('#timeline-button').click();
  await waitRuns(a, rows => rows[0].label === devA.name);
  await b.reload(); await b.locator('#composer').waitFor();
  await waitRuns(b, rows => rows.length === 2 && rows[0].label === devA.name);

  // A name again, then revoking A: B falls back to the device name and shows no error.
  await a.locator('#profile-button').click();
  await a.locator('#profile-name').fill('Ana'); await a.locator('#profile-name').press('Tab');
  await waitName(b, devA.id, 'Ana');
  await b.reload(); await b.locator('#composer').waitFor();
  await waitRuns(b, rows => rows.length === 2 && rows[0].label === 'Ana');
  assert.equal((await api(b, `/api/v1/devices/${devA.id}`, 'DELETE')).status, 204);
  await b.reload(); await b.locator('#composer').waitFor();
  seen = await waitRuns(b, rows => rows.length === 2 && rows[0].label === devA.name);
  assert.equal(await b.locator('#status, .error:visible').filter({hasText: /name|profile/i}).count(), 0);
  assert.deepEqual(errors, []);
});
