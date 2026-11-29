// Real browser, disposable same-origin storage and controlled API responses only.
const {test} = require('node:test');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {clickChatAction, openChatView} = require('./test-actions.cjs');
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
      if (op === 'GET /api/v1/server/storage') return route.fulfill({status:404});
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
async function revealProfile(p) {
  const toggle = p.locator('#sidebar-toggle');
  await toggle.waitFor();
  if (await toggle.getAttribute('aria-expanded') === 'false') await toggle.click();
}
async function openProfile(p, name) {
  await revealProfile(p); await profileButton(p, name).click();
}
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
  const timeline = page.locator('#timeline-button'), toggle = page.locator('#sidebar-toggle');
  if (width === 320) {
    assert.equal((await page.locator('#sidebar').boundingBox()).width, 56);
    assert.ok(await page.locator('#profile-button').isHidden());
  }
  await clickChatAction(page, '#select-messages'); await page.getByRole('checkbox').check();
  const positions = () => Promise.all(['#messages', '#recall-toolbar', '.recall-choice'].map(s => page.locator(s).boundingBox()));
  const before = await positions();
  // This fixture emulates a server without shared timelines, so no chooser is tabbable.
  const fromToggleToProfile = async () => {
    assert.ok(await toggle.evaluate(e => e.matches(':focus-visible')));
    if (width === 320) await page.keyboard.press('Enter');
    await page.keyboard.press('Shift+Tab');
    assert.ok(await shortcut.evaluate(e => e.matches(':focus-visible')));
  };
  await timeline.focus(); await page.keyboard.press('Shift+Tab'); await fromToggleToProfile();
  const hit = await shortcut.boundingBox(), photo = await page.locator('#sidebar-photo').boundingBox();
  const rail = await page.locator('#sidebar').boundingBox();
  assert.ok(hit.width >= 44 && hit.height >= 44 && hit.x >= 0 && hit.x + hit.width <= rail.width);
  assert.deepEqual([photo.width, photo.height], [40, 40]);
  assert.equal(await shortcut.getAttribute('title'), 'Ferry — Open local profile settings');
  await page.keyboard.press('Enter'); await inViewport(heading); assert.ok(await heading.evaluate(e => e.matches(':focus')));
  await page.keyboard.press('Tab'); assert.ok(await page.locator('#profile-name').evaluate(e => e.matches(':focus')));
  await seen(page, 'access-settings-status', 'No password');
  const auth = page.getByRole('region', {name:'Authentication', exact:true});
  await auth.getByRole('heading', {name:'Authentication', level:3}).waitFor();
  assert.equal(await auth.locator('form').count(), 2);
  for (const title of ['Local app lock', 'Shared access password']) {
    const form = auth.getByRole('form', {name:title, exact:true});
    await form.getByRole('heading', {name:title, level:4}).waitFor();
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
  await revealProfile(page); await shortcut.press('Space'); await inViewport(heading); assert.ok(await heading.evaluate(e => e.matches(':focus')));
  assert.equal(await proof.inputValue(), 'fixture-local'); assert.equal(await shared.inputValue(), 'fixture-shared');
  assert.equal(policyReads(), 1);
  await page.locator('#lock-save').click(); await seen(page, 'lock-status', 'saved');
  assert.equal(await shared.inputValue(), 'fixture-shared'); await page.locator('#save-access').click();
  await page.locator('#remove-access').waitFor();
  for (const input of [field, shared]) assert.equal(await input.getAttribute('placeholder'), '********');
  await auth.scrollIntoViewIfNeeded(); await screenshot(page, `authentication-${width}`);
  await Promise.all([decideConfirmation(page, false), page.locator('#remove-access').click()]);
  assert.equal(await shared.getAttribute('placeholder'), '********');
  await Promise.all([decideConfirmation(page), page.locator('#remove-access').click()]);
  await seen(page, 'access-settings-status', 'No password'); assert.equal(await field.getAttribute('placeholder'), '********');
  await timeline.click(); assert.ok(await page.getByRole('checkbox').isChecked()); assert.deepEqual(await positions(), before);
  // From another sidebar view (Export sits right after Timeline), Shift+Tab reaches the toggle.
  await page.locator('#export-button').click();
  for (let i = 0; i < 2; i++) await page.keyboard.press('Shift+Tab');
  await fromToggleToProfile();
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
  await page.reload(); await openProfile(page); await seen(page, 'access-settings-status', 'No password');
  await page.locator('#lock-new').fill('fixture-opening'); await page.locator('#lock-save').click(); await seen(page, 'lock-status', 'saved');
  const expand = page.getByRole('button', {name:'Expand local profile photo'});
  const viewer = page.getByRole('dialog', {name:'Local profile photo'});
  const requests = [];
  page.on('request', r => { if (new URL(r.url()).pathname !== '/api/v1/messages') requests.push(r.url()); });
  await openProfile(page); await page.keyboard.press('Tab'); assert.ok(await expand.evaluate(e => e.matches(':focus-visible')));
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
  const sibling = await page.context().newPage(); await sibling.goto(origin); await openProfile(sibling);
  await seen(sibling, 'access-settings-status', 'No password');
  await openProfile(page); await seen(page, 'access-settings-status', 'No password');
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
  assert.equal(await page.locator(`#${await choose.getAttribute('aria-describedby')}`).innerText(), 'PNG or JPEG, up to 2 MiB. The photo is shown to the other devices on this server.');
  assert.equal(await upload.isVisible(), false); // Do not expose a clipped native filename beside the trigger.
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'), page.keyboard.press('Enter')]);
  assert.equal(await chooser.element().getAttribute('id'), 'profile-photo');
  await chooser.setFiles({name:'synthetic.png', mimeType:'image/png', buffer:Buffer.from(data,'base64')});
  await page.getByRole('dialog', {name:'Edit profile photo'}).getByRole('button', {name:'Save', exact:true}).click();
  const alias = 'Harbor'.repeat(10);
  await page.locator('#profile-name').fill(alias); await page.locator('#profile-name').press('Tab');
  async function checkPhoto(p) {
    await revealProfile(p); await profileButton(p, alias).waitFor();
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
    await p.locator('#sidebar-toggle').click(); // Dismiss the 320px drawer before using the panel.
    assert.equal(await p.getByRole('img', {name:'Local profile photo', exact:true}).count(), 1);
    const box = await p.locator('#profile-preview').boundingBox(); assert.deepEqual([box.width,box.height], [96,96]);
  }
  await checkPhoto(page); await checkPhoto(sibling);
  await upload.setInputFiles({name:'invalid.png', mimeType:'image/png', buffer:Buffer.from('not a photo')});
  await seen(page, 'preferences-status', 'Photo not saved'); await checkPhoto(page);
  assert.deepEqual(calls.filter(c => c !== 'GET /api/v1/messages'), before);
  await page.reload(); await openProfile(page, alias); await checkPhoto(page);
  for (const width of [320,1280]) {
    await page.setViewportSize({width, height:800}); await page.emulateMedia({colorScheme:width === 320 ? 'dark' : 'light'});
    // Resizing crosses the auto-collapse breakpoint; measure one settled layout,
    // not an old panel box against controls from the next animation frame.
    await page.waitForFunction(width => innerWidth === width &&
      document.querySelector('#sidebar').getBoundingClientRect().width === (width <= 640 ? 56 : 257), width);
    const outside = await page.locator('#local-profile').evaluate(panel => {
      const bounds = panel.getBoundingClientRect();
      return [...panel.querySelectorAll('input, img, button')].filter(el => {
        const b = el.getBoundingClientRect(); return b.width && b.height && (b.left <= bounds.left || b.right >= bounds.right);
      }).map(el => el.id);
    });
    assert.deepEqual(outside, [], `${width}px: profile controls stay inside the panel`);
    await screenshot(page, `profile-${width}`);
  }
  assert.equal(await page.locator('.sender').textContent(), 'Joined browser');
  const fallback = async p => {
    await p.waitForFunction(() => document.querySelector('#sidebar-photo').naturalWidth === 64 && document.querySelector('#profile-preview').naturalWidth === 256);
    assert.equal(await p.getByRole('img', {name:'Default Ferry icon', exact:true}).count(), 1);
    assert.ok(await p.getByRole('button', {name:'Expand local profile photo'}).isDisabled());
  };
  const peer = await openBrowserProfile(); await openProfile(peer); await seen(peer, 'access-settings-status', 'No password');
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

const cropDialog = p => p.getByRole('dialog', {name:'Edit profile photo'});
const record = p => p.evaluate(key => localStorage.getItem(key), photoKey);
async function gridPhoto(page) {
  const data = await page.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 192; c.height = 128;
    const g = c.getContext('2d');
    for (let x = 0; x < 6; x++) for (let y = 0; y < 4; y++) {
      g.fillStyle = `rgb(${32+x*35},${80+y*45},${165-x*12})`; g.fillRect(32*x, 32*y, 32, 32);
    }
    return c.toDataURL().split(',')[1];
  });
  return {name:'tiles.png', mimeType:'image/png', buffer:Buffer.from(data,'base64')};
}
async function openCrop(page, photo) {
  await page.locator('#profile-photo').setInputFiles(photo);
  await page.locator('#photo-editor[open] #crop-save:enabled').waitFor();
}

