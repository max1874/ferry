// Real Chromium and the embedded assets; controlled API responses and a recorded
// Notification stub (no OS notifications, no live server, no stored user data).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {decideConfirmation} = require('./confirmation-test.cjs');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const api = '/api/v1/', localhost = 'http://localhost';
const W = 'a'.repeat(32), T = 'b'.repeat(32), M = 'd'.repeat(32);
const hex = n => n.toString(16).padStart(32, '0');
const device = {id:'me', name:'This browser'};
const headers = {'X-Ferry-Timelines':'1', 'X-Ferry-History':'1', 'X-Ferry-Local-AI':'1'};

async function fixture(t, {site = localhost, permission = 'granted', answer = 'granted', supported = true, prefs = {}} = {}) {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const f = {close:() => browser.close(), seq:0, edits:0, recalls:0, calls:[], errors:[], unexpected:[], interactions:[], fail:new Map(),
    rooms:[{id:'default', name:'Default'}, {id:W, name:'Work'}, {id:T, name:'Travel'}, {id:M, name:'Agent', protected:true}],
    rows:new Map([['default', []], [W, []], [T, []], [M, []]])};
  const ctx = await browser.newContext({viewport:{width:1280, height:840}});
  // The app needs a secure context. Grant the real permission there too, although the
  // headless shell still reports "denied": the recording stub below owns the permission state.
  if (site === localhost) await ctx.grantPermissions(['notifications'], {origin:site});
  await ctx.addInitScript(({permission, answer, supported, prefs}) => {
    for (const [key, value] of Object.entries(prefs)) localStorage.setItem(`ferry.web.v1.${key}`, JSON.stringify(value));
    // Deterministic app poll ticks, and a clock for the 15-second notification cadence.
    const interval = window.setInterval;
    window.setInterval = (fn, ms, ...args) => ms === 1500 ? (window.addEventListener('fixture-poll', () => fn()), 0) : interval(fn, ms, ...args);
    let now = 1e6;
    performance.now = () => now;
    window.addEventListener('fixture-advance', event => { now += event.detail; });
    // Every request the app starts, recorded synchronously.
    const realFetch = window.fetch, fetches = window.__fetches = [];
    window.fetch = (input, init) => { fetches.push(String(input)); return realFetch(input, init); };
    // This tab's visibility and window focus.
    const view = {hidden:false, focus:true};
    Object.defineProperty(Document.prototype, 'hidden', {configurable:true, get: () => view.hidden});
    Object.defineProperty(Document.prototype, 'visibilityState', {configurable:true, get: () => view.hidden ? 'hidden' : 'visible'});
    Document.prototype.hasFocus = () => view.focus && !view.hidden;
    window.__setView = (hidden, focus) => {
      const changed = view.hidden !== hidden;
      Object.assign(view, {hidden, focus});
      if (changed) document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event(focus ? 'focus' : 'blur'));
    };
    // Activating a notification: the browser brings the tab forward a moment later.
    window.focus = () => setTimeout(() => window.__setView(false, true));
    window.__channel = [];
    new BroadcastChannel('ferry.notifications.v1').onmessage = event => window.__channel.push(event.data);
    const real = window.Notification;
    const notes = window.__notes = [], perm = window.__perm = {state:permission, answer, asks:[], real:real?.permission};
    if (!supported) { delete window.Notification; return; }
    window.Notification = class extends EventTarget {
      static get permission() { return perm.state; }
      static requestPermission() {
        perm.asks.push(navigator.userActivation.isActive);
        perm.state = perm.answer; return Promise.resolve(perm.state);
      }
      constructor(title, options = {}) {
        super(); Object.assign(this, {title, body:options.body ?? '', tag:options.tag, closed:false}); notes.push(this);
      }
      close() { this.closed = true; }
    };
  }, {permission, answer, supported, prefs});
  await ctx.route('**/*', async route => {
    const req = route.request(), u = new URL(req.url()), p = u.pathname, q = u.searchParams, method = req.method();
    if (u.origin !== site) { f.unexpected.push(u.href); return route.abort(); }
    if (!p.startsWith(api)) return route.fulfill({path:path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
    f.calls.push(`${method} ${p}${u.search}`);
    const json = (body, extra = {}) => route.fulfill({json:body, ...extra});
    if (p === `${api}access`) return json({password_required:false});
    if (p === `${api}access/join`) return json({token:'device-token', device}, {status:201, headers});
    if (p === `${api}session`) return json({device}, {headers});
    if (p === `${api}server/storage`) return route.fulfill({status:404});
    if (p === `${api}timelines` && method === 'GET') return json({timelines:f.rooms});
    if (p === `${api}settings/local-ai`) return json({enabled:true, can_operate:true, online:true, revision:'r1', timeline_id:M, timeline_name:'Agent', commands:[]});
    if (p === `${api}settings/link-previews`) return json({enabled:false});
    if (p === `${api}settings/access`) return json({password_required:false});
    if (p === `${api}settings/file-limit`) return json({max_file_bytes:536870912});
    if (p === `${api}settings/integrations`) return json({tokens:[]});
    if (p === `${api}settings/time-zone` && method === 'GET') return json({time_zone:'UTC'});
    const scoped = p.match(/^\/api\/v1\/timelines\/(default|[a-f0-9]{32})(?:\/(.+))?$/);
    const id = scoped ? scoped[1] : 'default', rest = scoped ? scoped[2] || '' : p.slice(api.length);
    if (f.fail.has(id) && rest === 'messages') return json({error:{message:'Rejected'}}, {status:f.fail.get(id)});
    if (!f.rooms.some(r => r.id === id)) return json({error:{code:'timeline_not_found', message:'Timeline removed'}}, {status:404});
    if (rest.endsWith('/ai/progress') || rest === 'ai/progress') return json({error:{message:'none'}}, {status:404});
    if (rest === 'interactions' && method === 'POST') {
      const body = req.postDataJSON(); f.interactions.push(body); return json({id:body.id, state:'queued'});
    }
    if (rest.startsWith('interactions/')) return json({id:rest.split('/')[1], state:'queued'});
    if (rest === 'messages' && method === 'GET') {
      const rows = f.rows.get(id), live = rows.filter(m => !m.recalled);
      const top = rows.at(-1)?.sequence || 0, recallTop = Math.max(0, ...rows.map(m => m.recalled || 0));
      const editTop = Math.max(0, ...rows.map(m => m.edit_sequence || 0));
      if (q.get('history') === 'timeline') {
        const limit = Number(q.get('limit')), before = Number(q.get('before')) || Infinity;
        const older = live.filter(m => m.sequence < before), page = older.slice(-limit).reverse(), more = older.length > limit;
        return json({messages:page, has_more:more, next_before:more ? page.at(-1).sequence : 0, next_cursor:top,
          next_retraction_cursor:recallTop, next_edit_cursor:editTop, next_favorite_cursor:0, favorite_changes:[]});
      }
      const after = Number(q.get('after')), limit = Number(q.get('limit')), recallAfter = Number(q.get('after_retraction') || 0);
      const page = (q.get('live_only') === '1' ? live : rows).filter(m => m.sequence > after).slice(0, limit);
      const body = {messages:page, next_cursor:page.at(-1)?.sequence ?? Math.max(after, 0),
        retracted_ids:rows.filter(m => m.recalled > recallAfter).map(m => m.id), next_retraction_cursor:Math.max(recallAfter, recallTop)};
      if (q.has('after_edit')) {
        const editAfter = Number(q.get('after_edit'));
        Object.assign(body, {edited_messages:rows.filter(m => m.edit_sequence > editAfter && !m.recalled), next_edit_cursor:Math.max(editAfter, editTop)});
      }
      if (q.has('after_favorite')) Object.assign(body, {favorite_changes:[], next_favorite_cursor:Number(q.get('after_favorite'))});
      return json(body);
    }
    f.unexpected.push(`${method} ${p}`); return json({error:{message:'Unexpected route'}}, {status:404});
  });
  f.add = (room, {own = false, agent = false, file = '', text = 'Hello from the phone'} = {}) => {
    const n = ++f.seq, m = {id:hex(n), sequence:n, kind:file ? 'file' : 'text', sender_name:agent ? 'pi' : own ? device.name : 'Peer phone',
      sender_kind:own ? 'browser' : 'android', is_current_device:own, created_at:'2026-11-28T12:00:00Z'};
    if (agent) m.agent = true;
    if (file) m.file = {name:file, media_type:'application/pdf', size:3, download_url:`/api/v1/files/${hex(n)}`};
    else m.text = text;
    f.rows.get(room).push(m); return m;
  };
  f.edit = (m, text) => { m.text = text; m.edit_sequence = ++f.edits; m.edited_by = 'Peer phone'; };
  f.recall = m => { m.recalled = ++f.recalls; };
  f.open = async (query = '') => {
    const page = await ctx.newPage(); page.setDefaultTimeout(8000);
    page.on('pageerror', error => f.errors.push(error.message));
    await page.goto(site + '/' + query); await page.locator('#composer').waitFor({state:'attached'});
    await page.locator('#connection').filter({hasText:'Local'}).waitFor();
    await page.waitForFunction(() => !document.querySelector('#welcome-guide').hidden); // The opening history page arrived.
    return page;
  };
  t.after(() => { assert.deepEqual(f.errors, []); assert.deepEqual(f.unexpected, []); });
  return f;
}

const advance = page => page.evaluate(() => dispatchEvent(new CustomEvent('fixture-advance', {detail:15000})));
const poll = page => page.evaluate(() => dispatchEvent(new Event('fixture-poll')));
const tick = async page => { await advance(page); await poll(page); };
const fetches = (page, needle) => page.evaluate(n => window.__fetches.filter(u => u.includes(n)).length, needle);
const notes = page => page.evaluate(() => window.__notes.map(({title, body, tag, closed}) => ({title, body, tag, closed})));
const waitNotes = (page, n) => page.waitForFunction(n => window.__notes.length >= n, n);
const setView = (page, hidden, focus = !hidden) => page.evaluate(([h, f]) => window.__setView(h, f), [hidden, focus]);
const click = (page, i) => page.evaluate(i => window.__notes[i].dispatchEvent(new Event('click')), i);
const feed = id => `/api/v1/timelines/${id}/messages?after=`, seed = id => `/api/v1/timelines/${id}/messages?history=timeline&limit=1`;
// Tick until the app has started one more read of this kind; a round still in flight skips a tick.
async function read(page, needle, ticks = tick) {
  const before = await fetches(page, needle);
  for (let i = 0; i < 100; i++) {
    await ticks(page);
    if (await fetches(page, needle) > before) return;
    await page.waitForTimeout(20);
  }
  throw new Error(`No new request for ${needle}`);
}
// The first sight seeds the cursor; the next read proves the seed completed.
async function seeded(page, id) { await read(page, seed(id)); await read(page, feed(id)); }
const section = page => page.locator('#settings-page').getByRole('region', {name:'Notifications', exact:true});
const openSettings = async page => { await page.locator('#settings-button').click(); await section(page).waitFor(); };

test('defaults: Agent replies on, everything else off; the section follows Writing and sending and keeps local choices', async t => {
  const f = await fixture(t);
  const page = await f.open();
  assert.equal(await page.evaluate(() => [window.isSecureContext, Notification.permission].join()), 'true,granted');
  await openSettings(page);
  const group = page.locator('#settings-page').getByRole('region', {name:/^Timeline & sending$/i});
  assert.deepEqual(await group.locator(':scope > section h3').allInnerTexts(), ['Timeline content', 'Timeline features', 'Writing and sending', 'Notifications']);
  const s = section(page), agent = s.getByLabel('Agent replies', {exact:true}), messages = s.getByLabel('New messages', {exact:true});
  const preview = s.getByLabel('Show message preview', {exact:true});
  assert.equal(await agent.isChecked(), true); assert.equal(await messages.isChecked(), false); assert.equal(await preview.isChecked(), false);
  assert.ok(await s.getByText('Notify when the Agent replies and you aren’t viewing its timeline.', {exact:true}).isVisible());
  assert.ok(await s.getByText('Notify for messages from your other devices.', {exact:true}).isVisible());
  assert.ok(await s.getByText('Works while a Ferry tab is open in this browser, including in the background, where the browser may delay checks.', {exact:true}).isVisible());
  // Dependent choices stay visible but disabled while New messages is off, like other settings.
  for (const name of ['Timelines', 'Notify for']) assert.equal(await s.getByRole('combobox', {name, exact:true}).isDisabled(), true);
  assert.equal(await page.locator('#notify-status').innerText(), '');
  await messages.check();
  for (const name of ['Timelines', 'Notify for']) assert.equal(await s.getByRole('combobox', {name, exact:true}).isEnabled(), true);
  assert.equal(await s.getByRole('combobox', {name:'Timelines', exact:true}).inputValue(), 'all');
  assert.equal(await s.getByRole('combobox', {name:'Notify for', exact:true}).inputValue(), 'all');
  assert.deepEqual(await s.getByRole('combobox', {name:'Notify for', exact:true}).locator('option').allInnerTexts(), ['Messages and files', 'Files only']);
  assert.equal(await s.getByRole('group', {name:'Timelines to notify for'}).isVisible(), false);
  await s.getByRole('combobox', {name:'Timelines', exact:true}).selectOption('selected');
  const list = s.getByRole('group', {name:'Timelines to notify for'});
  assert.deepEqual(await list.locator('label').allInnerTexts(), ['Default', 'Work', 'Travel', 'Agent']);
  assert.ok((await list.getByRole('checkbox').evaluateAll(boxes => boxes.map(b => b.checked))).every(c => !c));
  await list.getByLabel('Travel', {exact:true}).check();
  await s.getByRole('combobox', {name:'Notify for', exact:true}).selectOption('files');
  for (const width of [1280, 320]) {
    await page.setViewportSize({width, height:840}); await s.scrollIntoViewIfNeeded();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    const layout = await list.evaluate(list => ({left:list.getBoundingClientRect().left,
      rows:[...list.children].map(label => { const r=label.getBoundingClientRect(); return {left:r.left, top:r.top, bottom:r.bottom}; })}));
    assert.ok(layout.rows[0].left > layout.left, 'selected timelines are indented beneath the scope');
    for (let i = 1; i < layout.rows.length; i++) {
      assert.ok(Math.abs(layout.rows[i].left - layout.rows[0].left) < 1, 'timeline choices share one column');
      assert.ok(layout.rows[i].top >= layout.rows[i-1].bottom, 'each timeline has its own row');
    }
    if (process.env.FERRY_SCREENSHOTS) await s.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, `settings-notifications-${width}.png`)});
  }
  assert.deepEqual(await page.evaluate(() => Object.fromEntries(Object.keys(localStorage).filter(k => k.includes('notify')).map(k => [k, localStorage[k]]))), {
    'ferry.web.v1.notify-new-messages':'true', 'ferry.web.v1.notify-timelines':'"selected"',
    'ferry.web.v1.notify-selected':`["${T}"]`, 'ferry.web.v1.notify-for':'"files"'});
  await page.reload(); await page.locator('#connection').filter({hasText:'Local'}).waitFor(); await openSettings(page);
  assert.equal(await messages.isChecked(), true); assert.equal(await list.getByLabel('Travel', {exact:true}).isChecked(), true);
  assert.equal(await list.getByLabel('Work', {exact:true}).isChecked(), false);
  assert.deepEqual(await page.evaluate(() => window.__perm.asks), [], 'an already granted permission is never requested');
});

