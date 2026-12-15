// Real packaged server + browser. Fixed UTC fixtures exercise display, not storage rewrites.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {mkdir} = require('node:fs/promises');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');

const instants = ['2026-01-01T00:30:00Z', '2026-03-08T06:59:00Z', '2026-03-08T07:00:00Z'];
const messages = ['Midnight planning', 'Before the daylight-saving change', 'After the daylight-saving change'];
function seedStore(dir) {
  execFileSync('python3', ['-c', `import sqlite3,sys,json
db=sqlite3.connect(sys.argv[1])
for i,(stamp,text) in enumerate(json.loads(sys.argv[2])):
 db.execute("INSERT INTO messages(id,kind,sender_name,sender_kind,text_body,created_at,timeline_id) VALUES(?, 'text', 'iPhone fixture', 'iphone', ?, ?, 'default')", (format(i+1,'032x'),text,stamp))
db.commit()
`, path.join(dir, 'ferry.db'), JSON.stringify(instants.map((stamp,i) => [stamp,messages[i]]))]);
}
async function fixture(t, timezoneId = 'America/Sao_Paulo') {
  return startFixture(t, null, null, {seedStore, contextOptions:{locale:'en-GB', ...(timezoneId ? {timezoneId} : {})}});
}
async function settings(page) {
  await page.locator('#settings-button').click();
  await page.locator('#custom-time-zone:enabled').waitFor();
}
const row = (page, index) => page.locator('#messages article[data-message-id="' + String(index+1).padStart(32, '0') + '"]');
async function capture(page, name) {
  if (!process.env.FERRY_SCREENSHOTS) return;
  await mkdir(process.env.FERRY_SCREENSHOTS, {recursive:true});
  await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, name)});
}

test('default uses the OS zone, overrides stay on each browser and UTC transport is unchanged', async t => {
  const {page, peer, errors} = await fixture(t);
  const requests = [];
  page.on('request', request => { if (request.url().endsWith('/settings/time-zone')) requests.push(request.method()); });
  await page.reload(); await page.locator('#composer').waitFor();
  await row(page, 0).waitFor();
  assert.equal(await row(page, 0).locator('time').innerText(), '21:30', 'upgrading retains the OS display zone');
  await settings(page);
  assert.equal(await page.locator('.settings-group[aria-labelledby="settings-personal"] #time-display-settings').count(), 1);
  assert.equal(await page.locator('#default-time-zone, #time-zone-save').count(), 0);
  assert.ok(!await page.locator('#custom-time-zone').isChecked());
  assert.ok(await page.locator('#device-time-zone-field').isHidden());
  assert.match(await page.locator('#time-zone-effective').innerText(), /Following the device time zone: America\/Sao_Paulo/);
  await page.locator('#custom-time-zone').check();
  await page.locator('#device-time-zone').selectOption('America/New_York');
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '19:30');
  assert.match(await row(page, 0).locator('time').getAttribute('title'), /31\/12\/2025/);
  assert.equal(await row(page, 1).locator('time').innerText(), '01:59');
  assert.equal(await row(page, 2).locator('time').innerText(), '03:00');
  assert.equal(await row(page, 0).locator('time').getAttribute('datetime'), instants[0]);
  await settings(peer);
  assert.ok(!await peer.locator('#custom-time-zone').isChecked());
  await peer.locator('#custom-time-zone').check();
  await peer.locator('#device-time-zone').selectOption('Asia/Tokyo');
  await peer.locator('#timeline-button').click();
  assert.equal(await row(peer, 0).locator('time').innerText(), '09:30');
  assert.equal(await row(page, 0).locator('time').innerText(), '19:30');
  const wire = await page.evaluate(async () => {
    const response = await fetch('/api/v1/messages?after=0', {headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')}});
    return (await response.json()).messages.slice(0, 3).map(message => message.created_at);
  });
  assert.deepEqual(wire, instants);
  assert.deepEqual(requests, [], 'time display never reads or writes a server setting');
  assert.deepEqual(errors, []);
});

test('same-origin tabs repaint metadata while preserving the editor, draft, focus and selection', async t => {
  const {page, errors} = await fixture(t);
  const tab = await page.context().newPage();
  await tab.goto(page.url()); await tab.locator('#composer').waitFor();
  await settings(tab); await tab.locator('#custom-time-zone').check();
  await page.bringToFront();
  const input = page.locator('#text');
  await input.fill('Keep this unsent draft and selection.');
  await input.focus(); await input.evaluate(el => el.setSelectionRange(5, 9));
  const editor = await input.elementHandle(), article = await row(page, 0).elementHandle();
  await tab.locator('#device-time-zone').selectOption('Asia/Tokyo');
  await page.waitForFunction(() => document.querySelector('#messages article time').textContent === '09:30');
  assert.equal(await input.inputValue(), 'Keep this unsent draft and selection.');
  assert.equal(await editor.evaluate(el => el === document.activeElement && el.selectionStart === 5 && el.selectionEnd === 9), true);
  assert.equal(await article.evaluate(el => el === document.querySelector('#messages article')), true);
  await settings(page);
  assert.ok(await page.locator('#custom-time-zone').isChecked());
  assert.equal(await page.locator('#device-time-zone').inputValue(), 'Asia/Tokyo');
  await tab.locator('#custom-time-zone').uncheck();
  await page.waitForFunction(() => !document.querySelector('#custom-time-zone').checked);
  assert.ok(await page.locator('#device-time-zone-field').isHidden());
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '21:30');
  assert.deepEqual(errors, []);
});

