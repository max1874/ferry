// Tags against the packaged server (FERRY_BIN): the Tags page, the Tags submenu of the message and
// group menus, pills, the chat filter and Search pickers, and sync between two devices.
// node --test scripts/web-tags.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const {openMessageActions, openChatView} = require('../internal/webui/test-actions.cjs');

const options = {contextOptions: {reducedMotion: 'reduce', locale: 'en-US', colorScheme: 'light'}};
const article = (p, text, root = '#messages') => p.locator(`${root} article.message`).filter({hasText: text});
const txt = (name, body = name) => ({name, mimeType: 'text/plain', buffer: Buffer.from(body)});
const origin = p => new URL(p.url()).origin;
const TAG_COLOR_NAMES = ['gray', 'red', 'orange', 'yellow', 'green', 'teal', 'blue', 'purple', 'pink',
  'slate', 'coral', 'amber', 'lime', 'mint', 'cyan', 'sky', 'violet', 'rose',
  'brown', 'maroon', 'gold', 'olive', 'tan', 'navy', 'indigo', 'lavender', 'magenta'];
async function screenshot(p, filename) {
  if (process.env.FERRY_SCREENSHOTS) await p.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}
async function api(p, pathname, method = 'GET', body) {
  return p.evaluate(async ({pathname, method, body}) => {
    const r = await fetch(pathname, {method, redirect: 'error', headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`,
      'Content-Type': 'application/json'}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: r.status, json: await r.json()};
  }, {pathname, method, body});
}
async function ok(p, pathname, method, body, status = 200) {
  const reply = await api(p, pathname, method, body);
  assert.equal(reply.status, status, `${method || 'GET'} ${pathname}: ${JSON.stringify(reply.json)}`);
  return reply.json;
}
// Every Ferry API request the page makes, in order.
function record(p) {
  const calls = [];
  p.on('request', r => {
    const u = new URL(r.url());
    if (u.pathname.startsWith('/api/v1/')) calls.push({method: r.method(), path: u.pathname, query: u.search, body: r.postData()});
  });
  return calls;
}
const catalog = async p => (await ok(p, '/api/v1/tags')).tags;
const newTag = (p, name, color, timeline) => ok(p, '/api/v1/tags', 'POST',
  timeline ? {name, color, scope: 'timeline', timeline_id: timeline} : {name, color, scope: 'all'}, 201);
const newTimeline = async (p, name) => (await ok(p, '/api/v1/timelines', 'POST', {name}, 201)).id;
const assign = (p, timeline, ids, add = [], remove = []) => ok(p, `/api/v1/timelines/${timeline}/messages/tags`, 'POST', {message_ids: ids, add, remove});
const messageID = (p, text, root) => article(p, text, root).first().getAttribute('data-message-id');
async function openRoom(p, id) {
  await p.goto(`${origin(p)}/${id === 'default' ? '' : `?timeline=${id}`}`); await p.locator('#composer').waitFor();
}
async function openTags(p) {
  await p.locator('#tags-button').click();
  await p.locator('#tags-page h1').waitFor();
  await p.waitForFunction(() => !document.querySelector('#tags-status').textContent);
}
// The Tags page as the user reads it: [section title, [row text...]] for each visible list.
const lists = p => p.locator('#tags-page section:not([hidden])').evaluateAll(sections => sections.map(s =>
  [s.querySelector('h2').textContent, [...s.querySelectorAll('.tag-row')].map(row =>
    `${row.querySelector('.tag-dot').className.match(/tag-color-(\w+)/)[1]} ${row.querySelector('.tag-name').textContent} · ${row.querySelector('.tag-count').textContent}`)]));
async function waitLists(p, expected) {
  try { await p.waitForFunction(want => JSON.stringify([...document.querySelectorAll('#tags-page section:not([hidden])')].map(s =>
    [s.querySelector('h2').textContent, [...s.querySelectorAll('.tag-row')].map(row =>
      `${row.querySelector('.tag-dot').className.match(/tag-color-(\w+)/)[1]} ${row.querySelector('.tag-name').textContent} · ${row.querySelector('.tag-count').textContent}`)])) === want,
    JSON.stringify(expected)); }
  catch { assert.deepEqual(await lists(p), expected); }
}
const tagRow = (p, name) => p.locator('#tags-page .tag-row').filter({has: p.locator('.tag-name', {hasText: new RegExp(`^${name}$`)})});
const editor = p => p.getByRole('dialog', {name: /^(Add|Edit) tag$/});
async function fillEditor(p, {name, color, shared}) {
  const dialog = editor(p); await dialog.waitFor();
  if (name !== undefined) await dialog.getByRole('textbox', {name: 'Name', exact: true}).fill(name);
  if (color) await dialog.getByRole('radio', {name: color, exact: true}).check({force: true});
  if (shared !== undefined) await dialog.getByRole('checkbox', {name: 'Share with all timelines', exact: true}).setChecked(shared);
  await dialog.getByRole('button', {name: 'Save', exact: true}).click();
}
// WCAG contrast of every pill color against its own background over the page, in the theme now applied.
const pillContrast = p => p.evaluate(TAG_COLOR_NAMES => {
  const canvas = document.createElement('canvas'); canvas.width = canvas.height = 1;
  const ctx = canvas.getContext('2d', {willReadFrequently: true});
  const over = (...colors) => { ctx.clearRect(0, 0, 1, 1); for (const c of colors) { ctx.fillStyle = c; ctx.fillRect(0, 0, 1, 1); } return [...ctx.getImageData(0, 0, 1, 1).data].slice(0, 3); };
  const luminance = rgb => rgb.map(v => v / 255).map(v => v <= .03928 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4).reduce((sum, v, i) => sum + v * [.2126, .7152, .0722][i], 0);
  const base = getComputedStyle(document.body).backgroundColor, out = {};
  for (const color of [...TAG_COLOR_NAMES, '']) {
    const pill = document.createElement('span'); pill.className = `tag-pill ${color ? `tag-color-${color}` : 'tag-more'}`; pill.textContent = 'Tag';
    document.querySelector('#messages').append(pill);
    const style = getComputedStyle(pill), back = luminance(over(base, style.backgroundColor)), ink = luminance(over(base, style.backgroundColor, style.color));
    out[color || '+N'] = Math.round((Math.max(back, ink) + .05) / (Math.min(back, ink) + .05) * 10) / 10;
    pill.remove();
  }
  return out;
}, TAG_COLOR_NAMES);
const status = p => p.locator('#tags-status').innerText();
const settled = (p, text) => p.waitForFunction(t => document.querySelector('#tags-status').textContent === t, text);
// Pills of one mounted message or group header: [[text, color]...] as painted, hidden containers read as none.
const pills = container => container.evaluate(el => el.hidden ? [] : [...el.querySelectorAll('.tag-pill')].map(p =>
  [p.textContent, (p.className.match(/tag-color-(\w+)/) || [, 'more'])[1]]));
const messagePills = (p, text, root) => pills(article(p, text, root).first().locator(':scope > .message-head > .message-tags'));
const waitPills = (p, text, expected, root = '#messages') => p.waitForFunction(({text, expected, root}) => {
  const a = [...document.querySelectorAll(`${root} article.message`)].find(a => a.textContent.includes(text));
  const c = a?.querySelector(':scope > .message-head > .message-tags');
  return !!c && JSON.stringify(c.hidden ? [] : [...c.querySelectorAll('.tag-pill')].map(p => p.textContent)) === JSON.stringify(expected);
}, {text, expected, root});
// Open Tags ▸ of a message (or of a group header) by keyboard.
// The chat's tag filter: entries as name:checked:color, chosen by clicking.
const tagFilterEntries = p => p.locator('#timeline-tag-filter-menu [role^="menuitem"]').evaluateAll(es =>
  es.map(e => `${e.textContent}:${e.getAttribute('aria-checked')}:${e.querySelector('.tag-dot')?.className.match(/tag-color-(\w+)/)[1] || ''}`));
async function chooseTag(p, name) {
  const menu = p.locator('#timeline-tag-filter-menu');
  if (await menu.isHidden()) await p.locator('#timeline-tag-filter').click();
  await menu.getByRole('menuitemcheckbox', {name, exact: true}).click();
  await p.keyboard.press('Escape'); await menu.waitFor({state: 'hidden'});
}
async function chooseType(p, name) {
  await p.locator('#timeline-filter').click();
  await p.locator('#timeline-filter-menu').getByRole('menuitemcheckbox', {name, exact: true}).click();
  await p.keyboard.press('Escape'); await p.locator('#timeline-filter-menu').waitFor({state: 'hidden'});
}
async function openTagMenu(p, target, group = false) {
  let actions;
  if (group) {
    await target.locator('summary').press('Shift+F10');
    actions = p.getByRole('group', {name: 'Group actions'}); await actions.waitFor();
  } else actions = await openMessageActions(target);
  await actions.getByRole('button', {name: 'Tags', exact: true}).click();
  const menu = actions.getByRole('group', {name: 'Tags', exact: true}); await menu.waitFor();
  return {actions, menu};
}
const menuState = menu => menu.locator('.tag-menu-item').evaluateAll(items => items.map(i =>
  `${i.querySelector('.tag-menu-name').textContent}:${i.getAttribute('aria-pressed')}:${i.querySelector('.tag-dot').className.match(/tag-color-(\w+)/)[1]}`));
async function toggleTag(p, menu, name) {
  const done = p.waitForResponse(r => /\/messages\/tags$/.test(new URL(r.url()).pathname) && r.request().method() === 'POST');
  await menu.getByRole('button', {name, exact: true}).click();
  const response = await done; assert.equal(response.status(), 200);
  await p.waitForFunction(() => !document.querySelector('.tag-menu-status')?.textContent);
  return JSON.parse(response.request().postData());
}

test('Tags page: add, edit, keep only here, delete and copy, with the exact copy and counts', async t => {
  const {page, errors} = await startFixture(t, null, null, options);
  const calls = record(page);
  // After Export, in the timeline views.
  assert.deepEqual(await page.getByRole('navigation', {name: 'Timeline views'}).locator('button').evaluateAll(es => es.map(e => `${e.id}|${e.textContent.trim()}`)),
    ['timeline-button|Timeline', 'tags-button|Tags', 'export-button|Export']);
  await openTags(page);
  assert.equal(await page.locator('#tags-button').getAttribute('aria-current'), 'page');
  assert.equal(await page.locator('#tags-page h1').innerText(), 'Tags');
  assert.equal(await page.locator('#tags-subtitle').textContent(), 'Timeline: Default');
  // The line above the title looks exactly like Export's and Favorites'.
  assert.deepEqual(...await page.evaluate(() => ['#tags-subtitle', '#export-page .devices-head > p'].map(s => {
    const c = getComputedStyle(document.querySelector(s));
    return [c.fontSize, c.fontWeight, c.color, c.textTransform, c.letterSpacing, c.marginTop, c.marginBottom];
  })));
  // Settings starts at the same height and uses the same line and title style as the other pages.
  assert.deepEqual(...await page.evaluate(() => [['#settings-page', '.settings-eyebrow', '#settings-title'], ['#tags-page', '#tags-subtitle', '#tags-title']].map(([main, line, title]) => {
    const css = s => getComputedStyle(document.querySelector(s)), l = css(line), t = css(title);
    return [css(main).paddingTop, l.fontSize, l.fontWeight, l.color, l.textTransform, l.letterSpacing, l.marginBottom, t.fontSize, t.letterSpacing, t.fontWeight, t.marginTop];
  })));
  assert.equal(await page.locator('#tags-empty').innerText(), 'No tags yet. Add one to label messages and file groups.');
  assert.deepEqual(await page.locator('#tags-page .tags-toolbar button').evaluateAll(es => es.map(e => `${e.textContent}|${e.disabled}`)), ['Add tag|false', 'Copy tags…|true']);
  assert.equal(await page.locator('#tag-copy-note').innerText(), 'This timeline has no tags of its own.');
  // Same top-right bar as Search and Favorites.
  const back = page.locator('#tags-page .page-bar .back-to-chat');
  assert.equal((await back.innerText()).trim(), await page.locator('#search-page .page-bar .back-to-chat').evaluate(e => e.textContent.trim()));
  const [bar, content] = await Promise.all([back.boundingBox(), page.locator('#tags-page .devices-content').boundingBox()]);
  assert.ok(bar.x + bar.width <= content.x + content.width + 1 && bar.x > content.x + content.width / 2, 'Back is at the top right');
  await screenshot(page, 'tags-empty.png');

  // Add: 27 named colors, sharing on by default.
  await page.getByRole('button', {name: 'Add tag', exact: true}).click();
  const dialog = editor(page); await dialog.waitFor();
  assert.equal(await dialog.locator('h2').innerText(), 'Add tag');
  assert.deepEqual(await dialog.getByRole('radio').evaluateAll(es => es.map(e => e.getAttribute('aria-label'))),
    TAG_COLOR_NAMES.map(n => n[0].toUpperCase() + n.slice(1)));
  assert.ok(await dialog.getByRole('checkbox', {name: 'Share with all timelines', exact: true}).isChecked());
  assert.ok(await dialog.getByRole('textbox', {name: 'Name', exact: true}).evaluate(e => e === document.activeElement));
  // An empty name is refused in place, before any request.
  await dialog.getByRole('button', {name: 'Save', exact: true}).click();
  assert.equal(await page.locator('#tag-editor-status').innerText(), 'Enter a tag name.');
  assert.equal(calls.filter(c => c.method === 'POST' && c.path === '/api/v1/tags').length, 0);
  await screenshot(page, 'tags-editor.png');
  await fillEditor(page, {name: '  Work  ', color: 'Blue'});
  await settled(page, 'Added “Work”.');
  assert.deepEqual(JSON.parse(calls.findLast(c => c.method === 'POST' && c.path === '/api/v1/tags').body), {name: 'Work', color: 'blue', scope: 'all'});
  assert.deepEqual(await lists(page), [['Shared with all timelines', ['blue Work · 0 messages']]]);
  assert.ok(await page.locator('#tags-empty').isHidden());

  // A tag of this timeline only.
  await page.getByRole('button', {name: 'Add tag', exact: true}).click();
  await fillEditor(page, {name: 'Errands', color: 'Red', shared: false});
  await settled(page, 'Added “Errands”.');
  assert.deepEqual(JSON.parse(calls.findLast(c => c.method === 'POST' && c.path === '/api/v1/tags').body),
    {name: 'Errands', color: 'red', scope: 'timeline', timeline_id: 'default'});
  assert.deepEqual(await lists(page), [['Shared with all timelines', ['blue Work · 0 messages']], ['Only in “Default”', ['red Errands · 0 messages']]]);
  assert.equal(await page.locator('#tag-copy-note').innerText(), '');
  assert.ok(await page.getByRole('button', {name: 'Copy tags…', exact: true}).isEnabled());

  // A name already available here is refused in the open form, which stays editable.
  await page.getByRole('button', {name: 'Add tag', exact: true}).click();
  await fillEditor(page, {name: 'work', color: 'Pink'});
  await page.waitForFunction(() => document.querySelector('#tag-editor-status').textContent === 'Another tag already uses this name here.');
  assert.ok(await dialog.evaluate(d => d.open));
  await fillEditor(page, {name: 'Later', color: 'Pink'});
  await settled(page, 'Added “Later”.');

  // Edit name and color.
  await tagRow(page, 'Work').getByRole('button', {name: 'Edit Work', exact: true}).click();
  assert.equal(await dialog.locator('h2').innerText(), 'Edit tag');
  assert.equal(await dialog.getByRole('textbox', {name: 'Name', exact: true}).inputValue(), 'Work');
  assert.ok(await dialog.getByRole('radio', {name: 'Blue', exact: true}).isChecked());
  await fillEditor(page, {name: 'Projects', color: 'Green'});
  await settled(page, 'Saved “Projects”.');
  const patch = calls.findLast(c => c.method === 'PATCH');
  const {expected_revision: revision, ...changed} = JSON.parse(patch.body);
  assert.deepEqual(changed, {name: 'Projects', color: 'green'}); assert.ok(revision);
  assert.deepEqual((await lists(page))[0], ['Shared with all timelines', ['pink Later · 0 messages', 'green Projects · 0 messages']]);

  // Usage: one message here and two in another timeline carry Projects; Later is used nowhere.
  const tags = Object.fromEntries((await catalog(page)).map(tag => [tag.name, tag.id]));
  const harbor = await newTimeline(page, 'Harbor');
  const sent = [];
  for (const [room, text] of [['default', 'here'], [harbor, 'there one'], [harbor, 'there two']]) {
    sent.push((await ok(page, `/api/v1/timelines/${room}/messages/text`, 'POST', {text}, 201)).id);
  }
  await assign(page, 'default', [sent[0]], [tags.Projects, tags.Errands]);
  await assign(page, harbor, sent.slice(1), [tags.Projects]);

  // Turning sharing off asks first, with the exact number of messages elsewhere. Cancel changes nothing.
  await page.locator('#timeline-button').click(); await openTags(page); // Reopening re-reads the counts.
  await waitLists(page, [['Shared with all timelines', ['pink Later · 0 messages', 'green Projects · 3 messages']], ['Only in “Default”', ['red Errands · 1 message']]]);
  await tagRow(page, 'Projects').getByRole('button', {name: 'Edit Projects', exact: true}).click();
  await fillEditor(page, {shared: false});
  const keep = page.locator('#tag-keep'); await keep.waitFor();
  assert.equal(await page.locator('#tag-keep-message').innerText(),
    '“Projects” will belong only to “Default”. It will be removed from 2 messages in other timelines. The messages stay.');
  assert.deepEqual(await keep.locator('button').evaluateAll(es => es.map(e => e.textContent)), ['Cancel', 'Keep only here']);
  assert.ok(await page.locator('#tag-fields').isHidden());
  await screenshot(page, 'tags-keep-only-here.png');
  await keep.getByRole('button', {name: 'Cancel', exact: true}).click();
  assert.ok(await page.locator('#tag-fields').isVisible());
  assert.equal(calls.filter(c => c.method === 'PATCH').length, 1, 'Cancel sends nothing');
  await dialog.getByRole('button', {name: 'Save', exact: true}).click(); await keep.waitFor();
  await keep.getByRole('button', {name: 'Keep only here', exact: true}).click();
  await settled(page, 'Saved “Projects”. Removed it from 2 messages in other timelines.');
  const {expected_revision: _, ...kept} = JSON.parse(calls.findLast(c => c.method === 'PATCH').body);
  assert.deepEqual(kept, {scope: 'timeline', timeline_id: 'default'});
  assert.deepEqual(await lists(page), [['Shared with all timelines', ['pink Later · 0 messages']], ['Only in “Default”', ['red Errands · 1 message', 'green Projects · 1 message']]]);
  assert.deepEqual((await ok(page, `/api/v1/tags/${tags.Projects}/usage`)), {total: 1, timelines: {default: 1}});

  // Nothing elsewhere: the confirmation says so.
  await tagRow(page, 'Later').getByRole('button', {name: 'Edit Later', exact: true}).click();
  await fillEditor(page, {shared: false}); await keep.waitFor();
  assert.equal(await page.locator('#tag-keep-message').innerText(), '“Later” will belong only to “Default”. No messages in other timelines use it.');
  await page.keyboard.press('Escape'); await dialog.waitFor({state: 'hidden'});
  assert.equal((await catalog(page)).find(tag => tag.name === 'Later').scope, 'all');

  // Sharing a local tag again removes nothing and asks nothing.
  await tagRow(page, 'Projects').getByRole('button', {name: 'Edit Projects', exact: true}).click();
  await fillEditor(page, {shared: true});
  await settled(page, 'Saved “Projects”.');
  assert.deepEqual((await lists(page))[0], ['Shared with all timelines', ['pink Later · 0 messages', 'green Projects · 1 message']]);

  // Copy this timeline's own tags to another timeline.
  await page.getByRole('button', {name: 'Add tag', exact: true}).click();
  await fillEditor(page, {name: 'Receipts', color: 'Teal', shared: false});
  await settled(page, 'Added “Receipts”.');
  // Already there under another case and color. The next poll tells this page that the catalog changed.
  const reread = page.waitForResponse(r => new URL(r.url()).pathname === '/api/v1/tags' && r.request().method() === 'GET');
  await newTag(page, 'receipts', 'gray', harbor); await reread;
  await page.getByRole('button', {name: 'Copy tags…', exact: true}).click();
  const copy = page.getByRole('dialog', {name: 'Copy tags', exact: true}); await copy.waitFor();
  assert.equal(await page.locator('#tag-copy-info').innerText(),
    'Copy this timeline’s own tags to another timeline. Messages keep their tags; only the tag names and colors are copied.');
  assert.ok(await copy.getByText('Shared tags are already available in every timeline.', {exact: true}).isVisible());
  // Harbor was added through the API after this page read the timeline list: opening the dialog re-reads it.
  await copy.locator('#tag-copy-target option[value]:not([value=""])').waitFor({state: 'attached'});
  assert.deepEqual(await copy.locator('#tag-copy-target option:not(:disabled)').evaluateAll(es => es.map(e => e.textContent)), ['Harbor']);
  assert.deepEqual(await copy.locator('#tag-copy-list label').evaluateAll(es => es.map(e => `${e.textContent}|${e.querySelector('input').checked}`)),
    ['Errands|true', 'Receipts|true']);
  assert.deepEqual(await copy.locator('.timeline-buttons button').evaluateAll(es => es.map(e => `${e.textContent}|${e.disabled}`)), ['Cancel|false', 'Copy|true']);
  await copy.locator('#tag-copy-target').selectOption({label: 'Harbor'});
  await screenshot(page, 'tags-copy.png');
  await copy.getByRole('button', {name: 'Copy', exact: true}).click();
  await settled(page, 'Copied 1 tag to “Harbor”. Skipped 1 already there.');
  const {expected_revision: __, ...copied} = JSON.parse(calls.findLast(c => c.path === '/api/v1/tags/copy').body);
  assert.deepEqual(copied, {from_timeline: 'default', to_timeline: harbor, tag_ids: [tags.Errands, (await catalog(page)).find(tag => tag.name === 'Receipts').id]});
  assert.deepEqual((await catalog(page)).filter(tag => tag.timeline_id === harbor).map(tag => `${tag.name}|${tag.color}|${tag.count}`), ['Errands|red|0', 'receipts|gray|0']);
  // A dialog reviewed before another device changed the catalog is refused, not applied blindly.
  await page.getByRole('button', {name: 'Copy tags…', exact: true}).click(); await copy.waitFor();
  await copy.locator('#tag-copy-target').selectOption({label: 'Harbor'});
  await ok(page, `/api/v1/tags/${(await catalog(page)).find(tag => tag.timeline_id === harbor && tag.name === 'Errands').id}`, 'DELETE',
    {expected_revision: (await ok(page, '/api/v1/tags')).revision});
  await copy.getByRole('button', {name: 'Copy', exact: true}).click();
  await settled(page, 'Tags changed on another device. Review them and try again.');
  await copy.waitFor({state: 'hidden'});
  // A chosen subset, nothing skipped. The page already shows the current catalog again.
  await page.getByRole('button', {name: 'Copy tags…', exact: true}).click(); await copy.waitFor();
  await copy.locator('#tag-copy-target').selectOption({label: 'Harbor'});
  await copy.getByRole('checkbox', {name: 'Receipts', exact: true}).uncheck();
  await copy.getByRole('button', {name: 'Copy', exact: true}).click();
  await settled(page, 'Copied 1 tag to “Harbor”.');
  await screenshot(page, 'tags-page-light.png');

  // Delete: the count, and the reach of a shared tag.
  await tagRow(page, 'Errands').getByRole('button', {name: 'Delete Errands', exact: true}).click();
  assert.equal(await decideConfirmation(page, false), 'Delete tag “Errands”? It will be removed from 1 message. The messages stay.');
  assert.equal(calls.filter(c => c.method === 'DELETE' && c.path.endsWith(tags.Errands)).length, 0, 'Cancel sends nothing');
  await tagRow(page, 'Projects').getByRole('button', {name: 'Delete Projects', exact: true}).click();
  assert.equal(await page.locator('#app-confirm-accept').innerText(), 'Delete tag');
  assert.equal(await decideConfirmation(page), 'Delete tag “Projects”? It will be removed from 1 message, in all timelines. The messages stay.');
  await settled(page, 'Deleted “Projects”. Removed it from 1 message.');
  assert.equal(await tagRow(page, 'Projects').count(), 0);
  assert.deepEqual((await catalog(page)).filter(tag => tag.scope === 'all').map(tag => tag.name), ['Later']);
  assert.deepEqual((await ok(page, '/api/v1/timelines/default/messages?history=timeline&limit=50')).messages.map(m => m.tags), [[tags.Errands]]);

  // Back returns to the chat and to the sidebar item that opened the page.
  await back.click();
  await page.locator('#composer').waitFor();
  assert.ok(await page.locator('#tags-page').isHidden());
  assert.ok(await page.locator('#tags-button').evaluate(e => e === document.activeElement && !e.hasAttribute('aria-current')));
  if (process.env.FERRY_SCREENSHOTS) {
    await page.emulateMedia({colorScheme: 'dark'}); await page.reload(); await page.locator('#composer').waitFor();
    await openTags(page); await tagRow(page, 'Errands').waitFor(); await screenshot(page, 'tags-page-dark.png');
  }
  assert.deepEqual(errors, []);
});

test('Tags submenu on a message and on a group: one atomic request per toggle, pills, +N, and a second device following', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, options);
  // No tags at all: the submenu still leads to the Tags page.
  await sendText(page, 'mine one'); await sendText(peer, 'peer one');
  await article(page, 'peer one').waitFor(); await article(peer, 'mine one').waitFor();
  {
    const {actions, menu} = await openTagMenu(page, article(page, 'mine one'));
    assert.equal(await menu.locator('.tag-menu-empty').innerText(), 'No tags for this timeline');
    assert.deepEqual(await menu.locator('button').evaluateAll(es => es.map(e => e.getAttribute('aria-label') || e.textContent)), ['Back to actions', 'Manage tags…']);
    await page.keyboard.press('Escape'); await menu.waitFor({state: 'detached'}); // Back to the actions first,
    assert.ok(await actions.getByRole('button', {name: 'Tags', exact: true}).evaluate(e => e === document.activeElement && e.getAttribute('aria-expanded') === 'false'));
    await page.keyboard.press('Escape'); await actions.waitFor({state: 'hidden'}); // then out of the menu.
  }
  const long = 'A very long tag name';
  const harbor = await newTimeline(page, 'Harbor');
  const tag = {};
  for (const [name, color, room] of [['Work', 'blue'], [long, 'yellow'], ['Urgent', 'red'], ['Local', 'green', 'default'], ['Elsewhere', 'pink', harbor]]) {
    tag[name] = (await newTag(page, name, color, room)).id;
  }
  const mine = await messageID(page, 'mine one'), theirs = await messageID(page, 'peer one');
  const calls = record(page), peerCalls = record(peer);

  // The tags available here, by name, each with its color dot; nothing checked yet; Manage tags… last.
  const mineArticle = article(page, 'mine one');
  let {actions, menu} = await openTagMenu(page, mineArticle);
  await menu.getByRole('button', {name: 'Work', exact: true}).waitFor(); // The poll brought the new catalog.
  assert.deepEqual(await menuState(menu), [`${long}:false:yellow`, 'Local:false:green', 'Urgent:false:red', 'Work:false:blue']);
  assert.equal(await menu.locator('button').last().innerText(), '');
  assert.equal(await menu.locator('button').last().getAttribute('aria-label'), 'Manage tags…');
  await screenshot(page, 'tags-menu.png');
  assert.deepEqual(await toggleTag(page, menu, 'Work'), {message_ids: [mine], add: [tag.Work]});
  // The menu stays open and shows the confirmed state.
  assert.deepEqual(await menuState(menu), [`${long}:false:yellow`, 'Local:false:green', 'Urgent:false:red', 'Work:true:blue']);
  assert.equal(await menu.getByRole('button', {name: 'Work', exact: true}).locator('.tag-check').innerText(), '✓');
  assert.deepEqual(await messagePills(page, 'mine one'), [['Work', 'blue']]);
  assert.deepEqual(await toggleTag(page, menu, 'Work'), {message_ids: [mine], remove: [tag.Work]});
  assert.deepEqual(await messagePills(page, 'mine one'), []);
  for (const name of ['Work', 'Local', long]) await toggleTag(page, menu, name);
  assert.equal(calls.filter(c => c.path.endsWith('/messages/tags')).length, 5, 'One request per toggle');
  await page.keyboard.press('Escape'); await page.keyboard.press('Escape'); await actions.waitFor({state: 'hidden'});
  // At most two pills, by name, a long name cut at 12 characters, then +N; the full list stays readable.
  assert.deepEqual(await messagePills(page, 'mine one'), [['A very long …', 'yellow'], ['Local', 'green'], ['+1', 'more']]);
  const minePills = mineArticle.locator(':scope > .message-head > .message-tags');
  assert.equal(await minePills.getAttribute('title'), `Tags: ${long}, Local, Work`);
  assert.equal(await minePills.locator('.sr-only').innerText(), `Tags: ${long}, Local, Work`);

  // Keyboard: Right opens the submenu, arrows move, Left returns to the Tags item.
  ({actions, menu} = {actions: await openMessageActions(article(page, 'peer one'))});
  const trigger = actions.locator('.tags-action'); // Covered by its submenu while that is open.
  assert.equal(await trigger.getAttribute('aria-label'), 'Tags');
  assert.equal(await trigger.evaluate(e => getComputedStyle(e, '::after').content), '"Tags ▸"');
  await trigger.focus(); await page.keyboard.press('ArrowRight');
  menu = actions.getByRole('group', {name: 'Tags', exact: true}); await menu.waitFor();
  assert.equal(await trigger.getAttribute('aria-expanded'), 'true');
  assert.equal(await page.evaluate(() => document.activeElement.textContent), long);
  await page.keyboard.press('ArrowDown'); await page.keyboard.press('ArrowDown');
  assert.equal(await page.evaluate(() => document.activeElement.querySelector('.tag-menu-name').textContent), 'Urgent');
  const toggled = page.waitForResponse(r => r.url().endsWith('/messages/tags'));
  await page.keyboard.press('Enter'); await toggled;
  await waitPills(page, 'peer one', ['Urgent']);
  assert.deepEqual(JSON.parse(calls.findLast(c => c.path.endsWith('/messages/tags')).body), {message_ids: [theirs], add: [tag.Urgent]});
  assert.equal(await page.evaluate(() => document.activeElement.querySelector('.tag-menu-name')?.textContent), 'Urgent', 'Focus stays on the toggled tag');
  await page.keyboard.press('ArrowLeft'); await menu.waitFor({state: 'detached'});
  assert.ok(await trigger.evaluate(e => e === document.activeElement));
  await page.keyboard.press('Escape'); await actions.waitFor({state: 'hidden'});

  // A sent message is right-aligned and its pills lead the line; a received one's pills trail it.
  const edges = async (p, text) => {
    const head = article(p, text).locator(':scope > .message-head');
    const [pill, time] = await Promise.all([head.locator('.message-tags').boundingBox(), head.locator('time').boundingBox()]);
    return {pill, time};
  };
  const own = await edges(page, 'mine one'), other = await edges(page, 'peer one');
  assert.ok(own.pill.x + own.pill.width <= own.time.x && Math.abs((own.pill.y + own.pill.height / 2) - (own.time.y + own.time.height / 2)) <= 2, 'Before the time on a sent message');
  assert.ok(other.pill.x >= other.time.x + other.time.width && Math.abs((other.pill.y + other.pill.height / 2) - (other.time.y + other.time.height / 2)) <= 2, 'After the time on a received message');
  await screenshot(page, 'tags-pills-light.png');
  // Readable in both themes: every color's text against its own pill.
  const light = await pillContrast(page);
  assert.ok(Object.values(light).every(ratio => ratio >= 4.5), `Light pill contrast: ${JSON.stringify(light)}`);
  await page.emulateMedia({colorScheme: 'dark'}); await page.reload(); await waitPills(page, 'peer one', ['Urgent']);
  assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), 'dark');
  const dark = await pillContrast(page);
  assert.ok(Object.values(dark).every(ratio => ratio >= 4.5), `Dark pill contrast: ${JSON.stringify(dark)}`);
  await waitPills(page, 'mine one', ['A very long …', 'Local', '+1']); // A reload reads the same tags from the history page.
  await screenshot(page, 'tags-pills-dark.png');
  await page.emulateMedia({colorScheme: 'light'}); await page.reload(); await waitPills(page, 'peer one', ['Urgent']);

  // The other device follows through its poll (after_tag), mirrored: what was sent here is received there.
  await waitPills(peer, 'mine one', ['A very long …', 'Local', '+1']); await waitPills(peer, 'peer one', ['Urgent']);
  assert.ok(peerCalls.some(c => c.method === 'GET' && c.path.endsWith('/messages') && /[?&]after_tag=\d+/.test(c.query)));
  const mirrored = await edges(peer, 'mine one');
  assert.ok(mirrored.pill.x >= mirrored.time.x + mirrored.time.width);
  // A removal on the other device arrives the same way.
  await assign(peer, 'default', [mine], [], [tag.Local, tag[long]]);
  await waitPills(page, 'mine one', ['Work']);

  // A group: the header shows the union; a tag on some members is mixed and the first toggle completes it.
  await page.locator('#file').setInputFiles([txt('one.txt'), txt('two.txt'), txt('three.txt')]); await page.locator('#send').click();
  const group = page.locator('#messages details.file-batch'); await group.waitFor();
  const members = await group.locator('article.message').evaluateAll(es => es.map(e => e.dataset.messageId));
  assert.equal(members.length, 3);
  const header = group.locator(':scope > summary > .message-tags');
  assert.deepEqual(await pills(header), []);
  await assign(peer, 'default', [members[0]], [tag.Work]); await assign(peer, 'default', [members[1]], [tag.Urgent, tag.Local]);
  await page.waitForFunction(() => document.querySelectorAll('#messages details.file-batch > summary > .message-tags .tag-pill').length === 3);
  assert.deepEqual(await pills(header), [['Local', 'green'], ['Urgent', 'red'], ['+1', 'more']]);
  assert.equal(await header.getAttribute('title'), 'Tags: Local, Urgent, Work');
  const [headerBox, metaBox] = await Promise.all([header.boundingBox(), group.locator(':scope > summary > .batch-meta').boundingBox()]);
  assert.ok(headerBox.x + headerBox.width <= metaBox.x, 'Before the group details of a sent group');
  assert.equal(await group.locator('article.message > .message-head > .message-tags').evaluateAll(es => es.filter(e => e.checkVisibility()).length), 0,
    'Members leave their tags to the header');
  ({actions, menu} = await openTagMenu(page, group, true));
  assert.deepEqual(await menuState(menu), [`${long}:false:yellow`, 'Local:mixed:green', 'Urgent:mixed:red', 'Work:mixed:blue']);
  assert.equal(await menu.getByRole('button', {name: 'Work', exact: true}).locator('.tag-check').innerText(), '–');
  assert.equal(await menu.locator('button').last().getAttribute('aria-label'), 'Manage tags…');
  await screenshot(page, 'tags-group-menu.png');
  assert.deepEqual(await toggleTag(page, menu, 'Work'), {message_ids: members, add: [tag.Work]});
  assert.deepEqual(await menuState(menu), [`${long}:false:yellow`, 'Local:mixed:green', 'Urgent:mixed:red', 'Work:true:blue']);
  assert.deepEqual(await toggleTag(page, menu, 'Work'), {message_ids: members, remove: [tag.Work]});
  assert.deepEqual(await toggleTag(page, menu, long), {message_ids: members, add: [tag[long]]});
  assert.deepEqual(await menuState(menu), [`${long}:true:yellow`, 'Local:mixed:green', 'Urgent:mixed:red', 'Work:false:blue']);
  assert.deepEqual(await pills(header), [['A very long …', 'yellow'], ['Local', 'green'], ['+1', 'more']]);
  assert.deepEqual((await ok(page, '/api/v1/timelines/default/messages?history=timeline&limit=50')).messages.filter(m => members.includes(m.id)).map(m => m.tags),
    [[tag[long]], [tag[long], tag.Urgent, tag.Local].sort(), [tag[long]]]);
  // Manage tags… opens the Tags page.
  await menu.getByRole('button', {name: 'Manage tags…', exact: true}).click();
  await page.locator('#tags-page h1').waitFor();
  assert.ok(await page.locator('#tags-page h1').evaluate(e => e === document.activeElement));
  assert.equal(await page.getByRole('group', {name: 'Group actions'}).count(), 0);
  await page.locator('#tags-page .back-to-chat').click(); await page.locator('#composer').waitFor();

  // A recalled message takes its tags with it, without an error on either device.
  await ok(peer, `/api/v1/timelines/default/messages/${theirs}`, 'DELETE');
  await article(page, 'peer one').waitFor({state: 'detached'});
  assert.equal(await page.locator('.tag-error').count(), 0);
  assert.equal((await catalog(page)).find(t => t.name === 'Urgent').count, 1);
  assert.deepEqual(errors, []);
});

test('filter by tag, Search by tag, and pills in filter results, Search and Favorites', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, options);
  const harbor = await newTimeline(page, 'Harbor');
  const work = (await newTag(page, 'Work', 'blue')).id, local = (await newTag(page, 'Local', 'green', 'default')).id;
  await newTag(page, 'Elsewhere', 'pink', harbor);
  for (const text of ['alpha note', 'beta note', 'gamma note']) await sendText(page, text);
  const [alpha, beta, gamma] = await Promise.all(['alpha note', 'beta note', 'gamma note'].map(text => messageID(page, text)));
  await assign(page, 'default', [alpha, beta], [work]); await assign(page, 'default', [beta], [local]);
  await waitPills(page, 'beta note', ['Local', 'Work']);
  const calls = record(page);
  const filter = page.locator('#timeline-filter'), results = '#timeline-filter-results';
  const shownIn = root => page.locator(`${root} article.message`).evaluateAll(es => es.map(e => e.dataset.messageId));
  const lastSearch = () => Object.fromEntries(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query));

  // The tag filter beside the type filter lists the tags available in this timeline, with their colors.
  assert.equal(await page.locator('.timeline-filter-control + #timeline-tag-filter-control').count(), 1);
  assert.deepEqual(await tagFilterEntries(page), ['All tags:true:', 'Local:false:green', 'Work:false:blue']);
  await chooseTag(page, 'Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  assert.equal(await page.locator('#timeline-tag-filter').innerText(), 'Work');
  assert.equal(await page.locator('#timeline-filter-heading').innerText(), 'All · Tag: Work');
  assert.equal(await filter.innerText(), 'All');
  assert.ok(await page.locator('#chat-favorites').isHidden() && await page.locator('#chat-search').isHidden());
  assert.deepEqual(await shownIn(results), [beta, alpha]);
  assert.equal(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query).get('tag'), work);
  assert.equal(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query).get('kind'), 'all');
  assert.deepEqual(await messagePills(page, 'beta note', results), [['Local', 'green'], ['Work', 'blue']]);
  assert.deepEqual(await messagePills(page, 'alpha note', results), [['Work', 'blue']]);
  await screenshot(page, 'tags-filter.png');
  // A type and a tag narrow the same results; dropping either keeps the other.
  await chooseType(page, 'Links');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === 'No matching messages.');
  assert.deepEqual(lastSearch(), {kind: 'link', tag: work, limit: '50', before: '0'});
  assert.equal(await page.locator('#timeline-filter-heading').innerText(), 'Links · Tag: Work');
  await chooseTag(page, 'All tags');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-heading').textContent === 'Links');
  assert.equal(lastSearch().tag, undefined);
  await chooseTag(page, 'Work'); await chooseType(page, 'All');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  assert.deepEqual(lastSearch(), {kind: 'all', tag: work, limit: '50', before: '0'});
  // Clearing both restores the chat and its tools.
  await chooseTag(page, 'All tags');
  await page.locator('#messages').waitFor();
  assert.ok(await page.locator('#timeline-filter-panel').isHidden() && await page.locator('#chat-favorites').isVisible() && await page.locator('#composer').isVisible());
  await chooseTag(page, 'Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  // Membership belongs to the server: a hit that loses the tag leaves; a message that gains it is announced.
  await assign(peer, 'default', [alpha], [], [work]);
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '1 shown, newest first. The timeline changed. Refresh to check for matches.');
  assert.deepEqual(await shownIn(results), [beta]);
  await page.locator('#timeline-filter-refresh').click();
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '1 shown, newest first.');
  await assign(peer, 'default', [gamma], [work]);
  await page.locator('#timeline-filter-refresh').waitFor();
  await page.locator('#timeline-filter-refresh').click();
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  assert.deepEqual(await shownIn(results), [gamma, beta]);
  // Several tags: any of them.
  await chooseTag(page, 'Local');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-heading').textContent === 'All · Tags: Local or Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  assert.deepEqual(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query).getAll('tag'), [local, work]);
  assert.equal(await page.locator('#timeline-tag-filter').innerText(), '2 tags');
  assert.deepEqual(await tagFilterEntries(page), ['All tags:false:', 'Local:true:green', 'Work:true:blue']);
  // Reset filters clears the tag filter too, then goes away.
  await page.keyboard.press('Escape'); await page.locator('#timeline-filter-reset').click();
  await page.locator('#timeline-filter-panel').waitFor({state: 'hidden'});
  assert.equal(await page.locator('#timeline-tag-filter').innerText(), 'Tags'); assert.ok(await page.locator('#timeline-filter-reset').isHidden());
  await chooseTag(page, 'Work'); await chooseTag(page, 'Local');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-heading').textContent === 'All · Tags: Local or Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  // A chosen tag deleted on another device drops out; the rest stays applied, without an error.
  await ok(peer, `/api/v1/tags/${local}`, 'DELETE', {expected_revision: (await ok(peer, '/api/v1/tags')).revision});
  await page.waitForFunction(() => document.querySelector('#timeline-filter-heading').textContent === 'All · Tag: Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === '2 shown, newest first.');
  assert.deepEqual(await shownIn(results), [gamma, beta]);
  assert.deepEqual(await tagFilterEntries(page), ['All tags:false:', 'Work:true:blue']);
  // When the only chosen tag goes: back to the whole timeline.
  const spare = (await newTag(peer, 'Spare', 'gray')).id;
  await page.locator('#timeline-tag-filter-menu [role="menuitemcheckbox"]', {hasText: 'Spare'}).waitFor({state: 'attached'});
  await chooseTag(page, 'Spare'); await chooseTag(page, 'Work');
  await page.waitForFunction(() => document.querySelector('#timeline-filter-status').textContent === 'No matching messages.');
  await ok(peer, `/api/v1/tags/${spare}`, 'DELETE', {expected_revision: (await ok(peer, '/api/v1/tags')).revision});
  await page.locator('#messages').waitFor();
  assert.equal(await filter.innerText(), 'All');
  assert.equal(await page.locator('#timeline-tag-filter').innerText(), 'Tags');
  assert.ok(await page.locator('#timeline-filter-panel').isHidden());
  assert.deepEqual(await tagFilterEntries(page), ['All tags:true:', 'Work:false:blue']);
  await waitPills(page, 'beta note', ['Work']);
  assert.ok(await page.locator('#composer').isVisible());

  // Search: Any tag plus this timeline's tags; a tag alone is a complete query.
  await openChatView(page, 'search');
  const select = page.getByRole('combobox', {name: 'Tag', exact: true});
  assert.deepEqual(await select.locator('option').evaluateAll(os => os.map(o => `${o.textContent}|${o.value ? 'id' : ''}`)), ['Any tag|', 'Work|id']);
  await select.selectOption({label: 'Work'}); await page.locator('#search-submit').click();
  await page.waitForFunction(() => document.querySelectorAll('#search-results article.message').length === 2);
  assert.equal(await page.locator('#search-heading').innerText(), 'Results: All · Tag: Work');
  assert.deepEqual(await shownIn('#search-results'), [gamma, beta]);
  assert.deepEqual(Object.fromEntries(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query)), {q: '', kind: 'all', tag: work, before: '0', limit: '50'});
  assert.deepEqual(await messagePills(page, 'gamma note', '#search-results'), [['Work', 'blue']]);
  await screenshot(page, 'tags-search.png');
  // Combined with text.
  await page.locator('#search-query').fill('beta'); await page.locator('#search-submit').click();
  await page.waitForFunction(() => document.querySelectorAll('#search-results article.message').length === 1);
  assert.equal(await page.locator('#search-heading').innerText(), 'Results: All · Tag: Work · “beta”');
  assert.deepEqual(await shownIn('#search-results'), [beta]);
  // Without a tag the text is required again, and no tag is sent.
  await select.selectOption({label: 'Any tag'}); await page.locator('#search-query').fill(''); await page.locator('#search-submit').click();
  assert.equal(await page.locator('#search-status').innerText(), 'Enter text or choose a type other than All.');
  await page.locator('#search-query').fill('note'); await page.locator('#search-submit').click();
  await page.waitForFunction(() => document.querySelectorAll('#search-results article.message').length === 3);
  assert.equal(new URLSearchParams(calls.findLast(c => c.path.endsWith('/search')).query).has('tag'), false);
  assert.deepEqual(await messagePills(page, 'alpha note', '#search-results'), []);
  // A tag added while the results are on screen shows on the hit too.
  await assign(peer, 'default', [alpha], [work]);
  await waitPills(page, 'alpha note', ['Work'], '#search-results');

  // Favorites show the same pills.
  await ok(page, `/api/v1/timelines/default/messages/${beta}/favorite`, 'PUT', {favorite: true});
  await openChatView(page, 'favorites');
  await waitPills(page, 'beta note', ['Work'], '#favorites-results');
  await screenshot(page, 'tags-favorites.png');
  assert.deepEqual(errors, []);
});

test('sync and resets: catalog changes from another device, one read for an unknown tag, timeline switch, removal and disconnect', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, options);
  await sendText(page, 'first note');
  const first = await messageID(page, 'first note');
  const calls = record(page);
  const catalogReads = () => calls.filter(c => c.method === 'GET' && c.path === '/api/v1/tags').length;
  const polls = n => { let seen = 0; return page.waitForResponse(r => /\/messages$/.test(new URL(r.url()).pathname) && /[?&]after_tag=/.test(r.url()) && ++seen >= n); };
  // No tags yet: the item is offered, the filter has no Tags section, and nothing re-reads the catalog.
  await polls(2);
  assert.equal(catalogReads(), 0);
  assert.ok(await page.locator('#timeline-tag-filter-control').isHidden());

  // A tag created and applied on another device arrives with one catalog read, not one per signal.
  const work = (await newTag(peer, 'Work', 'blue')).id;
  await assign(peer, 'default', [first], [work]);
  await waitPills(page, 'first note', ['Work']);
  await page.locator('#timeline-tag-filter-control').waitFor();
  await polls(2);
  assert.equal(catalogReads(), 1);
  assert.deepEqual(await tagFilterEntries(page), ['All tags:true:', 'Work:false:blue']);
  // A rename and recolor on another device repaint the pill in place.
  await ok(peer, `/api/v1/tags/${work}`, 'PATCH', {expected_revision: (await ok(peer, '/api/v1/tags')).revision, name: 'Office', color: 'purple'});
  await waitPills(page, 'first note', ['Office']);
  assert.deepEqual(await messagePills(page, 'first note'), [['Office', 'purple']]);
  assert.equal(catalogReads(), 2);

  // A tag ID the catalog does not explain asks for the catalog exactly once and shows no pill.
  const ghost = (await newTag(peer, 'Ghost', 'red')).id;
  await page.route(u => u.pathname === '/api/v1/tags', async route => {
    if (route.request().method() !== 'GET') return route.fallback();
    const response = await route.fetch(), body = await response.json();
    await route.fulfill({response, json: {...body, tags: body.tags.filter(tag => tag.id !== ghost)}});
  });
  await polls(2); const before = catalogReads();
  await assign(peer, 'default', [first], [ghost]);
  await page.waitForResponse(r => /\/messages$/.test(new URL(r.url()).pathname) && r.request().method() === 'GET' && r.url().includes('after_tag=') &&
    r.json().then(body => body.tag_changes?.length > 0));
  await polls(3);
  assert.equal(catalogReads() - before, 1);
  assert.deepEqual(await messagePills(page, 'first note'), [['Office', 'purple']]);
  await page.unroute(u => u.pathname === '/api/v1/tags');
  await ok(peer, `/api/v1/tags/${ghost}`, 'DELETE', {expected_revision: (await ok(peer, '/api/v1/tags')).revision});

  // Another timeline is another document: its own tags, the shared ones, and none of Default's.
  const harbor = await newTimeline(page, 'Harbor');
  const here = (await newTag(page, 'Only default', 'green', 'default')).id, there = (await newTag(page, 'Only harbor', 'teal', harbor)).id;
  await assign(page, 'default', [first], [here]);
  await waitPills(page, 'first note', ['Office', 'Only default']);
  await openRoom(page, harbor);
  await sendText(page, 'harbor note');
  const second = await messageID(page, 'harbor note');
  assert.deepEqual(await tagFilterEntries(page), ['All tags:true:', 'Office:false:purple', 'Only harbor:false:teal']);
  {
    const {actions, menu} = await openTagMenu(page, article(page, 'harbor note'));
    assert.deepEqual(await menuState(menu), ['Office:false:purple', 'Only harbor:false:teal']);
    assert.deepEqual(await toggleTag(page, menu, 'Only harbor'), {message_ids: [second], add: [there]});
    assert.match(calls.findLast(c => c.method === 'POST' && c.path.endsWith('/messages/tags')).path, new RegExp(`/timelines/${harbor}/messages/tags$`));
    await page.keyboard.press('Escape'); await page.keyboard.press('Escape'); await actions.waitFor({state: 'hidden'});
  }
  await assign(peer, harbor, [second], [work]);
  await waitPills(page, 'harbor note', ['Office', 'Only harbor']);
  // The server refuses another timeline's tag; the page never offers it.
  assert.equal((await api(page, `/api/v1/timelines/${harbor}/messages/tags`, 'POST', {message_ids: [second], add: [here]})).json.error.code, 'tag_not_allowed');
  await openTags(page);
  assert.equal(await page.locator('#tags-subtitle').textContent(), 'Timeline: Harbor');
  await waitLists(page, [['Shared with all timelines', ['purple Office · 2 messages']], ['Only in “Harbor”', ['teal Only harbor · 1 message']]]);

  // Keep only here from the other timeline: the shared tag leaves this one, pills and all, without an error.
  await page.locator('#tags-page .back-to-chat').click(); await article(page, 'harbor note').waitFor();
  await ok(peer, `/api/v1/tags/${work}`, 'PATCH', {expected_revision: (await ok(peer, '/api/v1/tags')).revision, scope: 'timeline', timeline_id: 'default'});
  await waitPills(page, 'harbor note', ['Only harbor']);
  await page.waitForFunction(() => document.querySelectorAll('#timeline-tag-filter-menu [role^="menuitem"]').length === 2); // The catalog follows the changes.
  assert.deepEqual(await tagFilterEntries(page), ['All tags:true:', 'Only harbor:false:teal']);

  // The open timeline is removed on another device while its Tags page, with the editor open, is on screen.
  await openTags(page);
  await tagRow(page, 'Only harbor').getByRole('button', {name: 'Edit Only harbor', exact: true}).click(); await editor(page).waitFor();
  const reviewed = await ok(peer, `/api/v1/timelines/${harbor}`);
  await ok(peer, `/api/v1/timelines/${harbor}`, 'DELETE', {confirmation: 'Delete timeline', revision: reviewed.revision});
  await page.locator('#tags-page').waitFor({state: 'hidden'});
  assert.equal(await page.locator('dialog[open]#tag-editor').count(), 0);
  assert.equal(await page.locator('#tags-status').innerText(), '');
  assert.equal(await page.locator('.tag-error').count(), 0);
  assert.deepEqual((await catalog(peer)).map(tag => tag.name), ['Office', 'Only default'], 'Its own tags went with it');

  // Back in Default the surviving tags are intact; a lost connection hides the Tags item until re-entry.
  await openRoom(page, 'default');
  await waitPills(page, 'first note', ['Office', 'Only default']);
  await openTags(page);
  await waitLists(page, [['Only in “Default”', ['purple Office · 1 message', 'green Only default · 1 message']]]);
  await page.route(u => /\/messages$/.test(u.pathname) && u.searchParams.has('after_tag'), route => route.fulfill({status: 401, json: {}}), {times: 1});
  await page.getByText('This device is no longer connected.').waitFor();
  assert.ok(await page.locator('#tags-page').isHidden());
  assert.equal(await page.locator('#tags-page .tag-row').count() + await page.locator('#timeline-tag-filter-menu [data-value]:not([data-value=""])').count(), 0, 'Nothing of the old session stays mounted');
  await page.getByRole('button', {name: 'Enter Ferry'}).click(); await page.locator('#composer').waitFor();
  await waitPills(page, 'first note', ['Office', 'Only default']);
  await openTags(page);
  await waitLists(page, [['Only in “Default”', ['purple Office · 1 message', 'green Only default · 1 message']]]);
  assert.deepEqual(errors, []);
});

test('touch: a long press opens the menu, and the Tags submenu works by tap on a narrow screen', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions: {...options.contextOptions, hasTouch: true, isMobile: true, viewport: {width: 390, height: 800}}});
  const work = (await newTag(page, 'Work', 'blue')).id;
  await newTag(page, 'A name that is thirty-two chars!', 'orange');
  await sendText(page, 'held note');
  const held = await messageID(page, 'held note'), bubble = article(page, 'held note').locator('.message-body');
  const calls = record(page);
  const box = await bubble.boundingBox(), cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: [{x: box.x + box.width / 2, y: box.y + box.height / 2}]});
  const actions = article(page, 'held note').getByRole('group', {name: 'Message actions'}); await actions.waitFor();
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  await actions.getByRole('button', {name: 'Tags', exact: true}).tap();
  const menu = actions.getByRole('group', {name: 'Tags', exact: true}); await menu.waitFor();
  const done = page.waitForResponse(r => r.url().endsWith('/messages/tags'));
  await menu.getByRole('button', {name: 'Work', exact: true}).tap(); await done;
  await waitPills(page, 'held note', ['Work']);
  assert.deepEqual(JSON.parse(calls.findLast(c => c.path.endsWith('/messages/tags')).body), {message_ids: [held], add: [work]});
  assert.ok(await menu.isVisible(), 'The submenu stays open for more tags');
  // Touch-sized targets, inside the viewport.
  const popup = await actions.boundingBox();
  assert.ok(popup.x >= 0 && popup.x + popup.width <= 390 && popup.y >= 0 && popup.y + popup.height <= 800);
  for (const item of await menu.locator('button').all()) assert.ok((await item.boundingBox()).height >= 44);
  await screenshot(page, 'tags-menu-phone.png');
  await menu.getByRole('button', {name: 'Back to actions', exact: true}).tap(); await menu.waitFor({state: 'detached'});
  assert.ok(await actions.getByRole('button', {name: 'Tags', exact: true}).isVisible());
  // The Tags page on a narrow screen keeps its rows inside the viewport.
  await actions.getByRole('button', {name: 'Tags', exact: true}).tap();
  await actions.getByRole('button', {name: 'Manage tags…', exact: true}).tap();
  await page.locator('#tags-page h1').waitFor(); await page.locator('#tags-page .tag-row').first().waitFor();
  const rows = await page.locator('#tags-page .tag-row').evaluateAll(es => es.map(e => { const b = e.getBoundingClientRect(); return [b.left, b.right]; }));
  assert.equal(rows.length, 2); for (const [left, right] of rows) assert.ok(left >= 0 && right <= 390);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390);
  await screenshot(page, 'tags-page-phone.png');
  // The 27 swatches: three rows of nine inside the phone dialog, in the dark theme too.
  await page.emulateMedia({colorScheme: 'dark'});
  await tagRow(page, 'Work').getByRole('button', {name: 'Edit Work', exact: true}).tap();
  const dialog = editor(page); await dialog.waitFor();
  const boxes = await dialog.locator('.tag-swatch span').evaluateAll(es => es.map(e => { const b = e.getBoundingClientRect(); return [Math.round(b.top), b.left, b.right, b.width]; }));
  assert.equal(boxes.length, 27);
  assert.equal(new Set(boxes.map(b => b[0])).size, 3, 'Three rows');
  for (const [, left, right, width] of boxes) assert.ok(left >= 0 && right <= 390 && width >= 24, `swatch ${left}-${right}`);
  assert.ok(await dialog.getByRole('radio', {name: 'Blue', exact: true}).isChecked());
  await screenshot(page, 'tags-swatches-phone-dark.png');
  await dialog.getByRole('button', {name: 'Cancel', exact: true}).tap();
  assert.deepEqual(errors, []);
});
