// Real browser, disposable same-origin storage and controlled API responses only.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const origin = 'http://localhost';
const photoKey = 'ferry.web.v1.profile-photo';

async function fixture(t, width) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const errors = [], calls = [];
  let shared = false;
  function respond(route) {
    const req = route.request(), url = new URL(req.url());
    const op = `${req.method()} ${url.pathname}`;
    if (url.origin === origin) {
      if (!url.pathname.startsWith('/api/')) return route.fulfill({path:path.join(__dirname, 'assets', url.pathname === '/' ? 'index.html' : url.pathname)});
      calls.push(op);
      const json = body => route.fulfill({json:body});
      if (op === 'GET /api/v1/access') return json({password_required:shared});
      if (op === 'POST /api/v1/access/join' || op === 'GET /api/v1/session') return json({token:'fixture-token', device:{id:'me', name:'Joined browser'}});
      if (op === 'GET /api/v1/messages') {
        const m = {id:'1'.padStart(32,'0'), sequence:1, kind:'text', text:'Profile fixture', sender_name:'Joined browser', created_at:'2026-11-01T12:00:00Z'};
        return json({messages:url.searchParams.get('after') === '0' ? [m] : [], next_cursor:1, next_edit_cursor:0});
      }
      if (op === 'PUT /api/v1/settings/access') shared = Boolean(req.postDataJSON().password);
      if (url.pathname === '/api/v1/settings/access') return json({password_required:shared});
    }
    errors.push(op); return route.abort();
  }
  async function openBrowserProfile() {
    const ctx = await browser.newContext({viewport:{width, height:800}, hasTouch:width === 320, colorScheme:width === 320 ? 'dark' : 'light'});
    ctx.on('page', p => p.on('pageerror', error => errors.push(error.message)));
    await ctx.route('**/*', respond);
    const p = await ctx.newPage(); await p.goto(origin); await p.locator('#messages article').waitFor();
    return p;
  }
  t.after(() => assert.deepEqual(errors, []));
  return {page:await openBrowserProfile(), openBrowserProfile, calls};
}

const profileButton = (p, name = 'Ferry') => p.getByRole('button', {name:`${name} — Open local profile settings`, exact:true});
const seen = (page, id, text) => page.locator(`#${id}`).filter({hasText:text}).waitFor();
async function inViewport(locator) {
  assert.ok(await locator.evaluate(e => { const r = e.getBoundingClientRect(); return r.width > 0 && r.top >= 0 && r.bottom <= innerHeight; }));
}
async function screenshot(page, name) {
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, `${name}.png`)});
}

