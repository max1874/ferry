// From the repo root, with local Go + Playwright Chromium installed:
// flock .verification/review-ui.lock sh -ec 'export FERRY_BIN="$(mktemp)"; trap "rm -f $FERRY_BIN" EXIT; GOPROXY=off go build -o "$FERRY_BIN" ./cmd/ferry; node --test scripts/web-timelines.test.cjs'
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');

const name = 'Harbor trip', phrase = 'Delete all';
const catalog = '/api/v1/timelines', selector = '#sidebar #timeline-chooser select#timeline-select';
const click = (p, id) => p.locator(id).click();
const origin = p => new URL(p.url()).origin;
const room = p => new URL(p.url()).searchParams.get('timeline') || 'default';
const file = (name, buffer) => ({name, mimeType:'application/octet-stream', buffer});
const article = (p, text) => p.locator('#messages article.message').filter({hasText:text});
const fixture = t => startFixture(t, undefined, undefined, {independentPeer:true, contextOptions:{deviceScaleFactor:1.5, reducedMotion:'reduce', locale:'en-US', colorScheme:'light'}});

async function api(p, pathname, method = 'GET', body) {
  return p.evaluate(async ({pathname, method, body}) => {
    const r = await fetch(pathname, {method, redirect:'error', headers:{Authorization:`Bearer ${localStorage.getItem('ferry_device_token')}`, 'Content-Type':'application/json'}, body:JSON.stringify(body)});
    return {status:r.status, json:await r.json()};
  }, {pathname, method, body});
}
async function get(p, pathname) {
  const {status, json} = await api(p, pathname);
  assert.equal(status, 200, pathname); return json;
}
const switcher = (p, label) => p.getByRole('button', {name:`Choose timeline: ${label}`, exact:true});
async function openCompactMenu(p, label) {
  const button = switcher(p, label);
  await button.waitFor(); assert.equal(await button.getAttribute('id'), 'timeline-switcher');
  assert.ok(await p.locator(selector).isHidden());
  await button.click();
  const menu = p.getByRole('dialog', {name:'Choose timeline', exact:true});
  await menu.waitFor(); assert.ok(await menu.evaluate(el => el.matches('dialog#timeline-menu:modal')));
  assert.equal(await p.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
  assert.ok(await menu.locator('select#timeline-select').evaluate(el => el.matches(':focus')));
  return menu;
}
async function chosen(p, label, compact = false) {
  if (compact) {
    await switcher(p, label).waitFor(); assert.ok(await p.locator(selector).isHidden());
    assert.equal(await p.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
    await p.locator('#composer-timeline').waitFor();
    assert.equal(await p.locator('#composer-timeline').innerText(), `Timeline: ${label}`);
  } else await p.locator(selector).waitFor();
  await p.waitForFunction(({selector, label}) => {
    const select = document.querySelector(selector), id = new URLSearchParams(location.search).get('timeline') || 'default';
    return select?.value === id && select.selectedOptions[0]?.label === label;
  }, {selector, label});
  await p.locator('#composer').waitFor();
}
async function create(p) {
  await click(p, '#timeline-new'); await p.locator('#timeline-picker #timeline-name').fill(name);
  await click(p, '#timeline-add'); await chosen(p, name);
  const id = room(p); assert.match(id, /^[0-9a-f]{32}$/); return id;
}
async function choose(p, id, label, {compactFrom} = {}) {
  // This browser joined before the peer created the room. Do not reload: the
  // list must catch up on focus or the next catalog refresh, without switching it.
  const previous = room(p), select = p.locator(selector);
  await p.bringToFront();
  if (compactFrom) {
    await p.setViewportSize({width:320, height:812}); await openCompactMenu(p, compactFrom);
  } else await select.focus();
  const option = select.locator(`option[value="${id}"]`); await option.waitFor({state:'attached',timeout:22000});
  assert.equal(await option.evaluate(el => el.label), label);
  assert.equal(await select.inputValue(), previous); assert.equal(room(p), previous);
  await select.selectOption(id); await chosen(p, label, Boolean(compactFrom)); assert.equal(room(p), id);
}
async function ids(p, list) {
  return p.locator(`${list} article.message`).evaluateAll(els => els.map(e => e.dataset.messageId));
}
async function postFile(p, f) {
  await p.locator('#file').setInputFiles(f); await click(p, '#send');
  await article(p, f.name).waitFor();
  return article(p, f.name).getAttribute('data-message-id');
}
async function seed(p, text, payload) {
  await sendText(p, text);
  const textID = await article(p, text).getAttribute('data-message-id');
  const f = file('crossing.bin', Buffer.from(payload)), fileID = await postFile(p, f);
  await clickMessageAction(article(p, f.name), 'Add to favorites');
  await article(p, f.name).locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  return {text, textID, f, fileID};
}
async function search(p) {
  await click(p, '#search-button'); await p.locator('#search-query').fill('crossing'); await click(p, '#search-submit');
}
async function checkViews(p, {text, textID, f, fileID}) {
  await article(p, f.name).waitFor(); assert.deepEqual(await ids(p, '#messages'), [textID, fileID]);
  // Both timelines match the same query and have the same starred filename. IDs and bytes, not labels, distinguish them.
  await search(p); await p.locator('#search-status').filter({hasText:'shown'}).waitFor();
  assert.deepEqual(await ids(p, '#search-results'), [fileID, textID]);
  await click(p, '#favorites-button'); await p.locator('#favorites-status').filter({hasText:/^1 favorite,/}).waitFor();
  assert.deepEqual(await ids(p, '#favorites-results'), [fileID]);
  await click(p, '#export-button'); await click(p, '#export-prepare');
  await p.locator('#export-files button').filter({hasText:f.name}).waitFor();
  assert.equal(await p.locator('#export-files button').count(), 1);
  const [download] = await Promise.all([p.waitForEvent('download'), click(p, '#export-zip')]);
  assert.equal(new URL(download.url()).origin, origin(p));
  assert.match(download.suggestedFilename(), /^Ferry-[0-9a-f]{32}\.zip$/);
  const entries = await readZIPMembers(download), ref = `files/${fileID}-${f.name}`;
  assert.deepEqual(entries.map(([key, method]) => [key, method]).sort(), [['conversation.txt',0],[ref,0]].sort());
  const bytes = key => Buffer.from(entries.find(([k]) => k === key)[2], 'base64');
  assert.deepEqual(bytes(ref), f.buffer);
  const records = bytes('conversation.txt').toString('utf8').trimEnd().split('\n\n');
  assert.equal(records.length, 2);
  const [textHeader, ...body] = records[0].split('\n'), [fileHeader, ...attachment] = records[1].split('\n');
  assert.match(textHeader, /^\[.+\] .+$/); assert.deepEqual(body, [text]);
  assert.match(fileHeader, /^\[.+\] .+ \[★\]$/); assert.deepEqual(attachment, [`File: ${f.name}`, ref]);
  await click(p, '#timeline-button'); return download.suggestedFilename();
}
async function layout(p, width) {
  const height = 812, mobile = width <= 640;
  await p.bringToFront(); await p.setViewportSize({width, height});
  // Chromium can acknowledge emulation before the document has applied its new
  // viewport. Wait for the actual CSS viewport and rail, including at exactly 640px.
  await p.waitForFunction(({width, height, mobile}) =>
    innerWidth === width && innerHeight === height && matchMedia('(max-width: 640px)').matches === mobile &&
    (!mobile || document.querySelector('#sidebar').getBoundingClientRect().width === 56),
  {width, height, mobile}, {timeout:5000});
  const inside = async loc => {
    const b = await loc.boundingBox(); assert.ok(b && b.width > 0 && b.height > 0 && b.x >= 0 && b.x+b.width <= width+1 && b.y >= 0 && b.y+b.height <= 813, `${width}px: ${loc} ${JSON.stringify(b)}`); return b;
  };
  const rail = p.locator('#sidebar'), railBox = await inside(rail);
  if (mobile) assert.equal(railBox.width, 56, `${width}px: preserve the icon rail`);
  const right = b => b.x+b.width, bottom = b => b.y+b.height;
  const boxes = [];
  for (const id of ['sidebar-toggle', ...(mobile ? ['timeline-switcher'] : []), 'timeline-button','search-button','favorites-button','export-button','device-button','settings-button']) {
    const b = await inside(rail.locator(`#${id}`));
    assert.ok(b.x >= railBox.x && right(b) <= right(railBox), `${width}px: ${id} stays in the rail`);
    boxes.push(b);
  }
  for (let i=1; i<boxes.length; i++) assert.ok(boxes[i].y >= bottom(boxes[i-1])-1, 'Rail controls must not overlap');
  const [timeline, , favorites, exportButton, devices] = boxes.slice(-6);
  assert.ok(devices.y > 812/2 && devices.y-exportButton.y > exportButton.y-favorites.y, 'Global navigation is separated at the bottom');
  assert.deepEqual(await rail.getByRole('navigation', {name:'Timeline views'}).locator('button').evaluateAll(es=>es.map(e=>e.id)), ['timeline-button','search-button','favorites-button','export-button']);
  assert.deepEqual(await rail.getByRole('navigation', {name:'Server and browser'}).locator('button').evaluateAll(es=>es.map(e=>e.id)), ['device-button','settings-button']);
  const selection = await inside(p.locator('#select-messages')), clear = await inside(p.locator('#clear-history'));
  assert.ok(Math.abs(selection.y-clear.y) < Math.max(selection.height,clear.height)/2 && (right(selection) <= clear.x+1 || right(clear) <= selection.x+1), 'Clear history beside selection');
  await inside(p.locator('#composer')); assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth === innerWidth));
  let menu;
  if (mobile) {
    assert.ok(await rail.locator('#profile-button').isHidden());
    assert.equal(await p.getByRole('combobox').count(), 0, 'Compact chat has no in-content selector');
    assert.ok(selection.y < bottom(boxes[0]), 'Do not reserve an empty selector row above the chat toolbar');
    menu = await openCompactMenu(p, name); await inside(menu);
  } else assert.ok(await rail.locator('#timeline-switcher').isHidden());
  const chooser = (menu || rail).locator('#timeline-chooser');
  const controls = [];
  for (const id of ['timeline-select','timeline-new','timeline-remove']) {
    const control = chooser.locator(`#${id}`), box = await inside(control);
    assert.ok(await control.evaluate(el => {
      const b = el.getBoundingClientRect(); return el.contains(document.elementFromPoint(b.x+b.width/2, b.y+b.height/2));
    }), `${width}px: ${id} must not be clipped or covered`);
    controls.push(box);
  }
  const [select, plus, minus] = controls;
  // A clipped select can be clickable while hiding its name.
  const label = await p.locator(selector).evaluate(el => {
    const style = getComputedStyle(el), ctx = document.createElement('canvas').getContext('2d');
    ctx.font = `${style.fontWeight} ${style.fontSize} ${style.fontFamily}`;
    const name = el.selectedOptions[0].label;
    return {name, textWidth:ctx.measureText(name).width, available:el.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight)};
  });
  assert.equal(label.name, name); assert.ok(label.available > label.textWidth, `${width}px: show the selected room name`);
  const edge = right(menu ? await inside(menu) : railBox);
  for (const button of [plus,minus]) {
    assert.ok(button.x-right(select) >= 4 && edge-right(button) >= 4, `${width}px: leave space on both sides of the action column`);
  }
  assert.ok(bottom(plus) <= minus.y && Math.abs((plus.x+plus.width/2)-(minus.x+minus.width/2)) <= 1, `${width}px: stack + above − in one column`);
  assert.ok(Math.abs(plus.y-select.y) <= 1, `${width}px: align the top of + with the top of the select`);
  assert.ok(Math.abs(bottom(minus)-bottom(select)) <= 1, `${width}px: align the bottom of − with the bottom of the select`);
  if (!mobile) {
    const profile = await inside(rail.locator('#profile-button')), toggle = boxes[0];
    assert.ok(right(profile) <= toggle.x && Math.abs((profile.y+profile.height/2)-(toggle.y+toggle.height/2)) <= 1, 'Toggle to the right of profile');
    const photo = await inside(rail.locator('#sidebar-photo'));
    assert.ok(Math.abs(select.x-photo.x) <= 1, `${width}px: align the select's left edge with the profile photo`);
    assert.ok(controls.every(b => b.y >= bottom(profile)-1 && bottom(b) <= timeline.y+1), 'Chooser between profile and timeline views');
  }
  await click(p, '#timeline-new'); await inside(p.locator('#timeline-picker')); await inside(p.locator('#timeline-name')); await inside(p.locator('#timeline-add'));
  await click(p, '#timeline-picker-close'); await p.locator('#timeline-picker').waitFor({state:'hidden'});
  if (menu) {
    assert.ok(await chooser.locator('#timeline-new').evaluate(el => el.matches(':focus')));
    await menu.getByRole('button', {name:'Close', exact:true}).click(); await menu.waitFor({state:'hidden'});
    assert.ok(await switcher(p, name).evaluate(el => el.matches(':focus')));
  }
}

