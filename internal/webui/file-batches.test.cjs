// Real timeline, renderer, controls and layout; small controlled file responses.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const path = require('node:path');
const {clickChatAction} = require('./test-actions.cjs');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const id = n => n.toString(16).padStart(32, '0');
const batch = id(12345), limit = 8 * 1024 * 1024;
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');
const file = (n, name = `Photo ${n}.png`, size = png.length, group = batch) => ({
  id: id(n), sequence: n, kind: 'file', batch_id: group, is_current_device: true, sender_name: 'Peer', sender_kind: 'mac',
  created_at: `2026-11-01T12:${String(n).padStart(2, '0')}:00Z`,
  file: {name, size, media_type: name.endsWith('.png') ? 'image/png' : 'text/plain', download_url: `/api/v1/files/${id(n)}`},
});
const row = (page, n) => page.locator(`article.message[data-message-id="${id(n)}"]`);

async function fixture(t, messages, images = 'auto') {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage({viewport: {width: 1280, height: 840}});
  page.setDefaultTimeout(5000);
  const errors = [], external = [], media = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.route('**/*', route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin !== 'http://localhost') { external.push(url.href); return route.abort(); }
    const json = body => route.fulfill({json: body});
    if (p === '/api/v1/access') return json({password_required: false});
    if (p === '/api/v1/access/join') return json({token: 'fixture', device: {id: 'me', name: 'Local'}});
    if (req.method() === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
    if (p === '/api/v1/messages') return json({messages: messages.filter(m => m.sequence > Number(url.searchParams.get('after'))), next_cursor: messages.at(-1).sequence});
    if (p.startsWith('/api/v1/files/')) {
      media.push(`${req.method()} ${p}`);
      return route.fulfill({body: messages.find(m => m.file.download_url === p).file.name === 'Broken.png' ? Buffer.from('not an image') : png, contentType: 'image/png'});
    }
    return route.fulfill({path: path.join(__dirname, 'assets', p === '/' ? 'index.html' : p)});
  });
  await page.addInitScript(images => {
    localStorage.setItem('ferry.web.v1.images', JSON.stringify(images));
    // Deterministic arrival, using the actual poll listener and message API.
    const interval = window.setInterval;
    window.setInterval = (fn, ms, ...args) => {
      if (ms !== 1500) return interval(fn, ms, ...args);
      window.addEventListener('batch-test-poll', fn); return 0;
    };
  }, images);
  await page.goto('http://localhost');
  await row(page, messages.at(-1).sequence).waitFor({state: 'attached'});
  t.after(() => { assert.deepEqual(errors, []); assert.deepEqual(external, []); });
  async function add(...next) {
    messages.push(...next);
    await page.evaluate(() => window.dispatchEvent(new Event('batch-test-poll')));
    await row(page, next.at(-1).sequence).waitFor({state: 'attached'});
  }
  return {page, media, add};
}

// Measure rows/columns from what was painted, not from a class or grid rule.
const tiles = group => group.locator('.message-image').evaluateAll(figures => figures.map(f => {
  const {x,y,width,height} = f.getBoundingClientRect(); return {x,y,width,height};
}));

