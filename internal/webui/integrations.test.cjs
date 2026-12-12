// Real controls and local verifier; synthetic device/API, no live credentials.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const base = '/api/v1/settings/integrations', id = 'a'.repeat(32);
const bearer = n => 'ferry_int_' + String(n).padStart(43, 'a');

async function fixture(t, site = 'http://localhost', before, withAI = false) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM}); t.after(() => browser.close());
  const page = await browser.newPage(); page.setDefaultTimeout(5000);
  const writes = [], errors = [], state = {reads: 0, row: null, issued: 0, enabled:false};
  const room = 'c'.repeat(32);
  page.on('pageerror', e => errors.push(e.message));
  const issue = () => {
    const token = bearer(++state.issued); state.row.last4 = token.slice(-4);
    return {...state.row, token};
  };
  await page.route('**/*', async route => {
    const req = route.request(), u = new URL(req.url()), p = u.pathname, method = req.method();
    const json = (body, status = 200) => route.fulfill({status, json:body});
    if (u.origin !== site || /ferry_int_|local-test-pass/.test(u.href + (req.postData() || ''))) {
      errors.push('Unexpected destination or credential in request'); return route.abort();
    }
    if (!p.startsWith('/api/')) return route.fulfill({path:path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
    if (p === '/api/v1/access') return json({password_required:false});
    if (p === '/api/v1/access/join' || p === '/api/v1/session') return route.fulfill({json:{device:{id:'me', name:'Test browser'}, token:'fixture-device'},
      headers:withAI ? {'X-Ferry-Local-AI':'1'} : {}});
    if (withAI && p === '/api/v1/settings/local-ai') {
      if (method === 'PUT') { writes.push({method,path:p,body:req.postData()}); state.enabled=req.postDataJSON().enabled; }
      return json({enabled:state.enabled,can_operate:true,online:false,revision:state.enabled?'r2':'r1',
        timeline_id:state.enabled?room:'',timeline_name:state.enabled?'Agent':'',commands:[]});
    }
    if (p === '/api/v1/messages') return json({messages:[], next_cursor:0});
    if (p === '/api/v1/settings/access') return json({password_required:false});
    if (p === '/api/v1/settings/file-limit') return json({max_file_bytes:536870912});
    if (p === '/api/v1/settings/link-previews') return json({enabled:false});
    assert.equal(req.headers().authorization, 'Bearer fixture-device');
    if (p === '/api/v1/settings/time-zone' && method === 'GET') return json({time_zone:'UTC'});
    if (p === '/api/v1/server/storage' && method === 'GET') return route.fulfill({status:404});
    // Like the server, a listed row names its issuing device; by default this browser.
    if (p === base && method === 'GET') { state.reads++; return json({tokens:state.row ? [{device_id:'me', device_name:'Test browser', ...state.row}] : []}); }
    writes.push({method, path:p, body:req.postData()});
    if (p === base && method === 'POST') { state.row = {...req.postDataJSON(), id}; return json(issue(), 201); }
    if (p === `${base}/${id}/regenerate` && method === 'POST') return json(issue());
    if (p === `${base}/${id}` && method === 'DELETE') { state.row = null; return route.fulfill({status:204}); }
    errors.push(`Unexpected ${method} route`); return route.abort();
  });
  if (before) await page.addInitScript(before);
  await page.goto(site); await page.locator('#settings-button').click();
  t.after(() => assert.deepEqual(errors, []));
  const el = suffix => page.locator('#integration-' + suffix);
  const open = () => page.getByRole('button', {name:'Manage API tokens', exact:true}).click();
  return {page, el, open, state, writes};
}

test('lazy token lifecycle, manual copy on LAN, separate confirmations and redaction', async t => {
  const {page, el, open, state, writes} = await fixture(t, 'http://192.168.1.51', () => { document.execCommand = () => false; });
  assert.equal(state.reads, 0); await open(); await el('new').click();
  assert.equal(state.reads, 1); assert.equal(writes.length, 0); assert.equal(await el('scope').inputValue(), 'read');
  assert.equal(await el('password').isVisible(), false);
  await el('scope').selectOption('read_write'); await el('name').fill('My script'); await el('apply').click();
  await el('secret').waitFor(); assert.equal(await el('secret').inputValue(), bearer(1));
  assert.deepEqual(JSON.parse(writes[0].body), {name:'My script', scope:'read_write'});
  await el('copy').click(); await el('status').filter({hasText:'Token selected'}).waitFor();
  assert.ok(await el('secret').evaluate(i => i === document.activeElement && i.selectionStart === 0 && i.selectionEnd === i.value.length));
  await el('done').click(); assert.equal(await el('secret').inputValue(), '');
  assert.match(await el('list').innerText(), /My script[\s\S]*Read and write[\s\S]*aaa1/);
  const rotate = page.getByRole('button', {name:/Regenerate My script/});
  await rotate.click(); await el('cancel').click(); assert.equal(writes.length, 1);
  await rotate.click(); await el('apply').click(); await el('secret').waitFor(); assert.equal(await el('secret').inputValue(), bearer(2));
  await page.keyboard.press('Escape'); assert.equal(await el('secret').inputValue(), '');
  await open(); const revoke = page.getByRole('button', {name:/Revoke My script ending in aaa2/});
  await revoke.click(); await el('cancel').click(); assert.equal(writes.length, 2);
  await revoke.click(); await el('apply').click(); await el('status').filter({hasText:'Token revoked'}).waitFor();
  assert.equal(await el('list').locator('li').count(), 0);
  assert.deepEqual(writes.slice(1), [
    {method:'POST', path:`${base}/${id}/regenerate`, body:null}, {method:'DELETE', path:`${base}/${id}`, body:null},
  ]);
  assert.equal(await page.evaluate(() => /ferry_int_/.test(JSON.stringify([localStorage, sessionStorage]) + document.body.innerText)), false);
});

test('every device lists every token with its issuer and last use; only the issuer regenerates', async t => {
  const {page, el, open, state, writes} = await fixture(t);
  state.row = {id, name:'Phone script', scope:'read', last4:'aaaa', device_id:'b'.repeat(32), device_name:'Old Phone',
    last_used_at:'2026-12-04T13:40:00.123456789Z'};
  await open(); await el('list').locator('li').waitFor();
  assert.match(await el('list').innerText(), /Phone script[\s\S]*Ending in aaaa · Issued by Old Phone · Last used /);
  assert.equal(await page.getByRole('button', {name:/Regenerate Phone script/}).count(), 0);
  await page.getByRole('button', {name:/Revoke Phone script ending in aaaa/}).click();
  assert.match(await el('review').innerText(), /Issued by Old Phone/);
  await el('apply').click(); await el('status').filter({hasText:'Token revoked'}).waitFor();
  assert.deepEqual(writes, [{method:'DELETE', path:`${base}/${id}`, body:null}]);
});

test('a hidden tab discards late issuance; unknown writes require a list read, never a replay', async t => {
  const {page, el, open, state, writes} = await fixture(t, undefined, () => {
    window.addEventListener('fixture-hide-tab', () => {
      Object.defineProperty(document, 'hidden', {value:true, configurable:true}); document.dispatchEvent(new Event('visibilitychange'));
      delete document.hidden; document.dispatchEvent(new Event('visibilitychange'));
    });
    const fetch = window.fetch;
    window.fetch = async (url, options) => {
      const res = await fetch(url, options);
      if (String(url).endsWith('/settings/integrations') && options.method === 'POST') {
        const json = res.json.bind(res);
        res.json = async () => {
          const data = await json(); document.body.dataset.held = 'yes';
          await new Promise(resolve => window.addEventListener('release-token', resolve, {once:true}));
          delete document.body.dataset.held; return data;
        };
      }
      return res;
    };
  });
  await open(); await el('new').click(); await el('name').fill('Script'); await el('apply').click();
  await page.locator('body[data-held]').waitFor();
  await page.evaluate(() => window.dispatchEvent(new Event('fixture-hide-tab')));
  await el('dialog').waitFor({state:'hidden'}); await open();
  assert.equal(state.reads, 1, 'do not list ahead of a submitted write');
  await page.evaluate(() => window.dispatchEvent(new Event('release-token')));
  await el('list').filter({hasText:'Script'}).waitFor(); assert.equal(await el('secret').inputValue(), '');
  let attempts = 0;
  await page.route(`**${base}/${id}/regenerate`, route => {
    attempts++; return route.fulfill({status:200, json:{...state.row, token:bearer(2)}}); // last4 does not match
  });
  await page.getByRole('button', {name:/Regenerate Script/}).click(); await el('apply').click();
  await el('status').filter({hasText:'Change not confirmed'}).waitFor();
  assert.equal(await el('new').isDisabled(), true); assert.equal(await el('secret').inputValue(), '');
  await el('refresh').click(); await el('list').filter({hasText:'Script'}).waitFor();
  assert.deepEqual([attempts, writes.length, state.reads], [1, 1, 3]);
});

test('malformed lists cannot authorize writes, and locking clears an open reveal', async t => {
  const {page, el, open, writes} = await fixture(t);
  await page.route(`**${base}`, route => route.fulfill({json:{tokens:[{id:'../devices', name:'Script', scope:'read', last4:'aaaa'}]}}), {times:1});
  await open(); await el('status').filter({hasText:'Could not load tokens'}).waitFor();
  assert.equal(await el('new').isDisabled(), true); assert.deepEqual(writes, []);
  await el('refresh').click(); await el('new').click(); await el('name').fill('Script'); await el('apply').click();
  await el('secret').waitFor(); assert.equal(await el('secret').inputValue(), bearer(1));
  await page.evaluate(() => {
    localStorage.setItem('ferry.local-lock.v1', 'unreadable');
    dispatchEvent(new StorageEvent('storage', {storageArea:localStorage, key:'ferry.local-lock.v1'}));
  });
  await el('dialog').waitFor({state:'hidden'}); assert.equal(await el('secret').inputValue(), '');
  // A changed lock invalidates token authorization without relocking an already open tab.
  assert.equal(await el('dialog').evaluate(d => d.open), false);
});

test('fresh verifier gates every operation; cancel, navigation, changed verifier and identity invalidate late proofs', async t => {
  const {page, el, open, writes} = await fixture(t, undefined, () => {
    const derive = SubtleCrypto.prototype.deriveBits;
    SubtleCrypto.prototype.deriveBits = async function(...args) {
      const bits = await derive.apply(this, args);
      if (document.body.dataset.hold) {
        document.body.dataset.held = 'yes';
        await new Promise(resolve => window.addEventListener('release-proof', resolve, {once:true}));
        delete document.body.dataset.held; delete document.body.dataset.hold;
      }
      return bits;
    };
  });
  await page.locator('#lock-new').fill('local-test-pass'); await page.locator('#lock-save').click();
  await page.locator('#lock-status').filter({hasText:'saved'}).waitFor();
  await open(); await el('new').click(); await el('name').fill('Script');
  await el('password').fill('wrong'); await el('apply').click(); await el('status').filter({hasText:'Nothing was sent'}).waitFor();
  assert.equal(await el('password').inputValue(), ''); assert.deepEqual(writes, []);
  await el('password').fill('local-test-pass'); await el('apply').click(); await el('secret').waitFor();
  await el('done').click();
  for (const boundary of ['cancel', 'navigation', 'verifier', 'identity']) {
    await page.getByRole('button', {name:/Regenerate Script/}).click();
    assert.equal(await el('apply').isDisabled(), true);
    await el('password').fill('local-test-pass'); await page.locator('body').evaluate(b => b.dataset.hold = 'yes');
    await el('apply').click(); await page.locator('body[data-held]').waitFor();
    assert.equal(await el('password').inputValue(), '');
    if (boundary === 'cancel') await el('cancel').click();
    else if (boundary === 'navigation') await page.locator('#timeline-button').dispatchEvent('click');
    else await page.evaluate(key => { document.body.dataset.original = localStorage[key]; localStorage.removeItem(key); },
      boundary === 'identity' ? 'ferry_device_token' : 'ferry.local-lock.v1'); // Earlier than the storage event.
    await page.evaluate(() => window.dispatchEvent(new Event('release-proof')));
    await page.locator('body[data-held]').waitFor({state:'detached'});
    if (boundary !== 'cancel') {
      await el('dialog').waitFor({state:'hidden'});
      if (boundary === 'navigation') await page.locator('#settings-button').click();
      else await page.evaluate(key => { localStorage[key] = document.body.dataset.original; delete document.body.dataset.original; },
        boundary === 'identity' ? 'ferry_device_token' : 'ferry.local-lock.v1');
      await open();
    }
    assert.equal(writes.length, 1); assert.equal(await el('secret').inputValue(), '');
  }
  await page.getByRole('button', {name:/Regenerate Script/}).click();
  await el('password').fill('local-test-pass'); await el('apply').click(); await el('secret').waitFor();
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', {persisted:true})));
  await el('dialog').waitFor({state:'hidden'}); assert.equal(await el('secret').inputValue(), '');
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted:true})));
  await page.locator('#unlock-password').fill('local-test-pass'); await page.locator('#unlock-form button').click();
  await page.locator('#settings-button').click(); await open(); await page.getByRole('button', {name:/Revoke Script/}).click();
  assert.equal(await el('apply').isDisabled(), true); assert.equal(await el('password').inputValue(), '');
  await el('password').fill('local-test-pass'); await el('apply').click(); await el('status').filter({hasText:'Token revoked'}).waitFor();
  assert.equal(writes.length, 3);
});