test('local override persists and disabling it immediately restores the OS zone', async t => {
  const {page, errors} = await fixture(t);
  await settings(page); await page.locator('#custom-time-zone').check();
  await page.locator('#device-time-zone').selectOption('Pacific/Chatham');
  await page.reload(); await page.locator('#composer').waitFor(); await settings(page);
  assert.ok(await page.locator('#custom-time-zone').isChecked());
  assert.equal(await page.locator('#device-time-zone').inputValue(), 'Pacific/Chatham');
  await page.locator('#custom-time-zone').uncheck();
  assert.ok(await page.locator('#device-time-zone-field').isHidden());
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '21:30');
  await settings(page); await page.locator('#custom-time-zone').check();
  assert.equal(await page.locator('#device-time-zone').inputValue(), 'Pacific/Chatham', 'disabling preserves the prior custom choice');
  assert.deepEqual(errors, []);
});

test('time display remains usable without a server time-zone capability or network connection', async t => {
  const {page, errors} = await fixture(t);
  const requests = [];
  page.on('request', request => { if (request.url().endsWith('/settings/time-zone')) requests.push(request.method()); });
  await settings(page);
  await page.context().setOffline(true);
  try {
    await page.locator('#custom-time-zone').check();
    await page.locator('#device-time-zone').selectOption('Asia/Tokyo');
    await page.locator('#timeline-button').click();
    assert.equal(await row(page, 0).locator('time').innerText(), '09:30');
  } finally { await page.context().setOffline(false); }
  assert.deepEqual(requests, []);
  assert.deepEqual(errors, []);
});

test('time display uses the existing responsive controls in both themes', async t => {
  const {page, errors} = await fixture(t);
  await settings(page);
  for (const theme of ['light', 'dark']) {
    await page.locator('#theme').selectOption(theme);
    for (const [width,height,name] of [[1280,900,'desktop'],[390,844,'mobile'],[320,760,'small']]) {
      await page.setViewportSize({width,height});
      await page.locator('#custom-time-zone').uncheck();
      await page.locator('#time-display-settings').evaluate(element => element.scrollIntoView({block:'start', behavior:'instant'}));
      await capture(page, theme + '-' + name + '-system-default.png');
      await page.locator('#custom-time-zone').check();
      await page.locator('#device-time-zone').selectOption('America/Sao_Paulo');
      await page.locator('#time-display-settings').evaluate(element => element.scrollIntoView({block:'start', behavior:'instant'}));
      const size = await page.locator('#device-time-zone').boundingBox();
      assert.ok(size.width > 80 && size.x >= 0 && size.x + size.width <= width, JSON.stringify(size));
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
      await capture(page, theme + '-' + name + '-device-override.png');
    }
  }
  assert.deepEqual(errors, []);
});