for (const width of [320, 1280]) test(`${width}px: profile shortcut focuses Local profile without restarting Authentication`, async t => {
  const {page, calls} = await fixture(t, width);
  const shortcut = profileButton(page), heading = page.getByRole('heading', {name:'Local profile', exact:true});
  const timeline = page.locator('#timeline-button'), rail = await page.locator('#sidebar').boundingBox();
  const hit = await shortcut.boundingBox(), photo = await page.locator('#sidebar-photo').boundingBox();
  if (width === 320) assert.equal(rail.width, 56);
  assert.ok(hit.width >= 44 && hit.height >= 44 && hit.x >= 0 && hit.x + hit.width <= rail.width);
  assert.deepEqual([photo.width, photo.height], [40, 40]);
  assert.equal(await shortcut.getAttribute('title'), 'Ferry — Open local profile settings');
  await page.locator('#select-messages').click(); await page.getByRole('checkbox').check();
  const positions = () => Promise.all(['#messages', '#recall-toolbar', '.recall-choice'].map(s => page.locator(s).boundingBox()));
  const before = await positions();
  await timeline.focus(); await page.keyboard.press('Shift+Tab');
  assert.ok(await shortcut.evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Enter'); await inViewport(heading); assert.ok(await heading.evaluate(e => e.matches(':focus')));
  await page.keyboard.press('Tab'); assert.ok(await page.locator('#profile-name').evaluate(e => e.matches(':focus')));
  await seen(page, 'access-settings-status', 'No password');
  const auth = page.getByRole('region', {name:'Authentication', exact:true});
  await auth.getByRole('heading', {name:'Authentication', level:2}).waitFor();
  assert.equal(await auth.locator('form').count(), 2);
  for (const title of ['Local app lock', 'Shared access password']) {
    const form = auth.getByRole('form', {name:title, exact:true});
    await form.getByRole('heading', {name:title, level:3}).waitFor();
    assert.equal(await form.locator('input').count(), 1);
    const input = form.locator('input[type=password]');
    assert.ok(await input.isEditable()); assert.equal(await input.inputValue(), '');
    assert.ok(await form.evaluate(e => !e.parentElement.closest('form') && e.querySelector('input').form === e));
  }
  const field = page.locator('#lock-new'), shared = page.locator('#settings-password');
  await field.fill('fixture-local'); await page.locator('#lock-save').click(); await seen(page, 'lock-status', 'saved');
  await field.fill('fixture-replacement'); await page.locator('#lock-save').click();
  const proof = page.getByLabel('Current local password', {exact:true}); await proof.fill('fixture-local');
  await shared.fill('fixture-shared');
  await page.evaluate(() => scrollTo(0, document.body.scrollHeight));
  assert.ok((await heading.boundingBox()).y < 0);
  const policyReads = () => calls.filter(s => s === 'GET /api/v1/settings/access').length;
  assert.equal(policyReads(), 1);
  await shortcut.press('Space'); await inViewport(heading); assert.ok(await heading.evaluate(e => e.matches(':focus')));
  assert.equal(await proof.inputValue(), 'fixture-local'); assert.equal(await shared.inputValue(), 'fixture-shared');
  assert.equal(policyReads(), 1);
  await page.locator('#lock-save').click(); await seen(page, 'lock-status', 'saved');
  assert.equal(await shared.inputValue(), 'fixture-shared'); await page.locator('#save-access').click();
  await page.locator('#remove-access').waitFor();
  for (const input of [field, shared]) assert.equal(await input.getAttribute('placeholder'), '********');
  await auth.scrollIntoViewIfNeeded(); await screenshot(page, `authentication-${width}`);
  page.once('dialog', dialog => dialog.dismiss()); await page.locator('#remove-access').click();
  assert.equal(await shared.getAttribute('placeholder'), '********');
  page.once('dialog', dialog => dialog.accept()); await page.locator('#remove-access').click();
  await seen(page, 'access-settings-status', 'No password'); assert.equal(await field.getAttribute('placeholder'), '********');
  await timeline.click(); assert.ok(await page.getByRole('checkbox').isChecked()); assert.deepEqual(await positions(), before);
  await page.locator('#favorites-button').click();
  for (let i = 0; i < 3; i++) await page.keyboard.press('Shift+Tab');
  assert.ok(await shortcut.evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Enter'); await inViewport(heading); await seen(page, 'access-settings-status', 'No password');
  assert.equal(policyReads(), 2);
  await page.reload(); await page.locator('#local-gate').waitFor(); assert.equal(await shortcut.count(), 0);
  const locked = calls.length;
  await page.locator('#profile-button').evaluate(e => e.click()); assert.equal(await heading.count(), 0); assert.equal(calls.length, locked);
});

test('saved photo expands locally by touch and keyboard, returns focus, and cannot outlive the local gate', async t => {
  const {page} = await fixture(t, 320);
  const source = await page.evaluate(key => {
    const c = document.createElement('canvas'); c.width = c.height = 128;
    c.getContext('2d').fillRect(0, 0, 128, 128);
    const value = c.toDataURL(); localStorage.setItem(key, JSON.stringify(value)); return value;
  }, photoKey);
  await page.reload(); await profileButton(page).click(); await seen(page, 'access-settings-status', 'No password');
  await page.locator('#lock-new').fill('fixture-opening'); await page.locator('#lock-save').click(); await seen(page, 'lock-status', 'saved');
  const expand = page.getByRole('button', {name:'Expand local profile photo'});
  const viewer = page.getByRole('dialog', {name:'Local profile photo'});
  const requests = [];
  page.on('request', r => { if (new URL(r.url()).pathname !== '/api/v1/messages') requests.push(r.url()); });
  await profileButton(page).click(); await page.keyboard.press('Tab'); assert.ok(await expand.evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Enter');
  const photo = viewer.getByRole('img', {name:'Local profile photo'}), close = viewer.getByRole('button', {name:'Close'});
  await photo.waitFor(); assert.equal(await photo.getAttribute('src'), source);
  assert.ok(await photo.evaluate(i => i.complete && i.naturalWidth === 128 && i.clientWidth > 96 && i.clientWidth <= innerWidth));
  assert.ok(await close.evaluate(e => e.matches(':focus')));
  await page.keyboard.press('Escape'); await viewer.waitFor({state:'detached'}); assert.ok(await expand.evaluate(e => e.matches(':focus')));
  await expand.tap(); await close.tap(); await viewer.waitFor({state:'detached'}); assert.ok(await expand.evaluate(e => e.matches(':focus')));
  await expand.press('Space'); await photo.click(); await viewer.waitFor({state:'detached'}); assert.ok(await expand.evaluate(e => e.matches(':focus')));
  await expand.tap(); await viewer.waitFor();
  await page.evaluate(() => {
    dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})); dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true}));
  });
  await page.locator('#local-gate').waitFor();
  await page.locator('#expand-profile-photo').evaluate(e => e.click()); assert.equal(await page.locator('.viewer').count(),0);
  assert.ok(await page.locator('#unlock-password').evaluate(e => e.matches(':focus')));
  assert.deepEqual(requests, []);
});