test('a growing explicit send has one open mosaic, a working image viewer/save, and independent documents', async t => {
  const {page, media, add} = await fixture(t, [file(1, 'Notes.txt'), file(2)]);
  const group = page.locator('details.file-batch'), header = group.locator('summary');
  const figure = row(page,2).locator('figure:not(.is-loading) img'); await figure.waitFor();
  const width = (await group.locator('.batch-photos').boundingBox()).width;
  const [one] = await tiles(group); assert.equal(one.width, width);
  assert.equal(await header.getAttribute('aria-expanded'), 'true');
  assert.equal(await group.locator('time:visible').count(), 1);
  assert.equal(await header.locator('time').getAttribute('datetime'), file(1).created_at);
  assert.equal(await group.locator('.message-source-icon:visible').count(), 1);
  assert.equal(await header.locator('.message-source-icon').getAttribute('title'), 'Peer');

  await figure.press('Enter');
  const viewer = page.getByRole('dialog', {name: 'Photo 2.png'}); await viewer.waitFor();
  await viewer.locator('.gallery-image').waitFor();
  assert.equal(await viewer.locator('.gallery-image').getAttribute('src'), await figure.getAttribute('src'));
  const savingImage = page.waitForEvent('download'); await viewer.getByRole('link', {name: 'Save'}).click();
  const imageDownload = await savingImage;
  assert.equal(imageDownload.suggestedFilename(), 'Photo 2.png'); assert.deepEqual(await readFile(await imageDownload.path()), png);
  await page.keyboard.press('Escape'); assert.ok(await figure.evaluate(img => img === document.activeElement));
  await row(page,1).getByRole('button', {name: /Notes\.txt/}).waitFor(); // Document bytes are checked against the live server in web-chat.test.cjs.

  // New arrivals keep the user's collapse choice. No proximity/label/name
  // heuristic may absorb legacy items, malformed keys, or another valid send.
  await header.press('Space'); await group.locator('summary[aria-expanded="false"]').waitFor();
  await add(file(3, 'Notes.txt', 14, ''), file(4), file(5, 'Notes.txt', 14, 'invalid'), file(6, 'Notes.txt', 14, id(98)));
  assert.equal(await group.locator('article').count(), 3);
  assert.equal(await header.getAttribute('aria-expanded'), 'false');
  assert.equal(media.includes(`GET /api/v1/files/${id(4)}`), false);
  await header.press('Enter'); await row(page,4).locator('figure:not(.is-loading) img').waitFor();
  const [a,b] = await tiles(group); assert.equal(a.y, b.y); assert.ok(b.x >= a.x + a.width && a.width < one.width);
  await add(file(7));
  const [hero,left,right] = await tiles(group);
  assert.equal(hero.width, one.width); assert.ok(left.y >= hero.y + hero.height); assert.equal(left.y, right.y);
  await add(file(8), file(9), file(10), file(11), file(12, 'Over-limit.png', limit + 1), file(13, 'Broken.png'),
    file(14, 'Notes.txt', 14, id(98)), file(15, 'Notes.txt', 14, 'invalid'), file(16, 'Notes.txt', 14, ''));
  await row(page,13).scrollIntoViewIfNeeded();
  await row(page,13).locator('.file-card').waitFor(); // Decode failure drops back into the document list.
  assert.equal(media.includes(`GET /api/v1/files/${id(12)}`), false);
  const mixed = group.filter({has: row(page,1)});
  assert.deepEqual(await mixed.locator('.file-title').allTextContents(), ['Notes.txt','Over-limit.png','Broken.png']);
  assert.equal(await group.count(), 2);
  assert.deepEqual(await page.locator('#messages > article').evaluateAll(els => els.map(e => e.dataset.sequence)), ['3','5','15','16']);
  const wide = await tiles(mixed); assert.equal(wide.length, 7);
  assert.equal(wide[0].y, wide[2].y); assert.ok(wide[3].y > wide[0].y);
  await page.setViewportSize({width: 320, height: 660});
  const narrow = await tiles(mixed); assert.equal(narrow[0].y, narrow[1].y); assert.ok(narrow[2].y > narrow[0].y);
  // The sender photo sits in the gutter outside the group on purpose; it must still fit the screen.
  assert.equal(await mixed.evaluate(el => {
    const mark = el.querySelector('.sender-mark'), right = mark?.getBoundingClientRect().right ?? 0;
    if (mark) mark.hidden = true;
    const fits = el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth && right <= innerWidth;
    if (mark) mark.hidden = false;
    return fits;
  }), true);
});

test('the open menu outlines only its original photo tile, without moving the mosaic', async t => {
  const {page} = await fixture(t, [file(1), file(2)]);
  const group = page.locator('#messages details.file-batch');
  await group.locator('figure:not(.is-loading)').nth(1).waitFor();
  const before = await tiles(group);
  for (const [theme, n, color] of [['light', 2, 'rgb(10, 10, 10)'], ['dark', 1, 'rgb(243, 243, 243)']]) {
    await page.emulateMedia({colorScheme:theme});
    await page.locator(`html[data-theme="${theme}"]`).waitFor();
    const img = row(page,n).locator('img');
    if (n === 2) await img.click({button:'right'}); else await img.press('Shift+F10');
    await row(page,n).getByRole('button', {name:'Save file'}).waitFor();
    const rings = await group.evaluate(group => [group, ...group.querySelectorAll('summary, article, .message-body')].flatMap(el => {
      const style = getComputedStyle(el);
      return style.outlineStyle === 'none' ? [] : [[el.className, el.closest('article')?.dataset.messageId, style.outlineColor, style.outlineWidth]];
    }));
    assert.deepEqual(rings, [['message-body has-image', id(n), color, '3px']]);
    assert.deepEqual(await tiles(group), before);
    await page.keyboard.press('Escape');
    assert.equal(await group.locator('.context-target').count(), 0);
  }
});