test('an Agent reply notifies while another timeline is open; history, own messages and other devices’ prompts do not', async t => {
  const f = await fixture(t);
  f.add(M, {agent:true, text:'An earlier answer'}); f.add(W, {text:'Work history'});
  const page = await f.open();
  await seeded(page, M);
  f.add(M, {own:true, text:'My prompt'}); f.add(M, {text:'A prompt from my phone'});
  await read(page, feed(M));
  const reply = f.add(M, {agent:true, text:'Here is the answer'});
  await read(page, feed(M)); await waitNotes(page, 1);
  assert.deepEqual(await notes(page), [{title:'The Agent replied', body:'', tag:`ferry-timeline-${M}`, closed:false}]);
  assert.ok(f.calls.some(c => c.includes(`timelines/${M}/messages?after=${reply.sequence - 1}&`)));
  // New messages is off: no other timeline is read, and the open one only through its own feed.
  assert.equal(await fetches(page, `/timelines/${W}/`), 0); assert.equal(await fetches(page, `/timelines/${T}/`), 0);
  assert.equal(await fetches(page, seed('default')), 0);
});

test('the viewed timeline never notifies; unfocused or hidden it does through its own feed; edits and recalls never; Settings → chat on click', async t => {
  const f = await fixture(t, {prefs:{'notify-new-messages':true}});
  const old = f.add(W, {text:'Already here'});
  const page = await f.open(`?timeline=${W}`);
  const shows = text => page.locator('#messages .message-text').filter({hasText:text}).waitFor();
  f.add(W, {text:'Seen while viewing'});
  await poll(page); await shows('Seen while viewing');
  await setView(page, false, false); // Visible behind another window.
  f.add(W, {text:'Arrived while unfocused'});
  await poll(page); await shows('Arrived while unfocused'); await waitNotes(page, 1);
  assert.deepEqual(await notes(page), [{title:'New message in Work', body:'', tag:`ferry-timeline-${W}`, closed:false}]);
  await setView(page, false, true);
  assert.equal((await notes(page))[0].closed, true, 'viewing the timeline again retires its notification');
  await openSettings(page);
  await setView(page, true);
  const feedReads = await fetches(page, `/timelines/${W}/messages?after=`);
  f.edit(old, 'Edited elsewhere'); f.recall(f.add(W, {text:'Recalled at once'})); f.add(W, {own:true, text:'Sent by this browser'});
  // The chat is behind Settings: wait for the rows to be mounted, not shown.
  await poll(page); await page.locator('#messages .message-text').filter({hasText:'Edited elsewhere'}).waitFor({state:'attached'});
  f.add(W, {file:'report.pdf'});
  await poll(page); await page.locator('#messages').getByText('report.pdf').first().waitFor({state:'attached'}); await waitNotes(page, 2);
  assert.equal((await notes(page)).length, 2, 'the edit, the recall and this device’s message never notified');
  assert.ok(await fetches(page, `/timelines/${W}/messages?after=`) >= feedReads + 2, 'a hidden tab keeps reading for an enabled notification');
  assert.equal(await fetches(page, seed(W)), 0, 'the open timeline is never read twice');
  await click(page, 1);
  await page.locator('#conversation').waitFor();
  assert.equal(await page.locator('#settings-page').isVisible(), false);
  assert.equal(page.url(), `${localhost}/?timeline=${W}`);
});

