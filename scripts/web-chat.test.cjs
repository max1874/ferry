// Run: go build -o ./ferry-test ./cmd/ferry && FERRY_BIN=./ferry-test node --test scripts/web-chat.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser. No live Ferry data is used.
const { test } = require('node:test');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const {clickMessageAction, openMessageActions, clickChatAction, openChatView, openView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const { mkdtemp, open, readFile, rm } = require('node:fs/promises');
const { createReadStream } = require('node:fs');
const { createHash } = require('node:crypto');
const { tmpdir } = require('node:os');
const path = require('node:path');

require('../internal/webui/assets/file-limit.js');

const row = (page, text) => page.locator('article.message').filter({hasText: text});

async function dropFiles(page, files) {
  return page.locator('#conversation').evaluate((element, items) => {
    const dataTransfer = new DataTransfer();
    for (const {name, text} of items) dataTransfer.items.add(new File([text], name, {type: 'text/plain'}));
    for (const type of ['dragenter', 'dragover', 'drop']) {
      const event = new DragEvent(type, {bubbles: true, cancelable: true, dataTransfer});
      element.dispatchEvent(event);
      if (type === 'drop') return event.defaultPrevented;
    }
  }, files);
}

async function sidebarState(page, expanded, width = expanded ? 257 : 56) {
  const name = expanded ? 'Collapse sidebar' : 'Expand sidebar';
  const button = page.getByRole('button', {name, exact:true, expanded});
  await button.waitFor();
  assert.equal(await button.getAttribute('id'), 'sidebar-toggle');
  assert.equal(await button.getAttribute('aria-expanded'), String(expanded));
  await button.locator('svg:visible').first().waitFor();
  await page.waitForFunction(width => {
    const w = document.querySelector('#sidebar').getBoundingClientRect().width;
    return width === null ? w > 56 && w < innerWidth : w === width;
  }, width, {timeout:5000});
  const rail = page.locator('#sidebar');
  const top = await button.boundingBox(), profile = rail.locator('#profile-button');
  const switcher = rail.locator('button#timeline-switcher');
  if (expanded) {
    const chooser = rail.locator('#timeline-chooser');
    const native = chooser.locator('select#timeline-select'); await native.waitFor();
    const select = await native.boundingBox();
    const manage = chooser.getByRole('button', {name:'Manage timelines', exact:true});
    const icon = await manage.boundingBox();
    assert.ok(select && icon && icon.x >= select.x + select.width && Math.abs((icon.y+icon.height/2) - (select.y+select.height/2)) <= 1,
      'The select and its single manager button share one row');
    assert.deepEqual(await chooser.locator('button:not(select button)').evaluateAll(els => els.map(el => el.id)), ['timeline-manage']);
    assert.ok(await manage.locator('svg').isVisible()); assert.equal((await manage.innerText()).trim(), '');
    if (await page.evaluate(() => matchMedia('(pointer: coarse)').matches)) {
      assert.ok(select.height >= 44 && icon.width >= 44 && icon.height >= 44, 'Keep the touch targets usable');
    } else assert.ok(Math.max(select.height,icon.height) < 50, 'Do not reserve the old two-button stack height');
    const b = await profile.boundingBox();
    assert.ok(b && b.x + b.width <= top.x + 1 && Math.abs((b.y + b.height/2) - (top.y + top.height/2)) <= 1,
      'The toggle is on the profile row, to its right');
    assert.ok(await switcher.isHidden());
  } else {
    await switcher.waitFor();
    assert.ok(await profile.isHidden());
    assert.ok(await page.locator('#timeline-chooser').isHidden());
    assert.equal(await page.locator('select#timeline-select:visible').count(), 0);
    const b = await switcher.boundingBox(), view = await rail.locator('#timeline-button').boundingBox();
    const r = await rail.boundingBox();
    assert.ok([top, b].every(box => box.x >= r.x && box.x + box.width <= r.x + r.width));
    assert.ok(top.y + top.height <= b.y + 1 && b.y + b.height <= view.y + 1,
      'The compact rail starts with the toggle, then the timeline switcher, above the views');
  }
  const settings = await rail.locator('#settings-button').boundingBox(), footer = await rail.locator('.sidebar-server').boundingBox();
  assert.ok(footer.y - (settings.y + settings.height) >= 12, 'Leave at least 12px between Settings and the server footer');
}

test('desktop sidebar reclaims space, remembers collapse and can explicitly restore the full rail', async t => {
  const {page, errors} = await startFixture(t);
  const toggle = page.locator('#sidebar-toggle');
  async function desktop(expanded) {
    await sidebarState(page, expanded);
    assert.equal((await page.locator('#conversation').boundingBox()).x, expanded ? 257 : 56);
    assert.ok(!await page.locator('#sidebar-shade').isVisible());
  }
  await desktop(true);
  await toggle.press('Enter'); await desktop(false);
  await page.reload(); await desktop(false);
  // A temporary phone drawer must not replace the saved desktop preference.
  await page.setViewportSize({width:640, height:812}); await sidebarState(page, false);
  await toggle.click(); await sidebarState(page, true, null);
  await page.setViewportSize({width:641, height:812}); await desktop(false);
  await toggle.click(); await desktop(true);
  await page.reload(); await desktop(true);
  assert.deepEqual(errors, []);
});

test('native dropdown menus share the timeline theme in Search and Settings', async t => {
  const {page, errors} = await startFixture(t);
  await page.bringToFront();
  const customizable = await page.evaluate(() => CSS.supports('appearance: base-select') && CSS.supports('selector(::picker(select))'));
  const search = page.getByRole('combobox', {name:'Message type'});
  const surfaces = [];
  for (const theme of ['dark', 'light']) {
    let reference;
    await page.emulateMedia({colorScheme:theme});
    await page.locator(`html[data-theme=${theme}]`).waitFor();
    for (const [view, controls] of [['timeline', '#sidebar select'], ['search', '#search-page select'], ['settings', '#settings-page select:visible']]) {
      await openView(page, view);
      for (const control of await page.locator(controls).all()) {
        if (await control.isDisabled() || !customizable) continue;
        const name = await control.getAttribute('id');
        assert.equal(await control.evaluate(s => getComputedStyle(s).appearance), 'base-select', name);
        const before = await control.inputValue();
        await control.click();
        await control.and(page.locator(':open')).waitFor();
        const style = await control.evaluate(s => {
          const picker = getComputedStyle(s, '::picker(select)'), chosen = s.selectedOptions[0];
          return [picker.backgroundColor, picker.borderRadius, getComputedStyle(chosen).backgroundColor, getComputedStyle(chosen, '::checkmark').order];
        });
        if (view === 'timeline') { reference = style; surfaces.push(style[0]); }
        assert.deepEqual(style, reference, name);
        assert.equal(style[3], '1', 'Selected option has a trailing checkmark');
        if (name === 'theme') {
          const checked = control.locator('option:checked'), other = control.locator('option:not(:checked)').first();
          const fill = option => option.evaluate(o => getComputedStyle(o).backgroundColor);
          await other.hover();
          assert.notEqual(await fill(other), style[2], 'Hover must not look selected');
          await checked.hover();
          assert.equal(await fill(checked), style[2], 'The selected fill stays put under the pointer');
        }
        if (view === 'search') assert.ok(await control.evaluate(s => [...s.options].every(o => {
          const text = document.createRange(); text.selectNodeContents(o);
          return text.getClientRects().length === 1;
        })), 'Even with All selected, each message type fits on one line');
        await page.keyboard.press('Escape');
        assert.equal(await control.evaluate(s => s.matches(':open')), false);
        assert.equal(await control.inputValue(), before);
      }
    }
  }
  if (customizable) assert.notEqual(surfaces[0], surfaces[1], 'The picker changes with the theme');
  assert.equal(await page.locator('#settings-page').getByRole('combobox', {name:/language/i}).count(), 0);
  await page.setViewportSize({width:320,height:600});
  await openChatView(page, 'search');
  await search.focus();
  if (customizable) await search.press('Enter');
  await page.keyboard.press('v');
  if (customizable) await page.keyboard.press('Enter');
  assert.equal(await search.inputValue(), 'voice');
  await page.locator('#search-submit').click();
  await page.getByRole('heading', {name:'Results: Voice', exact:true}).waitFor();
  assert.deepEqual(errors, []);
});

test('Settings shortcuts move within a named timeline without submitting or losing an unfinished setting', async t => {
  const {page, errors} = await startFixture(t, undefined, undefined, {contextOptions:{hasTouch:true, reducedMotion:'reduce'}});
  await page.bringToFront();
  await page.locator('#timeline-manage').click(); await page.locator('#timeline-new').click();
  await page.locator('#timeline-name').fill('Settings journey'); await page.locator('#timeline-add').click();
  await page.locator('#timeline-select option:checked').filter({hasText:'Settings journey'}).waitFor({state:'attached'});
  const url = page.url(), selected = new URL(url).searchParams.get('timeline');
  assert.match(selected, /^[a-f0-9]{32}$/);
  const writes = [];
  page.on('request', req => {
    if (!['GET','HEAD','OPTIONS'].includes(req.method())) writes.push(`${req.method()} ${new URL(req.url()).pathname}`);
  });
  await page.locator('#settings-button').click();
  const main = page.locator('#settings-page'), nav = main.getByRole('navigation');
  const draft = main.locator('#settings-password'); await draft.fill('unsaved fixture');
  const destinations = [['settings-personal', /^Profile & appearance$/i], ['settings-timeline', /^Timeline & sending$/i],
    ['settings-access', /^Access & integrations$/i]];
  for (const width of [1280, 320]) {
    await page.setViewportSize({width, height:812});
    await page.waitForFunction(w => innerWidth === w && (w > 640 || document.querySelector('#sidebar').getBoundingClientRect().width === 56), width);
    assert.ok(await main.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth), `${width}px overflow`);
    for (const [id, name] of destinations) {
      const jump = nav.getByRole('link', {name});
      assert.equal(await main.getByRole('heading', {name}).getAttribute('id'), id);
      assert.ok(await jump.evaluate(el => {
        const b = el.getBoundingClientRect(), n = el.closest('nav').getBoundingClientRect();
        const label = document.createRange(); label.selectNodeContents(el);
        const lines = [...label.getClientRects()];
        return b.left >= Math.max(0, n.left) - 1 && b.right <= Math.min(document.documentElement.clientWidth, n.right) + 1 && lines.length &&
          lines.every(r => r.width > 0 && r.left >= b.left - 1 && r.right <= b.right + 1 && r.top >= b.top - 1 && r.bottom <= b.bottom + 1);
      }), `${width}px: show the whole ${name} shortcut, including its label`);
      if (width === 320) await jump.tap();
      else {
        // press() focuses its target. Tab back to the shortcut to prove that it is actually in the keyboard order.
        await jump.press('Shift+Tab'); await page.keyboard.press('Tab');
        assert.ok(await jump.evaluate(el => el.matches(':focus-visible')));
        await page.keyboard.press('Enter');
      }
      await page.waitForFunction(({id, keyboard}) => {
        const el = document.getElementById(id), b = el.getBoundingClientRect();
        return (!keyboard || document.activeElement === el) && b.top >= 0 && b.bottom <= innerHeight &&
          el.contains(document.elementFromPoint(b.x + b.width/2, b.y + b.height/2));
      }, {id, keyboard:width !== 320}, {timeout:5000});
      assert.equal(page.url(), url, 'A shortcut must not rewrite the URL, including its fragment');
      assert.equal(await page.locator('#timeline-select').inputValue(), selected);
      assert.equal(await draft.inputValue(), 'unsaved fixture');
      assert.equal(await main.locator(':is(#profile-name, #theme, #images, #enter-mode, #lock-new, #manage-integrations):visible').count(), 6,
        'All six sections must still expose their controls without another activation');
    }
  }
  assert.deepEqual(writes, []); assert.deepEqual(errors, []);
});