test('AI compatibility and issuing its token are separate decisions; peers can revoke but cannot regenerate', async t => {
  const {page,el,state,writes} = await fixture(t,undefined,undefined,true);
  await page.locator('#ai-enabled:not([disabled])').check();
  await page.locator('#ai-token').waitFor();
  assert.deepEqual(writes.map(w=>w.path),['/api/v1/settings/local-ai']);
  assert.equal(state.row,null,'enabling never creates a credential or prompt');
  await page.locator('#ai-token').click();
  await el('apply').filter({hasText:'Generate AI token'}).click();
  await el('secret').waitFor();
  assert.equal(await el('secret').getAttribute('type'),'password');
  assert.equal(await el('secret').inputValue(),bearer(1));
  assert.deepEqual(JSON.parse(writes[1].body),{name:'AI connector',scope:'ai_bridge',timeline_id:'c'.repeat(32)});
  await el('done').click(); await el('close').click();
  state.row.device_id='b'.repeat(32); state.row.device_name='Connector phone';
  await page.locator('#ai-refresh').click(); await page.locator('#ai-token').click();
  await el('list').locator('li').waitFor();
  assert.match(await el('list').innerText(),/Issued by Connector phone/);
  assert.equal(await el('list').getByRole('button',{name:/Regenerate/}).count(),0);
  await el('list').getByRole('button',{name:/Revoke/}).click();
  assert.match(await el('review').innerText(),/Issued by Connector phone/);
  await el('apply').click(); await el('status').filter({hasText:'Token revoked'}).waitFor();
  assert.equal(state.row,null);
  assert.equal(await el('secret').inputValue(),'');
  assert.equal(writes.some(w=>w.path.includes('/interactions')),false);
});