test('a hidden tab stops reading the open feed unless a notification needs it', async t => {
  const f = await fixture(t);
  const page = await f.open();
  await seeded(page, M);
  const unscoped = '/api/v1/messages?after=';
  await setView(page, true);
  const before = await fetches(page, unscoped);
  for (let i = 0; i < 3; i++) await tick(page);
  assert.equal(await fetches(page, unscoped), before, 'Agent replies alone do not need the Default feed');
  await setView(page, false); await openSettings(page);
  await section(page).getByLabel('New messages', {exact:true}).check();
  await setView(page, true);
  await poll(page);
  assert.equal(await fetches(page, unscoped), before + 1);
  await setView(page, false);
  for (const label of ['New messages', 'Agent replies']) await section(page).getByLabel(label, {exact:true}).uncheck();
  await setView(page, true);
  const off = await fetches(page, '/messages?');
  for (let i = 0; i < 3; i++) await tick(page);
  assert.equal(await fetches(page, '/messages?'), off, 'nothing is read in the background with every option off');
});

test('New messages: selected timelines only, files only, and never a recalled or own file', async t => {
  const f = await fixture(t, {prefs:{'notify-agent-replies':false, 'notify-new-messages':true, 'notify-timelines':'selected', 'notify-selected':[T], 'notify-for':'files'}});
  const page = await f.open();
  await seeded(page, T);
  f.add(T, {text:'Text is not a file'}); f.add(W, {file:'work.pdf'}); f.add(M, {agent:true, text:'Agent is off'});
  f.recall(f.add(T, {file:'recalled.pdf'})); f.add(T, {own:true, file:'mine.pdf'});
  await read(page, feed(T));
  f.add(T, {file:'boarding-pass.pdf'});
  await read(page, feed(T)); await waitNotes(page, 1);
  assert.deepEqual(await notes(page), [{title:'New message in Travel', body:'', tag:`ferry-timeline-${T}`, closed:false}]);
  for (const id of [W, M]) assert.equal(await fetches(page, `/timelines/${id}/`), 0, `${id} is not watched`);
});