test('dropdowns prefer below, even when there is more room above or the inline edge must flip', async t => {
  const {page} = await startFixture(t);
  await page.bringToFront();
  if (!await page.evaluate(() => CSS.supports('appearance: base-select') && CSS.supports('selector(::picker(select))'))) {
    return t.skip('The platform owns native picker placement in this browser');
  }
  await page.locator('#settings-button').click();
  for (const width of [940, 320]) {
    await page.setViewportSize({width, height:600});
    await page.waitForFunction(w => innerWidth === w && (w > 640 || document.querySelector('#sidebar').getBoundingClientRect().width === 56), width);
    for (const [id, spaceBelow] of [['links', 160], ['enter-mode', 160], ['links', 12]]) {
      const control = page.locator(`#${id}`);
      await control.evaluate((s, gap) => window.scrollBy(0, s.getBoundingClientRect().bottom - innerHeight + gap), spaceBelow);
      await control.click();
      await control.and(page.locator(':open')).waitFor();
      const rows = await control.locator('option').evaluateAll(opts => opts.map(o => o.getBoundingClientRect().toJSON()));
      const box = await control.boundingBox();
      assert.ok(Math.abs(600 - box.y - box.height - spaceBelow) <= 1, 'Control is at the intended viewport edge');
      assert.ok(rows.every(r => r.left >= 0 && r.right <= width + 1 && r.top >= 0 && r.bottom <= 601));
      if (spaceBelow === 12) assert.ok(rows.at(-1).bottom <= box.y, 'Near the bottom the menu can flip above');
      else assert.ok(rows[0].top >= box.y + box.height, `Open ${id} below at ${width}px`);
      await page.keyboard.press('Escape');
    }
  }
});

test('a joined browser manages an integration with optional fresh local proof; its script never needs the local password', async t => {
  const {page, errors} = await startFixture(t);
  await page.bringToFront();
  const el = id => page.locator(`#integration-${id}`);
  const open = () => page.locator('#manage-integrations').click();
  const localProof = 'fixture browser lock only';
  const mutations = []; let leaked = false;
  page.on('request', r => {
    if ((r.postData() || '').includes(localProof) || r.url().includes('ferry_int_')) leaked = true;
    if (r.url().includes('/settings/integrations') && r.method() !== 'GET') mutations.push(r.method());
  });
  const apiStatus = async bearer => (await page.request.get(new URL('/api/v1/export', page.url()).href,
    {headers: bearer ? {Authorization: `Bearer ${bearer}`} : {}})).status();
  await page.locator('#settings-button').click(); await open();
  await el('status').filter({hasText:'No API tokens yet.'}).waitFor();
  assert.equal(await apiStatus(null), 401);
  await el('new').click(); await el('name').fill('Archive reader');
  assert.ok(await el('password').isHidden()); assert.equal(await el('scope').inputValue(), 'read');
  await el('apply').click(); await el('secret').waitFor(); const first = await el('secret').inputValue();
  assert.ok(first.startsWith('ferry_int_')); assert.equal(await apiStatus(first), 200);
  await el('done').click(); assert.ok(!await el('secret').inputValue()); await el('close').click();
  await page.locator('#lock-new').fill(localProof); await page.locator('#lock-save').click();
  await page.locator('#lock-state').filter({hasText:'Local password set.'}).waitFor();
  await open(); const row = el('list').getByRole('listitem').filter({hasText:'Archive reader'});
  await row.waitFor(); assert.ok(!(await row.innerText()).includes(first));
  if (process.env.FERRY_SCREENSHOTS) await el('dialog').screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'integration-list.png')});
  await row.getByRole('button', {name:/Regenerate/}).click(); await el('password').waitFor();
  await el('password').fill('incorrect'); await el('apply').click();
  await el('status').filter({hasText:'Could not verify'}).waitFor();
  assert.deepEqual(mutations, ['POST']); assert.equal(await apiStatus(first), 200);
  await el('password').fill(localProof); await el('apply').click(); await el('secret').waitFor();
  const second = await el('secret').inputValue(); assert.ok(first !== second);
  assert.equal(await apiStatus(first), 401); assert.equal(await apiStatus(second), 200);
  await el('close').click(); await open(); await row.waitFor();
  await row.getByRole('button', {name:/Revoke/}).click(); assert.ok(!await el('password').inputValue());
  await el('password').fill(localProof); await el('apply').click(); await el('status').filter({hasText:'Token revoked'}).waitFor();
  assert.equal(await apiStatus(second), 401); assert.deepEqual(mutations, ['POST', 'POST', 'DELETE']);
  assert.ok(!leaked); assert.deepEqual(errors, []);
});

async function visibleServerNotice(page) {
  const note = page.getByRole('tooltip');
  await note.waitFor();
  assert.equal(await note.getAttribute('id'), 'server-notice');
  assert.equal(await note.innerText(), 'Your data stays on this Ferry server.');
  assert.ok((await page.locator('#server-info').getAttribute('aria-describedby') || '').split(/\s+/).includes('server-notice'));
  assert.ok(await note.evaluate(el => {
    const b = el.getBoundingClientRect();
    return b.left >= 0 && b.right <= innerWidth && b.top >= 0 && b.bottom <= innerHeight &&
      el.contains(document.elementFromPoint(b.x + b.width/2, b.y + b.height/2));
  }), 'The tooltip must be readable, not clipped by the rail');
}

test('server notice belongs to Local or its compact icon, not the Ferry Server label', async t => {
  const {page, errors} = await startFixture(t);
  await page.bringToFront();
  const info = page.locator('#server-info'), local = info.getByText('Local', {exact:true});
  const label = page.getByText('Ferry Server', {exact:true}), note = page.locator('#server-notice');
  await local.waitFor();
  assert.ok(!await note.isVisible());
  await label.hover({position:{x:5, y:5}}); assert.ok(!await note.isVisible());
  await local.hover(); await visibleServerNotice(page);
  await page.locator('#sidebar-toggle').hover(); await note.waitFor({state:'hidden'});
  await local.hover(); await visibleServerNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state:'hidden'});
  await info.click(); await visibleServerNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state:'hidden'});
  await label.hover(); await info.press('Shift+Tab'); await page.keyboard.press('Tab');
  assert.ok(await info.evaluate(e => e.matches(':focus-visible')));
  await visibleServerNotice(page); await page.keyboard.press('Escape'); await note.waitFor({state:'hidden'});
  await page.locator('#sidebar-toggle').click(); await sidebarState(page, false);
  await info.locator('img:visible').hover(); await visibleServerNotice(page);
  await page.keyboard.press('Escape'); await note.waitFor({state:'hidden'});
  assert.deepEqual(errors, []);
});

test('narrow sidebar overlays the timeline without disturbing the draft, checked original or scroll offset', async t => {
  const {page, peer, errors} = await startFixture(t, undefined, undefined, {contextOptions:{viewport:{width:640, height:650}, hasTouch:true}});
  const toggle = page.locator('#sidebar-toggle'), shade = page.locator('#sidebar-shade');
  await sidebarState(page, false); // Fresh load at the inclusive breakpoint.
  await page.setViewportSize({width:320, height:650}); await sidebarState(page, false);
  await page.locator('#server-info img:visible').tap(); await visibleServerNotice(page);
  await page.keyboard.press('Escape'); await page.locator('#server-notice').waitFor({state:'hidden'});
  const history = Array(60).fill('Pier').join('\n');
  await sendText(peer, 'Selected crossing'); await sendText(peer, history); await page.bringToFront();
  await row(page, 'Pier').waitFor();
  const checked = row(page, 'Selected crossing').locator('input[type="checkbox"]');
  await page.locator('#text').fill('Unsent crossing');
  await page.locator('#file').setInputFiles({name:'draft.txt', mimeType:'text/plain', buffer:Buffer.from('unsent')});
  const queued = page.locator('#attachment-queue .file-name'); await queued.waitFor();
  await clickChatAction(page, '#select-messages');
  await page.evaluate(() => window.scrollTo({top:0, behavior:'instant'})); await checked.check();
  await page.evaluate(() => window.scrollTo({top:240, behavior:'instant'}));
  const position = () => page.locator('#conversation').evaluate(el => {
    const {left, width} = el.getBoundingClientRect(); return {left, width, y:scrollY};
  });
  const initial = await position(); assert.equal(initial.y, 240);
  async function drawer(expanded) {
    await sidebarState(page, expanded, expanded ? null : 56);
    assert.equal(await shade.isVisible(), expanded);
    assert.deepEqual(await position(), initial, 'Overlay must not push or scroll the timeline');
    assert.equal(await page.locator('#text').inputValue(), 'Unsent crossing');
    assert.equal(await queued.innerText(), 'draft.txt');
    assert.ok(await checked.isChecked());
    assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  }
  await page.locator('#timeline-switcher').tap();
  const manager = page.getByRole('dialog', {name:'Manage timelines', exact:true});
  assert.ok(await manager.getByRole('combobox', {name:'Timeline', exact:true}).isVisible());
  await manager.locator('#timeline-menu-close').tap(); await drawer(false);
  await toggle.tap(); await drawer(true); await page.locator('#timeline-manage').tap();
  assert.equal(await manager.getByRole('combobox').count(), 0);
  await manager.locator('#timeline-new').tap(); await manager.locator('#timeline-name').fill('Not a new room');
  await page.keyboard.press('Escape'); await manager.locator('#timeline-new').waitFor();
  await page.keyboard.press('Escape'); await manager.waitFor({state:'hidden'}); await drawer(true);
  await toggle.tap(); await drawer(false);
  await toggle.tap(); await drawer(true);
  const select = page.getByRole('combobox', {name:'Timeline', exact:true});
  await select.tap(); await select.getByRole('option', {name:'Default', exact:true}).waitFor();
  await page.keyboard.press('Escape'); await drawer(true); // Dismiss the options, not the whole sidebar.
  await page.keyboard.press('Escape'); await drawer(false);
  await toggle.tap(); await drawer(true);
  const b = await shade.boundingBox(); // The center of a full-width shade is behind the drawer at 320px.
  await shade.tap({position:{x:b.width - 3, y:b.height / 2}}); await drawer(false);
  await toggle.tap(); await drawer(true); await page.locator('#export-button').tap();
  await page.locator('#export-page').waitFor(); await sidebarState(page, false); assert.ok(!await shade.isVisible());
  await page.locator('#timeline-button').tap(); assert.equal(await page.locator('#text').inputValue(), 'Unsent crossing');
  assert.deepEqual(errors, []);
});

