// Real Chromium controls and local persistence; controlled API responses, no live data.
const {test} = require('node:test');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {openMessageActions, clickMessageAction, clickChatAction} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const origin = 'http://localhost';
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');
const id = n => n.toString(16).padStart(32, '0');
const batch = id(31);
const file = (n, type, group) => ({id:id(n), sequence:n, kind:'file', sender_name:'Peer', created_at:'2026-11-01T12:00:00Z',
  batch_id:group, file:{name:`part-${n}`, size:png.length, media_type:type, download_url:`/api/v1/files/${id(n)}`}});
const text = {id:id(1), sequence:1, kind:'text', text:'https://github.com/max1874/ferry', sender_name:'Peer', created_at:'2026-11-01T12:00:00Z'};

async function fixture(t, before, messages = [text], site = origin) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const requests = [], posted = [], files = [], errors = [], unexpected = [];
  const state = {password:false, favorite:false};
  async function context() {
    const ctx = await browser.newContext({colorScheme:'light'});
    ctx.on('page', p => p.on('pageerror', e => errors.push(e.message)));
    await ctx.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname;
      if (url.origin !== site) { unexpected.push(url.href); return route.abort(); }
      if (!p.startsWith('/api/')) return route.fulfill({path:path.join(__dirname,'assets',p === '/' ? 'index.html' : p)});
      const method = req.method();
      requests.push(`${method} ${p}`);
      const json = body => route.fulfill({json:body});
      if (method === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
      if (p === '/api/v1/access') return json({password_required:false});
      if (p === '/api/v1/access/join' || p === '/api/v1/session') return json({token:'device-token',device:{id:'me',name:'Joined browser'}});
      if (p === '/api/v1/messages') {
        const after = Number(url.searchParams.get('after'));
        const favorite = Number(url.searchParams.get('after_favorite'));
        if (url.searchParams.get('limit') === '1') return json({messages:messages.filter(m => m.sequence === after + 1)});
        return json({messages:messages.filter(m => m.sequence > after), next_cursor:messages.at(-1)?.sequence || 0, next_edit_cursor:0,
          favorite_changes:state.favorite && !favorite ? [{id:id(4),favorite:true,sequence:1}] : [], next_favorite_cursor:state.favorite ? 1 : 0});
      }
      if (p === `/api/v1/messages/${text.id}/link-preview`) return json({title:'Repository handbook'});
      if (p === '/api/v1/messages/text') { posted.push(req.postDataJSON().text); return json({}); }
      if (p === '/api/v1/messages/file') {
        const form = await new Response(req.postDataBuffer(), {headers:{'content-type':req.headers()['content-type']}}).formData();
        const f = form.get('file'); files.push([f.name, await f.text(), req.headers()['x-ferry-batch-id']]); return json({});
      }
      if (p === '/api/v1/devices') return json({devices:[{id:'me',name:'Joined browser',kind:'browser'}]});
      if (p === '/api/v1/settings/access') {
        if (method === 'PUT') state.password = req.postDataJSON().password === 'shared';
        return json({password_required:state.password});
      }
      if (p === '/api/v1/search') return json({messages:[messages.find(m => m.id === id(4))],has_more:false,next_before:0});
      if (method === 'PUT' && p.endsWith('/favorite')) { state.favorite = true; return json({id:id(4),favorite:true,sequence:1}); }
      if (method === 'DELETE' && p.startsWith('/api/v1/messages/')) return json({retracted_id:p.split('/').pop()});
      if (p.startsWith('/api/v1/files/')) return route.fulfill({body:png,contentType:'image/png'});
      unexpected.push(p); return route.abort();
    });
    await ctx.addInitScript(() => {
      const interval = window.setInterval;
      window.setInterval = (fn, ms, ...args) => {
        if (ms !== 1500) return interval(fn, ms, ...args);
        window.addEventListener('fixture-poll', fn); return 0;
      };
    });
    if (before) await ctx.addInitScript(before);
    return ctx;
  }
  const ctx = await context(), page = await ctx.newPage();
  await page.goto(site);
  t.after(() => {assert.deepEqual(errors, []); assert.deepEqual(unexpected, []);});
  return {ctx, page, context, requests, posted, files, state};
}
const settings = p => p.locator('#settings-button').click();
const timeline = p => p.locator('#timeline-button').click();
const row = (p,n) => p.locator(`article[data-message-id="${id(n)}"]`);
const status = (p,selector,needle) => p.locator(selector).filter({hasText:needle}).waitFor();
const unlock = async (p,pw) => { await p.locator('#unlock-password').fill(pw); await p.locator('#unlock-form button').click(); };
const allHidden = async p => {
  await p.locator('#local-gate').waitFor();
  for (const s of ['#app-shell','#access','#conversation','#sidebar','#settings-page']) assert.equal(await p.locator(s).isVisible(), false, s);
};