test('preview is off by default; on it shows sender and 100 characters or the filename; a local lock hides it', async t => {
  const f = await fixture(t, {prefs:{'notify-new-messages':true}});
  const page = await f.open();
  await seeded(page, T);
  const long = `First line\n\n${'x'.repeat(120)}`;
  f.add(T, {text:long});
  await read(page, feed(T)); await waitNotes(page, 1);
  assert.deepEqual((await notes(page))[0], {title:'New message in Travel', body:'', tag:`ferry-timeline-${T}`, closed:false});
  await openSettings(page); await section(page).getByLabel('Show message preview', {exact:true}).check();
  assert.equal(await page.locator('#notify-lock-note').isVisible(), false);
  f.add(T, {text:long});
  await read(page, feed(T)); await waitNotes(page, 2);
  assert.deepEqual((await notes(page))[1], {title:'Peer phone · Travel', body:`First line ${'x'.repeat(89)}…`, tag:`ferry-timeline-${T}`, closed:false});
  f.add(T, {file:'holiday-photos.zip'});
  await read(page, feed(T)); await waitNotes(page, 3);
  assert.equal((await notes(page))[2].body, 'holiday-photos.zip');
  // A configured lock (this opening is already unlocked) never shows a preview.
  await page.evaluate(() => localStorage.setItem(FerryLocalLock.key, '{"v":1}'));
  await poll(page); await page.locator('#notify-lock-note').filter({hasText:'Previews stay hidden while a local app lock is set.'}).waitFor();
  f.add(M, {agent:true, text:'Secret answer'}); f.add(T, {text:'Secret text'});
  await read(page, feed(M)); await waitNotes(page, 5);
  assert.deepEqual((await notes(page)).slice(3).map(({title, body}) => [title, body]), [['New message in Travel', ''], ['The Agent replied', '']]);
});

