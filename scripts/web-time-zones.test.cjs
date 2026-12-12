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
async function fixture(t) {
  return startFixture(t, null, null, {seedStore, contextOptions:{locale:'en-GB', timezoneId:'America/Sao_Paulo'}});
}
async function api(page, method = 'GET', body) {
  return page.evaluate(async ({method,body}) => {
    const response = await fetch('/api/v1/settings/time-zone', {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'), 'Content-Type':'application/json'},
      ...(body ? {body:JSON.stringify(body)} : {})});
    return {status:response.status, body:await response.json()};
  }, {method,body});
}
async function settings(page) {
  await page.locator('#settings-button').click();
  await page.locator('#default-time-zone:enabled').waitFor();
}
async function save(page, zone) {
  await page.locator('#default-time-zone').selectOption(zone);
  await page.locator('#time-zone-save').click();
  await page.locator('#time-zone-status').filter({hasText:'Default timezone saved.'}).waitFor();
}
const row = (page, index) => page.locator('#messages article[data-message-id="' + String(index+1).padStart(32, '0') + '"]');
async function capture(page, name) {
  if (!process.env.FERRY_SCREENSHOTS) return;
  await mkdir(process.env.FERRY_SCREENSHOTS, {recursive:true});
  await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, name)});
}

test('default and local scopes, live propagation and UTC transport keep drafts/focus intact', async t => {
  const {page, peer, errors} = await fixture(t);
  await row(page, 0).waitFor();
  assert.equal(await row(page, 0).locator('time').innerText(), '00:30', 'server UTC overrides the OS timezone by default');
  const writes = [];
  page.on('request', r => { if (r.method() === 'PUT' && r.url().endsWith('/settings/time-zone')) writes.push(r.postDataJSON()); });
  await settings(page);
  assert.equal(await page.locator('.settings-group[aria-labelledby="settings-personal"] #time-display-settings').count(), 1);
  assert.ok(await page.locator('#device-time-zone-field').isHidden());
  await page.locator('#custom-time-zone').check();
  await page.locator('#device-time-zone').selectOption('America/New_York');
  assert.equal(writes.length, 0);
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '19:30');
  assert.match(await row(page, 0).locator('time').getAttribute('title'), /31\/12\/2025/);
  assert.equal(await row(page, 1).locator('time').innerText(), '01:59');
  assert.equal(await row(page, 2).locator('time').innerText(), '03:00');
  assert.equal(await row(page, 0).locator('time').getAttribute('datetime'), instants[0]);
  await settings(peer); await save(peer, 'Asia/Tokyo');
  await page.waitForFunction(() => document.querySelector('#time-zone-current').textContent.includes('Asia/Tokyo'), null, {timeout:20000});
  assert.equal(await row(page, 0).locator('time').innerText(), '19:30', 'local override stays local');
  await settings(page); await page.locator('#custom-time-zone').uncheck();
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '09:30');
  const input = page.locator('#text');
  await input.fill('Keep this unsent draft and selection.');
  await input.focus(); await input.evaluate(el => el.setSelectionRange(5, 9));
  const element = await input.elementHandle();
  await save(peer, 'UTC');
  await page.waitForFunction(() => document.querySelector('#time-zone-current').textContent.includes('UTC'), null, {timeout:20000});
  assert.equal(await input.inputValue(), 'Keep this unsent draft and selection.');
  assert.equal(await element.evaluate(el => el === document.activeElement && el.selectionStart === 5 && el.selectionEnd === 9), true);
  assert.equal(await row(page, 0).locator('time').innerText(), '00:30');
  const wire = await page.evaluate(async () => {
    const r = await fetch('/api/v1/messages?after=0', {headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token')}});
    return (await r.json()).messages.slice(0, 3).map(message => message.created_at);
  });
  assert.deepEqual(wire, instants);
  assert.deepEqual(errors, []);
});

