// FERRY_BIN=/path/to/packaged/ferry node --test scripts/web-timeline-filter.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');

const selector = '#timeline-filter', panel = '#timeline-filter-panel', results = '#timeline-filter-results';
const more = '#timeline-filter-more', refresh = '#timeline-filter-refresh', status = '#timeline-filter-status';
const kinds = ['all','media','document','link','music','voice','gif'];
// The type filter: check exactly `wanted` (none means All), then close it.
async function setTypes(page, wanted) {
  const menu = page.locator('#timeline-filter-menu'), item = v => menu.locator(`[data-value="${v}"]`);
  if (await menu.isHidden()) await page.locator(selector).click();
  if (!wanted.length) await item('').click();
  for (const v of wanted) if (await item(v).getAttribute('aria-checked') !== 'true') await item(v).click();
  for (const v of kinds.slice(1)) if (!wanted.includes(v) && await item(v).getAttribute('aria-checked') === 'true') await item(v).click();
  await page.keyboard.press('Escape'); await menu.waitFor({state:'hidden'});
}
const typesOf = page => page.locator('#timeline-filter-menu [aria-checked="true"]').evaluateAll(es => es.map(e => e.dataset.value || 'all'));
const ids = (page, root) => page.locator(`${root} article[data-message-id]`).evaluateAll(rows => rows.map(r => r.dataset.messageId));
const file = (name, mimeType, buffer) => ({name, mimeType, buffer});
// Same short, valid Ogg Opus recording: the recorder's filename, not the audio bytes, distinguishes Voice from Music.
const audio = Buffer.from('T2dnUwACAAAAAAAAAAAAAAAAAAAAAAIotXIBE09wdXNIZWFkAQE4AYC7AAAAAABPZ2dTAAAAAAAAAAAAAAAAAAABAAAA88vQ2wEWT3B1c1RhZ3MGAAAAZmZtcGVnAAAAAE9nZ1MABDAGAAAAAAAAAAAAAAIAAAC6G46IAg8ReAvkwTbsxY2MSUaZpCaweAfJcifhROpV8fDA1d3pUmA=', 'base64');
const voice = file('Voice-2026-11-01T16-34-10-000Z.ogg', 'audio/ogg', audio);

async function seed(peer) {
  const origin = new URL(peer.url()).origin;
  const headers = {Authorization:`Bearer ${await peer.evaluate(() => localStorage.getItem('ferry_device_token'))}`};
  async function post(endpoint, opts) {
    const r = await peer.request.post(origin + endpoint, {maxRedirects:0, ...opts, headers:{...headers, ...opts.headers}});
    assert.equal(r.status(), 201, `seed ${endpoint}: ${r.status()}`); return r.json();
  }
  const {id} = await post('/api/v1/timelines', {data:{name:'Evening crossing'}}), scope = `/api/v1/timelines/${id}`;
  const upload = (scope, f, batch) => post(scope+'/messages/file', {multipart:{file:f}, headers:batch ? {'X-Ferry-Batch-ID':batch} : {}});
  const batch = '1234567890abcdef1234567890abcdef';
  const doc = file('Deck notes.txt', 'text/plain', Buffer.from('Meet on the upper deck.\n'));
  await upload('/api/v1', doc); await upload('/api/v1', voice); // Same filename; Voice initially has no match in the named room.
  const photo = await upload(scope, file('Pier.png','image/png',Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAIAAAASFvFNAAAAFUlEQVR4nGNUyahgYGBgYGBgYoABABIwAQik+6jsAAAAAElFTkSuQmCC','base64')), batch);
  const document = await upload(scope, doc, batch);
  const video = await upload(scope, file('Crossing.webm','video/webm',readFileSync(path.join(__dirname,'fixtures/video/Signal.webm'))), batch);
  assert.ok(photo.batch_id); assert.equal(photo.batch_id, video.batch_id); assert.equal(photo.batch_id, document.batch_id);
  const music = await upload(scope, file('Boarding chime.ogg', 'audio/ogg', audio));
  const gif = await upload(scope, file('Signal.gif','image/gif',Buffer.from('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==','base64')));
  const text = text => post(scope+'/messages/text', {data:{text}});
  await text('Check the return sailing before boarding.');
  const links = [];
  for (let n = 1; n <= 51; n++) links.unshift((await text(`Sailing ${n}: https://schedule.example.invalid/trips/${n}`)).id);
  async function revision() {
    const r = await peer.request.get(origin+scope, {headers, maxRedirects:0}); assert.equal(r.status(),200);
    const {revision} = await r.json(); assert.match(revision,/^[0-9a-f]{32}$/); return revision;
  }
  return {id, scope, revision, links, media:[video.id,photo.id], document:[document.id], music:[music.id], gif:[gif.id], addVoice:() => upload(scope,voice)};
}

async function reachable(page, id) {
  const control = page.getByRole('button', {name:/\S/}).and(page.locator(id));
  await control.focus(); await control.click({trial:true});
  assert.ok(await control.evaluate(el => {
    const b = el.getBoundingClientRect();
    return el.matches(':focus') && el.tabIndex >= 0 && b.left >= 0 && b.right <= innerWidth + 1 &&
      b.top >= 0 && b.bottom <= innerHeight + 1 && el.contains(document.elementFromPoint(b.x + b.width/2, b.y + b.height/2));
  }), `${id} must be named, focusable, on screen and uncovered`);
}
async function shown(page, expected) {
  await page.locator(`${results} article[data-message-id="${expected.at(-1)}"]`).waitFor();
  assert.deepEqual(await ids(page, results), expected, 'All mounted originals, including any hidden batch siblings');
  assert.equal(await page.locator(results).getByRole('button',{name:'Go to message'}).count(), expected.length);
}
async function screenshot(page, name) {
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS,`timeline-filter-${name}.png`), animations:'disabled'});
}