test('two joined browsers and independent tabs isolate sends, search, stars and original ZIP bytes; navigation and settings stay global', async t => {
  const {page, peer, errors} = await fixture(t);
  await chosen(page, 'Default'); await chosen(peer, 'Default');
  const home = await page.context().newPage(); await home.goto(origin(page)); await chosen(home, 'Default');
  await click(page, '#settings-button'); await page.locator('#profile-name').fill('Office PC'); await page.locator('#profile-name').press('Tab');
  await click(page, '#timeline-button'); await page.locator('#text').fill('Do not move this draft');
  await page.locator('#file').setInputFiles(file('unsent.bin', Buffer.from('never publish')));
  await page.locator('#attachment-queue .file-name').filter({hasText:'unsent.bin'}).waitFor();
  assert.equal(await page.locator('#text').inputValue(), 'Do not move this draft');
  let discardPrompt;
  page.once('dialog', d => { discardPrompt = d.message(); return d.accept(); });
  const id = await create(page); assert.match(discardPrompt, /discard unsent/i);
  assert.equal(await page.locator('#text').inputValue(), '');
  assert.equal(await page.locator('#attachment-queue li').count(), 0); assert.ok(await page.locator('#send').isDisabled());
  assert.equal(room(home), 'default'); assert.equal(room(peer), 'default');
  const a = await seed(home, 'Morning crossing at Pier 4.', [0,255,1]);
  const b = await seed(page, 'Evening crossing at Beacon Island.', [255,127,0,13]);
  const archiveA = await checkViews(peer, a);
  await choose(peer, id, name, {compactFrom:'Default'}); const archiveB = await checkViews(peer, b); assert.notEqual(archiveA, archiveB);
  await home.reload(); await chosen(home, 'Default'); await article(home, a.text).waitFor();
  assert.deepEqual(await ids(home, '#messages'), [a.textID,a.fileID]);
  for (const p of [home, page]) {
    await click(p, '#device-button'); await p.locator('#device-list .device-row').nth(1).waitFor();
    assert.equal(await p.locator('#device-list .device-row').count(), 2);
    await click(p, '#settings-button'); assert.equal(await p.locator('#profile-name').inputValue(), 'Office PC');
    await click(p, '#timeline-button');
  }
  for (const width of [1280,640,320]) await layout(page, width);
  assert.equal(await page.locator('#composer-timeline').innerText(), `Timeline: ${name}`);
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'rail-320-review.png')});
  await click(page, '#select-messages'); await article(page, b.text).getByRole('checkbox').check();
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected'); assert.ok(!await page.locator('#clear-history').isVisible());
  await click(page, '#cancel-selection'); await page.locator('#clear-history').waitFor();

  // The local lock is global to this profile; a proof typed in another tab must
  // not survive locking it. Explicitly clearing Default later keeps Harbor trip intact.
  await home.bringToFront(); await home.setViewportSize({width:320, height:812});
  await confirmation(home, '#clear-history', 2, 'Default'); await home.locator('#timeline-confirmation').fill(phrase);
  await page.bringToFront(); await click(page, '#settings-button'); await page.locator('#lock-new').fill('local-demo-only');
  await click(page, '#lock-save'); await page.locator('#lock-disable').waitFor();
  await home.bringToFront(); await home.locator('#local-gate').waitFor();
  assert.ok(!await home.locator('#timeline-confirm-dialog').isVisible());
  await home.locator('#unlock-password').fill('local-demo-only'); await home.locator('#unlock-password').press('Enter');
  await article(home, a.text).waitFor(); await confirmation(home, '#clear-history', 2, 'Default');
  assert.deepEqual(await (await confirm(home, catalog+'/default/clear', 'POST', 200)).json(), {id:'default',cleared:2});
  await home.locator('#welcome-guide').waitFor(); assert.deepEqual(await ids(home, '#messages'), []);
  assert.equal(await checkViews(peer, b), archiveB);
  assert.deepEqual(errors, []);
});