test('320px compact rail has no horizontal overflow and short-height sidebar controls remain reachable', async t => {
  const {page, errors} = await startFixture(t);
  await page.bringToFront();
  // Use a named timeline so Rename and Remove are genuinely tabbable too.
  await page.locator('#timeline-manage').click(); await page.locator('#timeline-new').click();
  await page.locator('#timeline-name').fill('Short rail'); await page.locator('#timeline-add').click();
  await page.locator('#timeline-select option:checked').filter({hasText:'Short rail'}).waitFor({state:'attached'});
  await sendText(page, 'Short rail layout');
  for (const [height, expanded] of [[650, false], [250, false], [250, true]]) {
    await page.setViewportSize({width:320, height});
    await page.waitForFunction(h => innerWidth === 320 && innerHeight === h, height);
    if (expanded) await page.locator('#sidebar-toggle').click();
    await sidebarState(page, expanded, expanded ? null : 56);
    const overflow = await page.evaluate(() => {
      const rail = document.querySelector('#sidebar'), rr = rail.getBoundingClientRect();
      const nav = document.querySelector('#timeline-button').closest('nav');
      const bad = [];
      function check(el, left, right, measureScroll = true) {
        const b = el.getBoundingClientRect();
        if (b.width <= 0 || b.left < left - 0.5 || b.right > right + 0.5 || (measureScroll && el.scrollWidth > el.clientWidth))
          bad.push({element:el.id || el.className || el.tagName, left:b.left, right:b.right, scroll:el.scrollWidth, client:el.clientWidth});
      }
      for (const el of document.querySelectorAll('html, body, #conversation, #composer-shell, #recall-toolbar')) check(el, 0, document.documentElement.clientWidth);
      // The viewport alone can pass with overflow-x:hidden; the upper scrollport can still pan or clip its own buttons.
      for (let el = nav; el && el !== rail.parentElement; el = el.parentElement) check(el, rr.left, rr.right);
      const top = nav.parentElement.getBoundingClientRect();
      const header = document.querySelector('#sidebar-toggle').getAttribute('aria-expanded') === 'true'
        ? ['#profile-button', '#sidebar-photo', '#timeline-chooser', '#timeline-select', '#timeline-manage'] : ['#timeline-switcher'];
      for (const s of ['#sidebar-toggle', ...header]) check(document.querySelector(s), top.left, top.right);
      check(nav, top.left, top.right, false);
      const nr = nav.getBoundingClientRect();
      for (const el of nav.querySelectorAll('button, svg')) check(el, nr.left, nr.right, false);
      return bad;
    });
    assert.deepEqual(overflow, [], `${expanded ? 'overlay' : 'compact'} overflow at 320×${height}`);
    if (height !== 250) continue;
    const header = expanded ? ['profile-button', 'sidebar-toggle', 'timeline-select', 'timeline-manage']
      : ['sidebar-toggle', 'timeline-switcher'];
    const ids = [...header, 'timeline-button', 'tags-button', 'export-button', 'device-button', 'settings-button', 'server-info'];
    const reachable = async id => {
      assert.equal(await page.evaluate(() => document.activeElement.id), id, `Tab should reach ${id} in visual order`);
      await page.waitForFunction(id => {
        const el = document.activeElement, b = el.getBoundingClientRect();
        return el.id === id && el.contains(document.elementFromPoint(b.x + b.width/2, b.y + b.height/2));
      }, id, {timeout:3000});
    };
    await page.locator(`#${ids[0]}`).focus();
    for (const id of ids) {
      if (id !== ids[0]) await page.keyboard.press('Tab');
      await reachable(id);
      if (id === 'timeline-switcher' || id === 'timeline-manage') {
        await page.keyboard.press('Enter');
        const controls = [...(expanded ? [] : ['timeline-select']), 'timeline-new', 'timeline-rename', 'timeline-remove', 'timeline-menu-close'];
        for (const control of controls) {
          if (control !== controls[0]) await page.keyboard.press('Tab');
          await reachable(control);
        }
        await page.keyboard.press('Enter'); await reachable(id);
      }
    }
  }
  assert.deepEqual(errors, []);
});

test('idle or active composer stays near the bottom, including on send failure and retry', async t => {
  const {page, errors} = await startFixture(t);
  const status = page.locator('#status');
  const gap = () => page.locator('#composer').evaluate(e => innerHeight - e.getBoundingClientRect().bottom);
  await page.locator('#welcome-guide').waitFor();
  assert.equal(await status.innerText(), ''); assert.equal(await status.isVisible(), false);
  const idle = await gap(); assert.ok(idle >= 0 && idle <= 10, 'empty chat composer is at the bottom');
  await sendText(page, 'A compact composer');
  await page.setViewportSize({width:320, height:650});
  await page.waitForFunction(() => innerWidth === 320 && innerHeight === 650);
  const before = await gap(); assert.ok(before >= 0 && before <= 10);
  await page.route('**/api/v1/messages/text', r => r.fulfill({status:503, json:{error:{message:'Upload interrupted'}}}), {times:1});
  await page.locator('#text').fill('Retry this draft'); await page.locator('#send').click();
  await status.filter({hasText:'Upload interrupted'}).waitFor(); assert.equal(await gap(), before);
  assert.equal(await page.locator('#text').inputValue(), 'Retry this draft');
  await sendText(page, 'Retry this draft'); await status.waitFor({state:'hidden'});
  assert.equal(await gap(), before); assert.deepEqual(errors, []);
});

test('dropping a file stages it for explicit send and preserves its bytes', async t => {
  const {page, peer, errors} = await startFixture(t);
  const file = {name: 'drop.txt', text: 'Ferry drag test\n'};
  assert.equal(await dropFiles(page, [file]), true);
  await page.locator('#attachment-queue .file-name', {hasText: file.name}).waitFor();
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'drop-staged.png')});
  await page.locator('#attachment-queue .remove-file').click();
  assert.equal(await page.locator('#send').isDisabled(), true);
  assert.equal(await peer.locator('article.message').count(), 0);
  await dropFiles(page, [file]);
  await page.locator('#send').click();
  const downloadEvent = peer.waitForEvent('download');
  await row(peer, file.name).getByRole('button', {name: /drop\.txt/}).click();
  const downloaded = await downloadEvent;
  assert.equal(downloaded.suggestedFilename(), file.name);
  assert.equal(await readFile(await downloaded.path(), 'utf8'), file.text);
  assert.deepEqual(errors, []);
});

test('a multi-file picker retries the failed upload without duplicating the first', async t => {
  const {page, peer, errors} = await startFixture(t);
  const names = ['first.txt', 'retry.txt'];
  let attempts = 0;
  await page.route('**/api/v1/messages/file', route => {
    if (++attempts === 2) return route.fulfill({status: 503, json: {error: {message: 'Temporary upload failure'}}});
    return route.continue();
  });
  await page.locator('#file').setInputFiles(names.map(name => ({name, mimeType: 'text/plain', buffer: Buffer.from(name)})));
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: /Temporary upload failure/}).waitFor();
  await row(peer, names[0]).waitFor();
  assert.equal(await row(peer, names[1]).count(), 0);
  await page.locator('#send').click();
  const group = peer.getByRole('button', {name: /\b2 files\b/});
  await group.waitFor(); assert.equal(await group.getAttribute('aria-expanded'), 'true');
  await row(peer, names[1]).waitFor();
  assert.deepEqual(await peer.locator('.file-title').allTextContents(), names);
  assert.equal(attempts, 3);
  assert.deepEqual(errors, []);
});

test('multiple dropped files publish in order after one Send', async t => {
  const {page, peer, errors} = await startFixture(t);
  const files = ['drop-first.txt', 'drop-second.txt'].map(name => ({name, text: name}));
  await dropFiles(page, files);
  assert.equal(await peer.locator('article.message').count(), 0);
  await page.locator('#send').click();
  await peer.getByRole('button', {name: /\b2 files\b/, expanded: true}).waitFor();
  await row(peer, files[1].name).waitFor();
  assert.deepEqual(await peer.locator('.file-title').allTextContents(), files.map(file => file.name));
  const saving = peer.waitForEvent('download');
  await clickMessageAction(row(peer, files[1].name), 'Save file');
  assert.equal(await peer.locator('#messages').getByRole('checkbox').count(), 0);
  const downloaded = await saving;
  assert.equal(downloaded.suggestedFilename(), files[1].name);
  assert.equal(await readFile(await downloaded.path(), 'utf8'), files[1].text);
  assert.deepEqual(errors, []);
});