// Hold a *parsed real response*: aborting the network cannot retract a completion already queued for JS.
async function installResponseGate(page, endpoint) {
  await page.addInitScript(endpoint => {
    const original = Response.prototype.json;
    Response.prototype.json = async function() {
      const url = new URL(this.url, location.href);
      if (!document.body?.dataset.holdFilter || url.pathname !== endpoint || url.searchParams.get('kind') !== 'document') return original.call(this);
      Response.prototype.json = original;
      const payload = await original.call(this); document.body.dataset.filterHeld = 'true';
      await new Promise(resolve => window.addEventListener('release-filter',resolve,{once:true}));
      delete document.body.dataset.filterHeld;
      return payload;
    };
  }, endpoint);
}

test('compact filter matches action height and opens from its larger touch target', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions:{hasTouch:true, viewport:{width:320, height:690}}});
  await page.locator('#text').fill('Meet on the upper deck.'); await page.locator('#send').click();
  const box = id => page.locator(id).boundingBox();
  await page.locator('#chat-more').waitFor();
  const badge = await box(`${selector} > svg`), target = await box(selector);
  for (const id of ['#chat-favorites','#chat-search','#chat-more']) {
    const button = await box(id);
    assert.equal(badge.width, button.height); assert.equal(badge.height, button.height);
    // Chromium rounds the icon and native button border boxes independently (the fork reference differs by 0.5px too).
    assert.ok(Math.abs((badge.y + badge.height/2) - (button.y + button.height/2)) <= 1, 'Compact controls share the same visual center');
  }
  const x = target.x + 1, y = target.y + target.height/2;
  assert.ok(target.width >= 44 && target.height >= 44 && x < badge.x);
  await page.touchscreen.tap(x, y); await page.locator('#timeline-filter-menu').waitFor();
  assert.equal(await page.locator(selector).getAttribute('aria-expanded'), 'true');
  const menu = await box('#timeline-filter-menu');
  assert.ok(menu.x >= 0 && menu.x + menu.width <= 320 && menu.y + menu.height <= 690, 'The popover stays on screen');
  await screenshot(page,'touch-picker');
  await page.getByRole('menuitemcheckbox',{name:'GIFs', exact:true}).tap();
  await page.locator(status).filter({hasText:/no matching/i}).waitFor();
  assert.deepEqual(await typesOf(page),['gif']);
  // A tap outside closes the popover; the choice stays.
  await page.touchscreen.tap(160, 620); await page.locator('#timeline-filter-menu').waitFor({state:'hidden'});
  assert.equal(await page.locator(selector).innerText(), 'GIFs'); assert.deepEqual(errors,[]);
});