test('notification switches review unsaved attachments and retain the local text draft on return', async t => {
  const f = await fixture(t);
  const page = await f.open();
  await seeded(page, M);
  await page.locator('#text').fill('Unsent draft');
  await page.locator('#file').setInputFiles({name:'unsent.txt', mimeType:'text/plain', buffer:Buffer.from('Not saved in the local draft')});
  await setView(page, true);
  f.add(M, {agent:true, text:'Reply one'});
  await read(page, feed(M)); await waitNotes(page, 1);
  let decision = decideConfirmation(page, false);
  await click(page, 0);
  assert.match(await decision, /text draft stays saved on this device/);
  assert.equal((await notes(page))[0].closed, true);
  assert.equal(page.url(), `${localhost}/`); assert.equal(await page.locator('#text').inputValue(), 'Unsent draft');
  await page.locator('.remove-file').click();
  await setView(page, true);
  f.add(M, {agent:true, text:'Reply two'});
  await read(page, feed(M)); await waitNotes(page, 2);
  await click(page, 1);
  await page.waitForURL(`${localhost}/?timeline=${M}`);
  await page.locator('#messages .message-text').filter({hasText:'Reply two'}).waitFor();
  assert.equal(await page.locator('#text').inputValue(), '');
  await page.locator('#timeline-select').selectOption('default');
  await page.waitForURL(url => url.origin === localhost && url.pathname === '/' &&
    [null, 'default'].includes(url.searchParams.get('timeline')));
  await page.locator('#composer').waitFor();
  assert.equal(await page.locator('#timeline-select').inputValue(), 'default');
  assert.equal(await page.locator('#text').inputValue(), 'Unsent draft');
  assert.deepEqual(f.interactions, [], 'restoring a draft never invokes the Agent');
});