test('sender and recipient see useful automatic metadata and one original link per token', async t => {
  const video = 'https://youtu.be/jNQXAC9IVRw?t=12#pier';
  const thumbnail = 'https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg';
  const repo = 'https://github.com/example/harbor#readme', site = 'https://example.org/pier';
  const embed = 'https://www.youtube-nocookie.com/embed/jNQXAC9IVRw?autoplay=1&playsinline=1';
  const titles = new Map([[repo, 'Harbor notebook'], [site, 'Visitor guide'], [video, 'Sunrise at the pier']]);
  const external = [];
  const {page, peer, errors, previewRequests} = await startFixture(t, route => {
    external.push(route.request());
    if (route.request().url() === embed) return route.fulfill({contentType:'text/html', body:'<p>Offline player</p>'});
    if (route.request().url() !== thumbnail) return route.abort();
    return route.fulfill({status: 200, headers: {'content-type': 'image/jpeg', 'access-control-allow-origin': '*'},
      body: Buffer.from('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAACAAIDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAb/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAABQf/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCfAGqc/9k=', 'base64')
    });
  }, route => route.fulfill({json:{title:titles.get(route.request().postDataJSON().url)}}));
  const raw = `Day trip:\n${site}\n${repo}\n${video}`;
  await sendText(page, raw);
  for (const client of [page, peer]) {
    const image = row(client, video).locator('.link-thumbnail');
    await image.waitFor(); // No click on either client.
    assert.ok(await image.evaluate(img => img.complete && img.naturalWidth === 2 && img.src.startsWith('blob:')));
    const card = row(client, video);
    for (const text of titles.values()) await card.getByText(text, {exact:true}).waitFor();
    assert.equal(await card.locator('.message-text').textContent(), raw);
    assert.deepEqual(await card.locator('a').evaluateAll(as => as.map(a=>[a.textContent, a.getAttribute('href')])),
      [[site,site], [repo,repo], [video,video], [titles.get(video),video]]);
    assert.equal(await card.locator('.message-body :is(button:not(.youtube-play),input,iframe)').count(), 0);
    assert.equal(await card.locator('button.youtube-play > img').count(), 1);
    assert.deepEqual(previewRequests.filter(r=>r.frame().page()===client).map(r=>r.postDataJSON().url), [site,repo,video]);
    const requests = external.filter(r => r.frame().page() === client);
    assert.deepEqual(requests.map(r => r.url()), [thumbnail]);
    const headers = await requests[0].allHeaders();
    for (const header of ['authorization', 'cookie', 'referer']) assert.equal(headers[header], undefined);
  }
  if (process.env.FERRY_SCREENSHOTS) await peer.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'link-cards.png')});
  // The real handler's CSP admits this player without opening script-src or connect-src.
  await row(page,video).getByRole('button',{name:'Play inline on YouTube'}).press('Space');
  await page.frameLocator('iframe').getByText('Offline player').waitFor();
  assert.equal(await peer.locator('iframe').count(), 0);
  assert.deepEqual(errors, []);
});

test('editing on another device keeps identity, order and unsent drafts; cancel and reload are safe', async t => {
  const {page, peer, errors} = await startFixture(t);
  const before = 'wrong link';
  const after = 'Corrected: https://github.com/max1874/ferry';
  await sendText(page, before);
  await sendText(page, 'later message');
  const original = row(peer, before);
  await original.waitFor();
  const id = await original.getAttribute('data-message-id');
  const message = peer.locator(`article[data-message-id="${id}"]`);
  const editor = peer.locator('textarea:not(#text):visible');
  await peer.locator('#text').fill('unsent composer draft');
  await clickMessageAction(message, 'Edit');
  await editor.fill('discard me');
  await peer.getByRole('button', {name: 'Cancel', exact: true}).click();
  assert.equal(await message.locator('.message-text').textContent(), before);
  await clickMessageAction(message, 'Edit');
  await editor.fill(after);
  if (process.env.FERRY_SCREENSHOTS) await peer.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'editing.png')});
  await peer.getByRole('button', {name: 'Save', exact: true}).click();
  for (const client of [peer, page]) {
    const updated = client.locator(`article[data-message-id="${id}"]`);
    await updated.locator('.message-text').filter({hasText: after}).waitFor();
    await updated.locator('.message-text a[href="https://github.com/max1874/ferry"]').waitFor();
    assert.equal(await updated.locator('a').count(), 1);
    assert.deepEqual(await client.locator('article.message .message-text').allTextContents(), [after, 'later message']);
  }
  assert.equal(await peer.locator('#text').inputValue(), 'unsent composer draft');
  assert.equal(await message.evaluate(el => el.classList.contains('is-current-device')), false);
  await peer.reload();
  await peer.locator(`article[data-message-id="${id}"] .message-text`).waitFor();
  assert.deepEqual(await peer.locator('article.message .message-text').allTextContents(), [after, 'later message']);
  assert.deepEqual(errors, []);
});

test('two editors cannot silently overwrite the first save', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(page, 'initial');
  for (const [client, draft] of [[page, 'first save'], [peer, 'stale draft']]) {
    await clickMessageAction(row(client, 'initial'), 'Edit');
    await client.locator('textarea:not(#text):visible').fill(draft);
  }
  await page.getByRole('button', {name: 'Save', exact: true}).click();
  await row(page, 'first save').locator('.message-text').waitFor();
  const save = peer.getByRole('button', {name: 'Save', exact: true});
  // A client may detect the conflict in its poll before it even sends the stale PUT.
  if (await save.isVisible() && await save.isEnabled()) await save.click();
  const editor = peer.locator('textarea:not(#text):visible');
  assert.equal(await editor.inputValue(), 'stale draft');
  await peer.getByRole('button', {name: 'Cancel', exact: true}).click();
  await row(peer, 'first save').locator('.message-text').waitFor();
  await page.reload();
  await row(page, 'first save').locator('.message-text').waitFor();
  assert.equal(await page.locator('.message-text').count(), 1);
  assert.deepEqual(errors, []);
});

// The native OS folder dialog is outside the browser automation protocol. Substitute
// only the picker; all file handles, streams, persistence and HTTP requests are real.
async function useBrowserTestFolder(page) {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'showDirectoryPicker', {configurable: true,
      value: () => navigator.storage.getDirectory()});
  });
  await page.reload();
  await page.locator('#composer').waitFor();
}

async function readBrowserExport(page) {
  return page.evaluate(async () => {
    const dest = await navigator.storage.getDirectory();
    const archives = [];
    for await (const [name, dir] of dest.entries()) {
      if (dir.kind !== 'directory' || !/^Ferry-[0-9a-f]{32}$/.test(name)) continue;
      const fileDir = await dir.getDirectoryHandle('files');
      const files = {};
      for await (const [key, handle] of fileDir.entries()) {
        if (/^[0-9a-f]{32}-/.test(key)) files[`files/${key}`] = await (await handle.getFile()).text();
      }
      const transcript = await (await (await dir.getFileHandle('conversation.txt')).getFile()).text();
      archives.push({files, transcript});
    }
    return archives;
  });
}

test('folder export is resumable: zero repeated downloads and one up-to-date transcript', async t => {
  const {page, peer, errors} = await startFixture(t);
  await useBrowserTestFolder(page);
  await sendText(peer, 'meeting at eight');
  const downloads = [];
  page.on('request', req => {
    const match = new URL(req.url()).pathname.match(/^\/api\/v1\/files\/([0-9a-f]{32})$/);
    if (req.method() === 'GET' && match) downloads.push(match[1]);
  });
  async function sendAttachment(name, text) {
    const cards = peer.locator('#messages article.message').filter({hasText: name});
    const next = cards.nth(await cards.count());
    await peer.locator('#file').setInputFiles({name, mimeType: 'application/octet-stream', buffer: Buffer.from(text)});
    const done = peer.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/messages/file'));
    await peer.locator('#send').click();
    const response = await done;
    assert.equal(response.status(), 201);
    // Compare the acknowledged, rendered original with the bytes exported on disk.
    await next.waitFor({timeout: 5000});
    const id = await next.getAttribute('data-message-id');
    assert.match(id, /^[0-9a-f]{32}$/);
    return id;
  }
  async function exportNow() {
    await page.bringToFront();
    await page.locator('#export-button').click();
    const catalog = page.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === '/api/v1/export');
    await page.locator('#export-start').click();
    await catalog;
    await page.locator('#export-start:not(:disabled)').waitFor();
    assert.match(await page.locator('#export-status').textContent(), /Export complete/i);
    const archives = await readBrowserExport(page);
    assert.equal(archives.length, 1);
    return archives[0];
  }
  const first = await sendAttachment('same.bin', 'first file');
  const empty = await sendAttachment('same.bin', '');
  const initial = await exportNow();
  assert.deepEqual(downloads, [first, empty]);
  assert.equal(initial.files[`files/${first}-same.bin`], 'first file');
  assert.equal(initial.files[`files/${empty}-same.bin`], '');
  for (const ref of Object.keys(initial.files)) assert.ok(initial.transcript.includes(ref));
  assert.match(initial.transcript, /\[\d{4}-[^\]]+\].*\nmeeting at eight/);
  await page.reload();
  const repeat = await exportNow();
  assert.deepEqual(repeat, initial);
  assert.deepEqual(downloads, [first, empty]);

  await clickMessageAction(row(peer, 'meeting at eight'), 'Edit');
  await peer.locator('.message-editor textarea').fill('meeting at nine');
  await peer.locator('.edit-save').click();
  await row(peer, 'meeting at nine').waitFor();
  const added = await sendAttachment('new.bin', 'new file');
  const updated = await exportNow();
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'incremental-export.png')});
  assert.deepEqual(downloads, [first, empty, added]);
  assert.deepEqual(updated.files, {...initial.files, [`files/${added}-new.bin`]: 'new file'});
  assert.equal(updated.transcript.split('meeting at nine').length - 1, 1);
  assert.equal(updated.transcript.includes('meeting at eight'), false);
  for (const ref of Object.keys(updated.files)) assert.equal(updated.transcript.split(ref).length - 1, 1);
  assert.deepEqual(errors, []);
});

test('a browser without a folder picker downloads an English transcript and the original bytes from a real server', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.addInitScript(() => Object.defineProperty(window, 'showDirectoryPicker', {value: undefined, configurable: true}));
  await page.reload();
  await sendText(peer, 'Read on both devices');
  const bytes = Buffer.from([0, 128, 255, 10, 13]);
  await peer.locator('#file').setInputFiles({name: 'sample.bin', mimeType: 'application/octet-stream', buffer: bytes});
  await peer.locator('#send').click();
  await row(peer, 'sample.bin').waitFor();
  await page.bringToFront();
  const tickets = [];
  page.on('request', r => { if (r.method() === 'POST' && new URL(r.url()).pathname.endsWith('/link')) tickets.push(r.url()); });
  await page.locator('#export-button').click();
  await page.locator('#export-prepare').click();
  const download = async (button, name) => {
    const [d] = await Promise.all([page.waitForEvent('download'), button.click()]);
    assert.equal(d.suggestedFilename(), name);
    return readFile(await d.path());
  };
  const transcript = await download(page.locator('#export-transcript'), 'conversation.txt');
  assert.match(transcript.toString('utf8'), /Read on both devices/);
  assert.match(transcript.toString('utf8'), /sample\.bin/);
  assert.equal(tickets.length, 0, 'No attachment ticket before choosing the file');
  assert.deepEqual(await download(page.locator('#export-files button').filter({hasText:'sample.bin'}), 'sample.bin'), bytes);
  assert.equal(tickets.length, 1);
  assert.deepEqual(errors, []);
});

