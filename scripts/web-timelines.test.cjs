// From the repo root, with local Go + Playwright Chromium installed:
// flock .verification/review-ui.lock sh -ec 'export FERRY_BIN="$(mktemp)"; trap "rm -f $FERRY_BIN" EXIT; GOPROXY=off go build -o "$FERRY_BIN" ./cmd/ferry; node --test scripts/web-timelines.test.cjs'
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const {clickMessageAction, clickChatAction, openChatView} = require('../internal/webui/test-actions.cjs');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');

const name = 'Harbor trip', phrase = 'Delete all', removePhrase = 'Delete timeline';
const catalog = '/api/v1/timelines', selector = '#sidebar #timeline-chooser select#timeline-select';
const click = (p, id) => p.locator(id).click();
const origin = p => new URL(p.url()).origin;
const room = p => new URL(p.url()).searchParams.get('timeline') || 'default';
const file = (name, buffer) => ({name, mimeType:'application/octet-stream', buffer});
const article = (p, text) => p.locator('#messages article.message').filter({hasText:text});
const fixture = (t, hasTouch = false) => startFixture(t, undefined, undefined, {independentPeer:true, contextOptions:{hasTouch, deviceScaleFactor:1.5, reducedMotion:'reduce', locale:'en-US', colorScheme:'light'}});
async function screenshot(p, filename) {
  if (process.env.FERRY_SCREENSHOTS) await p.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, filename), animations:'disabled'});
}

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
const manage = p => p.locator('#timeline-chooser').getByRole('button', {name:'Manage timelines', exact:true});
const focused = async loc => assert.ok(await loc.evaluate(el => el.matches(':focus')), `Expected focus on ${loc}`);
async function uncovered(loc) {
  assert.ok(await loc.evaluate(el => {
    const r = el.getBoundingClientRect(); return el.contains(document.elementFromPoint(r.x+r.width/2, r.y+r.height/2));
  }), `${loc} is clipped or covered`);
}
async function manager(p, compactLabel, via = 'click') {
  await p.bringToFront();
  const opener = compactLabel ? switcher(p, compactLabel) : manage(p);
  await opener.waitFor(); assert.equal(await opener.getAttribute('id'), compactLabel ? 'timeline-switcher' : 'timeline-manage');
  assert.equal(await opener.getAttribute('aria-controls'), 'timeline-menu');
  assert.equal(await opener.getAttribute('aria-haspopup'), 'dialog');
  if (via === 'keyboard') {
    await p.locator(compactLabel ? '#sidebar-toggle' : selector).press('Tab'); await focused(opener); await p.keyboard.press('Enter');
  } else if (via === 'touch') await opener.tap();
  else await opener.click();
  const menu = p.getByRole('dialog', {name:'Manage timelines', exact:true});
  await menu.waitFor(); assert.ok(await menu.evaluate(el => el.matches('dialog#timeline-menu:modal')));
  assert.equal(await p.locator('select#timeline-select').count(), 1);
  if (compactLabel) {
    assert.equal(await p.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
    const quick = menu.getByRole('combobox', {name:'Timeline', exact:true});
    assert.equal(await quick.getAttribute('id'), 'timeline-select'); await focused(quick);
    assert.ok(await manage(p).isHidden());
  } else {
    assert.equal(await menu.locator('select').count(), 0, 'Expanded quick switch stays in the sidebar');
    await focused(menu.locator('#timeline-new'));
  }
  for (const [id, label] of [['timeline-new','Add timeline'],['timeline-rename','Rename timeline'],['timeline-remove','Remove timeline']]) {
    const action = menu.getByRole('button', {name:label, exact:true});
    assert.equal(await action.getAttribute('id'), id); assert.equal(await action.innerText(), label);
  }
  return menu;
}
async function protectedActions(menu) {
  for (const id of ['timeline-rename','timeline-remove']) {
    const action = menu.locator(`#${id}`); assert.ok(await action.isVisible()); assert.ok(await action.isDisabled());
  }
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
async function create(p, dirty = false) {
  const menu = await manager(p); await menu.locator('#timeline-new').click();
  assert.equal(await p.locator('dialog#timeline-picker').count(), 0);
  const input = menu.getByRole('textbox', {name:'New timeline name', exact:true});
  await focused(input); await input.fill(name);
  const discard = dirty && decideConfirmation(p);
  await menu.getByRole('button', {name:'Add and open', exact:true}).click();
  if (dirty) assert.match(await discard, /discard unsent/i);
  await chosen(p, name);
  const id = room(p); assert.match(id, /^[0-9a-f]{32}$/); return id;
}
async function choose(p, id, label, {compactFrom} = {}) {
  // This browser joined before the peer created the room. Do not reload: the
  // list must catch up on focus or the next catalog refresh, without switching it.
  const previous = room(p), select = p.locator(selector);
  await p.bringToFront();
  if (compactFrom) {
    await p.setViewportSize({width:320, height:568}); await manager(p, compactFrom);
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
  await openChatView(p, 'search'); await p.locator('#search-query').fill('crossing'); await click(p, '#search-submit');
}
async function checkViews(p, {text, textID, f, fileID}) {
  await article(p, f.name).waitFor(); assert.deepEqual(await ids(p, '#messages'), [textID, fileID]);
  // Both timelines match the same query and have the same starred filename. IDs and bytes, not labels, distinguish them.
  await search(p); await p.locator('#search-status').filter({hasText:'shown'}).waitFor();
  assert.deepEqual(await ids(p, '#search-results'), [fileID, textID]);
  await openChatView(p, 'favorites'); await p.locator('#favorites-status').filter({hasText:/^1 favorite,/}).waitFor();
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
async function layout(p, width, height, currentName) {
  const mobile = width <= 640;
  await p.bringToFront(); await p.setViewportSize({width, height});
  // Chromium can acknowledge emulation before the document has applied its new
  // viewport. Wait for the actual CSS viewport and rail, including at exactly 640px.
  await p.waitForFunction(({width, height, mobile}) =>
    innerWidth === width && innerHeight === height && matchMedia('(max-width: 640px)').matches === mobile &&
    (!mobile || document.querySelector('#sidebar').getBoundingClientRect().width === 56),
  {width, height, mobile}, {timeout:5000});
  const inside = async loc => {
    const b = await loc.boundingBox(); assert.ok(b && b.width > 0 && b.height > 0 && b.x >= 0 && b.x+b.width <= width+1 && b.y >= 0 && b.y+b.height <= height+1, `${width}×${height}: ${loc} ${JSON.stringify(b)}`); return b;
  };
  const rail = p.locator('#sidebar'), railBox = await inside(rail);
  if (mobile) assert.equal(railBox.width, 56, `${width}px: preserve the icon rail`);
  const right = b => b.x+b.width, bottom = b => b.y+b.height;
  const boxes = [];
  for (const id of ['sidebar-toggle', ...(mobile ? ['timeline-switcher'] : []), 'timeline-button','tags-button','export-button','device-button','settings-button']) {
    const b = await inside(rail.locator(`#${id}`));
    assert.ok(b.x >= railBox.x && right(b) <= right(railBox), `${width}px: ${id} stays in the rail`);
    boxes.push(b);
  }
  for (let i=1; i<boxes.length; i++) assert.ok(boxes[i].y >= bottom(boxes[i-1])-1, 'Rail controls must not overlap');
  const [timeline, exportButton, tags, devices] = boxes.slice(-5);
  assert.ok(devices.y > height/2 && devices.y-tags.y > tags.y-exportButton.y && tags.y-exportButton.y === exportButton.y-timeline.y, 'Global navigation is separated at the bottom');
  assert.deepEqual(await rail.getByRole('navigation', {name:'Timeline views'}).locator('button').evaluateAll(es=>es.map(e=>e.id)), ['timeline-button','tags-button','export-button']);
  assert.deepEqual(await rail.getByRole('navigation', {name:'Server and browser'}).locator('button').evaluateAll(es=>es.map(e=>e.id)), ['device-button','settings-button']);
  // The chat bar: the filter, then Favorites, Search and More options on one row.
  const tools = ['#timeline-filter','#chat-favorites','#chat-search','#chat-more'], toolBoxes = [];
  for (const id of tools) toolBoxes.push(await inside(p.locator(id)));
  const middle = b => b.y+b.height/2;
  for (let i=1; i<tools.length; i++) {
    assert.ok(right(toolBoxes[i-1]) <= toolBoxes[i].x+1 && Math.abs(middle(toolBoxes[i])-middle(toolBoxes[0])) <= 1, `${width}px: ${tools[i]} follows ${tools[i-1]} on one row`);
  }
  const more = toolBoxes.at(-1);
  await click(p, '#chat-more');
  assert.deepEqual(await p.locator('#chat-more-menu [role="menuitem"]').evaluateAll(es => es.map(e => e.id)), ['select-messages','auto-cleanup','clear-history']);
  for (const id of ['#select-messages','#auto-cleanup','#clear-history']) { await inside(p.locator(id)); await uncovered(p.locator(id)); }
  await screenshot(p, `chat-menu-${width}.png`);
  await p.keyboard.press('Escape'); await p.locator('#chat-more-menu').waitFor({state:'hidden'}); await focused(p.locator('#chat-more'));
  await inside(p.locator('#composer')); assert.ok(await p.evaluate(()=>document.documentElement.scrollWidth === innerWidth));
  if (!mobile) {
    assert.ok(await rail.locator('#timeline-switcher').isHidden());
    const chooser = rail.locator('#timeline-chooser'), row = await inside(chooser);
    const profile = await inside(rail.locator('#profile-button')), toggle = boxes[0], photo = await inside(rail.locator('#sidebar-photo'));
    const select = await inside(chooser.locator('#timeline-select')), action = await inside(manage(p));
    // A customizable native select can contain its own inert presentation button.
    assert.deepEqual(await chooser.locator('button:not(select button)').evaluateAll(es=>es.map(e=>e.id)), ['timeline-manage']);
    await uncovered(chooser.locator('#timeline-select')); await uncovered(manage(p));
    assert.ok(right(profile) <= toggle.x && Math.abs((profile.y+profile.height/2)-(toggle.y+toggle.height/2)) <= 1, 'Toggle to the right of profile');
    assert.ok(Math.abs(select.x-photo.x) <= 1 && row.y >= bottom(profile)-1 && bottom(row) <= timeline.y+1, 'Chooser below avatar, before timeline views');
    assert.equal(timeline.height, 40, 'Standard desktop sidebar control height');
    assert.ok([row.height, select.height, action.height, action.width].every(size => size === timeline.height),
      'Both controls match the navigation row height and the manager is square');
    assert.ok(right(select) < action.x && right(action) <= right(row)+1 && Math.abs(action.y-select.y) <= 1, 'One selector row, no stacked actions');
    await screenshot(p, 'rail-desktop-review.png');
  } else {
    assert.ok(await rail.locator('#profile-button').isHidden());
    assert.deepEqual(await p.getByRole('combobox').evaluateAll(es => es.map(e => e.id)), [], 'Compact chat offers no second room switcher');
    assert.equal(await p.getByRole('button', {name: /^Filter by type/}).count(), 1, 'Compact chat offers a content filter');
    assert.ok(more.y < bottom(boxes[0]), 'Do not reserve an empty selector row above the chat toolbar');
  }
  const menu = await manager(p, mobile ? currentName : null, 'keyboard'); await inside(menu);
  if (mobile) { await inside(menu.locator('#timeline-select')); await uncovered(menu.locator('#timeline-select')); }
  for (const id of ['timeline-new','timeline-rename','timeline-remove','timeline-menu-close']) {
    const action = menu.locator(`#${id}`); await inside(action); await uncovered(action);
  }
  // Even a clickable native select can clip a short name.
  const label = await p.locator(selector).evaluate(el => {
    const style = getComputedStyle(el), ctx = document.createElement('canvas').getContext('2d');
    ctx.font = `${style.fontWeight} ${style.fontSize} ${style.fontFamily}`;
    const name = el.selectedOptions[0].label;
    return {name, textWidth:ctx.measureText(name).width, available:el.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight)};
  });
  assert.equal(label.name, currentName); assert.ok(label.available > label.textWidth, `${width}px: show the selected room name`);
  const add = menu.locator('#timeline-new'); await add.press('Enter');
  const input = menu.locator('#timeline-name'); await inside(input); await inside(menu.locator('#timeline-add')); await focused(input);
  assert.equal(await p.locator('dialog:modal').count(), 1, 'Editor is inline, not a second Add dialog');
  await p.keyboard.press('Escape'); await input.waitFor({state:'hidden'}); await focused(add);
  await p.keyboard.press('Escape'); await menu.waitFor({state:'hidden'}); await focused(mobile ? switcher(p, currentName) : manage(p));
}

async function rename(p, from, to, compact) {
  const url = p.url(), id = room(p), documentStart = await p.evaluate(() => performance.timeOrigin);
  const menu = await manager(p, compact ? from : null, 'keyboard'), size = compact ? '320' : 'desktop';
  if (!compact) assert.equal(await menu.locator('#timeline-current').innerText(), `Current timeline: ${from}`);
  await screenshot(p, `timeline-manager-${size}.png`);
  const action = menu.locator('#timeline-rename'); await action.press('Enter');
  const input = menu.getByRole('textbox', {name:'Timeline name',exact:true}), save = menu.getByRole('button', {name:'Save name',exact:true});
  assert.equal(await input.getAttribute('id'), 'timeline-name'); assert.equal(await save.getAttribute('id'), 'timeline-add');
  await focused(input); assert.equal(await input.inputValue(), from); assert.ok(await save.isDisabled());
  await input.fill(to); await screenshot(p, `timeline-rename-${size}.png`);
  const endpoint = origin(p)+`${catalog}/${id}`;
  const [reply] = await Promise.all([p.waitForResponse(r => r.url() === endpoint && r.request().method() === 'PATCH'), compact ? save.click() : input.press('Enter')]);
  assert.deepEqual(reply.request().postDataJSON(), {name:to,expected_name:from});
  assert.equal(reply.status(), 200); assert.deepEqual(await reply.json(), {id,name:to});
  await menu.locator('#timeline-picker-status').filter({hasText:`Renamed timeline to “${to}”.`}).waitFor(); await focused(action);
  await menu.getByRole('button', {name:'Close', exact:true}).click(); await focused(compact ? switcher(p,to) : manage(p));
  await chosen(p, to, compact); assert.equal(p.url(), url); assert.equal(await p.evaluate(() => performance.timeOrigin), documentStart, 'Rename does not navigate');
}

async function exerciseRenames(page, peer, home, id, history) {
  const scope = `${catalog}/${id}`, before = await get(peer, scope+'/export');
  // Keep independent, unsent work in both the writer and the reading tab.
  const drafts = [[page,'Keep desktop notes','desktop.bin'], [peer,'Keep mobile notes','mobile.bin']];
  for (const [p,text,filename] of drafts) {
    await p.locator('#text').fill(text); await p.locator('#file').setInputFiles(file(filename, Buffer.from(text)));
    await p.locator('#attachment-queue .file-name').filter({hasText:filename}).waitFor();
  }
  const next = 'Evening ferry', last = 'Night crossing';
  await search(peer); await peer.locator('#search-status').filter({hasText:'2 shown'}).waitFor();
  await rename(page, name, next, false);
  const stale = await api(peer, scope, 'PATCH', {name:'Outdated copy',expected_name:name});
  assert.equal(stale.status, 409); assert.equal(stale.json.error.code, 'timeline_changed');
  // A different tab of the *same profile* stays in Default but refreshes its
  // catalog. The independent compact client must also refresh the active label.
  await home.bringToFront(); await home.locator(selector).focus();
  const option = home.locator(selector).locator(`option[value="${id}"]`).filter({hasText:next});
  await option.waitFor({state:'attached', timeout:22000}); await chosen(home, 'Default');
  await peer.bringToFront(); await switcher(peer, next).waitFor({timeout:22000});
  await peer.locator('#search-page').waitFor(); assert.equal(await peer.locator('#search-page .devices-head > p').textContent(), `Timeline: ${next}`);
  assert.deepEqual(await ids(peer, '#search-results'), [history.fileID,history.textID]);
  await click(peer, '#timeline-button'); await chosen(peer, next, true);
  await rename(peer, next, last, true);
  await page.bringToFront(); await page.locator(selector).focus(); await chosen(page, last);
  for (const [p,text,filename] of drafts) {
    assert.equal(room(p), id); assert.deepEqual(await ids(p, '#messages'), [history.textID,history.fileID]);
    assert.equal(await p.locator('#text').inputValue(), text); assert.deepEqual(await p.locator('#attachment-queue .file-name').allTextContents(), [filename]);
    await p.locator('#attachment-queue .remove-file').click(); await p.locator('#text').fill('');
  }
  const after = await get(page, scope+'/export'); assert.equal(after.archive_id, before.archive_id); assert.deepEqual(after.items, before.items);
  return last;
}

test('two joined browsers and independent tabs isolate sends, search, stars and ZIPs; desktop and compact renames preserve drafts and history', async t => {
  const {page, peer, errors} = await fixture(t);
  await chosen(page, 'Default'); await chosen(peer, 'Default');
  const home = await page.context().newPage(); await home.goto(origin(page)); await chosen(home, 'Default');
  await click(page, '#settings-button'); await page.locator('#profile-name').fill('Office PC'); await page.locator('#profile-name').press('Tab');
  await click(page, '#timeline-button'); await page.locator('#text').fill('Do not move this draft');
  await page.locator('#file').setInputFiles(file('unsent.bin', Buffer.from('never publish')));
  await page.locator('#attachment-queue .file-name').filter({hasText:'unsent.bin'}).waitFor();
  assert.equal(await page.locator('#text').inputValue(), 'Do not move this draft');
  const id = await create(page, true);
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
  const renamed = await exerciseRenames(page, peer, home, id, b);
  for (const [width,height] of [[1280,700],[640,600],[320,568]]) await layout(page, width, height, renamed);
  assert.equal(await page.locator('#composer-timeline').innerText(), `Timeline: ${renamed}`);
  await screenshot(page, 'rail-320-review.png');
  await clickChatAction(page, '#select-messages'); await article(page, b.text).getByRole('checkbox').check();
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected'); assert.ok(!await page.locator('#chat-more').isVisible());
  await click(page, '#cancel-selection'); await page.locator('#chat-more').waitFor();

  // The local lock is global to this profile; a proof typed in another tab must
  // not survive locking it. Clearing Default must keep the renamed history intact.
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
  assert.equal(await checkViews(peer, b), archiveB, 'Renaming preserves the ZIP identity, transcript and original file bytes');
  assert.deepEqual(errors, []);
});

async function confirmation(p, button, count, label = name) {
  if (button === '#timeline-remove') await manager(p);
  if (button === '#clear-history') await clickChatAction(p, button); else await click(p, button);
  await p.locator('#timeline-confirmation:enabled').waitFor();
  const dialog = p.locator('dialog#timeline-confirm-dialog:modal'); await focused(dialog.locator('#timeline-cancel'));
  const summary = await dialog.locator('#timeline-confirm-summary').innerText();
  assert.ok(summary.includes(label), summary); assert.match(summary, new RegExp(`\\b${count}\\b`));
  const box = await dialog.boundingBox(), vp = p.viewportSize();
  assert.ok(box.x >= 0 && box.y >= 0 && box.x+box.width <= vp.width+1 && box.y+box.height <= vp.height+1, 'Whole confirmation fits the viewport');
  assert.equal(await dialog.locator('label[for="timeline-confirmation"] strong').innerText(), button === '#timeline-remove' ? removePhrase : phrase); assert.equal(await p.locator('#timeline-confirmation').inputValue(), '');
  assert.ok(await p.locator('#timeline-confirm').isDisabled()); assert.ok(!await p.locator('#timeline-confirm').evaluate(e=>e===document.activeElement));
}
async function confirm(p, endpoint, method, status) {
  await p.locator('#timeline-confirmation').fill(method === 'DELETE' ? removePhrase : phrase);
  const [response] = await Promise.all([p.waitForResponse(r => new URL(r.url()).pathname === endpoint && r.request().method() === method), click(p, '#timeline-confirm')]);
  assert.equal(response.status(), status);
  return response;
}

async function shortTouchManager(p) {
  // At this height the dialog can scroll. Controls must remain reachable by
  // touch without sideways panning in both the compact rail and expanded drawer.
  const viewport = p.viewportSize(); await p.setViewportSize({width:320,height:250});
  const toggle = p.locator('#sidebar-toggle');
  for (const compact of [true,false]) {
    if (!compact) await toggle.tap();
    const opener = compact ? switcher(p, name) : manage(p); await opener.waitFor();
    const size = await opener.boundingBox(); assert.ok(size.height >= 44 && (compact || size.width >= 44), 'Coarse-pointer target, not the slim desktop icon');
    const menu = await manager(p, compact ? name : null, 'touch');
    const fits = async () => assert.ok(await menu.evaluate(el => {
      const b = el.getBoundingClientRect(); return b.left >= 0 && b.right <= innerWidth+1 && b.top >= 0 && b.bottom <= innerHeight+1 && el.scrollWidth <= el.clientWidth;
    }), 'Short viewport: dialog stays inside the screen without horizontal overflow');
    await fits(); const action = menu.locator('#timeline-rename'); await action.tap();
    const input = menu.locator('#timeline-name'); await focused(input); await input.fill('Do not publish'); await fits();
    const cancel = menu.getByRole('button', {name:'Cancel', exact:true});
    await p.keyboard.press('Tab'); await focused(cancel); await uncovered(cancel); await cancel.tap(); await focused(action);
    if (!compact) {
      const remove = menu.locator('#timeline-remove'); await remove.tap();
      const review = p.locator('dialog#timeline-confirm-dialog:modal'); await review.locator('#timeline-confirmation:enabled').waitFor();
      const back = review.getByRole('button', {name:'Cancel', exact:true}); await focused(back); await back.tap(); await focused(remove);
    }
    await menu.getByRole('button', {name:'Close', exact:true}).tap(); await menu.waitFor({state:'hidden'}); await focused(opener);
  }
  await p.setViewportSize(viewport); await chosen(p, name);
}

test('clear requires exact current confirmation and affects only one timeline; a peer cannot send to Default after removal', async t => {
  const {page, peer, errors} = await fixture(t, true);
  const a = await seed(page, 'Keep the morning crossing.', [7,0,247]);
  const before = await get(page, '/api/v1/export');
  await chosen(peer, 'Default'); await chosen(page, 'Default');
  const defaultMenu = await manager(page); await protectedActions(defaultMenu); await defaultMenu.getByRole('button', {name:'Close', exact:true}).click();
  const protectedRename = await api(page, `${catalog}/default`, 'PATCH', {name:'Not Default',expected_name:'Default'});
  assert.equal(protectedRename.status, 409); assert.equal(protectedRename.json.error.code, 'default_timeline');
  const protectedDefault = await api(page, `${catalog}/default`, 'DELETE', {confirmation:removePhrase, revision:before.revision});
  assert.equal(protectedDefault.status, 409); assert.equal(protectedDefault.json.error.code, 'default_timeline');
  const id = await create(page), scope = `${catalog}/${id}`, clear = scope+'/clear';
  await shortTouchManager(page);
  await choose(peer, id, name); const b = await seed(peer, 'Clear the evening crossing.', [8,0,248]);
  await article(page, b.f.name).waitFor(); const snapshot = await get(peer, scope+'/export');
  const writes = []; page.on('request', req => { if (req.url() === origin(page)+clear && req.method()==='POST') writes.push(req.postDataJSON()); });
  const input = page.locator('#timeline-confirmation'), dialog = page.locator('#timeline-confirm-dialog');
  await confirmation(page, '#clear-history', 2);
  if (process.env.FERRY_SCREENSHOTS) await dialog.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'clear-history.png'), animations:'disabled'});
  for (const wrong of [removePhrase,'delete all','Delete all ',' Delete all']) {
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
  await peer.bringToFront(); await openChatView(peer, 'favorites'); await peer.locator('#favorites-results article').waitFor();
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
    await openChatView(p, 'favorites'); await p.locator('#favorites-status').filter({hasText:'No favorites'}).waitFor(); assert.deepEqual(await ids(p, '#favorites-results'), []);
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
    await input.fill(phrase); assert.ok(await page.locator('#timeline-confirm').isDisabled());
    const reviewed = await get(page, scope);
    assert.equal((await api(page, scope, 'DELETE', {confirmation:phrase, revision:reviewed.revision})).status, 400);
    assert.deepEqual(await get(page, scope), reviewed);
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
  const missingMenu = await manager(watching); await protectedActions(missingMenu); await missingMenu.getByRole('button', {name:'Close', exact:true}).click();
  await watching.locator(selector).selectOption('default'); await chosen(watching, 'Default'); await article(watching, a.text).waitFor();
  await chosen(page, 'Default'); await article(page, a.text).waitFor(); assert.deepEqual(await ids(page, '#messages'), [a.textID,a.fileID]);
  assert.deepEqual(await get(page, '/api/v1/export'), before); assert.deepEqual((await get(page, catalog)).timelines, [{id:'default',name:'Default'}]);
  await checkViews(page, a); assert.deepEqual(errors, []);
});