for (const outgoing of [false, true]) test(`group checkbox ${outgoing ? 'follows' : 'precedes'} sender metadata without moving members`, async t => {
  const {page, media} = await fixture(t, [file(1), file(2, 'Notes.txt'), file(3), file(4, 'Over-limit.png', limit + 1), file(5)].map(m => ({...m, is_current_device: outgoing})), 'tap');
  const group = page.locator('details.file-batch');
  assert.equal(await group.locator('.preview-image').count(), 3);
  assert.deepEqual(media, []);
  const optedIn = [1,3];
  for (const n of optedIn) {
    await row(page,n).getByRole('button', {name: 'Preview image'}).click();
    await row(page,n).locator('figure:not(.is-loading) img').waitFor();
  }
  assert.equal(await group.locator('.batch-photos > article').count(), 2);
  assert.equal(await group.getByRole('checkbox').count(), 0);
  await page.setViewportSize({width: 320, height: 844});
  // Document coordinates distinguish layout movement from normal viewport scrolling.
  const geometry = () => group.evaluate(el => [el,...el.querySelectorAll('summary, summary time, article, figure, .file-title')].map(item => {
    const r = item.getBoundingClientRect(); return [r.x + scrollX, r.y + scrollY, r.width, r.height];
  }));
  const before = await geometry();
  await clickChatAction(page, '#select-messages');
  assert.deepEqual(await geometry(), before);
  assert.equal(await group.getByRole('checkbox').count(), 6);
  const all = group.getByRole('checkbox', {name: 'Select all 5 files in this group'});
  const time = await group.locator('summary time').boundingBox();
  const icon = await group.locator('summary .message-source-icon').boundingBox();
  const headerBox = await all.boundingBox();
  assert.ok(outgoing ? headerBox.x >= time.x + time.width : headerBox.x + headerBox.width <= icon.x);
  for (const n of [1,2,3,4,5]) {
    const choice = row(page,n).getByRole('checkbox');
    assert.equal(await choice.evaluate(input => input instanceof HTMLInputElement && input.type === 'checkbox'), true);
    const box = await choice.boundingBox();
    const member = await row(page,n).boundingBox();
    assert.ok(box.x >= member.x && box.x + box.width <= member.x + member.width, `Member ${n}: checkbox outside its tile`);
    await choice.check(); assert.ok(await choice.isChecked());
    assert.equal(await all.evaluate(el => el.indeterminate), n !== 5);
  }
  assert.equal(await page.locator('#selection-count').innerText(), '5 selected');
  assert.ok(await all.isChecked());
  await group.locator('summary strong').click();
  await group.locator('summary[aria-expanded="false"]').waitFor();
  assert.equal(await group.getByRole('checkbox').count(), 1);
  await all.press('Space');
  assert.equal(await page.locator('#selection-count').innerText(), '0 selected');
  await all.check();
  assert.equal(await page.locator('#selection-count').innerText(), '5 selected');
  assert.equal(await group.locator('summary').getAttribute('aria-expanded'), 'false');
  await group.locator('summary strong').click();
  await page.locator('#cancel-selection').click();
  assert.equal(await group.getByRole('checkbox').count(), 0);
  assert.deepEqual(await geometry(), before);
  assert.deepEqual(media, optedIn.map(n => `GET /api/v1/files/${id(n)}`));
});

test('audio players reach the right edge of their row, in a group and alone, at every width', async t => {
  const names = {4: 'Harbor recording at the north pier, take two.mp3', 5: 'Memo.mp3'};
  const audio = (n, group = batch) => {
    const m = file(n, names[n] ?? `Track ${n}.mp3`, 2048, group);
    return {...m, file: {...m.file, media_type: 'audio/mpeg'}};
  };
  const {page, media} = await fixture(t, [audio(1), audio(2), audio(3), audio(4, ''), audio(5, '')]);
  const group = page.locator('#messages details.file-batch');
  await group.locator('.audio-player').nth(2).waitFor();
  // A group member's content box is its article; a single message's is its bubble.
  const rows = () => page.locator('#messages article.message:has(.audio-player)').evaluateAll(articles => articles.map(article => {
    const inGroup = !!article.closest('.file-batch'), item = inGroup ? article : article.querySelector('.message-body');
    const style = getComputedStyle(item), box = item.getBoundingClientRect();
    const right = box.right - parseFloat(style.borderRightWidth) - parseFloat(style.paddingRight);
    const player = article.querySelector('.audio-player').getBoundingClientRect(), bar = article.querySelector('audio').getBoundingClientRect();
    const card = article.querySelector('.file-card').getBoundingClientRect(), toggle = article.querySelector('.audio-toggle').getBoundingClientRect();
    return {inGroup, player: right - player.right, bar: right - bar.right, card: right - card.right, width: player.width,
      toggle: toggle.left - bar.left, overflow: player.left < box.left - 1 || document.documentElement.scrollWidth > innerWidth};
  }));
  for (const width of [320, 390, 490, 1280]) {
    await page.setViewportSize({width, height: 844});
    const measured = await rows();
    assert.deepEqual(measured.map(r => r.inGroup), [true, true, true, false, false]);
    for (const r of measured) {
      assert.ok(Math.abs(r.player) <= 1 && Math.abs(r.bar) <= 1, `${width}px: player stops ${r.player}px short of its row`);
      if (r.inGroup) assert.ok(Math.abs(r.card) <= 1, `${width}px: the file card and the player end together`);
      // Alone, a short name must not shrink the bubble below the native bar's 300px where there is room.
      else if (width >= 490) assert.ok(r.width >= 299, `${width}px: a single player is ${r.width}px wide`);
      assert.ok(Math.abs(r.toggle) <= 0.5 && !r.overflow, `${width}px: Play sits on the bar's left and nothing overflows`);
    }
    if (process.env.FERRY_SCREENSHOTS && width !== 320) {
      await page.emulateMedia({colorScheme: 'dark'});
      await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, `audio-group-${width}.png`), fullPage: true});
    }
  }
  assert.deepEqual(media, [], 'Laying out players reads no audio bytes');
});