test('following the OS refreshes on return and first enabling captures the current OS choice', async t => {
  // This session owns the emulation; a separate context override would conflict.
  const {page, errors} = await fixture(t, null);
  const session = await page.context().newCDPSession(page);
  try {
    await session.send('Emulation.setTimezoneOverride', {timezoneId:'Asia/Tokyo'});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    assert.equal(await row(page, 0).locator('time').innerText(), '09:30');
    await settings(page);
    assert.match(await page.locator('#time-zone-effective').innerText(), /Following the device time zone: Asia\/Tokyo/);
    await page.locator('#custom-time-zone').check();
    assert.equal(await page.locator('#device-time-zone').inputValue(), 'Asia/Tokyo');
    await session.send('Emulation.setTimezoneOverride', {timezoneId:''});
    await session.send('Emulation.setTimezoneOverride', {timezoneId:'America/Sao_Paulo'});
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    assert.equal(await page.locator('#device-time-zone').inputValue(), 'Asia/Tokyo');
    await page.locator('#timeline-button').click();
    assert.equal(await row(page, 0).locator('time').innerText(), '09:30');
    await settings(page); await page.locator('#custom-time-zone').uncheck();
    await page.locator('#timeline-button').click();
    assert.equal(await row(page, 0).locator('time').innerText(), '21:30');
  } finally { await session.detach(); }
  assert.deepEqual(errors, []);
});

test('enabling a custom OS zone freezes that IANA choice across a relaunch in another OS zone', async t => {
  const {page, fixtureContext, errors} = await fixture(t);
  await settings(page); await page.locator('#custom-time-zone').check();
  assert.equal(await page.locator('#device-time-zone').inputValue(), 'America/Sao_Paulo');
  const saved = await page.context().storageState();
  assert.equal(saved.origins[0].localStorage.find(item => item.name === 'ferry.web.v1.device-time-zone').value, '"America/Sao_Paulo"');
  const context = await fixtureContext({newContext:options => page.context().browser().newContext({...options, timezoneId:'Asia/Tokyo', storageState:saved})});
  const changedOS = await context.newPage();
  await changedOS.goto(page.url()); await changedOS.locator('#composer').waitFor();
  await settings(changedOS);
  assert.ok(await changedOS.locator('#custom-time-zone').isChecked());
  assert.equal(await changedOS.locator('#device-time-zone').inputValue(), 'America/Sao_Paulo');
  await changedOS.locator('#timeline-button').click();
  assert.equal(await row(changedOS, 0).locator('time').innerText(), '21:30');
  await settings(changedOS); await changedOS.locator('#custom-time-zone').uncheck();
  await changedOS.locator('#timeline-button').click();
  assert.equal(await row(changedOS, 0).locator('time').innerText(), '09:30');
  await context.close(); assert.deepEqual(errors, []);
});

test('saved aliases stay selected and unsupported choices are retained with an explicit OS fallback', async t => {
  const {page, errors} = await fixture(t);
  for (const zone of ['US/Eastern', 'Unknown/Region']) {
    await page.evaluate(zone => {
      localStorage.setItem('ferry.web.v1.custom-time-zone', 'true');
      localStorage.setItem('ferry.web.v1.device-time-zone', JSON.stringify(zone));
    }, zone);
    await page.reload(); await page.locator('#composer').waitFor(); await settings(page);
    assert.ok(await page.locator('#custom-time-zone').isChecked());
    assert.equal(await page.locator('#device-time-zone').inputValue(), zone);
    if (zone === 'Unknown/Region') assert.match(await page.locator('#time-zone-effective').innerText(), /not supported.*device time zone: America\/Sao_Paulo/);
    await page.locator('#timeline-button').click();
    assert.equal(await row(page, 0).locator('time').innerText(), zone === 'US/Eastern' ? '19:30' : '21:30');
    assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.device-time-zone')), JSON.stringify(zone));
  }
  assert.deepEqual(errors, []);
});
