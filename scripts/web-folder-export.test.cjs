// Run: go build -o ./ferry-test ./cmd/ferry && FERRY_BIN=./ferry-test node --test scripts/web-chat.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser. No live Ferry data is used.
const { test } = require('node:test');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const {clickMessageAction, openMessageActions, clickChatAction, openChatView, openView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {startFixture, sendText, readZIPMembers} = require('./web-test-fixture.cjs');
const { readFile } = require('node:fs/promises');
const path = require('node:path');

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
