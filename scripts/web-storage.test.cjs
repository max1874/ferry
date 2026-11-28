// FERRY_BIN=/path/to/freshly-built/ferry node --test --test-concurrency=1 scripts/web-storage.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {mkdir} = require('node:fs/promises');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');

const endpoint = '/api/v1/server/storage', meter = '#storage-meter', box = '.server-popover';
const notice = 'Your data stays on this Ferry server.';
const sample = {available_bytes:300_000_000_000, total_bytes:1_000_000_000_000};
const details = '300 GB free of 1 TB';
const waitSample = page => page.locator(meter + '[data-known]').waitFor();
const closed = page => page.locator(box).waitFor({state:'hidden'});
async function capture(page, name) {
  const dir = process.env.FERRY_SCREENSHOTS;
  if (!dir) return;
  assert.ok(dir.endsWith('.noindex')); await mkdir(dir,{recursive:true});
  await page.screenshot({path:path.join(dir,`storage-${name}.png`), animations:'disabled'});
}
async function shows(page, storage, privacy) {
  const popup = page.locator(box); await popup.waitFor();
  const text = await popup.innerText(); assert.equal(text.includes(notice), privacy);
  if (storage) assert.ok(text.includes(storage));
  else assert.doesNotMatch(text, /storage|free of/i);
  const b = await popup.boundingBox(), screen = page.viewportSize();
  assert.ok(b.x >= 0 && b.y >= 0 && b.x + b.width <= screen.width && b.y + b.height <= screen.height);
}
async function fixture(t, touch, initial = sample) {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions:{hasTouch:touch, viewport:touch ? {width:320,height:690} : {width:1280,height:800}}});
  await peer.context().close(); await page.bringToFront(); page.setDefaultTimeout(7000);
  // First read is served by the packaged server on its real, isolated attachment volume.
  await waitSample(page); assert.match(await page.locator('#storage-summary').textContent(), / free of /);
  const token = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  const f = {reads:0, reply:{json:initial}};
  await page.route('**' + endpoint, route => {
    const req = route.request(); assert.equal(req.method(),'GET'); assert.ok(token && req.headers().authorization === `Bearer ${token}`);
    f.reads++; return route.fulfill(f.reply);
  });
  await page.addInitScript(() => {
    // Tick the app's real poll handler deterministically, without spending a minute per state.
    let now = 0;
    performance.now = () => now;
    const interval = window.setInterval;
    window.setInterval = (fn, ms, ...args) => {
      if (ms !== 1500) return interval(fn, ms, ...args);
      window.addEventListener('test-minute', () => { now += 60_000; fn(); }); return 0;
    };
    document.addEventListener('test-hidden', () => {
      Object.defineProperty(document,'hidden',{configurable:true, value:true}); document.dispatchEvent(new Event('visibilitychange'));
    });
    document.addEventListener('test-visible', () => { delete document.hidden; document.dispatchEvent(new Event('visibilitychange')); });
  });
  await page.reload(); await waitSample(page); assert.equal(f.reads,1);
  t.after(() => assert.deepEqual(errors,[])); return {page, state:f};
}
async function minute(page) {
  await Promise.all([page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/messages')),
    page.evaluate(() => dispatchEvent(new Event('test-minute')))]);
}
// With no notification enabled a hidden page polls nothing; a later round trip orders after any read it started.
async function hiddenMinute(page) {
  await page.evaluate(async () => { dispatchEvent(new Event('test-minute')); await fetch('/healthz'); });
}
async function checkGraphic(page, style) {
  // Inspect the painted geometry, not just a percentage echoed in text.
  const graphic = await page.locator(meter).evaluate((m, style) => {
    const width = el => el.getBoundingClientRect().width;
    if (style === 'ring') {
      const arc = m.querySelector('.storage-arc'), s = getComputedStyle(arc);
      return [width(arc) > 0 && arc.getAttribute('pathLength') === '100', parseFloat(s.strokeDasharray), s.stroke];
    }
    if (style === 'line') {
      const fill = m.querySelector('.storage-line i'); return [true, width(fill) * 100 / width(fill.parentElement), getComputedStyle(fill).backgroundColor];
    }
    const ticks = [...m.querySelector('.storage-segments').children];
    const parts = ticks.map(el => parseFloat(getComputedStyle(el,'::before').width) / width(el));
    return [parts.length === 9 && parts.slice(0,6).every(n => n > .99) && parts[6] > 0 && parts[6] < 1 && parts[7] === 0,
      parts.reduce((a,b) => a+b,0) * 100 / 9, getComputedStyle(ticks[0],'::before').backgroundColor];
  }, style);
  assert.ok(graphic[0]); assert.ok(Math.abs(graphic[1] - 70) < .15, `${style}: ${graphic[1]}% occupied`);
  assert.equal(graphic[2],'rgb(221, 170, 48)');
}

test('the default ring stays blue through 50 percent occupied', async t => {
  const total = 1_000_000_000_000;
  const {page, state} = await fixture(t, false, {available_bytes: 0.6 * total, total_bytes: total});
  const arc = page.locator(meter + ' .storage-arc');
  const painted = () => arc.evaluate(el => getComputedStyle(el).stroke);
  const button = page.getByRole('button', {name:'Server storage', exact:true});
  await closed(page); assert.equal(await painted(), 'rgb(33, 119, 222)');
  await capture(page, 'blue-40-rest');
  await button.hover(); await shows(page, '600 GB free of 1 TB', false);
  assert.match(await page.locator(box).innerText(), /40% used/); await capture(page, 'blue-40-detail');
  state.reply = {json:{available_bytes:total / 2,total_bytes:total}}; await minute(page);
  await page.locator('#storage-usage').filter({hasText:'50% used'}).waitFor();
  assert.equal(await painted(), 'rgb(33, 119, 222)');
});