test('a remote change leaves the open Settings draft and expected snapshot intact', async t => {
  const {page, peer, errors} = await fixture(t);
  await settings(page); await settings(peer);
  await page.locator('#default-time-zone').selectOption('America/Sao_Paulo');
  await save(peer, 'Asia/Tokyo');
  await page.locator('#time-zone-current').filter({hasText:'Asia/Tokyo'}).waitFor({timeout:20000});
  assert.equal(await page.locator('#default-time-zone').inputValue(), 'America/Sao_Paulo');
  const put = page.waitForRequest(r => r.method() === 'PUT' && r.url().endsWith('/settings/time-zone'));
  await page.locator('#time-zone-save').click();
  assert.deepEqual((await put).postDataJSON(), {time_zone:'America/Sao_Paulo', expected_time_zone:'UTC'});
  await page.locator('#time-zone-status').filter({hasText:'changed on another device'}).waitFor();
  assert.ok(await page.locator('#time-zone-save').isDisabled());
  assert.equal((await api(page)).body.time_zone, 'Asia/Tokyo');
  await page.locator('#time-zone-retry').click(); await page.locator('#default-time-zone:enabled').waitFor();
  assert.equal(await page.locator('#default-time-zone').inputValue(), 'Asia/Tokyo');
  await save(page, 'America/Sao_Paulo');
  assert.deepEqual(errors, []);
});

test('local override persists in this browser and disabling it follows the latest server default', async t => {
  const {page, peer, errors} = await fixture(t);
  await settings(page); await page.locator('#custom-time-zone').check();
  await page.locator('#device-time-zone').selectOption('Pacific/Chatham');
  await page.reload(); await page.locator('#composer').waitFor(); await settings(page);
  assert.ok(await page.locator('#custom-time-zone').isChecked());
  assert.equal(await page.locator('#device-time-zone').inputValue(), 'Pacific/Chatham');
  await settings(peer); assert.ok(!await peer.locator('#custom-time-zone').isChecked());
  await save(peer, 'America/Sao_Paulo');
  await page.locator('#time-zone-current').filter({hasText:'America/Sao_Paulo'}).waitFor({timeout:20000});
  await page.locator('#custom-time-zone').uncheck();
  assert.ok(await page.locator('#device-time-zone-field').isHidden());
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '21:30');
  assert.deepEqual(errors, []);
});

test('older and unavailable servers explain the fallback while local display remains usable', async t => {
  const {page, errors} = await fixture(t);
  await page.route('**/api/v1/session', async route => {
    const response = await route.fetch(), body = await response.json(); delete body.time_zone;
    await route.fulfill({response, json:body});
  });
  await page.route('**/api/v1/settings/time-zone', route => route.fulfill({status:404, json:{error:{code:'not_found'}}}));
  await page.reload(); await page.locator('#composer').waitFor();
  await page.locator('#settings-button').click();
  await page.locator('#time-zone-status').filter({hasText:'Update the Ferry server'}).waitFor();
  assert.ok(await page.locator('#default-time-zone').isDisabled());
  await page.locator('#custom-time-zone').check();
  await page.locator('#device-time-zone').selectOption('Asia/Tokyo');
  await page.locator('#timeline-button').click();
  assert.equal(await row(page, 0).locator('time').innerText(), '09:30');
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
      await page.locator('#time-display-settings').scrollIntoViewIfNeeded();
      await capture(page, theme + '-' + name + '-server-default.png');
      await page.locator('#custom-time-zone').check();
      await page.locator('#device-time-zone').selectOption('America/Sao_Paulo');
      await page.locator('#time-display-settings').scrollIntoViewIfNeeded();
      const size = await page.locator('#device-time-zone').boundingBox();
      assert.ok(size.width > 80 && size.x >= 0 && size.x + size.width <= width, JSON.stringify(size));
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
      await capture(page, theme + '-' + name + '-device-override.png');
    }
  }
  assert.deepEqual(errors, []);
});

test('enabling a custom OS zone freezes that IANA choice across an OS timezone change', async t => {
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
  await context.close(); assert.deepEqual(errors, []);
});

test('supported persisted aliases stay selected and unknown IANA choices retain an explicit UTC fallback', async t => {
  const {page, errors} = await fixture(t);
  for (const zone of ['US/Eastern', 'Unknown/Region']) {
    await page.evaluate(zone => {
      localStorage.setItem('ferry.web.v1.custom-time-zone', 'true');
      localStorage.setItem('ferry.web.v1.device-time-zone', JSON.stringify(zone));
    }, zone);
    await page.reload(); await page.locator('#composer').waitFor(); await settings(page);
    assert.ok(await page.locator('#custom-time-zone').isChecked());
    assert.equal(await page.locator('#device-time-zone').inputValue(), zone);
    if (zone === 'Unknown/Region') assert.match(await page.locator('#time-zone-effective').innerText(), /not supported.*UTC/);
    await page.locator('#timeline-button').click();
    assert.equal(await row(page, 0).locator('time').innerText(), zone === 'US/Eastern' ? '19:30' : '00:30');
  }
  assert.deepEqual(errors, []);
});