test('filtered group actions save, favorite and recall just those originals across browsers', async t => {
  const {page, peer, errors} = await startFixture(t);
  const names = ['map.bin', 'private-notes.bin', 'map.bin'];
  const payloads = [Buffer.from([0, 255, 128, 41]), Buffer.from('not in results'), Buffer.alloc(0)];
  await sendText(peer, 'Keep this text outside the group');
  await peer.locator('#file').setInputFiles(names.map((name,i) => ({name, mimeType:'application/octet-stream', buffer:payloads[i]})));
  await peer.locator('#send').click(); await peer.locator('#messages .file-batch article').nth(2).waitFor();
  await page.bringToFront(); await page.locator('#messages .file-batch article').nth(2).waitFor();
  const all = await page.locator('#messages .file-batch article').evaluateAll(els => els.map(e => e.dataset.messageId));
  const selected = [all[0], all[2]], groupMenu = page.getByRole('group', {name:'Group actions', exact:true});
  const apply = async (view, name) => {
    const group = page.locator(`#${view}-results .file-batch`);
    await group.locator('summary').click({button:'right'}); await groupMenu.waitFor();
    assert.ok(await group.evaluate(e => e.classList.contains('context-target')));
    await groupMenu.getByRole('button', {name, exact:true}).click();
  };
  await openChatView(page, 'search'); await page.locator('#search-query').fill('map.bin');
  await page.locator('#search-submit').click(); await page.locator('#search-results .file-batch article').nth(1).waitFor();
  const requests = [], downloads = [];
  page.on('request', req => { if (req.method() !== 'GET') requests.push(req); });
  page.on('download', d => downloads.push(d));
  const saved = page.waitForEvent('download'); await apply('search', 'Save group');
  const members = await readZIPMembers(await saved);
  assert.deepEqual(members, selected.map((id,i) => [`files/${id}-map.bin`, 0, payloads[i*2].toString('base64')]));
  assert.equal(downloads.length, 1); assert.equal(requests.length, 1);
  assert.equal(new URL(requests[0].url()).pathname, '/api/v1/export/group-zip-link');
  assert.deepEqual([...requests[0].postDataJSON().message_ids].sort(), [...selected].sort());
  await apply('search', 'Favorite group');
  await openChatView(peer, 'favorites'); await peer.locator('#favorites-results .file-batch article').nth(1).waitFor();
  assert.deepEqual(await peer.locator('#favorites-results article').evaluateAll(els => els.map(e => e.dataset.messageId).sort()), [...selected].sort());
  await page.bringToFront(); await openChatView(page, 'favorites'); await page.locator('#favorites-results .file-batch article').nth(1).waitFor();
  const countBefore = requests.length;
  await Promise.all([decideConfirmation(page, false), apply('favorites','Unfavorite group')]);
  await Promise.all([decideConfirmation(page, false), apply('favorites','Delete group')]);
  assert.equal(requests.length, countBefore); assert.equal(await page.locator('#favorites-results article').count(),2);
  const [prompt] = await Promise.all([decideConfirmation(page), apply('favorites','Delete group')]);
  await peer.locator('#favorites-status').filter({hasText:'No favorites'}).waitFor(); assert.match(prompt,/\b2\b/);
  assert.deepEqual(requests.filter(r => r.method() === 'DELETE').map(r => new URL(r.url()).pathname.split('/').pop()).sort(), [...selected].sort());
  await peer.locator('#timeline-button').click(); const kept = peer.locator(`#messages article[data-message-id="${all[1]}"]`);
  await kept.waitFor(); const original = peer.waitForEvent('download'); await kept.locator('.file-card').click();
  assert.deepEqual(await readFile(await (await original).path()),payloads[1]);
  await peer.locator('#messages .message-text').filter({hasText:'Keep this text outside the group'}).waitFor();
  assert.deepEqual(errors, []);
});