test('sidebar storage: used graphics, separate details, compact ring, preference and disabled reads', async t => {
  const {page,state} = await fixture(t,false);
  const control = page.getByRole('button',{name:'Server storage', exact:true}), info = page.locator('#server-info');
  await closed(page); assert.doesNotMatch(await page.locator('.sidebar-server').innerText(), /storage|free of|% used/i);
  await capture(page,'desktop-ring');
  await control.hover(); await shows(page, details, false); await capture(page,'desktop-ring-hover');
  await page.keyboard.press('Escape'); await closed(page);
  await info.hover(); await shows(page, null, true); await info.focus(); await page.keyboard.press('Tab');
  assert.ok(await control.evaluate(b => b.matches(':focus-visible'))); await shows(page,details,false);
  await page.keyboard.press('Escape'); await closed(page);
  await page.locator('#settings-button').click();
  const enabled = page.getByLabel('Show storage indicator'), style = page.getByLabel('Indicator style');
  assert.ok(await enabled.isChecked()); assert.equal(await style.inputValue(),'ring');
  for (const value of ['ring','line','segments']) {
    if (value === 'segments') await page.locator('#theme').selectOption('dark');
    await style.selectOption(value); await checkGraphic(page,value);
    if (value !== 'ring') { await control.hover(); await shows(page,details,false); await capture(page,`desktop-${value}`); }
    await page.locator('#sidebar-toggle').click(); await checkGraphic(page,value);
    await (value === 'ring' ? info : control).click(); await shows(page,details,value === 'ring');
    assert.match(await page.locator(box).innerText(),/70% used/);
    await page.locator('#settings-title').click(); await closed(page);
    await page.locator('#sidebar-toggle').click();
  }
  assert.equal(state.reads,1,'restyling and disclosure must reuse the sample');
  await enabled.uncheck(); assert.ok(await style.isDisabled()); assert.equal(await style.inputValue(),'segments');
  assert.ok(await control.isHidden()); await capture(page,'appearance-disabled'); await minute(page); assert.equal(state.reads,1);
  await page.reload(); await page.locator('#composer').waitFor(); await minute(page); assert.equal(state.reads,1,'disabled before app startup');
  await page.locator('#settings-button').click(); assert.ok(!await enabled.isChecked()); assert.equal(await style.inputValue(),'segments');
  state.reply = {status:404}; await enabled.check(); await control.click(); await shows(page,'Storage unavailable',false);
  state.reply = {json:sample}; await minute(page); await waitSample(page); await shows(page,details,false);
  state.reply = {json:{available_bytes:8,total_bytes:4}}; await minute(page); await page.locator(meter+'[data-known]').waitFor({state:'detached'});
  await shows(page,'Storage unavailable',false); assert.doesNotMatch(await page.locator(box).innerText(),/%|free of/);
});

test('hidden page, local gate and unjoined password screen never read capacity', async t => {
  const {page,state} = await fixture(t,false);
  await page.locator('#welcome-guide').waitFor();
  await page.evaluate(() => document.dispatchEvent(new Event('test-hidden')));
  await hiddenMinute(page); assert.equal(state.reads,1); assert.ok(!await page.locator(meter).evaluate(el => el.hasAttribute('data-known')));
  await page.evaluate(() => document.dispatchEvent(new Event('test-visible'))); await waitSample(page); assert.equal(state.reads,2);
  await page.locator('#settings-button').click();
  await page.locator('#settings-password').fill('fixture-join'); await page.locator('#save-access').click(); await page.locator('#remove-access').waitFor();
  await page.locator('#lock-new').fill('fixture-lock'); await page.locator('#lock-save').click(); await page.locator('#lock-disable').waitFor();
  await page.evaluate(() => localStorage.removeItem('ferry_device_token'));
  await page.reload(); await page.locator('#local-gate').waitFor(); assert.equal(state.reads,2);
  await page.locator('#unlock-password').fill('fixture-lock'); await page.locator('#unlock-form button').click();
  await page.locator('#access-password').waitFor(); await page.evaluate(() => dispatchEvent(new Event('test-minute')));
  assert.ok(await page.locator('#sidebar').isHidden()); assert.equal(state.reads,2);
});

test('320px touch: compact server icon and expanded indicator open on tap and dismiss outside', async t => {
  const {page} = await fixture(t,true);
  const info = page.locator('#server-info'), toggle = page.locator('#sidebar-toggle');
  assert.equal(await toggle.getAttribute('aria-expanded'),'false');
  await info.tap(); await shows(page,details,true); await capture(page,'compact-touch');
  await page.locator('#timeline-button').tap(); await closed(page);
  await toggle.tap(); await page.locator(meter).tap(); await shows(page,details,false); await capture(page,'drawer-touch');
  await page.keyboard.press('Escape'); await closed(page); assert.equal(await toggle.getAttribute('aria-expanded'),'true');
  await info.tap(); await shows(page,null,true); await info.tap(); await closed(page);
  await page.locator('#settings-button').tap();
  for (const value of ['segments','line']) {
    await page.getByLabel('Indicator style').selectOption(value); await page.locator(meter).tap(); await shows(page,details,false);
    await info.tap(); await shows(page,null,true); await page.keyboard.press('Escape'); await closed(page);
  }
});