test('actual local raster is cropped once, shared only between same-origin tabs, and removable', async t => {
  const {page, openBrowserProfile, calls} = await fixture(t, 320);
  const sibling = await page.context().newPage(); await sibling.goto(origin); await profileButton(sibling).click();
  await seen(sibling, 'access-settings-status', 'No password');
  await profileButton(page).click(); await seen(page, 'access-settings-status', 'No password');
  const before = calls.filter(c => c !== 'GET /api/v1/messages');
  const data = await page.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 192; c.height = 64;
    const g = c.getContext('2d');
    for (const [i, color] of ['#ff0000', '#00bbaa', '#0000ff'].entries()) { g.fillStyle = color; g.fillRect(64*i, 0, 64, 64); }
    return c.toDataURL().split(',')[1];
  });
  const upload = page.locator('#profile-photo');
  const choose = page.getByRole('button', {name:'Choose photo', exact:true});
  await page.locator('#profile-name').focus(); await page.keyboard.press('Tab');
  assert.ok(await choose.evaluate(e => e.matches(':focus-visible')));
  assert.equal(await page.locator(`#${await choose.getAttribute('aria-describedby')}`).innerText(), 'PNG or JPEG, up to 2 MiB.');
  assert.equal(await upload.isVisible(), false); // Do not expose a clipped native filename beside the trigger.
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'), page.keyboard.press('Enter')]);
  assert.equal(await chooser.element().getAttribute('id'), 'profile-photo');
  await chooser.setFiles({name:'synthetic.png', mimeType:'image/png', buffer:Buffer.from(data,'base64')});
  const alias = 'Harbor'.repeat(10);
  await page.locator('#profile-name').fill(alias); await page.locator('#profile-name').press('Tab');
  async function checkPhoto(p) {
    await profileButton(p, alias).waitFor();
    assert.equal(await profileButton(p, alias).getAttribute('title'), `${alias} — Open local profile settings`);
    for (const id of ['sidebar-photo', 'profile-preview']) {
      const img = p.locator(`#${id}`);
      await p.waitForFunction(id => document.getElementById(id).naturalWidth === 128, id);
      assert.ok(await img.evaluate((img,key) => img.currentSrc === JSON.parse(localStorage.getItem(key)) && img.naturalHeight === 128, photoKey));
      const samples = await img.evaluate(img => {
        const c = document.createElement('canvas'); c.width = c.height = 128;
        const g = c.getContext('2d'); g.drawImage(img, 0, 0);
        return [4, 64, 124].map(x => Array.from(g.getImageData(x, 64, 1, 1).data));
      });
      assert.deepEqual(samples, Array(3).fill([0,187,170,255]));
    }
    assert.equal(await p.getByRole('img', {name:'Local profile photo', exact:true}).count(), 1);
    const box = await p.locator('#profile-preview').boundingBox(); assert.deepEqual([box.width,box.height], [96,96]);
  }
  await checkPhoto(page); await checkPhoto(sibling);
  await upload.setInputFiles({name:'invalid.png', mimeType:'image/png', buffer:Buffer.from('not a photo')});
  await seen(page, 'preferences-status', 'Photo not saved'); await checkPhoto(page);
  assert.deepEqual(calls.filter(c => c !== 'GET /api/v1/messages'), before);
  await page.reload(); await profileButton(page, alias).click(); await checkPhoto(page);
  for (const width of [320,1280]) {
    await page.setViewportSize({width, height:800}); await page.emulateMedia({colorScheme:width === 320 ? 'dark' : 'light'});
    const panel = await page.locator('#local-profile').boundingBox();
    for (const el of await page.locator('#local-profile :is(input, img, button):visible').all()) {
      const box = await el.boundingBox(); assert.ok(box.x > panel.x && box.x + box.width < panel.x + panel.width);
    }
    await screenshot(page, `profile-${width}`);
  }
  assert.equal(await page.locator('.sender').textContent(), 'Joined browser');
  const fallback = async p => {
    await p.waitForFunction(() => document.querySelector('#sidebar-photo').naturalWidth === 64 && document.querySelector('#profile-preview').naturalWidth === 256);
    assert.equal(await p.getByRole('img', {name:'Default Ferry icon', exact:true}).count(), 1);
    assert.ok(await p.getByRole('button', {name:'Expand local profile photo'}).isDisabled());
  };
  const peer = await openBrowserProfile(); await profileButton(peer).click(); await seen(peer, 'access-settings-status', 'No password');
  await fallback(peer); assert.equal(await peer.locator('#profile-name').inputValue(), '');
  const beforeRemoval = calls.filter(c => c !== 'GET /api/v1/messages');
  const src = await page.locator('#profile-preview').getAttribute('src');
  await page.getByRole('button', {name:'Expand local profile photo'}).tap(); await page.getByRole('dialog').waitFor();
  await sibling.locator('#remove-photo').click(); await fallback(sibling); await fallback(page);
  assert.equal(await page.locator('.viewer').count(),0);
  assert.equal(await page.evaluate(key => localStorage.getItem(key), photoKey), null); assert.ok(await page.locator('#remove-photo').isDisabled());
  const store = value => sibling.evaluate(([key, value]) => localStorage.setItem(key, JSON.stringify(value)), [photoKey,value]);
  await store(src.slice(0, 'data:image/png;base64,'.length + 32)); // Valid dimensions but not a decodable PNG.
  await seen(page, 'preferences-status', 'could not be displayed'); await fallback(page);
  await store('https://example.invalid/not-local.png'); await seen(page, 'preferences-status', 'could not be read'); await fallback(page);
  assert.deepEqual(calls.filter(c => c !== 'GET /api/v1/messages'), beforeRemoval);
  await sibling.evaluate(() => localStorage.removeItem('ferry_device_token')); await seen(page, 'access-error', 'connection changed');
  assert.equal(await profileButton(page, alias).count(), 0);
  await page.locator('#profile-button').evaluate(e => e.click());
  assert.equal(await page.locator('#settings-page').isVisible(), false);
  assert.deepEqual(calls.filter(c => c !== 'GET /api/v1/messages'), beforeRemoval);
});