test('one ZIP download from Go, without folder access, manifest preparation or per-file requests', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.addInitScript(() => Object.defineProperty(window, 'showDirectoryPicker', {value: undefined}));
  await page.reload();
  await sendText(peer, 'Crossing at noon ⛴\nBring notes.');
  const originals = [Buffer.from([0x00, 0x80, 0xff, 0x0d, 0x0a]), Buffer.alloc(0)];
  await peer.locator('#file').setInputFiles(originals.map(buffer => ({name: 'same.bin', mimeType: 'application/octet-stream', buffer})));
  await peer.locator('#send').click(); await peer.locator('.file-title').nth(1).waitFor();
  await page.bringToFront();
  const requests = [], downloads = [];
  page.on('request', req => { if (/^\/api\/v1\/(export\b|files\/|downloads\/)/.test(new URL(req.url()).pathname)) requests.push(req); });
  page.on('download', d => downloads.push(d));
  await page.locator('#export-button').click();
  const zip = page.getByRole('button', {name: 'Download all (.zip)', exact: true});
  assert.equal(await page.getByRole('region', {name: 'Folder export'}).count(), 0);
  assert.equal(await page.locator('#export-downloads').isVisible(), false);
  for (const [width, colorScheme] of [[320, 'dark'], [1280, 'light']]) {
    await page.setViewportSize({width, height: 812}); await page.emulateMedia({colorScheme});
    const b = await zip.boundingBox(), secondary = await page.locator('#export-browser').boundingBox();
    assert.ok(b.x >= 0 && b.x + b.width <= width && b.y >= 0 && b.y + b.height <= Math.min(812, secondary.y));
    assert.ok(await zip.isEnabled());
    assert.deepEqual(await page.locator('#export-page button.primary:visible').allTextContents(), ['Download all (.zip)']);
  }
  assert.deepEqual(requests, []); assert.deepEqual(downloads, []);
  const issue = page.waitForResponse('**/api/v1/export/zip-link');
  const [d] = await Promise.all([page.waitForEvent('download'), zip.click()]);
  const response = await issue, ticket = await response.json();
  assert.equal(response.status(), 201); assert.equal(response.request().method(), 'POST');
  assert.ok((await response.request().allHeaders()).authorization?.startsWith('Bearer '));
  assert.equal(response.request().postData(), null);
  assert.match(ticket.url, /^\/api\/v1\/export\/downloads\/[A-Za-z0-9_-]{43}$/);
  assert.ok(d.url() === new URL(ticket.url, page.url()).href); // Not a JS-created Blob URL.
  assert.equal(await d.failure(), null);
  await page.locator('#export-zip-status').filter({hasText: 'ZIP requested.'}).waitFor();
  await page.locator('#timeline-button').click();
  // Browser-managed GETs can bypass Playwright request events. The real download
  // above is authoritative. No fetch/XHR of ZIP bytes, list, ticket or originals.
  assert.deepEqual(requests.filter(r => r.method() !== 'GET').map(r => new URL(r.url()).pathname), ['/api/v1/export/zip-link']);
  const gets = requests.filter(r => r.method() === 'GET'); assert.ok(gets.length <= 1);
  for (const r of gets) {
    assert.equal(r.url(), d.url()); assert.ok(!['xhr', 'fetch'].includes(r.resourceType()));
    assert.equal((await r.allHeaders()).authorization, undefined);
  }
  assert.equal(downloads.length, 1); assert.ok(downloads[0] === d);
  // Independent oracle *after* download, from the other device. Exact UTF-8
  // transcript (including timestamps), relative paths and original binary data.
  const manifest = await peer.evaluate(async () => (await fetch('/api/v1/export', {
    headers: {Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`},
  })).json());
  assert.equal(manifest.items.length, 3); assert.equal(d.suggestedFilename(), `Ferry-${manifest.archive_id}.zip`);
  const expected = [['conversation.txt', Buffer.from(manifest.items.map(m => m.entry).join(''))],
    ...manifest.items.slice(1).map((m, i) => [`files/${m.id}-same.bin`, originals[i]])];
  const members = await readZIPMembers(d);
  assert.deepEqual(members.sort(), expected.map(([name, bytes]) => [name, 0, bytes.toString('base64')]).sort());
  assert.deepEqual(errors, []);
});

test('browser export panel layout contains long names, separates actions and preserves keyboard downloads', async t => {
  const {page, peer, errors} = await startFixture(t);
  const filename = 'crossing'.repeat(16) + '.bin', bytes = Buffer.from([0, 127, 255]);
  await peer.locator('#file').setInputFiles(['berth.txt', filename].map(name => ({name, mimeType: 'application/octet-stream', buffer: bytes})));
  await peer.locator('#send').click(); await row(peer, filename).waitFor();
  await page.addInitScript(() => Object.defineProperty(window, 'showDirectoryPicker', {value: undefined}));
  await page.reload(); await page.bringToFront(); await page.locator('#export-button').click();
  const browserMethod = page.getByRole('region', {name: 'Separate files'});
  assert.equal(await page.getByRole('region', {name: 'Folder export'}).count(), 0);
  await browserMethod.locator('summary', {hasText: 'Download details'}).press('Enter');
  await browserMethod.getByText(/Your browser controls where each download is saved/).waitFor();
  await browserMethod.locator('summary').press('Enter');
  await page.locator('#export-prepare').press('Enter');
  const group = page.getByRole('group', {name: 'Individual downloads'});
  const files = group.getByRole('list', {name: 'Attachment downloads'}).getByRole('button');
  await files.nth(1).waitFor(); await group.getByRole('button', {name: `Download ${filename}`, exact: true}).waitFor();
  await browserMethod.getByRole('status').filter({hasText: '2 attachments'}).waitFor();
  assert.ok(await group.getByRole('heading').evaluate(e => e.matches(':focus')));
  assert.deepEqual(await page.getByRole('button', {name: /^Download all/i}).allTextContents(), ['Download all (.zip)']);
  assert.ok(!await page.locator('#export-prepare').isVisible());
  for (const width of [1280, 375, 320]) {
    await page.setViewportSize({width, height: 840});
    const actual = await group.evaluate(field => {
      const panel = field.closest('section'), bounds = panel.getBoundingClientRect();
      const box = sel => panel.querySelector(sel).getBoundingClientRect();
      const buttons = [...field.querySelectorAll('li button')], last = buttons.at(-1), name = document.createRange();
      name.selectNodeContents(last.querySelector('.export-item-copy > span'));
      // Text can spill out of a correctly sized button, and body overflow-x:hidden
      // can mask an oversized grid track. Check the rendered label and panel itself.
      const rects = [...name.getClientRects()], b = last.getBoundingClientRect();
      return {
        viewport: document.documentElement.clientWidth, documentWidth: document.documentElement.scrollWidth,
        rightInset: innerWidth - bounds.right,
        contained: [...panel.querySelectorAll('h2, h3, summary, p, output, legend, ol, button')].filter(e => e.getClientRects().length).every(e => {
          const r = e.getBoundingClientRect(); return r.left >= bounds.left + 8 && r.right <= bounds.right - 8;
        }),
        labelFits: rects.length > 0 && rects.every(r => r.left >= b.left && r.right <= b.right && r.top >= b.top && r.bottom <= b.bottom),
        lines: rects.length, legendGap: box('legend').top - box('header').bottom,
        titleGap: box('#export-individual p').top - box('legend').bottom,
        closeGap: box('#export-cancel').top - b.bottom,
        fileGap: b.top - buttons[0].getBoundingClientRect().bottom,
        fileIndent: box('li button').left - box('#export-transcript').left,
      };
    });
    const why = `${width}px: ${JSON.stringify(actual)}`;
    assert.equal(actual.documentWidth, actual.viewport, why);
    assert.ok(actual.rightInset >= 8 && actual.contained && actual.labelFits, why);
    if (width < 400) assert.ok(actual.lines > 1, why);
    assert.ok(actual.legendGap >= 12 && actual.titleGap >= 4 && actual.fileGap >= 4 && actual.closeGap >= 12, why);
    assert.ok(Math.abs(actual.fileIndent) < 8, why);
  }
  await browserMethod.locator('summary').focus();
  for (const target of [group.getByRole('button', {name: 'Download conversation.txt'}), files.first(), files.last()]) {
    await page.keyboard.press('Tab');
    assert.ok(await target.evaluate(e => e.matches(':focus-visible') && getComputedStyle(e).outlineStyle !== 'none'));
  }
  const [download] = await Promise.all([page.waitForEvent('download'), page.keyboard.press('Enter')]);
  assert.equal(download.suggestedFilename(), filename); assert.deepEqual(await readFile(await download.path()), bytes);
  await files.last().focus(); await page.keyboard.press('Tab');
  const close = browserMethod.getByRole('button', {name: 'Close download list'});
  assert.ok(await close.evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Enter'); assert.ok(!await group.isVisible());
  assert.ok(await page.locator('#export-prepare').evaluate(e => e.matches(':focus-visible')));
  assert.deepEqual(errors, []);
});

test('narrow panel layout keeps Settings, Devices and the attachment choices within their own column', async t => {
  const {page, errors} = await startFixture(t);
  await page.setViewportSize({width: 320, height: 812});
  await page.locator('#settings-button').click(); await page.locator('#theme').press('Tab');
  assert.ok(await page.locator('#text-size').evaluate(e => e.matches(':focus-visible') && getComputedStyle(e).outlineStyle !== 'none'));
  async function contains(container, child) {
    const parent = await container.boundingBox(), box = await child.boundingBox();
    assert.ok(parent && box && box.width > 0 && box.x >= parent.x && box.x + box.width <= parent.x + parent.width + 1,
      JSON.stringify({parent, box}));
  }
  for (const panel of await page.locator('#settings-page .access-settings').all()) {
    for (const select of await panel.locator('select:not(dialog select)').all()) await contains(panel, select);
  }
  await page.locator('#manage-integrations').click(); await page.locator('#integration-new').click();
  await contains(page.locator('#integration-dialog'), page.locator('#integration-scope'));
  await contains(page.locator('body'), page.locator('#integration-dialog'));
  await page.locator('#integration-close').click();
  const name = 'Notebook'.repeat(7);
  const joined = await fetch(new URL('/api/v1/access/join', page.url()), {method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({device_name: name, password: ''})});
  assert.equal(joined.status, 201);
  await page.locator('#device-button').click();
  const device = page.locator('.device-row').filter({hasText: name});
  await contains(page.locator('.device-list'), device.getByRole('button', {name: 'Revoke'}));
  await contains(device.locator('.device-identity'), device.locator('.device-name'));
  await page.locator('#timeline-button').click(); await page.locator('#attach').press('Enter');
  await contains(page.locator('#composer'), page.locator('#attachment-menu'));
  assert.ok(await page.locator('#choose-photos').evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Tab'); assert.ok(await page.locator('#choose-files').evaluate(e => e.matches(':focus-visible')));
  await page.keyboard.press('Escape'); assert.ok(await page.locator('#attach').evaluate(e => e.matches(':focus')));
  assert.deepEqual(errors, []);
});

test('individual export previews only the hovered image; Enter downloads exactly the chosen original', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.setViewportSize({width: 1280, height: 1280}); // Keep the list in view during hover and capture.
  await page.locator('#export-button').click(); // No visible timeline image on this client.
  const transfers = [], downloads = [];
  page.on('request', req => {
    const path = new URL(req.url()).pathname;
    if (/^\/api\/v1\/(?:files|downloads)\/|^\/api\/v1\/export\//.test(path)) transfers.push([req.method(), path]);
  });
  page.on('download', d => downloads.push(d));
  const png = await peer.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 23; c.height = 11;
    const ctx = c.getContext('2d');
    ctx.fillStyle = '#cee6ee'; ctx.fillRect(0, 0, 23, 7);
    ctx.fillStyle = '#285d72'; ctx.fillRect(0, 7, 23, 4);
    ctx.fillStyle = '#83522d'; ctx.fillRect(0, 5, 14, 1); ctx.fillRect(11, 5, 1, 5);
    return c.toDataURL().split(',')[1];
  });
  const bytes = Buffer.from(png, 'base64');
  await peer.locator('#file').setInputFiles([{name: 'pier.png', mimeType: 'image/png', buffer: bytes},
    {name: 'README', mimeType: 'text/plain', buffer: Buffer.from('notes')}]);
  await peer.locator('#send').click(); await row(peer, 'README').waitFor();
  await page.bringToFront(); await page.locator('#export-prepare').click();
  const image = page.getByRole('button', {name: 'Download pier.png', exact: true});
  const notes = page.getByRole('button', {name: 'Download README', exact: true});
  await notes.getByText('File · 5 B').waitFor();
  await image.getByText(`Image · ${bytes.length} B`).waitFor();
  if (process.env.FERRY_SCREENSHOTS) await page.locator('#export-individual').screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'individual-export-sizes.png')});
  assert.deepEqual(transfers, []); assert.deepEqual(downloads, []);
  assert.notEqual(await notes.locator('svg path').getAttribute('d'), await image.locator('svg path').getAttribute('d'));
  await image.hover(); const thumb = image.locator('img'); await thumb.waitFor();
  assert.deepEqual(await thumb.evaluate(i => [i.naturalWidth, i.naturalHeight, i.src.startsWith('blob:')]), [23, 11, true]);
  if (process.env.FERRY_SCREENSHOTS) await page.locator('#export-browser').screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'individual-export-preview.png')});
  await notes.hover(); await thumb.waitFor({state: 'detached'});
  assert.equal(transfers.length, 1); const [[method, originalPath]] = transfers;
  assert.equal(method, 'GET'); assert.match(originalPath, /^\/api\/v1\/files\/[a-f0-9]{32}$/); assert.deepEqual(downloads, []);
  await image.focus(); assert.equal(await thumb.count(), 0);
  const [download] = await Promise.all([page.waitForEvent('download'), page.keyboard.press('Enter')]);
  assert.equal(download.suggestedFilename(), 'pier.png'); assert.deepEqual(await readFile(await download.path()), bytes);
  assert.deepEqual(transfers.filter(([, p]) => p === originalPath), [['GET', originalPath]], 'Keyboard focus and Enter must not fetch a second preview');
  assert.deepEqual(transfers.filter(([m]) => m === 'POST'), [['POST', originalPath + '/link']]);
  assert.equal(downloads.length, 1); assert.deepEqual(errors, []);
});

test('Search and Favorites show the original bytes in a filtered photo mosaic, not the rest of the send', async t => {
  const {page, peer, errors} = await startFixture(t);
  // Synthesize the images locally; the third member is neither a hit nor a star.
  const photos = await peer.evaluate(() => ['match-blue.png', 'unrelated.png', 'match-red.png'].map((name,i) => {
    const c = document.createElement('canvas'); c.width = 12 + i; c.height = 9;
    const ctx = c.getContext('2d'); ctx.fillStyle = ['blue','green','red'][i]; ctx.fillRect(0,0,c.width,c.height);
    return {name, data:c.toDataURL().split(',')[1]};
  }));
  await peer.locator('#photo').setInputFiles(photos.map(({name,data})=>({name,mimeType:'image/png',buffer:Buffer.from(data,'base64')})));
  await peer.locator('#send').click();
  // The same send has opposite edges on the two devices, even in a narrow chat.
  for (const [client, outgoing] of [[peer, true], [page, false]]) {
    const batch = client.locator('#messages > .file-batch[open]');
    await batch.locator('article.message').nth(2).waitFor();
    for (const width of [320, 1280]) {
      // The context menu intentionally closes on resize. setViewportSize can
      // resolve before that event; finish resizing before testing keyboard actions.
      await client.evaluate(() => window.addEventListener('resize', () => { document.body.dataset.resizedTo = innerWidth; }, {once:true}));
      await client.setViewportSize({width, height: 840});
      await client.waitForFunction(w => Number(document.body.dataset.resizedTo) === w, width);
      const bounds = await batch.evaluate(el => {
        const b = el.getBoundingClientRect(), chat = el.parentElement.getBoundingClientRect();
        // In the chat a sender's rows leave a gutter on their own side for the sender's photo.
        return {left: b.left - chat.left, right: chat.right - b.right, own: el.classList.contains('is-current-device'),
          gutter: parseFloat(getComputedStyle(el).getPropertyValue('--sender-gutter')) || 0};
      });
      assert.equal(bounds.own, outgoing);
      assert.ok(Math.abs((outgoing ? bounds.right : bounds.left) - bounds.gutter) <= 1, `Wrong batch edge at ${width}px: ${JSON.stringify(bounds)}`);
      assert.ok((outgoing ? bounds.left : bounds.right) > 4, 'The two sides must remain distinguishable');
    }
  }
  const photo = (root,name) => root.locator('article.message').filter({has:page.locator(`.message-image img[alt="${name}"]`)});
  const chat = page.locator('#messages'), ids = [];
  for (const {name} of [photos[2],photos[0]]) {
    const original = photo(chat,name); await original.locator('figure:not(.is-loading)').waitFor();
    ids.push(await original.getAttribute('data-message-id'));
    await clickMessageAction(original,'Add to favorites');
    await original.locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  }
  await page.locator('#text').fill('unsent');
  for (const view of ['favorites','search']) {
    await openView(page, view);
    if (view === 'search') { await page.locator('#search-query').fill('match-'); await page.locator('#search-submit').click(); }
    const list = page.locator(`#${view}-results`), mosaic = list.locator('.file-batch[open] .batch-photos');
    await mosaic.locator('figure:not(.is-loading)').nth(1).waitFor();
    assert.deepEqual(await list.locator('article').evaluateAll(els => els.map(el=>el.dataset.messageId)), ids);
    assert.deepEqual(await mosaic.locator('img').evaluateAll(imgs => imgs.map(img => [img.alt,img.naturalWidth,getComputedStyle(img).objectFit])),
      [2,0].map(i=>[photos[i].name,12+i,'cover']));
    // Use the actual viewer Save, not fetch(blob:…), which the server's CSP disallows.
    await photo(list,photos[2].name).locator('img').click();
    const saving = page.waitForEvent('download'); await page.locator('.viewer-save').click();
    assert.deepEqual(await readFile(await (await saving).path()), Buffer.from(photos[2].data,'base64'));
    await page.keyboard.press('Escape');
    await photo(list,photos[0].name).getByRole('button',{name:'Go to message'}).click();
    await page.locator(`#messages article[data-message-id="${ids[1]}"]:focus`).waitFor();
    assert.equal(await page.locator('#text').inputValue(),'unsent');
  }
  assert.deepEqual(errors, []);
});

test('full-history search finds an old original and a filename without losing the draft', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(peer, 'São Paulo — oldest reference');
  await peer.locator('#file').setInputFiles({name: 'São Paulo.txt', mimeType: 'text/plain', buffer: Buffer.from('other content')});
  await peer.locator('#send').click();
  await row(peer, 'São Paulo.txt').waitFor();
  // Move the original behind both a full timeline page and a full search page.
  await peer.evaluate(async () => {
    const headers = {'Content-Type': 'application/json', Authorization: `Bearer ${localStorage.getItem('ferry_device_token')}`};
    for (let i = 0; i < 201; i++) {
      const text = i < 50 ? `São Paulo note ${i}` : `unrelated newer item ${i}`;
      const resp = await fetch('/api/v1/messages/text', {method: 'POST', headers, body: JSON.stringify({text})});
      if (!resp.ok) throw Error(`Could not seed history: ${resp.status}`);
    }
  });
  await page.locator('#text').fill('keep draft');
  await openChatView(page, 'search');
  const query = page.locator('#search-query'), hits = page.locator('#search-results .message-result');
  await query.fill('sÃO PAULO'); await query.press('Enter');
  await hits.nth(49).waitFor();
  assert.equal(await hits.count(), 50);
  await page.locator('#search-more').click();
  await hits.filter({hasText: 'oldest reference'}).waitFor();
  assert.equal(await hits.count(), 52);
  await page.locator('#search-kind').selectOption('document'); await query.press('Enter');
  await hits.filter({hasText: 'São Paulo.txt'}).waitFor();
  assert.equal(await hits.count(), 1);
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'history-search.png')});
  const originalID = await hits.getAttribute('data-message-id');
  await hits.getByRole('button', {name: 'Go to message'}).click();
  // The search result and the original can coexist during navigation. Verify
  // focus and viewport position on the original, never on its search copy.
  const target = page.locator(`#messages article[data-message-id="${originalID}"]:focus`);
  await target.waitFor(); assert.ok((await target.innerText()).includes('São Paulo.txt'));
  await page.waitForFunction(id => {
    const box = document.querySelector(`#messages article[data-message-id="${id}"]:focus`)?.getBoundingClientRect();
    return box && box.top >= 0 && box.top < innerHeight && box.height > 0;
  }, originalID);
  assert.equal(await page.locator('#text').inputValue(), 'keep draft');
  assert.deepEqual(errors, []);
});