async function confirmation(p, button, count, label = name) {
  await click(p, button);
  await p.locator('#timeline-confirmation:enabled').waitFor();
  const dialog = p.locator('#timeline-confirm-dialog');
  const summary = await dialog.locator('#timeline-confirm-summary').innerText();
  assert.ok(summary.includes(label), summary); assert.match(summary, new RegExp(`\\b${count}\\b`));
  const box = await dialog.boundingBox(), vp = p.viewportSize();
  assert.ok(box.x >= 0 && box.y >= 0 && box.x+box.width <= vp.width+1 && box.y+box.height <= vp.height+1, 'Whole confirmation fits the viewport');
  assert.equal(await dialog.locator('label[for="timeline-confirmation"] strong').innerText(), phrase); assert.equal(await p.locator('#timeline-confirmation').inputValue(), '');
  assert.ok(await p.locator('#timeline-confirm').isDisabled()); assert.ok(!await p.locator('#timeline-confirm').evaluate(e=>e===document.activeElement));
}
async function confirm(p, endpoint, method, status) {
  await p.locator('#timeline-confirmation').fill(phrase);
  const [response] = await Promise.all([p.waitForResponse(r => new URL(r.url()).pathname === endpoint && r.request().method() === method), click(p, '#timeline-confirm')]);
  assert.equal(response.status(), status);
  return response;
}