test('lock and session loss close notifications and stop every read', async t => {
  const f = await fixture(t);
  const page = await f.open();
  await seeded(page, M);
  f.add(M, {agent:true});
  await read(page, feed(M)); await waitNotes(page, 1);
  await page.evaluate(() => {
    localStorage.setItem(FerryLocalLock.key, '{"v":1}');
    dispatchEvent(new PageTransitionEvent('pagehide', {persisted:true})); dispatchEvent(new PageTransitionEvent('pageshow', {persisted:true}));
  });
  await page.locator('#local-gate').waitFor();
  assert.equal((await notes(page))[0].closed, true);
  const reads = await fetches(page, '/messages?');
  f.add(M, {agent:true}); for (let i = 0; i < 3; i++) await tick(page);
  assert.equal(await fetches(page, '/messages?'), reads); assert.equal((await notes(page)).length, 1);

  await page.evaluate(() => localStorage.removeItem(FerryLocalLock.key)); // A new tab opens without the gate.
  const other = await f.open();
  await seeded(other, M);
  f.add(M, {agent:true});
  await read(other, feed(M)); await waitNotes(other, 1);
  f.fail.set(M, 401);
  await read(other, feed(M));
  await other.locator('#access-error').filter({hasText:'This device is no longer connected.'}).waitFor();
  assert.equal((await notes(other))[0].closed, true);
});