test('Settings keeps all six original sections on one grouped page, with language as information only', async t => {
  const {page} = await fixture(t, undefined, []);
  await settings(page);
  const main = page.locator('#settings-page');
  const groups = [
    [/^Profile & appearance$/i, [['Local profile','profile-title'], ['Appearance','appearance-title']]],
    [/^Timeline & sending$/i, [['Timeline content','display-title'], ['Writing and sending','composer-title']]],
    [/^Access & integrations$/i, [['Authentication','authentication-title'], ['Integrations','integrations-title']]],
  ];
  for (const [name, sections] of groups) {
    const group = main.getByRole('region', {name});
    for (const [title, id] of sections) {
      const section = group.getByRole('region', {name:title, exact:true});
      assert.equal(await section.getByRole('heading', {name:title, exact:true}).getAttribute('id'), id);
    }
  }
  // A hidden mobile or desktop copy is still a duplicate: event handlers and label/ARIA references use these IDs.
  assert.deepEqual(await main.locator('[id]').evaluateAll(els => els.map(e => e.id).filter((id, i, ids) => ids.indexOf(id) !== i)), []);
  const writing = main.getByRole('region', {name:'Writing and sending', exact:true});
  assert.equal(await writing.getByLabel('Offer .txt for long pasted text').isChecked(), true);
  assert.equal(await writing.getByLabel('Physical keyboard').isEnabled(), true);
  assert.equal(await writing.getByText(/interface language/i).count(), 0);
  const note = main.getByText(/^Interface language:\s*English$/i);
  assert.ok(await note.isVisible());
  assert.ok(await note.evaluate(el => {
    const control = 'a[href], button, input, select, textarea, [tabindex]:not([tabindex="-1"]), [role="button"], [role="combobox"]';
    return !el.closest(control) && !el.querySelector(control);
  }), 'The language note must not act like a setting');
  assert.equal(await main.getByText(/Language\s*—\s*TO-DO/i).count(), 0);
});

test('Settings aligns desktop selects and keeps controls and preview privacy usable at 320px', async t => {
  const {page} = await fixture(t, undefined, []);
  await settings(page);
  const main = page.locator('#settings-page');
  const selects = ['theme', 'text-size', 'density', 'images', 'links', 'long-paste', 'enter-mode'];
  // Inputs, checkboxes and leading actions use the same rail; the avatar is a preview.
  const railControls = [...selects, 'profile-name', 'choose-profile-photo', 'group-files', 'auto-youtube-thumbnails',
    'offer-long-paste', 'lock-new', 'lock-save', 'settings-password', 'save-access', 'manage-integrations', 'ai-enabled'];
  const controls = [...railControls, 'expand-profile-photo', 'remove-photo'];
  for (const width of [1280, 320]) {
    await page.setViewportSize({width, height:800});
    if (width === 320) await page.locator('#sidebar-toggle[aria-expanded="false"]').waitFor();
    const rail = await page.locator('#sidebar').boundingBox();
    let column;
    for (const id of controls) {
      const select = selects.includes(id), field = main.locator(`${select ? 'select' : ''}#${id}`);
      assert.ok(await field.isVisible(), `#${id} must be visible without opening another section at ${width}px`);
      const box = await field.boundingBox(), left = box.x, right = left + box.width;
      assert.ok(left >= rail.x + rail.width - 1 && right <= width + 1, `#${id} [${left}, ${right}] outside the usable ${width}px page`);
      if (width === 1280 && railControls.includes(id)) {
        column ??= {left, right};
        assert.ok(Math.abs(left - column.left) <= 1, `#${id} must start on the control rail`);
        if (select) assert.ok(Math.abs(right - column.right) <= 1, `#${id} must use the full menu width`);
      }
    }
  }

  const section = main.getByRole('region', {name:'Timeline content', exact:true});
  const detail = section.locator('details'), summary = detail.locator(':scope > summary');
  assert.equal(await detail.count(), 1);
  assert.equal(await detail.evaluate(d => d.open), false);
  const hostname = /i\.ytimg\.com/;
  // The host belongs in the disclosure body, not in the summary or a duplicate paragraph beside it.
  assert.equal(await section.getByText(hostname).and(section.locator(':visible:not(details)')).count(), 0);
  // body has overflow-x:hidden; the viewport alone can mask overflow in Settings itself.
  async function assertFits() {
    for (const area of [page.locator('html'), page.locator('body'), main]) {
      assert.ok(await area.evaluate(el => el.scrollWidth <= el.clientWidth), 'Settings must fit at 320px');
    }
  }
  await assertFits();
  // press() focuses its target. Tab away and back to prove the summary is in the keyboard order.
  await summary.press('Shift+Tab'); await page.keyboard.press('Tab');
  assert.ok(await summary.evaluate(el => el === document.activeElement));
  await page.keyboard.press('Enter');
  assert.equal(await detail.evaluate(d => d.open), true);
  const explanation = await detail.innerText();
  assert.match(explanation, hostname);
  assert.match(explanation, /referrer[^.]*origin[^.]*not the page path or query/i);
  await assertFits();
});