test('favorites synchronize across joined browsers and removing a star keeps the original attachment', async t => {
  const {page, peer, errors} = await startFixture(t);
  await peer.locator('#file').setInputFiles({name: 'keep-me.txt', mimeType: 'text/plain', buffer: Buffer.from('original bytes')});
  await peer.locator('#send').click();
  const file = row(page, 'keep-me.txt');
  await clickMessageAction(file, 'Add to favorites');
  await openMessageActions(row(peer, 'keep-me.txt'));
  await row(peer, 'keep-me.txt').getByRole('button', {name: 'Remove from favorites', exact: true}).waitFor();
  await page.locator('#text').fill('draft stays here');
  await openChatView(page, 'favorites');
  await page.locator('#favorites-results').getByText('keep-me.txt', {exact: true}).waitFor();
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'shared-favorites.png')});
  await peer.bringToFront(); await peer.reload();
  await Promise.all([decideConfirmation(peer), clickMessageAction(row(peer, 'keep-me.txt'), 'Remove from favorites')]);
  await page.bringToFront();
  await page.locator('#favorites-results').getByText('keep-me.txt', {exact: true}).waitFor({state: 'detached'});
  await page.locator('#timeline-button').click();
  await openMessageActions(file);
  await file.getByRole('button', {name: 'Add to favorites', exact: true}).waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('#text').inputValue(), 'draft stays here');
  const saving = page.waitForEvent('download'); await file.getByRole('button', {name: /keep-me\.txt/}).click();
  assert.equal(await readFile(await (await saving).path(), 'utf8'), 'original bytes');
  assert.deepEqual(errors, []);
});

test('Settings isolates local preferences and opening lock from server admission', async t => {
  const {page, peer, errors, fixtureContext} = await startFixture(t);
  await sendText(peer, 'private settings fixture');
  await page.locator('#device-button').click();
  assert.equal(await page.locator('#devices-page #save-access').count(), 0);
  await page.locator('#settings-button').click();
  assert.ok(await page.locator('#group-files').isChecked()); assert.ok(await page.locator('#offer-long-paste').isChecked());
  assert.equal(await page.locator('#long-paste').inputValue(), 'ask');
  await page.locator('#theme').selectOption('dark'); await page.locator('#profile-name').fill('Office PC'); await page.locator('#profile-name').press('Tab');
  await page.locator('#sidebar-name').getByText('Office PC').waitFor();
  const jpeg = await page.evaluate(() => {
    const c = document.createElement('canvas'); c.width = 64; c.height = 32;
    const g = c.getContext('2d'); g.fillStyle = '#26a'; g.fillRect(0, 0, 32, 32);
    return c.toDataURL('image/jpeg').split(',')[1];
  });
  await page.locator('#profile-photo').setInputFiles({name:'synthetic.jpg', mimeType:'image/jpeg', buffer:Buffer.from(jpeg, 'base64')});
  const crop = page.getByRole('dialog', {name:'Edit profile photo'});
  await crop.getByRole('button', {name:/Rotate clockwise/}).click();
  assert.equal(await page.locator('#sidebar-photo').getAttribute('src'), '/ferry-icon-64.png');
  await crop.getByRole('button', {name:'Save', exact:true}).click();
  await page.locator('#profile-preview').click();
  const full = page.getByRole('dialog', {name:'Local profile photo'});
  assert.ok(await full.getByRole('img').evaluate(async img => { await img.decode(); return img.naturalWidth === 128 && img.src.startsWith('data:image/png;base64,'); }));
  await full.getByRole('button', {name:'Close'}).click();
  assert.equal(await peer.locator('#sidebar-photo').getAttribute('src'), '/ferry-icon-64.png');
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'settings-panel.png')});
  await page.locator('#settings-password').fill('fixture-shared-join'); await page.locator('#save-access').click();
  await page.locator('#access-settings-status').filter({hasText:/enabled/i}).waitFor();
  const local = page.locator('#lock-new'), saveLock = page.locator('#lock-save');
  const removeLock = page.locator('#lock-disable'), cancelLock = page.locator('#lock-cancel');
  const proof = page.getByLabel('Current local password', {exact:true});
  async function fields() {
    for (const id of ['lock-settings','shared-access-settings']) {
      assert.equal(await page.locator(`#${id} input`).count(), 1);
      assert.equal(await page.locator(`#${id} input`).getAttribute('type'), 'password');
    }
  }
  await fields(); await local.fill('fixture-opening-local'); await saveLock.click();
  await removeLock.waitFor(); await fields(); assert.equal(await local.getAttribute('placeholder'), '********');
  assert.equal(await peer.locator('.sidebar-brand #sidebar-name').innerText(), 'Ferry');
  const calls=[]; const observe=req=>{if(new URL(req.url()).pathname.startsWith('/api/')) calls.push(req.url())}; page.on('request', observe);
  await page.reload(); await page.locator('#local-gate').waitFor(); assert.ok(!await page.locator('#app-shell').isVisible()); assert.deepEqual(calls,[]);
  await page.locator('#unlock-password').fill('fixture-shared-join'); await page.locator('#unlock-password').press('Enter'); await page.locator('#unlock-error').filter({hasText:/unlock/i}).waitFor(); assert.deepEqual(calls,[]);
  await page.locator('#unlock-password').fill('fixture-opening-local'); await page.locator('#unlock-password').press('Enter'); await row(page,'private settings fixture').waitFor();
  assert.equal(await page.locator('#sidebar-name').innerText(),'Office PC'); assert.equal(await page.locator('html').getAttribute('data-theme'),'dark');
  await page.locator('#settings-button').click();
  await local.fill('fixture-replacement'); await saveLock.click(); await fields();
  assert.equal(await proof.inputValue(), ''); await proof.fill('fixture-wrong'); await saveLock.click();
  await page.locator('#lock-status').filter({hasText:/could not/i}).waitFor();
  await proof.fill('fixture-opening-local'); await saveLock.click(); await removeLock.waitFor();
  await page.reload(); await page.locator('#unlock-password').fill('fixture-opening-local'); await page.locator('#unlock-form button').click();
  await page.locator('#unlock-error').filter({hasText:/could not/i}).waitFor();
  await page.locator('#unlock-password').fill('fixture-replacement'); await page.locator('#unlock-form button').click();
  await page.locator('#settings-button').click(); await removeLock.click(); await fields();
  await proof.fill('fixture-replacement'); await cancelLock.click(); await removeLock.waitFor();
  assert.equal(await local.inputValue(), ''); await removeLock.click();
  await proof.fill('fixture-replacement'); await saveLock.click(); await page.locator('#lock-status').filter({hasText:/removed/i}).waitFor();
  await fields(); assert.equal(await local.getAttribute('placeholder'), '');
  await page.reload();await row(page,'private settings fixture').waitFor();
  // Independent join uses neither the local lock nor the existing device token.
  const context=await fixtureContext(); try {const newcomer=await context.newPage();await newcomer.goto(page.url());await newcomer.locator('#access-password').waitFor();assert.ok(!await newcomer.locator('#local-gate').isVisible());await newcomer.locator('#access-password').fill('fixture-shared-join');await newcomer.locator('#access-form button').click();await row(newcomer,'private settings fixture').waitFor();} finally {await context.close();}
  assert.deepEqual(errors,[]);
});