test('another focused tab viewing the timeline suppresses the notification until it looks away', async t => {
  const f = await fixture(t);
  const page = await f.open(), viewer = await f.open(`?timeline=${M}`);
  await setView(page, true);
  await seeded(page, M);
  const announced = room => page.waitForFunction(room => window.__channel.at(-1)?.room === room, room);
  f.add(M, {agent:true, text:'Read in the other tab'});
  await advance(page); await tick(viewer); await announced(M);
  await read(page, feed(M), poll);
  await viewer.locator('#messages .message-text').filter({hasText:'Read in the other tab'}).waitFor();
  await setView(viewer, false, false); await announced('');
  f.add(M, {agent:true, text:'Nobody is looking'});
  await read(page, feed(M)); await waitNotes(page, 1);
  assert.deepEqual((await notes(page)).map(n => n.title), ['The Agent replied']);
  assert.deepEqual(await notes(viewer), []);
});

test('permission is requested only by turning an option on or by the first Agent turn; a denial is shown, never nagged', async t => {
  const f = await fixture(t, {permission:'default', answer:'denied'});
  const page = await f.open();
  for (let i = 0; i < 2; i++) await tick(page);
  await openSettings(page);
  assert.deepEqual(await page.evaluate(() => window.__perm.asks), []);
  assert.equal(await page.locator('#notify-status').innerText(), '');
  await section(page).getByLabel('New messages', {exact:true}).check();
  await page.locator('#notify-status').filter({hasText:'Notifications are blocked. Allow them in browser settings.'}).waitFor();
  await section(page).getByLabel('Show message preview', {exact:true}).check();
  await section(page).getByLabel('Agent replies', {exact:true}).uncheck(); await section(page).getByLabel('Agent replies', {exact:true}).check();
  for (let i = 0; i < 2; i++) await tick(page);
  assert.deepEqual(await page.evaluate(() => window.__perm.asks), [true], 'one request, inside the click');
  assert.equal(f.calls.filter(c => c.includes('limit=1')).length, 0, 'nothing is read without permission');


  // Independent permission states run in sequence; release this browser before the next fixture.
  await f.close();
  const turns = await fixture(t, {permission:'default', answer:'default'});
  const agent = await turns.open(`?timeline=${M}`);
  assert.deepEqual(await agent.evaluate(() => window.__perm.asks), []);
  for (const prompt of ['First prompt', 'Second prompt']) {
    await agent.locator('#text').fill(prompt); await agent.locator('#send:not([disabled])').click();
    await agent.waitForFunction(() => !document.querySelector('#text').value);
  }
  assert.deepEqual(turns.interactions.map(i => i.text), ['First prompt', 'Second prompt']);
  assert.deepEqual(await agent.evaluate(() => window.__perm.asks), [true], 'asked on the first turn only, with user activation');
  assert.equal(await agent.evaluate(() => localStorage.getItem('ferry.web.v1.notify-turn-asked')), 'true');
  // A dismissed prompt is not repeated on a later visit either.
  await agent.reload(); await agent.locator('#connection').filter({hasText:'Local'}).waitFor();
  await agent.locator('#text').fill('Third prompt'); await agent.locator('#send:not([disabled])').click();
  await agent.waitForFunction(() => !document.querySelector('#text').value);
  assert.equal(turns.interactions.length, 3); assert.deepEqual(await agent.evaluate(() => window.__perm.asks), []);
});