test('a local lock precedes every startup including a fresh tab and cache restore; another tab cannot keep a stale session', async t => {
  const {page,ctx,requests,context} = await fixture(t);
  await row(page,1).waitFor();
  const sibling = await ctx.newPage(); await sibling.goto(origin); await row(sibling,1).waitFor();
  await settings(page); await page.locator('#lock-new').fill('not-shared'); await page.locator('#lock-save').click();
  await status(page,'#lock-status','saved'); await allHidden(sibling);
  const field = page.locator('#lock-new'), save = page.locator('#lock-save');
  const remove = page.locator('#lock-disable'), cancel = page.locator('#lock-cancel');
  const element = await field.elementHandle();
  async function singleField(proof, configured = true) {
    assert.equal(await page.locator('#lock-settings input').count(), 1);
    assert.equal(await page.locator('#shared-access-settings input').count(), 1);
    assert.ok(await element.evaluate(el => el === document.querySelector('#lock-new')));
    assert.equal(await field.getAttribute('type'), 'password');
    assert.equal(await field.getAttribute('placeholder'), configured ? '********' : '');
    assert.equal(await field.inputValue(), ''); assert.equal(await field.isEditable(), true);
    assert.equal(await save.isDisabled(), true); assert.equal(await cancel.isVisible(), proof);
    assert.equal(await remove.isVisible(), configured && !proof);
    assert.equal(await field.getAttribute('autocomplete'), proof ? 'current-password' : 'new-password');
  }
  await singleField(false);
  const separate = await (await context()).newPage(); await separate.goto(origin); await row(separate,1).waitFor(); await separate.close();
  const tab = await ctx.newPage();
  const traffic = []; tab.on('request', req => { if (req.url().includes('/api/v1/')) traffic.push(req.url()); });
  await tab.goto(origin); await allHidden(tab); await unlock(tab,'wrong'); await status(tab,'#unlock-error','Could not');
  await tab.evaluate(() => window.dispatchEvent(new Event('fixture-poll'))); assert.deepEqual(traffic, []);
  await unlock(tab,'not-shared'); await row(tab,1).waitFor(); assert.match(traffic[0], /\/session$/);
  await tab.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})));
  assert.equal(await tab.locator('#app-shell').isVisible(), false);
  traffic.length = 0;
  await tab.evaluate(() => { window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})); window.dispatchEvent(new Event('fixture-poll')); });
  await allHidden(tab); assert.deepEqual(traffic, []);
  await unlock(tab,'not-shared'); await row(tab,1).waitFor();
  await page.bringToFront();
  const record = () => page.evaluate(() => localStorage.getItem('ferry.local-lock.v1'));
  const original = await record();
  await page.locator('#lock-settings').dispatchEvent('submit'); await singleField(false);
  await field.fill('discard-replacement'); await save.click(); await singleField(true);
  await field.fill('discard-proof'); await cancel.click(); await singleField(false);
  await field.fill('discard-on-leave'); await save.click(); await timeline(page); await settings(page); await singleField(false);
  assert.equal(await record(), original);
  await field.fill('second'); await save.click(); await singleField(true);
  await field.fill('wrong'); await save.click(); await status(page,'#lock-status','Could not'); await singleField(true);
  assert.equal(await record(), original); assert.equal(await row(tab,1).isVisible(), true);
  await field.fill('not-shared'); await save.click(); await allHidden(tab); await singleField(false);
  await unlock(tab,'not-shared'); await status(tab,'#unlock-error','Could not');
  await unlock(tab,'second'); await row(tab,1).waitFor();
  await page.bringToFront();
  await field.fill('not-a-proof'); await remove.click(); await singleField(true);
  await field.fill('second'); await cancel.click(); await singleField(false);
  await remove.click(); await field.fill('wrong'); await save.click(); await status(page,'#lock-status','Could not'); await singleField(true);
  assert.ok(await record());
  await field.fill('second'); await save.click(); await status(page,'#lock-status','removed'); await singleField(false, false);
  assert.equal(await record(), null);
  await page.reload(); await row(page,1).waitFor();
  assert.equal(requests.includes('PUT /api/v1/settings/access'),false);
});