test('clear requires exact current confirmation and affects only one timeline; a peer cannot send to Default after removal', async t => {
  const {page, peer, errors} = await fixture(t);
  const a = await seed(page, 'Keep the morning crossing.', [7,0,247]);
  const before = await get(page, '/api/v1/export');
  await chosen(peer, 'Default'); await chosen(page, 'Default');
  const remove = page.locator('#timeline-chooser #timeline-remove'); assert.ok(await remove.isVisible()); assert.ok(await remove.isDisabled());
  const protectedDefault = await api(page, `${catalog}/default`, 'DELETE', {confirmation:phrase, revision:before.revision});
  assert.equal(protectedDefault.status, 409); assert.equal(protectedDefault.json.error.code, 'default_timeline');
  const id = await create(page), scope = `${catalog}/${id}`, clear = scope+'/clear';
  await choose(peer, id, name); const b = await seed(peer, 'Clear the evening crossing.', [8,0,248]);
  await article(page, b.f.name).waitFor(); const snapshot = await get(peer, scope+'/export');
  const writes = []; page.on('request', req => { if (req.url() === origin(page)+clear && req.method()==='POST') writes.push(req.postDataJSON()); });
  const input = page.locator('#timeline-confirmation'), dialog = page.locator('#timeline-confirm-dialog');
  await confirmation(page, '#clear-history', 2);
  if (process.env.FERRY_SCREENSHOTS) await dialog.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'clear-history.png'), animations:'disabled'});
  for (const wrong of ['delete all','Delete all ',' Delete all']) {
    await input.fill(wrong); assert.ok(await page.locator('#timeline-confirm').isDisabled()); await input.press('Enter'); assert.ok(await dialog.isVisible());
    // Even an independently joined client submitting the right revision cannot bypass this check.
    assert.equal((await api(peer, clear, 'POST', {confirmation:wrong, revision:snapshot.revision})).status, 400);
  }
  await input.fill(phrase); await click(page, '#timeline-cancel'); await dialog.waitFor({state:'hidden'});
  await confirmation(page, '#clear-history', 2); await input.fill(phrase); await page.keyboard.press('Escape'); await dialog.waitFor({state:'hidden'});
  assert.deepEqual(writes, []); assert.deepEqual(await get(peer, scope+'/export'), snapshot);
  await confirmation(page, '#clear-history', 2);
  const late = 'One more crossing before confirmation.'; await sendText(peer, late);
  const stale = await confirm(page, clear, 'POST', 409); assert.equal(stale.request().postDataJSON().revision, snapshot.revision);
  await page.locator('#timeline-confirm-status').filter({hasText:/changed|stale|again/i}).waitFor();
  await click(page, '#timeline-cancel'); await dialog.waitFor({state:'hidden'});
  await article(page, late).waitFor(); assert.deepEqual(await ids(page, '#messages'), await ids(peer, '#messages'));
  const changed = await get(peer, scope+'/export'); assert.deepEqual(changed.items.slice(0,2), snapshot.items); assert.equal(changed.items.length, 3);
  // Leave real Search and Favorites results mounted. Recall must retract them
  // on the peer, not merely return an empty list on its next manual search.
  const watching = await peer.context().newPage(); await watching.goto(peer.url());
  await search(watching); await watching.locator('#search-status').filter({hasText:'3 shown'}).waitFor();
  await peer.bringToFront(); await click(peer, '#favorites-button'); await peer.locator('#favorites-results article').waitFor();
  await confirmation(page, '#clear-history', 3);
  assert.deepEqual(await (await confirm(page, clear, 'POST', 200)).json(), {id,cleared:3});
  assert.deepEqual(writes, [snapshot.revision,changed.revision].map(revision=>({confirmation:phrase,revision})));
  await peer.locator('#favorites-status').filter({hasText:'No favorites'}).waitFor(); assert.deepEqual(await ids(peer, '#favorites-results'), []);
  await click(peer, '#timeline-button'); await watching.bringToFront();
  await watching.locator('#search-results article').first().waitFor({state:'detached'});
  await click(watching, '#timeline-button');
  for (const p of [peer,page]) {
    await p.locator('#welcome-guide').waitFor(); assert.equal(room(p), id); assert.deepEqual(await ids(p, '#messages'), []);
    await search(p); await p.locator('#search-status').filter({hasText:'No matching messages'}).waitFor(); assert.deepEqual(await ids(p, '#search-results'), []);
    await click(p, '#favorites-button'); await p.locator('#favorites-status').filter({hasText:'No favorites'}).waitFor(); assert.deepEqual(await ids(p, '#favorites-results'), []);
    await click(p, '#timeline-button');
  }
  assert.equal((await api(peer, scope+'/files/'+b.fileID)).status, 404);
  assert.deepEqual((await get(peer, scope+'/export')).items, []);
  assert.deepEqual(await get(peer, '/api/v1/export'), before);
  const fresh = 'New crossing after clear.'; await sendText(page, fresh); await article(peer, fresh).waitFor();
  await article(watching, fresh).waitFor();
  const draft = 'Never redirect this draft to Default.';
  await peer.bringToFront(); await peer.locator('#text').fill(draft);
  // Hold the peer's feed and any catalog refresh before they reach Go: Send
  // must encounter the actual server-side deletion before either read discovers it.
  let timer;
  const held = await new Promise((resolve, reject) => {
    timer = setTimeout(() => reject(Error('Peer did not poll the named timeline')), 10000);
    peer.route(u => u.pathname === scope+'/messages', resolve, {times:1}).catch(reject);
  }).finally(() => clearTimeout(timer));
  let resumeCatalog;
  const catalogGate = new Promise(resolve => { resumeCatalog = resolve; }), catalogURL = origin(peer)+catalog;
  try {
    await peer.route(catalogURL, async route => { await catalogGate; await route.continue(); });
    await confirmation(page, '#timeline-remove', 1);
    // Success navigates this tab to Default. Capture the real server's body
    // before handing it to the app: Chromium may evict it on navigation.
    let deletionReceipt;
    await page.route(origin(page)+scope, async route => {
      if (route.request().method() !== 'DELETE') return route.fallback();
      const response = await route.fetch({maxRedirects:0});
      deletionReceipt = await response.json();
      await route.fulfill({response});
    });
    await confirm(page, scope, 'DELETE', 200); assert.deepEqual(deletionReceipt, {id,cleared:1});
    assert.equal(room(peer), id);
    const [denied] = await Promise.all([peer.waitForResponse(r=>r.request().method()==='POST' && r.url().endsWith('/messages/text')), click(peer, '#send')]);
    assert.equal(new URL(denied.url()).pathname, scope+'/messages/text'); assert.equal(denied.status(),404);
  } finally { resumeCatalog(); await held.continue(); await peer.unroute(catalogURL); }
  await peer.locator('#timeline-problem').waitFor(); assert.ok(!await peer.locator('#send').isVisible());
  assert.equal(await peer.locator('#timeline-drafts textarea[readonly]').inputValue(), draft);
  // A passive viewer discovers deletion without reloading or trying a write.
  await watching.bringToFront(); await watching.locator('#timeline-problem').waitFor();
  assert.equal(room(watching), id); assert.ok(!await watching.locator('#composer').isVisible());
  assert.equal(await watching.locator(selector).inputValue(), '');
  const minus = watching.locator('#timeline-remove'); assert.ok(await minus.isVisible()); assert.ok(await minus.isDisabled());
  await watching.locator(selector).selectOption('default'); await chosen(watching, 'Default'); await article(watching, a.text).waitFor();
  await chosen(page, 'Default'); await article(page, a.text).waitFor(); assert.deepEqual(await ids(page, '#messages'), [a.textID,a.fileID]);
  assert.deepEqual(await get(page, '/api/v1/export'), before); assert.deepEqual((await get(page, catalog)).timelines, [{id:'default',name:'Default'}]);
  await checkViews(page, a); assert.deepEqual(errors, []);
});