test('shared password: empty and cancel never write; only confirmed removal opens admission', async t => {
  const {page, peer, errors, fixtureContext} = await startFixture(t);
  const settings = p => p.locator('#settings-button').click();
  const field = page.locator('#settings-password');
  const save = page.locator('#save-access'), remove = page.locator('#remove-access');
  const writes = []; // Record the operation, never retain credentials or request bodies.
  page.on('request', req => {
    if (req.method() === 'PUT' && req.url().endsWith('/api/v1/settings/access')) writes.push(req.postDataJSON().password === '' ? 'remove' : 'change');
  });
  await settings(peer);
  await peer.getByRole('button', {name:'Set shared password'}).waitFor();
  await peer.locator('#settings-password').fill('synthetic-first');
  await peer.locator('#save-access').click();
  await peer.locator('#remove-access').waitFor();

  // This client never set the password. Its mask must come from an authenticated read.
  await page.reload(); await settings(page); await remove.waitFor();
  assert.equal(await page.locator('#shared-access-settings input').count(), 1);
  assert.equal(await page.locator('#lock-settings input').count(), 1);
  assert.equal(await field.isEditable(), true);
  assert.equal(await field.getAttribute('placeholder'), '********');
  assert.equal(await field.inputValue(), '');
  assert.equal(await save.textContent(), 'Change shared password');
  assert.equal(await save.isDisabled(), true);
  await page.locator('#lock-state').filter({hasText:'No local password set.'}).waitFor();
  if (process.env.FERRY_SCREENSHOTS) {
    await page.locator('#lock-settings').evaluate(el => window.scrollBy(0, el.getBoundingClientRect().top - 70));
    const local = await page.locator('#lock-settings').boundingBox(), shared = await page.locator('#shared-access-settings').boundingBox();
    const height = 701, y = Math.round((local.y + shared.y + shared.height - height) / 2);
    assert.ok(y <= local.y && y + height >= shared.y + shared.height);
    await page.screenshot({clip:{x:local.x, y, width:local.width, height}, path:path.join(process.env.FERRY_SCREENSHOTS,'passwords.png')});
  }
  await field.press('Enter');
  // The handler itself must reject an empty submit even without native validation.
  await page.locator('#shared-access-settings').dispatchEvent('submit');
  const [prompt] = await Promise.all([decideConfirmation(page, false), remove.click()]);
  assert.match(prompt, /new devices.*join without a password/i);
  assert.match(prompt, /does not change the local app lock/i);
  assert.deepEqual(writes, []);
  const newcomer = await (await fixtureContext()).newPage(); await newcomer.goto(page.url());
  async function tryJoin(password, expectedStatus) {
    await newcomer.locator('#access-password').fill(password);
    const result = newcomer.waitForResponse(r => r.url().endsWith('/access/join'));
    await newcomer.locator('#access-form button').click();
    assert.equal((await result).status(), expectedStatus);
  }
  await tryJoin('synthetic-wrong', 401);
  await newcomer.locator('#access-error').filter({hasText:/incorrect/i}).waitFor();
  await page.bringToFront(); await remove.waitFor();
  await field.fill('synthetic-replacement'); await save.click(); await remove.waitFor();
  assert.equal(await field.inputValue(), '');
  assert.deepEqual(writes, ['change']);
  await tryJoin('synthetic-first', 401);
  await tryJoin('synthetic-replacement', 201); await newcomer.locator('#composer').waitFor();

  await page.bringToFront(); await remove.waitFor();
  await Promise.all([decideConfirmation(page), remove.click()]);
  await page.getByRole('button', {name:'Set shared password'}).waitFor();
  assert.equal(await remove.isVisible(), false); assert.equal(await save.isDisabled(), true);
  assert.equal(await field.getAttribute('placeholder'), '');
  assert.deepEqual(writes, ['change', 'remove']);
  // Brand new storage: not a previously admitted device resuming with its bearer token.
  const fresh = await (await fixtureContext()).newPage();
  const join = fresh.waitForResponse(r => r.url().endsWith('/access/join'));
  await fresh.goto(page.url()); await fresh.locator('#composer').waitFor();
  const admitted = await join;
  assert.equal(admitted.status(), 201);
  assert.equal(admitted.request().postDataJSON().password, '');
  assert.equal((await admitted.request().allHeaders()).authorization, undefined);
  assert.deepEqual(errors, []);
});

test('real paste queues an intact UTF-8 file only on request and modified Enter remains explicit', async t => {
  const {page,peer,errors}=await startFixture(t); const body='á'.repeat(32768)+'!';
  // Use Chromium's real clipboard/paste path, not updating the composer's value directly.
  await page.bringToFront(); await page.context().grantPermissions(['clipboard-read','clipboard-write']);
  await page.evaluate(s=>navigator.clipboard.writeText(s),body);
  const posts=[];page.on('request',r=>{if(r.method()==='POST' && /\/messages\/(file|text)$/.test(r.url()))posts.push(r.url());});
  const draft = page.locator('#text'); await draft.fill('before|after'); await draft.evaluate(el => el.setSelectionRange(6,7));
  await Promise.all([decideConfirmation(page, false), page.keyboard.press('Control+v')]);
  assert.equal(await draft.inputValue(), 'before'+body+'after'); assert.equal(await page.locator('.file-chip').count(),0); assert.deepEqual(posts,[]);
  await draft.fill('');
  await page.locator('#settings-button').click();await page.locator('#long-paste').selectOption('queue'); await page.locator('#enter-mode').selectOption({index:1}); await page.locator('#timeline-button').click();
  await page.locator('#text').focus();await page.keyboard.press('Control+v');await page.locator('#attachment-queue .file-name').filter({hasText:/\.txt$/i}).waitFor();assert.deepEqual(posts,[]);assert.equal(await peer.locator('article.message').count(),0);
  await page.locator('#send').click();const remote=peer.locator('.file-title');await remote.waitFor();const name=await remote.innerText();const dl=peer.waitForEvent('download');await row(peer,name).getByRole('button',{name:new RegExp(name.replace(/[.*+?^${}()|[\]\\]/g,'\\$&'))}).click();assert.equal(await readFile(await(await dl).path(),'utf8'),body);
  await page.locator('#text').fill('keyboard line');await page.locator('#text').press('Enter');assert.equal(await page.locator('#text').inputValue(),'keyboard line\n');assert.equal(posts.length,1);await page.locator('#text').press('Control+Enter');await row(peer,'keyboard line').waitFor();assert.equal(posts.length,2);assert.deepEqual(errors,[]);
});

async function checksum(file) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}

test('a maximum-size file arrives byte-for-byte; one extra byte cannot be sent', async t => {
  const {page, peer, errors} = await startFixture(t);
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-boundary-'));
  t.after(() => rm(dir, {recursive: true, force: true}));
  const {maxBytes: size, maxMiB} = globalThis.FerryFileLimit;
  const source = path.join(dir, 'boundary.bin');
  const file = await open(source, 'w');
  try {
    await file.truncate(size);
    await file.write(Buffer.from('Ferry')); // Check both ends of the stream.
    await file.write(Buffer.from([0x7e]), 0, 1, size - 1);
  } finally { await file.close(); }
  let uploads = 0;
  page.on('request', req => { if (req.method() === 'POST' && req.url().endsWith('/messages/file')) uploads++; });
  await page.locator('#file').setInputFiles(source);
  await page.locator('#send').click();
  await row(peer, 'boundary.bin').waitFor({timeout: 120000});
  const saving = peer.waitForEvent('download');
  await row(peer, 'boundary.bin').getByRole('button', {name: /boundary\.bin/}).click();
  const saved = await saving;
  assert.equal(await checksum(await saved.path()), await checksum(source));
  const oversized = await open(path.join(dir, 'too-big.bin'), 'w');
  try { await oversized.truncate(size + 1); } finally { await oversized.close(); }
  await page.locator('#file').setInputFiles(path.join(dir, 'too-big.bin'));
  await page.locator('#status').filter({hasText: `${maxMiB} MiB per file`}).waitFor();
  assert.equal(await page.locator('#send').isDisabled(), true);
  assert.equal(uploads, 1);
  assert.equal(await page.locator('article.message').count(), 1);
  assert.deepEqual(errors, []);
});

test('recall a selection once, preserve the rest on both clients', async t => {
  const {page, peer, errors} = await startFixture(t);
  await sendText(page, 'keep this');
  await sendText(peer, 'remove this text');
  await page.locator('#file').setInputFiles({name: 'remove-this-file.txt', mimeType: 'text/plain', buffer: Buffer.from('sample')});
  await page.locator('#send').click();
  await row(peer, 'remove-this-file.txt').waitFor();
  await page.bringToFront(); await row(page, 'remove this text').waitFor();
  await row(page, 'remove this text').locator('.message-body').click({button:'right'});
  await row(page, 'remove this text').getByRole('button',{name:'Copy'}).waitFor();
  assert.equal(await page.getByRole('checkbox').count(), 0);
  await page.keyboard.press('Escape');
  await clickChatAction(page, '#select-messages');
  for (const text of ['remove this text', 'remove-this-file.txt']) {
    await row(page, text).getByRole('checkbox').check();
  }
  await Promise.all([decideConfirmation(page, false), page.locator('#recall-selected').click()]);
  assert.equal(await page.locator('article.message').count(), 3);
  await Promise.all([decideConfirmation(page), page.locator('#recall-selected').click()]);
  for (const client of [page, peer]) {
    for (const text of ['remove this text', 'remove-this-file.txt']) {
      await row(client, text).waitFor({state: 'detached'});
    }
    assert.equal(await row(client, 'keep this').count(), 1);
  }
  await peer.reload();
  await row(peer, 'keep this').waitFor();
  assert.equal(await peer.locator('article.message').count(), 1);
  assert.deepEqual(errors, []);
});