test('leaving a local password proof discards the draft and prevents a late verifier commit', async t => {
  const {page} = await fixture(t, () => {
    const derive = SubtleCrypto.prototype.deriveBits;
    SubtleCrypto.prototype.deriveBits = async function(...args) {
      const bits = await derive.apply(this, args);
      // Hold a completed derivation immediately before the verifier can commit to storage.
      if (document.body.dataset.remaining && --document.body.dataset.remaining === 0) {
        document.body.dataset.held = 'yes';
        await new Promise(resolve => window.addEventListener('release-derive', resolve, {once:true}));
        delete document.body.dataset.held; delete document.body.dataset.remaining;
      }
      return bits;
    };
  }, []);
  await settings(page);
  const field = page.locator('#lock-new'), save = page.locator('#lock-save'), remove = page.locator('#lock-disable');
  const record = () => page.evaluate(() => localStorage.getItem('ferry.local-lock.v1'));
  const proof = page.getByLabel('Current local password', {exact:true});
  await field.fill('synthetic-opening'); await save.click(); await remove.waitFor();
  const original = await record();
  for (const boundary of ['cancel', 'leave', 'pagehide', 'disconnect']) {
    if (boundary === 'cancel') await remove.click();
    else { await field.fill('synthetic-replacement'); await save.click(); }
    await proof.fill('synthetic-opening');
    assert.equal(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]).includes('synthetic-')), false);
    await page.locator('body').evaluate((el,n) => el.dataset.remaining = n, boundary === 'cancel' ? 1 : 2);
    await save.click(); await page.locator('body[data-held]').waitFor({state:'attached'});
    if (boundary === 'cancel') await page.locator('#lock-cancel').click();
    else if (boundary === 'leave') await timeline(page);
    else if (boundary === 'pagehide') await page.evaluate(() => dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})));
    else await page.evaluate(() => { localStorage.removeItem('ferry_device_token'); dispatchEvent(new StorageEvent('storage', {storageArea:localStorage, key:'ferry_device_token'})); });
    await page.evaluate(() => dispatchEvent(new Event('release-derive')));
    await page.locator('body[data-held]').waitFor({state:'detached'});
    assert.equal(await record(), original); assert.equal(await field.inputValue(), '');
    assert.equal(await proof.count(), 0); assert.equal(await page.locator('#lock-cancel').isVisible(), false);
    if (boundary === 'pagehide') {
      await page.evaluate(() => dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})));
      await allHidden(page); await unlock(page,'synthetic-opening');
    }
    if (boundary !== 'disconnect') { await settings(page); await remove.waitFor(); }
  }
});

test('shared password fails closed on malformed reads and failed writes; retry reads, 401 disconnects', async t => {
  const {page, state, requests} = await fixture(t, undefined, []);
  state.password = true;
  const api = '**/api/v1/settings/access', form = page.locator('#shared-access-settings');
  const next = form.locator('#settings-password'), retry = form.locator('#retry-access');
  const remove = form.locator('#remove-access'), save = form.locator('#save-access');
  await settings(page); await remove.waitFor();
  assert.equal(await form.locator('input').count(), 1);
  assert.equal(await next.getAttribute('placeholder'), '********');
  await page.route(api, route => route.fulfill({json:{password_required:'false'}}), {times:1});
  await settings(page); await retry.waitFor();
  assert.equal(await next.isDisabled(), true); assert.equal(await remove.isVisible(), false);
  assert.equal(await next.getAttribute('placeholder'), '');
  await form.dispatchEvent('submit'); await form.locator('#remove-access').dispatchEvent('click');
  assert.equal(requests.includes('PUT /api/v1/settings/access'), false);
  await retry.click(); await remove.waitFor();
  let writes = 0;
  await page.route(api, route => {
    assert.equal(route.request().method(), 'PUT'); writes++;
    return route.fulfill({status:503, json:{error:{message:'synthetic-secret-must-not-echo'}}});
  }, {times:1});
  await next.fill('synthetic-secret-must-not-echo'); await save.click(); await retry.waitFor();
  assert.equal(await next.getAttribute('placeholder'), ''); assert.equal(await remove.isVisible(), false); assert.equal(await save.isDisabled(), true);
  assert.equal(await next.inputValue(), ''); assert.doesNotMatch(await form.innerText(), /synthetic-secret/);
  assert.equal(await page.evaluate(() => /synthetic-secret/.test(JSON.stringify([localStorage, sessionStorage]))), false);
  await retry.click(); await remove.waitFor(); assert.equal(writes, 1);
  assert.equal(requests.includes('PUT /api/v1/settings/access'), false, 'retry must not replay a write');
  await page.route(api, route => route.fulfill({status:401}), {times:1});
  await Promise.all([decideConfirmation(page), remove.click()]);
  await page.locator('#access-error').filter({hasText:/no longer connected/}).waitFor();
  assert.equal(await page.locator('#settings-page').isVisible(), false);
  assert.equal(await next.getAttribute('placeholder'), ''); assert.equal(await remove.evaluate(el => el.hidden), true);
});

test('leaving and reopening Settings cannot authorize an old password removal', async t => {
  const {page,state,requests} = await fixture(t, undefined, []);
  state.password = true;
  const remove = page.locator('#remove-access'), dialog = page.locator('#app-confirm-dialog');
  await settings(page); await remove.click(); await dialog.waitFor();
  // Simulate application navigation (an actual pointer cannot click behind a modal).
  await page.locator('#timeline-button').dispatchEvent('click');
  await settings(page); await remove.waitFor();
  await page.locator('#app-confirm-accept').evaluate(button => button.click());
  await dialog.waitFor({state:'hidden'});
  assert.ok(state.password); assert.equal(requests.includes('PUT /api/v1/settings/access'), false);
  assert.equal(await page.locator('#settings-password').getAttribute('placeholder'), '********');
});