test('crop: keyboard, zoom, rotation and pointer drag agree with rendered tiles and every saved pixel', async t => {
  const {page, calls} = await fixture(t, 1280);
  await profileButton(page).click(); await seen(page, 'access-settings-status', 'No password');
  const before = calls.filter(c => c !== 'GET /api/v1/messages');
  const color = (x,y) => [32+x*35, 80+y*45, 165-x*12, 255];
  await openCrop(page, await gridPhoto(page));
  assert.equal(await record(page), null);
  const stage = cropDialog(page).getByRole('application', {name:'Photo position'});
  assert.ok(await stage.evaluate(e => e.matches(':focus')));
  // Sample the actual compositor output, including the CSS frame. Pixels just
  // beyond the square and inside its clipped corner must be darkened, not hidden.
  const shot = (await stage.screenshot()).toString('base64');
  const [overflow, corner, inside] = await page.evaluate(async shot => {
    const img = new Image(); img.src = 'data:image/png;base64,' + shot; await img.decode();
    const c = document.createElement('canvas'); c.width = c.height = 192;
    const g = c.getContext('2d'); g.drawImage(img, 0, 0, 192, 192);
    return [[16,48],[34,34],[48,48]].map(([x,y]) => [...g.getImageData(x,y,1,1).data]);
  }, shot);
  for (const [actual, original] of [[overflow,color(0,0)], [corner,color(1,0)]]) {
    for (let ch = 0; ch < 3; ch++) assert.ok(actual[ch] > original[ch]*.3 && actual[ch] < original[ch]*.7, JSON.stringify(actual));
  }
  assert.deepEqual(inside, color(1,0));
  const canvas = page.locator('#crop-preview');
  async function samples(tiles) {
    const actual = await canvas.evaluate(c => [[48,48],[144,48],[48,144],[144,144]].map(([x,y]) => [...c.getContext('2d').getImageData(x,y,1,1).data]));
    assert.deepEqual(actual, tiles.map(([x,y]) => color(x,y)));
  }
  await samples([[1,0],[4,0],[1,3],[4,3]]);
  // Reach the edge and try going farther; the frame cannot expose an empty strip.
  for (let i = 0; i < 3; i++) await stage.press('Shift+ArrowRight');
  await samples([[0,0],[3,0],[0,3],[3,3]]);
  await page.keyboard.press('Tab'); const zoom = page.getByRole('slider', {name:'Zoom'});
  assert.ok(await zoom.evaluate(e => e.matches(':focus-visible')));
  await zoom.press('Tab'); assert.ok(await page.getByRole('slider', {name:'Angle'}).evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Tab'); await page.keyboard.press('Space');
  await samples([[0,3],[0,0],[3,3],[3,0]]);
  await zoom.press('End'); await samples([[1,2],[1,1],[2,2],[2,1]]);
  const b = await stage.boundingBox();
  await page.mouse.move(b.x+b.width*.75,b.y+b.height/2); await page.mouse.down();
  await page.mouse.move(b.x+b.width*.25,b.y+b.height/2); await page.mouse.up();
  await samples([[1,1],[1,0],[2,1],[2,0]]);
  await page.getByRole('button', {name:'Reset', exact:true}).click();
  await samples([[1,0],[4,0],[1,3],[4,3]]);
  const angle = page.getByRole('slider', {name:'Angle'});
  assert.equal(await angle.inputValue(), '0'); assert.equal(await zoom.inputValue(), '100');
  for (let i = 0; i < 30; i++) await angle.press('ArrowRight');
  assert.equal(await angle.getAttribute('aria-valuetext'), '30°');
  // At 30° the cover scale is (sqrt(3)+1)/2. TL/TR/BL/BR sample
  // approximately (48,51), (109,16), (83,112), (144,77) in the source.
  await samples([[1,1],[3,0],[2,3],[4,2]]);
  for (let i = 0; i < 8; i++) await stage.press('Shift+ArrowLeft');
  await samples([[2,1],[4,0],[3,3],[5,2]]); // clamped at source centre (128,64)
  await zoom.press('End'); await samples([[3,1],[4,1],[3,2],[4,2]]);
  assert.deepEqual(await canvas.evaluate(c => [[32,32],[159,32],[32,159],[159,159]].map(([x,y]) => c.getContext('2d').getImageData(x,y,1,1).data[3])), [255,255,255,255]);
  const displayed = await canvas.evaluate(c => {
    const out = document.createElement('canvas'); out.width = out.height = 128;
    out.getContext('2d').putImageData(c.getContext('2d').getImageData(32,32,128,128),0,0);
    return out.toDataURL();
  });
  await cropDialog(page).getByRole('button', {name:'Save'}).click();
  assert.equal(JSON.parse(await record(page)), displayed);
  assert.ok(await page.locator('#choose-profile-photo').evaluate(e => e.matches(':focus')));
  await page.locator('#profile-preview').click();
  assert.equal(await page.getByRole('dialog', {name:'Local profile photo'}).getByRole('img').getAttribute('src'), displayed);
  assert.deepEqual(calls.filter(c => c !== 'GET /api/v1/messages'), before);
});

test('crop: cancellation, stale storage, late decode and lock discard drafts without touching the saved photo', async t => {
  const {page} = await fixture(t, 320);
  await openProfile(page);
  const photo = await gridPhoto(page), save = page.locator('#crop-save');
  await openCrop(page, photo); await save.click(); const original = await record(page);
  const sibling = await page.context().newPage(); await sibling.goto(origin); await openProfile(sibling);
  for (const action of ['cancel', 'escape', 'leave', 'external name']) {
    await openCrop(page, photo); await page.locator('#crop-rotate').tap();
    if (action === 'cancel') await page.locator('#crop-cancel').tap();
    if (action === 'escape') await page.keyboard.press('Escape');
    if (action === 'leave') await page.locator('#timeline-button').evaluate(el => el.click());
    if (action === 'external name') await sibling.locator('#profile-name').fill('New name');
    await cropDialog(page).waitFor({state:'hidden'}); assert.equal(await record(page), original);
    if (action === 'leave') await openProfile(page);
    else assert.ok(await page.locator('#choose-profile-photo').evaluate(e => e.matches(':focus')));
  }
  await openCrop(page, photo); await sibling.locator('#remove-photo').click();
  await cropDialog(page).waitFor({state:'hidden'}); assert.equal(await record(page), null);
  await page.getByRole('img', {name:'Default Ferry icon'}).waitFor();
  await openCrop(page, photo); await save.click();
  // Save must also re-read storage. Simulate an external change whose notification
  // has not run yet, then explicitly try to commit the obsolete crop.
  await openCrop(page, photo);
  await page.evaluate(key => localStorage.removeItem(key), photoKey); // No event in the editing document.
  await save.click();
  await cropDialog(page).waitFor({state:'hidden'}); assert.equal(await record(page), null);
  await seen(page, 'preferences-status', 'Local settings changed');
  await openCrop(page, photo); await save.click(); assert.equal(await record(page), original);
  await page.addInitScript(() => {
    const decode = window.createImageBitmap;
    window.createImageBitmap = async (...args) => {
      const bitmap = await decode(...args);
      document.body.dataset.held = 'yes';
      await new Promise(resolve => addEventListener('release-decode', resolve, {once:true}));
      setTimeout(() => document.body.dataset.released = String(bitmap.width === 0), 0);
      return bitmap;
    };
  });
  await page.reload(); await openProfile(page, 'New name');
  await page.locator('#profile-photo').setInputFiles(photo); await page.locator('body[data-held]').waitFor({state:'attached'});
  assert.ok(await save.isDisabled());
  await sibling.locator('#lock-new').fill('synthetic-key'); await sibling.locator('#lock-save').click();
  await page.locator('#unlock-password').waitFor(); assert.ok(!await cropDialog(page).isVisible());
  await page.evaluate(() => dispatchEvent(new Event('release-decode'))); await page.locator('body[data-released="true"]').waitFor({state:'attached'});
  await save.evaluate(el => el.click()); assert.equal(await record(page), original);
  assert.ok(await page.locator('#unlock-password').evaluate(e => e.matches(':focus')));
});

test('crop: unsafe inputs never reach decode; failed persistence leaves both the draft and old image intact', async t => {
  const {page} = await fixture(t, 1280);
  await profileButton(page).click(); const photo = await gridPhoto(page);
  await openCrop(page, photo); await page.locator('#crop-save').click(); const original = await record(page);
  await page.addInitScript(key => {
    const decode = window.createImageBitmap;
    window.createImageBitmap = async (...args) => {
      document.body.dataset.decoded = 'yes'; const bitmap = await decode(...args);
      if (!document.body.dataset.mismatch) return bitmap;
      // Exercise a decoder/header dimension disagreement without allocating a huge raster.
      return {width:4097, height:bitmap.height, close() { bitmap.close(); document.body.dataset.closed = 'yes'; }};
    };
    const set = Storage.prototype.setItem;
    Storage.prototype.setItem = function(k,v) {
      if (k === key && document.body?.dataset.full) { delete document.body.dataset.full; throw new DOMException('Full','QuotaExceededError'); }
      return set.call(this,k,v);
    };
  }, photoKey);
  await page.reload(); await profileButton(page).click();
  const wide = Buffer.from(photo.buffer.subarray(0,24)); wide.writeUInt32BE(4097,16);
  for (const [buffer, message] of [[wide,'4096 pixels'], [Buffer.alloc(2*1024*1024+1), '2 MiB'], [Buffer.from('<svg/>'), 'PNG or JPEG']]) {
    await page.locator('#profile-photo').setInputFiles({...photo, buffer});
    await seen(page, 'preferences-status', message); assert.equal(await record(page), original);
  }
  assert.equal(await page.locator('body[data-decoded]').count(), 0);
  await page.evaluate(() => document.body.dataset.mismatch = 'yes');
  await page.locator('#profile-photo').setInputFiles(photo); await seen(page, 'preferences-status', 'decoded photo is too large');
  assert.equal(await page.locator('body[data-closed]').count(), 1); assert.equal(await record(page), original);
  await page.evaluate(() => delete document.body.dataset.mismatch);
  await openCrop(page, photo); await page.locator('#crop-rotate').click();
  await page.evaluate(() => document.body.dataset.full = 'yes');
  await page.locator('#crop-save').click(); await seen(page, 'crop-status', 'Photo not saved');
  assert.equal(await record(page), original);
  await page.locator('#crop-save').click(); await cropDialog(page).waitFor({state:'hidden'});
  assert.notEqual(await record(page), original);
});

test('crop: touch drag positions a local photo and the dialog fits narrow and wide screens', async t => {
  const {page} = await fixture(t, 320); await openProfile(page);
  // Fictional lighthouse, drawn in the browser. No downloaded image or photo library.
  const data = await page.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 288; c.height = 128;
    const g = c.getContext('2d');
    const sky = g.createLinearGradient(0,0,0,86); sky.addColorStop(0,'#80adb9'); sky.addColorStop(1,'#ffe4bb');
    g.fillStyle = sky; g.fillRect(0,0,288,128);
    g.fillStyle = '#fcdf9d'; g.beginPath(); g.arc(131,52,16,0,2*Math.PI); g.fill();
    const shape = (color, ...points) => { g.fillStyle = color; g.beginPath(); g.moveTo(...points[0]); points.slice(1).forEach(p => g.lineTo(...p)); g.fill(); };
    shape('#91a8a4',[0,78],[32,59],[70,74],[96,68],[118,79],[165,64],[192,74],[236,58],[288,74],[288,96],[0,96]);
    g.fillStyle = '#46818a'; g.fillRect(0,80,288,48);
    for (let i=0; i<60; i++) { g.fillStyle = i%3 ? '#6b9e9e' : '#bad1bd'; g.fillRect(i*73%288,83+i*19%45,2+i%14,1); }
    shape('#3c6464',[132,108],[162,94],[181,94],[198,85],[217,86],[237,80],[288,86],[288,128],[147,128]);
    shape('#294f55',[112,128],[151,110],[178,106],[217,95],[248,96],[288,92],[288,128]);
    shape('#f6ebcd',[180,88],[185,44],[194,44],[199,88]);
    shape('#ad5143',[182,72],[183,64],[196,64],[197,72]);
    g.fillStyle='#304f54'; g.fillRect(182,42,15,3); g.fillRect(185,34,9,8);
    g.fillStyle='#ffdb92'; g.fillRect(187,35,5,6);
    shape('#a74e3e',[181,34],[189,27],[198,34]);
    return c.toDataURL().split(',')[1];
  });
  const beacon = {name:'beacon.png', mimeType:'image/png', buffer:Buffer.from(data,'base64')};
  await openCrop(page, beacon);
  const b = await page.locator('#crop-stage').boundingBox();
  const sample = x => page.locator('#crop-preview').evaluate((c,x) => [...c.getContext('2d').getImageData(x,100,1,1).data],x);
  const stripe = await sample(141); assert.deepEqual(stripe,[173,81,67,255]);
  const session = await page.context().newCDPSession(page);
  const point = {x:b.x+b.width*.75,y:b.y+b.height*.5};
  await session.send('Input.synthesizeScrollGesture', {...point, xDistance:-b.width*.25, speed:180, gestureSourceType:'touch', preventFling:true});
  await session.detach();
  // Chromium includes its platform touch slop in a scroll gesture. Locate the
  // moved stripe in the preview, then check the same pixel in the saved raster.
  const moved = await page.locator('#crop-preview').evaluate((c,stripe) => {
    const row = c.getContext('2d').getImageData(0,100,192,1).data;
    return Array.from({length:192}, (_,x) => x).find(x => stripe.every((v,i) => v === row[4*x+i]));
  }, stripe);
  assert.ok(moved >= 65 && moved <= 101, `Stripe moved to ${moved}`);
  await page.locator('#crop-save').tap(); await cropDialog(page).waitFor({state:'hidden'});
  assert.deepEqual(await page.locator('#profile-preview').evaluate(async (img,x) => {
    await img.decode(); const c = document.createElement('canvas'); const g = c.getContext('2d'); g.drawImage(img,0,0);
    return [...g.getImageData(x-32,68,1,1).data];
  }, moved), stripe);
  await openCrop(page, beacon);
  for (let i=0;i<3;i++) await page.locator('#crop-stage').press('Shift+ArrowLeft');
  for (let i=0;i<6;i++) await page.locator('#crop-angle').press('ArrowLeft');
  await page.locator('#crop-zoom').press('ArrowRight');
  for (const [width,height] of [[1280,800],[568,320],[320,640]]) {
    await page.setViewportSize({width,height}); await page.emulateMedia({colorScheme:width === 320 ? 'dark' : 'light'});
    const panel = cropDialog(page), bounds = await panel.boundingBox();
    assert.ok(bounds.x >= 0 && bounds.y >= 0 && bounds.x+bounds.width <= width && bounds.y+bounds.height <= height);
    assert.ok(await panel.evaluate(el => el.scrollWidth <= el.clientWidth));
    await inViewport(panel.getByRole('button', {name:'Save'}));
    await screenshot(page, width === 568 ? 'crop-landscape' : `crop-editor-${width}`);
  }
  const saved = await record(page);
  await page.keyboard.press('Escape'); await cropDialog(page).waitFor({state:'hidden'});
  assert.equal(await record(page), saved);
});