test('timeline filters browse scoped originals with actions and restore the normal chat', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {contextOptions:{locale:'en-US', reducedMotion:'reduce'}});
  const f = await seed(peer), baseline = await f.revision(), endpoint = f.scope + '/search';
  await page.addInitScript(() => { // No preview lookup or media playback needed to browse metadata.
    localStorage.setItem('ferry.web.v1.images','"tap"');
  });
  await installResponseGate(page,endpoint);
  await page.bringToFront(); await page.goto(new URL(`/?timeline=${f.id}`, page.url()).href);
  const normal = '#messages', choose = kind => setTypes(page, kind === 'all' ? [] : [kind]);
  await page.locator(`${normal} article`).nth(49).waitFor();
  const latest = f.links.slice(0,50).reverse(); assert.deepEqual(await ids(page, normal), latest);
  const draft = 'Check the tide before sending'; await page.locator('#text').fill(draft);
  await page.locator('#file').setInputFiles(file('unsent.txt','text/plain',Buffer.from(draft)));
  const queued = page.locator('#attachment-queue .file-name'); await queued.waitFor();
  await page.locator(selector).click();
  assert.deepEqual(await page.locator('#timeline-filter-menu [role="menuitemcheckbox"]').evaluateAll(es => es.map(e => e.dataset.value || 'all')), kinds);
  await page.keyboard.press('Escape');
  assert.deepEqual(await typesOf(page), ['all']);

  const writes = [], searches = [];
  page.on('request', req => {
    const u = new URL(req.url());
    if (u.pathname.startsWith('/api/') && !['GET','HEAD'].includes(req.method())) writes.push(`${req.method()} ${u.pathname}`);
    if (u.pathname.endsWith('/search')) searches.push({path:u.pathname, kind:u.searchParams.get('kind'), kinds:u.searchParams.getAll('kind').join(), before:u.searchParams.get('before')});
  });
  for (const width of [1280,320]) {
    await page.setViewportSize({width,height:width === 320 ? 640 : 840});
    for (const id of [selector,'#chat-favorites','#chat-search','#chat-more']) await reachable(page,id);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await choose('media'); await shown(page,f.media); await reachable(page,selector);
    // Whole-timeline controls stay hidden; result selection has its own scope.
    for (const id of [normal,'#composer','#clear-history','#chat-favorites','#chat-search']) assert.ok(await page.locator(id).isHidden(), `${id} in filtered mode`);
    const list = page.locator(results);
    assert.equal(await list.locator('.file-batch').count(), 0, 'Filters retain their flat matching originals');
    assert.equal(await list.locator('.recall-choice').count(), f.media.length);
    await reachable(page,'#chat-more');
    await list.locator('article time').first().click({button:'right'});
    assert.equal(await page.getByRole('group',{name:'Message actions',exact:true}).count(), 1);
    assert.equal(await page.getByRole('button',{name:'Select messages',exact:true}).isVisible(), true);
    await page.keyboard.press('Escape');
    await screenshot(page,width === 320 ? '320' : 'desktop'); await choose('all');
  }
  for (const kind of ['document','gif','music']) { await choose(kind); await shown(page,f[kind]); }
  await choose('link'); await shown(page,f.links.slice(0,50)); await reachable(page,more);
  await page.locator(more).press('Enter'); await shown(page,f.links); assert.ok(await page.locator(more).isHidden());
  assert.ok(searches.some(r => r.kind === 'link' && Number(r.before) > 0), 'More must seek older scoped matches');

  await page.locator('body').evaluate(el => el.dataset.holdFilter = 'true');
  await choose('document'); await page.locator('body[data-filter-held]').waitFor();
  await choose('gif'); await shown(page,f.gif);
  await page.evaluate(() => dispatchEvent(new Event('release-filter')));
  await page.locator('body[data-filter-held]').waitFor({state:'detached'});
  assert.deepEqual(await typesOf(page), ['gif']); await shown(page,f.gif);
  // Several types: any of them, newest first; the button stays short and the heading names them.
  await setTypes(page, ['media','gif']); await shown(page,[...f.gif, ...f.media]);
  // Reset filters shows only while a filter is applied; it clears every filter at once and restores the chat.
  const reset = page.locator('#timeline-filter-reset');
  assert.ok(await reset.isVisible()); await reset.click();
  await page.locator('#timeline-filter-panel').waitFor({state:'hidden'}); await page.locator('#messages').waitFor();
  assert.ok(await reset.isHidden()); assert.equal(await page.evaluate(() => document.activeElement.id), 'timeline-filter');
  await page.locator(selector).click(); assert.deepEqual(await typesOf(page), ['all']); await page.keyboard.press('Escape');
  await setTypes(page, ['media','gif']); await shown(page,[...f.gif, ...f.media]);
  assert.equal(await page.locator(selector).innerText(), 'Media +1');
  assert.equal(await page.locator('#timeline-filter-heading').innerText(), 'Media or GIFs');
  assert.equal(searches.at(-1).kinds, 'media,gif');
  // Keyboard: Enter opens on a checked entry, arrows move, Space and Enter toggle, Escape returns focus.
  await page.locator(selector).focus(); await page.keyboard.press('Enter');
  await page.locator('#timeline-filter-menu [data-value="media"]:focus').waitFor();
  await page.keyboard.press('Space'); await page.keyboard.press('ArrowDown');
  await page.locator('#timeline-filter-menu [data-value="document"]:focus').waitFor();
  await page.keyboard.press('Enter'); await page.keyboard.press('Escape');
  await page.locator(`${selector}:focus`).waitFor();
  assert.deepEqual(await typesOf(page), ['document','gif']); await shown(page,[...f.gif, ...f.document]);
  assert.equal(searches.at(-1).kinds, 'document,gif');
  await choose('all'); await page.locator('#composer').waitFor(); assert.ok(await page.locator(panel).isHidden());
  for (const id of ['#chat-favorites','#chat-search']) await reachable(page,id); // back with the normal chat
  assert.deepEqual(await ids(page, normal), latest); assert.equal(await page.locator('#text').inputValue(), draft);
  assert.equal(await queued.innerText(), 'unsent.txt');

  const anchor = page.locator(`${normal} article[data-message-id="${latest[24]}"]`);
  await anchor.evaluate(el => el.scrollIntoView({block:'center', behavior:'instant'}));
  const readingY = (await anchor.boundingBox()).y;
  await choose('gif'); await shown(page,f.gif); await choose('all');
  assert.ok(Math.abs((await anchor.boundingBox()).y - readingY) <= 1, 'All restores the current reading position');

  await choose('voice'); await page.locator(status).filter({hasText:/no matching/i}).waitFor();
  assert.deepEqual(await ids(page,results), []); assert.ok(await page.locator(more).isHidden());
  assert.equal(await f.revision(), baseline, 'Browsing must not change shared state');
  const recording = await f.addVoice(); // Only the independent fixture writer publishes; refresh must not send the draft.
  const updated = await f.revision(); assert.notEqual(updated,baseline);
  await reachable(page,refresh); await page.locator(refresh).press('Enter'); await shown(page,[recording.id]);
  await choose('document'); await shown(page,f.document);
  await page.locator(results).getByRole('button',{name:'Go to message'}).click();
  await page.locator(`${normal} article[data-message-id="${f.document[0]}"]:focus`).waitFor();
  assert.deepEqual(await typesOf(page), ['all']); assert.equal(await page.locator('#text').inputValue(),draft);
  assert.equal(new URL(page.url()).searchParams.get('timeline'), f.id);
  assert.deepEqual([...new Set(searches.map(r => r.kind))].sort(), kinds.slice(1).sort());
  assert.ok(searches.every(r => r.path === endpoint), 'No filter search may fall back to Default');
  assert.equal(await f.revision(), updated); assert.deepEqual(writes, []); assert.deepEqual(errors, []);
});