test('shared password ignores obsolete reads, serializes reopen after PUT, and clears on cross-tab lock', async t => {
  const {page, ctx, requests, state} = await fixture(t, () => {
    const fetch = window.fetch;
    window.fetch = async (url, options) => {
      const res = await fetch(url, options);
      const method = options?.method || 'GET';
      if (new URL(url, location.origin).pathname === '/api/v1/settings/access' && document.body.dataset.hold === method) {
        const json = res.json.bind(res);
        res.json = async () => {
          const result = await json(); // Even aborting the network now can't recall these bytes.
          delete document.body.dataset.hold; document.body.dataset.held = method;
          await new Promise(resolve => window.addEventListener('release-setting', resolve, {once:true}));
          delete document.body.dataset.held; return result;
        };
      }
      return res;
    };
  }, []);
  const hold = method => page.locator('body').evaluate((el, method) => el.dataset.hold = method, method);
  const held = () => page.locator('body[data-held]').waitFor({state:'attached'});
  const release = () => page.evaluate(() => window.dispatchEvent(new Event('release-setting')));
  const reads = () => requests.filter(s => s === 'GET /api/v1/settings/access').length;
  const set = page.getByRole('button', {name:'Set shared password'}), remove = page.locator('#remove-access');
  const field = page.locator('#settings-password');
  state.password = true;
  await hold('GET'); await settings(page); await held();
  assert.equal(await field.getAttribute('placeholder'), ''); assert.equal(await field.isDisabled(), true);
  state.password = false;
  await timeline(page); await settings(page); await set.waitFor();
  await release(); assert.equal(await field.getAttribute('placeholder'), ''); assert.equal(await set.isVisible(), true);
  await hold('PUT'); await field.fill('shared'); await set.click(); await held();
  assert.equal(state.password, true); assert.equal(await field.inputValue(), '');
  const before = reads();
  await timeline(page); await settings(page);
  assert.equal(await field.isDisabled(), true); assert.equal(reads(), before);
  state.password = false; // Another device has already changed it since that PUT.
  await release(); await set.waitFor(); assert.equal(reads(), before + 1);
  assert.equal(await remove.isVisible(), false);

  const sibling = await ctx.newPage(); await sibling.goto(origin); await settings(sibling);
  await page.bringToFront(); await set.waitFor();
  await hold('PUT'); await field.fill('shared'); await set.click(); await held();
  await sibling.locator('#lock-new').fill('synthetic-local'); await sibling.locator('#lock-save').click();
  await allHidden(page); const lockedReads = reads(); await release();
  assert.equal(await remove.evaluate(el => el.hidden), true); assert.equal(await field.inputValue(), '');
  assert.equal(await field.getAttribute('placeholder'), '');
  assert.equal(await page.locator('#access-settings-status').textContent(), ''); assert.equal(reads(), lockedReads);
  await unlock(page, 'synthetic-local'); await settings(page); await remove.waitFor();
});

test('late session, access and join bodies after another tab enables its lock cannot publish stale state', async t => {
  const {page,ctx} = await fixture(t); await row(page,1).waitFor();
  await ctx.addInitScript(() => {
    const held = location.search.slice(1);
    // Exercise the credential-less startup paths in the same-origin test tabs.
    const get = Storage.prototype.getItem;
    Storage.prototype.getItem = function(key) { return held !== 'session' && key === 'ferry_device_token' ? null : get.call(this,key); };
    const fetch = window.fetch;
    window.fetch = async (url,opts) => {
      const res = await fetch(url,opts);
      if (new URL(url,location.origin).pathname === `/api/v1/${held}`) {
        const data = await res.json();
        res.json = async () => {
          document.body.dataset.waiting = 'true';
          await new Promise(resolve => window.addEventListener('release-json',resolve,{once:true}));
          if (held === 'access/join') data.token = 'stale-token';
          return data;
        };
      }
      return res;
    };
  });
  const waiting = [];
  for (const path of ['session','access','access/join']) {
    const tab = await ctx.newPage(); await tab.goto(`${origin}/?${path}`);
    await tab.locator('body[data-waiting]').waitFor({state:'attached'}); waiting.push(tab);
  }
  await settings(page); await page.locator('#lock-new').fill('private'); await page.locator('#lock-save').click(); await status(page,'#lock-status','saved');
  for (const tab of waiting) {
    await allHidden(tab);
    const requests = []; tab.on('request', req => requests.push(req.url()));
    await tab.evaluate(() => { window.dispatchEvent(new Event('release-json')); window.dispatchEvent(new Event('fixture-poll')); });
    assert.equal(await tab.locator('article.message').count(),0); await allHidden(tab);
    assert.equal(requests.some(url=>url.includes('/api/')),false);
  }
  assert.equal(await page.evaluate(()=>localStorage.getItem('ferry_device_token')),'device-token');
});