test('without a secure context or the Notification API the options stay visible, disabled and explained', async t => {
  for (const options of [{site:'http://ferry.test'}, {supported:false}]) {
    const f = await fixture(t, {...options, prefs:{'notify-new-messages':true}});
    const page = await f.open();
    await openSettings(page);
    const s = section(page);
    await page.locator('#notify-status').filter({hasText:'Browser notifications need HTTPS or localhost.'}).waitFor();
    assert.equal(await s.getByLabel('Agent replies', {exact:true}).isChecked(), true);
    assert.equal(await s.getByLabel('New messages', {exact:true}).isChecked(), true);
    for (const control of await s.locator('input, select').all()) assert.equal(await control.isDisabled(), true);
    await setView(page, true);
    const reads = await fetches(page, '/messages?');
    for (let i = 0; i < 3; i++) await tick(page);
    assert.equal(await fetches(page, '/messages?'), reads, JSON.stringify(options));
    assert.deepEqual(await page.evaluate(() => [window.__perm.asks, window.__notes.length]), [[], 0]);
    await f.close();
  }
});

test('forwarding to Agent submits literal text, preserves drafts, and checks an ambiguous receipt without resending', async t => {
  const {clickMessageAction} = require('./test-actions.cjs');
  const f = await fixture(t);
  const literal = '/name This must stay literal';
  f.add('default', {text:literal});
  const page = await f.open();
  const article = page.locator('#messages article.message').filter({hasText:literal});
  await page.locator('#text').fill('Keep my unsent draft');
  await clickMessageAction(article, 'Forward');
  assert.deepEqual(await page.locator('#forward-timeline option').evaluateAll(options => options.map(o=>o.value)), [W,T,M]);
  await page.locator('#forward-timeline').selectOption(M);
  await page.locator('#forward-send:enabled').waitFor();
  assert.match(await page.locator('#forward-detail').innerText(), /AI connector.*connected service/);
  await page.locator('#forward-send').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.equal(f.interactions.length, 1);
  assert.deepEqual({kind:f.interactions[0].kind, text:f.interactions[0].text}, {kind:'prompt', text:literal});
  assert.equal(await page.locator('#text').inputValue(), 'Keep my unsent draft');
  assert.equal(await article.count(), 1);
  let posts = 0;
  await page.route('**/timelines/' + M + '/interactions', async route => { posts++; await route.abort(); });
  await clickMessageAction(article, 'Forward');
  await page.locator('#forward-timeline').selectOption(M);
  await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-status').filter({hasText:'Outcome unknown'}).waitFor();
  assert.equal(await page.locator('#forward-send').isDisabled(), true);
  await page.locator('#forward-check').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.equal(posts, 1, 'receipt check is GET only; the uncertain POST is never retried');
  assert.equal(await page.locator('#text').inputValue(), 'Keep my unsent draft');
});

test('timeline mute is offered before auto-cleanup only with New messages on and suppresses Agent replies too', async t => {
  const {clickChatAction} = require('./test-actions.cjs');
  const f = await fixture(t);
  const page = await f.open('?' + new URLSearchParams({timeline:M}));
  assert.equal(await page.locator('#mute-timeline').isHidden(), true);
  await openSettings(page);
  await section(page).getByLabel('New messages', {exact:true}).check();
  await page.locator('#timeline-button').click();
  await page.locator('#chat-more').click();
  assert.equal(await page.locator('#mute-timeline').innerText(), 'Mute timeline');
  assert.equal(await page.locator('#mute-timeline').evaluate(e => e.nextElementSibling.id), 'auto-cleanup');
  await page.locator('#mute-timeline').click();
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.notify-muted')), JSON.stringify([M]));
  await setView(page, false, false);
  f.add(M, {agent:true, text:'Muted Agent answer'});
  await poll(page);
  await page.locator('#messages .message-text').filter({hasText:'Muted Agent answer'}).waitFor();
  assert.deepEqual(await notes(page), []);
  await page.reload();
  await page.locator('#connection').filter({hasText:'Local'}).waitFor();
  await page.locator('#chat-more').click();
  assert.equal(await page.locator('#mute-timeline').innerText(), 'Unmute timeline');
  await page.locator('#mute-timeline').click();
  await setView(page, false, false);
  f.add(M, {agent:true, text:'Unmuted Agent answer'});
  await poll(page); await waitNotes(page, 1);
  assert.equal((await notes(page))[0].title, 'The Agent replied');
});