test('plain LAN HTTP uses a local password worker without SubtleCrypto or sending the opening password', async t => {
  const {page,requests}=await fixture(t, undefined, [text], 'http://192.168.20.9');
  assert.equal(await page.evaluate(() => Boolean(crypto.subtle)), false);
  await row(page,1).waitFor(); await settings(page);
  const before=requests.filter(s=>s.startsWith('POST ') || s.startsWith('PUT '));
  await page.locator('#lock-new').fill('fixture local only'); await page.locator('#lock-save').click();
  await status(page,'#lock-status','saved');
  assert.deepEqual(requests.filter(s=>s.startsWith('POST ') || s.startsWith('PUT ')),before);
  await page.reload(); await allHidden(page); await unlock(page,'fixture local only'); await row(page,1).waitFor();
});

test('unreadable local lock state closes Settings rather than displaying a configured or unset field', async t => {
  const {page} = await fixture(t, () => {
    const get = Storage.prototype.getItem;
    Storage.prototype.getItem = function(key) {
      if (key === 'ferry.local-lock.v1' && document.body?.dataset.denyLockRead) throw new Error('Storage unavailable');
      return get.call(this,key);
    };
  }, []);
  await page.locator('#composer').waitFor();
  await page.locator('body').evaluate(el => { el.dataset.denyLockRead = 'yes'; });
  await settings(page); await allHidden(page); await status(page,'#unlock-error','unavailable');
  assert.equal(await page.locator('#lock-new').getAttribute('placeholder'), '');
  assert.equal(await page.locator('#settings-password').getAttribute('placeholder'), '');
});

test('corrupt lock never falls through to join or polling', async t => {
  const {page,requests} = await fixture(t, () => localStorage.setItem('ferry.local-lock.v1','{bad'));
  await allHidden(page); await unlock(page,'anything'); await status(page,'#unlock-error','Could not');
  await page.evaluate(() => window.dispatchEvent(new Event('fixture-poll'))); assert.deepEqual(requests, []);
});

test('local profile, appearance, access and media settings apply to real views and survive reopening', async t => {
  const {page,requests,context} = await fixture(t, undefined, [text,file(2,'image/png')]);
  await row(page,2).locator('figure:not(.is-loading) img').waitFor();
  await page.locator('#device-button').click(); await page.getByText('This device',{exact:true}).waitFor();
  assert.equal(requests.includes('GET /api/v1/settings/access'), false);
  assert.equal(await page.locator('#devices-page #server-address').inputValue(), origin);
  await settings(page); await status(page,'#access-settings-status','No password');
  await page.locator('#settings-password').fill('shared'); await page.locator('#save-access').click(); await status(page,'#access-settings-status','enabled');
  await page.locator('#profile-name').fill('Local only'); await page.locator('#profile-name').press('Tab');
  assert.equal(await page.locator('#sidebar-name').innerText(), 'Local only');
  const photo = await page.evaluate(() => { const c=document.createElement('canvas'); c.width=c.height=4; return c.toDataURL().split(',')[1]; });
  await page.locator('#profile-photo').setInputFiles({name:'local.png',mimeType:'image/png',buffer:Buffer.from(photo,'base64')});
  await page.getByRole('dialog', {name:'Edit profile photo'}).getByRole('button', {name:'Save', exact:true}).click();
  await page.waitForFunction(() => document.querySelector('#sidebar-photo').naturalWidth === 128);
  const src = await page.locator('#sidebar-photo').getAttribute('src');
  await page.locator('#profile-photo').setInputFiles({name:'not.png',mimeType:'image/png',buffer:Buffer.from('<svg/>')});
  await status(page,'#preferences-status','Photo not saved'); assert.equal(await page.locator('#sidebar-photo').getAttribute('src'),src);
  await page.locator('#theme').selectOption('system'); await page.emulateMedia({colorScheme:'dark'});
  await page.waitForFunction(() => getComputedStyle(document.body).backgroundColor === 'rgb(5, 5, 5)');
  await page.locator('#theme').selectOption('light');
  assert.equal(await page.locator('body').evaluate(el=>getComputedStyle(el).backgroundColor),'rgb(255, 255, 255)');
  const preview = page.getByRole('figure', {name:'Preview'});
  await preview.waitFor();
  const metrics = () => preview.evaluate(el => [getComputedStyle(el).backgroundColor,
    getComputedStyle(el.querySelector('.appearance-samples')).gap, getComputedStyle(el.querySelector('span')).fontSize]);
  assert.deepEqual(await metrics(), ['rgb(255, 255, 255)', '18px', '15px']);
  await page.locator('#density').selectOption('compact'); await page.locator('#text-size').selectOption('large');
  await page.locator('#theme').selectOption('dark');
  assert.deepEqual(await metrics(), ['rgb(5, 5, 5)', '6px', '19px']);
  await page.locator('#theme').selectOption('light');
  await page.locator('#images').selectOption('tap'); await page.locator('#links').selectOption('address');
  assert.equal(await page.getByRole('heading', {name:'Message actions'}).count(), 0);
  assert.equal(await page.locator('#settings-page input[id^="inline-"]').count(), 0);
  // Old installations may have hidden every action. Those values must not
  // hide actions in the new menu or cause other preferences to be reset.
  await page.evaluate(() => {
    for (const action of ['copy','favorite','edit','remove']) localStorage.setItem(`ferry.web.v1.inline-${action}`, 'false');
  });
  await page.reload(); await row(page,1).waitFor();
  assert.equal(await page.locator('#sidebar-name').innerText(), 'Local only');
  assert.equal(await page.locator('#sidebar-photo').getAttribute('src'),src);
  assert.equal(await row(page,1).locator('.sender').innerText(),'Peer');
  assert.equal(await row(page,1).locator('.message-text').evaluate(el=>getComputedStyle(el).fontSize),'19px');
  assert.equal(await page.locator('#messages').evaluate(el=>getComputedStyle(el).gap),'6px');
  assert.equal(await page.locator('ferry-link-preview').count(),0);
  assert.equal(requests.filter(x=>x === `GET /api/v1/files/${id(2)}`).length,1);
  await row(page,2).getByRole('button',{name:'Preview image'}).click(); await row(page,2).locator('figure:not(.is-loading) img').waitFor();
  assert.equal(await row(page,1).getByRole('button',{name:'Copy'}).count(),0);
  const actions = await openMessageActions(row(page,1));
  assert.equal(await actions.getByRole('button').count(),4);
  for (const name of ['Copy','Add to favorites','Edit','Delete']) await actions.getByRole('button',{name,exact:true}).waitFor();
  await actions.getByRole('button',{name:'Edit'}).click(); await row(page,1).locator('.edit-cancel').click();
  const fileActions = await openMessageActions(row(page,2));
  assert.equal(await fileActions.getByRole('button',{name:'Edit'}).count(),0);
  await Promise.all([decideConfirmation(page, false), clickMessageAction(row(page,1),'Delete')]);
  assert.equal(requests.some(x=>x.startsWith('DELETE')),false);
  await Promise.all([decideConfirmation(page), clickMessageAction(row(page,1),'Delete')]); await row(page,1).waitFor({state:'detached'});
  const other = await (await context()).newPage(); await other.goto(origin); await row(other,1).waitFor();
  assert.equal(await other.locator('.sidebar-brand #sidebar-name').innerText(),'Ferry'); await other.getByText('Repository handbook',{exact:true}).waitFor();
});

// Synthetic paste events have no UA insertion default. If the event isn't
// cancelled, use insertText to supply that default, preserving the selection.
async function paste(p, text) {
  const field = p.locator('#text'); await field.focus();
  const passthrough = await field.evaluate((el,s) => { const dt = new DataTransfer(); dt.setData('text/plain',s);
    return el.dispatchEvent(new ClipboardEvent('paste',{bubbles:true,cancelable:true,clipboardData:dt})); },text);
  if (passthrough) await p.keyboard.insertText(text);
  return passthrough;
}
test('paste uses the actual pasted UTF-8 bytes; Ask/Queue never send and opting out never truncates', async t => {
  const {page,files,posted} = await fixture(t); await settings(page);
  assert.equal(await page.locator('#group-files').isChecked(),true); assert.equal(await page.locator('#offer-long-paste').isChecked(),true);
  assert.equal(await page.locator('#long-paste').inputValue(),'ask'); await timeline(page);
  const exact = 'é'.repeat(32768), long = exact+'x';
  const draft = page.locator('#text'); await draft.fill('draft'); await draft.press('End');
  assert.equal(await paste(page,exact),true); assert.equal(await draft.inputValue(),'draft'+exact);
  await draft.fill('keep|replace|tail'); await draft.evaluate(el => el.setSelectionRange(5,12));
  const [, cancelDefault] = await Promise.all([decideConfirmation(page, false), paste(page,long)]);
  assert.equal(cancelDefault,false); assert.equal(await draft.inputValue(),'keep|'+long+'|tail');
  assert.equal(await page.locator('.file-chip').count(),0);
  await draft.fill('original');
  const [, acceptDefault] = await Promise.all([decideConfirmation(page), paste(page,long)]);
  assert.equal(acceptDefault,false); assert.equal(await draft.inputValue(),'original');
  assert.deepEqual(files,[]); assert.deepEqual(posted,[]);
  await page.locator('#send').click(); await page.locator('.file-chip').waitFor({state:'detached'});
  assert.match(files[0][0], /\.txt$/); assert.deepEqual(files[0].slice(1),[long,undefined]); assert.equal(await draft.inputValue(),'original');
  await settings(page); await page.locator('#long-paste').selectOption('queue'); await timeline(page);
  assert.equal(await paste(page,long),false); await page.locator('.remove-file').click(); assert.equal(files.length,1);
  await settings(page); await page.locator('#offer-long-paste').uncheck(); assert.equal(await page.locator('#long-paste').isDisabled(),true); await timeline(page);
  await draft.fill(''); assert.equal(await paste(page,long),true); await page.locator('#send').click(); await status(page,'#status','exceeds 64 KiB');
  assert.equal(await draft.inputValue(),long); assert.deepEqual(posted,[]);
});

test('a pending long paste cannot overwrite a changed draft or follow the user past disconnect', async t => {
  const {page,files,posted} = await fixture(t);
  const field = page.locator('#text'), dialog = page.locator('#app-confirm-dialog'), long = 'x'.repeat(65537);
  await field.fill('private draft'); assert.equal(await paste(page,long), false); await dialog.waitFor();
  assert.equal(await field.inputValue(), 'private draft'); assert.equal(await page.locator('.file-chip').count(), 0);
  await field.evaluate(el => { el.value = 'revised draft'; el.dispatchEvent(new Event('input', {bubbles:true})); });
  await page.locator('#app-confirm-cancel').click(); await dialog.waitFor({state:'hidden'});
  assert.equal(await field.inputValue(), 'revised draft'); assert.equal(await page.locator('.file-chip').count(), 0);

  assert.equal(await paste(page,long), false); await dialog.waitFor();
  await page.evaluate(() => {
    localStorage.removeItem('ferry_device_token');
    dispatchEvent(new StorageEvent('storage',{key:'ferry_device_token',storageArea:localStorage}));
  });
  await dialog.waitFor({state:'hidden'}); await page.locator('#access-form').waitFor();
  // Unlike an explicit Keep-as-text choice in an unchanged draft, invalidation does not insert.
  assert.equal(await field.inputValue(), ''); assert.equal(await page.locator('.file-chip').count(), 0);
  assert.deepEqual(files,[]); assert.deepEqual(posted,[]);
});

test('physical Enter, modified Enter, Shift and composing key events preserve intentional multiline input', async t => {
  const {page,posted} = await fixture(t); await row(page,1).waitFor();
  const field=page.locator('#text'); await field.fill('one'); await field.press('Shift+Enter'); await field.press('a'); await field.press('Enter');
  await page.waitForFunction(()=>!document.querySelector('#text').value); assert.deepEqual(posted,['one\na']);
  await settings(page); await page.locator('#enter-mode').selectOption('modifier'); await timeline(page);
  await field.fill('two'); await field.press('Enter'); await field.press('b');
  for (const opts of [{isComposing:true},{keyCode:229}]) {
    assert.equal(await field.evaluate((el,opts)=>el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',ctrlKey:true,bubbles:true,cancelable:true,...opts})),opts),true);
  }
  assert.equal(await field.inputValue(),'two\nb'); assert.equal(posted.length,1);
  await field.press('Control+Enter'); await page.waitForFunction(()=>!document.querySelector('#text').value);
  await field.fill('three'); await field.press('Meta+Enter'); await page.waitForFunction(()=>!document.querySelector('#text').value);
  assert.deepEqual(posted,['one\na','two\nb','three']);
});

test('only authoritative send members group; jumps open originals and recall selection stays per-file', async t => {
  const {page,requests} = await fixture(t,undefined,[file(2,'text/plain',batch),file(3,'text/plain'),file(4,'image/png',batch),file(5,'text/plain',id(32))]);
  const header = page.getByRole('button',{name:/Peer.*\b2 files\b/}); await header.waitFor();
  assert.equal(await header.getAttribute('aria-expanded'),'true'); await row(page,3).waitFor(); await row(page,5).waitFor();
  await row(page,4).locator('figure:not(.is-loading) img').waitFor();
  await row(page,4).press('Shift+F10'); await row(page,4).getByRole('button',{name:'Add to favorites'}).click();
  await row(page,4).locator('.favorite-action[aria-pressed="true"]').waitFor({state:'attached'}); await header.click();
  await page.locator('#favorites-button').click(); await page.locator('#favorites-results .go-to-message').click();
  await page.locator(`article[data-message-id="${id(4)}"]:focus`).waitFor(); assert.equal(await header.getAttribute('aria-expanded'),'true');
  await header.click(); await page.locator('#search-button').click(); await page.locator('#search-query').fill('part-4'); await page.locator('#search-submit').click();
  await page.locator('#search-results .go-to-message').click(); await page.locator(`article[data-message-id="${id(4)}"]:focus`).waitFor();
  await clickChatAction(page, '#select-messages'); await row(page,2).getByRole('checkbox').check();
  await settings(page); await page.locator('#group-files').uncheck(); await timeline(page);
  assert.equal(await row(page,2).getByRole('checkbox').isChecked(),true);
  const flat = () => page.locator('#messages > article').evaluateAll(els=>els.map(el=>el.dataset.messageId));
  assert.deepEqual(await flat(),[2,3,4,5].map(id));
  await settings(page); await page.locator('#group-files').check(); await timeline(page);
  assert.equal(await row(page,2).getByRole('checkbox').isChecked(),true);
  await Promise.all([decideConfirmation(page), page.locator('#recall-selected').click()]); await status(page,'#recall-result','Recalled 1 of 1');
  assert.deepEqual(requests.filter(s=>s.startsWith('DELETE')),[`DELETE /api/v1/messages/${id(2)}`]);
  assert.deepEqual(await flat(),[3,4,5].map(id));
});
