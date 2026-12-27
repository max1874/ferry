// Run: go build -o /tmp/ferry-test ./cmd/ferry && FERRY_BIN=/tmp/ferry-test node --test --test-concurrency=1 scripts/web-drop-queue.test.cjs
// Requires an installed Playwright-compatible Chromium driver and its browser
// (FERRY_BROWSER_DRIVER and FERRY_CHROMIUM override them). No live Ferry data is used.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { mkdtemp, readFile, rm } = require('node:fs/promises');
const { createServer } = require('node:net');
const { tmpdir } = require('node:os');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const { clickMessageAction } = require('../internal/webui/test-actions.cjs');

async function startFixture(t) {
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-web-test-'));
  let browser, server, stopped;
  t.after(async () => {
    try { await browser?.close(); } finally {
      try { if (server?.pid) { server.kill(); await stopped; } }
      finally { await rm(dir, { recursive: true, force: true }); }
    }
  });
  const probe = createServer();
  await new Promise(resolve => probe.listen(0, '127.0.0.1', resolve));
  const address = `127.0.0.1:${probe.address().port}`;
  await new Promise(resolve => probe.close(resolve));
  const url = `http://${address}`;
  server = spawn(path.resolve(process.env.FERRY_BIN || './ferry-test'), ['-listen', address, '-data-dir', dir], {stdio: 'inherit'});
  await once(server, 'spawn');
  stopped = once(server, 'exit');
  for (let attempt = 0; ; attempt++) {
    if (server.exitCode !== null) throw new Error('Test server exited');
    try { if ((await fetch(`${url}/api/v1/access`)).ok) break; } catch { /* starting */ }
    if (attempt > 100) throw new Error('Test server did not start');
    await delay(50);
  }
  browser = await chromium.launch({headless: true, executablePath: process.env.FERRY_CHROMIUM});
  const errors = [];
  async function join() {
    const context = await browser.newContext({viewport: {width: 1280, height: 840}, acceptDownloads: true});
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(url);
    await page.locator('#composer').waitFor();
    return page;
  }
  return { page: await join(), peer: await join(), errors };
}

// A synthetic drag carries real File objects, as a drop from the desktop does.
// Returns whether the page handled the drop (and so kept the browser from opening the file).
async function dropFiles(page, files, target = '#conversation') {
  return page.locator(target).evaluate((element, items) => {
    const dataTransfer = new DataTransfer();
    for (const {name, text, size} of items) {
      dataTransfer.items.add(new File([size === undefined ? text ?? name : new ArrayBuffer(size)], name, {type: 'text/plain'}));
    }
    let handled = false;
    for (const type of ['dragenter', 'dragover', 'drop']) {
      const event = new DragEvent(type, {bubbles: true, cancelable: true, dataTransfer});
      element.dispatchEvent(event);
      if (type === 'drop') handled = event.defaultPrevented;
    }
    return handled;
  }, files);
}

const text = (name, contents = name) => ({name, mimeType: 'text/plain', buffer: Buffer.from(contents)});
const row = (page, value) => page.locator('article.message').filter({hasText: value});
const queued = page => page.locator('#attachment-queue .file-name');

async function assertEditorLayout(page) {
  const m = await page.locator('.message-editor').evaluate(form => {
    const box = element => element.getBoundingClientRect();
    const visible = element => box(element).width > 0 && box(element).height > 0 && getComputedStyle(element).visibility !== 'hidden';
    const input = form.querySelector('textarea');
    const buttons = Array.from(form.querySelectorAll('button')).filter(visible);
    const actions = buttons[0].parentElement;
    let previous = actions.previousElementSibling;
    while (previous && !visible(previous)) previous = previous.previousElementSibling;
    const font = element => { const s = getComputedStyle(element); return [s.fontFamily, s.fontSize, s.lineHeight]; };
    const composer = document.querySelector('#text'), frame = box(form), width = document.documentElement.clientWidth;
    return {
      width, theme: document.documentElement.dataset.theme, gap: box(actions).top - box(previous).bottom,
      font: font(input), composerFont: font(composer), messageFont: font(form.closest('article')?.querySelector('.message-text') || composer),
      bounded: document.documentElement.scrollWidth <= width + 1 && frame.left >= -1 && frame.right <= width + 1 &&
        [input, ...buttons].every(element => box(element).left >= frame.left && box(element).right <= frame.right + 1),
      buttons: buttons.map(button => {
        const s = getComputedStyle(button), b = box(button);
        return {label: button.textContent, disabled: button.disabled, opacity: Number(s.opacity), radius: parseFloat(s.borderTopLeftRadius), height: b.height, width: b.width};
      }),
    };
  });
  const context = `${m.theme} at ${m.width}px`;
  assert.ok(m.gap >= 7.9, `${context}: controls need 8px of space after the preceding content; got ${m.gap}px`);
  assert.ok(m.bounded, `${context}: editor fields and controls must fit without horizontal overflow`);
  assert.deepEqual(m.font, m.composerFont, `${context}: editing must retain the composer's text metrics`);
  assert.deepEqual(m.font, m.messageFont, `${context}: editing must retain the message's text metrics`);
  assert.ok(m.buttons.length >= 2, `${context}: the editor has visible actions`);
  for (const button of m.buttons) {
    assert.ok(button.radius >= Math.min(button.height, button.width) / 2 - .1, `${context}: ${button.label} needs a pill-shaped outline`);
    if (button.disabled) assert.ok(button.opacity < m.buttons.find(other => !other.disabled).opacity, `${context}: ${button.label} must visibly dim when disabled`);
  }
}

test('a dropped file waits for Send and arrives with its bytes', async t => {
  const {page, peer, errors} = await startFixture(t);
  const file = {name: 'drop.txt', text: 'Ferry drag test\n'};
  assert.equal(await dropFiles(page, [file]), true);
  await queued(page).filter({hasText: file.name}).waitFor();
  assert.equal(await page.locator('#text').isEnabled(), true, 'Text can be added to it');
  await page.locator('#attachment-queue .remove-file').click();
  assert.equal(await queued(page).count(), 0);
  assert.equal(await page.locator('#send').isDisabled(), true);
  assert.equal(await page.locator('#text').isEnabled(), true);

  // Outside the chat a file drop is swallowed, never staged or opened by the browser.
  await page.locator('#device-button').click();
  assert.equal(await dropFiles(page, [file], '#devices-page'), true);
  await page.locator('#timeline-button').click();
  assert.equal(await queued(page).count(), 0);

  await dropFiles(page, [file]);
  await delay(500);
  assert.equal(await peer.locator('article.message').count(), 0, 'nothing is sent before Send');
  await page.locator('#send').click();
  await row(peer, file.name).waitFor();
  const download = peer.waitForEvent('download');
  await row(peer, file.name).getByRole('button', {name: /drop\.txt/}).click();
  const saved = await download;
  assert.equal(saved.suggestedFilename(), file.name);
  assert.equal(await readFile(await saved.path(), 'utf8'), file.text);
  assert.equal(await queued(page).count(), 0);

  // Only a file Send locks the composer: after Enter on text, the field keeps focus for the next message.
  await page.locator('#text').click();
  await page.keyboard.type('next note');
  await page.keyboard.press('Enter');
  await row(peer, 'next note').waitFor();
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'text');
  assert.deepEqual(errors, []);
});

test('picks and drops queue in order; a failed upload stays queued with the rest for retry', async t => {
  const {page, peer, errors} = await startFixture(t);
  const attempts = [];
  let release;
  const firstBlocked = new Promise(resolve => { release = resolve; });
  await page.route('**/api/v1/messages/file', async route => {
    const request = route.request();
    const form = await new Response(request.postDataBuffer(), {headers: {'content-type': request.headers()['content-type']}}).formData();
    attempts.push(await form.get('file').text());
    if (attempts.length === 1) await firstBlocked;
    if (attempts.length === 2) return route.fulfill({status: 503, json: {error: {code: 'unavailable', message: 'Disk busy'}}});
    return route.continue();
  });

  await page.locator('#settings-button').click();
  await page.locator('#file-limit-current').filter({hasText: '512 MB'}).waitFor();
  await page.locator('#file-limit-value').fill('1');
  await page.locator('#file-limit-unit').selectOption('KB');
  await page.locator('#file-limit-save').click();
  await page.locator('#file-limit-status').filter({hasText: 'Saved.'}).waitFor();
  await page.locator('#timeline-button').click();
  // Dropped and picked files join the text draft and leave it as it is.
  await page.locator('#text').fill('text for the files');
  await dropFiles(page, [{name: 'no.txt'}]);
  assert.deepEqual(await queued(page).allTextContents(), ['no.txt']);
  await page.getByRole('button', {name: 'Remove no.txt'}).click();
  await page.locator('#file').setInputFiles([text('dup.txt', 'removed'), text('dup.txt', 'kept')]);
  await page.locator('#photo').setInputFiles([text('2.txt'), text('3.txt')]);
  assert.equal(await dropFiles(page, [{name: '4.txt'}, {name: '5.txt'}]), true);
  // The configured limit is inclusive; the boundary check uses small real files.
  await dropFiles(page, [{name: 'limit.bin', size: 1024}, {name: 'over.bin', size: 1025}]);
  assert.match(await page.locator('#status').innerText(), /“over\.bin” is too large\. The limit on this server is 1 KB per file\./);
  assert.deepEqual(await queued(page).allTextContents(), ['dup.txt', 'dup.txt', '2.txt', '3.txt', '4.txt', '5.txt', 'limit.bin']);
  await page.getByRole('button', {name: 'Remove limit.bin'}).click();
  await page.getByRole('button', {name: 'Remove dup.txt'}).first().click();
  assert.equal(await page.locator('#text').inputValue(), 'text for the files');
  assert.deepEqual(attempts, [], 'nothing is uploaded before Send');

  const started = page.waitForRequest('**/api/v1/messages/file');
  await page.locator('#send').click();
  await started;
  await page.locator('#send-progress-label').filter({hasText: 'Sending 1 of 5: dup.txt'}).waitFor();
  assert.equal(await page.locator('#status').innerText(), '', 'Upload progress belongs to the tiles');
  assert.equal(await page.locator('#attachment-queue .remove-file').first().isDisabled(), true);
  assert.equal(await page.locator('#send').isDisabled(), true);
  // Nothing joins a Send in progress, and a second submit does not start another.
  await dropFiles(page, [{name: 'late.txt'}]);
  await page.locator('#composer').evaluate(form => form.requestSubmit());
  assert.equal(await queued(page).count(), 5);

  release();
  await page.locator('#status').filter({hasText: 'Sent 1 of 5; 4 still queued. Stopped on “2.txt”: Disk busy'}).waitFor();
  assert.equal(await page.locator('#status').evaluate(element => element.classList.contains('error')), true);
  // The confirmed file shows at once, without waiting for the next poll.
  await row(page, 'dup.txt').waitFor({timeout: 1000});
  assert.deepEqual(attempts, ['kept', '2.txt']);
  assert.deepEqual(await queued(page).allTextContents(), ['2.txt', '3.txt', '4.txt', '5.txt']);

  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Sent 4 files.'}).waitFor();
  assert.deepEqual(attempts, ['kept', '2.txt', '2.txt', '3.txt', '4.txt', '5.txt']);
  assert.equal(await queued(page).count(), 0);
  assert.equal(await page.locator('#text').inputValue(), '', 'The text went out after the last file');
  assert.equal(await page.locator('#text').isEnabled(), true);
  await row(peer, 'text for the files').waitFor();
  await row(peer, '5.txt').waitFor();
  assert.deepEqual(await peer.locator('.file-title').allTextContents(), ['dup.txt', '2.txt', '3.txt', '4.txt', '5.txt']);
  assert.deepEqual(errors, []);
});

test('losing the session clears the queue, and a late upload cannot change the next one', async t => {
  const {page, errors} = await startFixture(t);
  let release;
  const blocked = new Promise(resolve => { release = resolve; });
  let uploads = 0;
  await page.route('**/api/v1/messages/file', async route => {
    uploads++;
    await blocked;
    try { await route.continue(); } catch { /* the page already aborted it */ }
  });
  await dropFiles(page, [{name: 'old-first.txt'}, {name: 'old-second.txt'}]);
  const started = page.waitForRequest('**/api/v1/messages/file');
  await page.locator('#send').click();
  await started;
  await page.route('**/api/v1/messages?*', route => route.fulfill({status: 401, json: {error: {code: 'unauthorized', message: 'revoked'}}}), {times: 1});
  await page.getByText('This device is no longer connected.').waitFor();
  assert.equal(await page.locator('#attachment-queue .file-chip').count(), 0);
  await page.getByRole('button', {name: 'Enter Ferry'}).click();
  await page.locator('#composer').waitFor();
  await dropFiles(page, [{name: 'new-draft.txt'}]);
  release();
  await delay(500);
  assert.deepEqual(await queued(page).allTextContents(), ['new-draft.txt']);
  assert.equal(await page.locator('#send').isEnabled(), true);
  assert.equal(uploads, 1);
  assert.deepEqual(errors, []);
});


test('long Paste asks or queues a .txt without sending and preserves Keep as text insertion', async t => {
  const {page, peer, errors} = await startFixture(t);
  const long = 'Ferry Ω\r\n'.repeat(10000);
  let uploads = 0;
  page.on('request', request => { if (request.method() === 'POST' && request.url().endsWith('/api/v1/messages/file')) uploads++; });
  async function paste(value) {
    await page.locator('#text').evaluate((input, text) => {
      const clipboardData = new DataTransfer(); clipboardData.setData('text/plain', text);
      input.dispatchEvent(new ClipboardEvent('paste', {clipboardData, bubbles: true, cancelable: true}));
    }, value);
  }
  const nativeTextPaste = await page.locator('#text').evaluate(input => {
    const clipboardData = new DataTransfer(); clipboardData.setData('text/plain', 'short text');
    const event = new ClipboardEvent('paste', {clipboardData, bubbles: true, cancelable: true});
    input.dispatchEvent(event);
    return !event.defaultPrevented;
  });
  assert.equal(nativeTextPaste, true, 'Short text keeps the browser Paste path');
  await page.locator('#text').evaluate(input => {
    const bytes = Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1sAAAAASUVORK5CYII='), ch => ch.charCodeAt(0));
    const clipboardData = new DataTransfer();
    clipboardData.items.add(new File([bytes], 'paste-image.png', {type: 'image/png'}));
    input.dispatchEvent(new ClipboardEvent('paste', {clipboardData, bubbles: true, cancelable: true}));
  });
  await queued(page).filter({hasText: 'paste-image.png'}).waitFor();
  assert.equal(uploads, 0, 'Pasted images also wait for Send');
  await page.locator('#attachment-queue .remove-file').click();
  await page.locator('#text').fill('prefixsuffix');
  await page.locator('#text').evaluate(input => input.setSelectionRange(6, 6));
  await paste(long);
  await page.locator('#app-confirm-dialog').waitFor();
  await page.locator('#app-confirm-cancel').click();
  await page.waitForFunction(() => document.querySelector('#text').value.length > 65536);
  assert.equal(await page.locator('#text').inputValue(), 'prefix' + long.replace(/\r\n?/g, '\n') + 'suffix');
  assert.equal(await queued(page).count(), 0);
  assert.equal(uploads, 0);

  await page.locator('#text').fill('Keep the existing draft');
  await paste(long);
  await page.locator('#app-confirm-dialog').waitFor();
  await page.locator('#app-confirm-accept').click();
  await queued(page).waitFor();
  const filename = await queued(page).innerText();
  assert.match(filename, /^Pasted-.*\.txt$/);
  assert.equal(await page.locator('#text').inputValue(), 'Keep the existing draft');
  assert.equal(uploads, 0);
  await page.locator('#send').click();
  await row(peer, filename).waitFor();
  const downloading = peer.waitForEvent('download');
  await row(peer, filename).getByRole('button', {name: new RegExp(filename.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))}).click();
  const saved = await downloading;
  assert.equal(await readFile(await saved.path(), 'utf8'), long);
  assert.equal(uploads, 1);
  await row(peer, 'Keep the existing draft').waitFor();
  assert.equal(await page.locator('#text').inputValue(), '');

  await page.locator('#settings-button').click();
  await page.locator('#long-paste').selectOption('queue');
  await page.locator('#timeline-button').click();
  await paste(long);
  await queued(page).waitFor();
  assert.ok(!await page.locator('#app-confirm-dialog').isVisible());
  assert.equal(uploads, 1, 'Direct queueing is still not sending');
  assert.deepEqual(errors, []);
});

test('editing another device text preserves drafts and requires explicit conflict review', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.locator('#text').fill('Original shared text');
  await page.locator('#send').click();
  await row(peer, 'Original shared text').waitFor();
  const id = await row(page, 'Original shared text').getAttribute('data-message-id');
  const here = page.locator(`[data-message-id="${id}"]`);
  const there = peer.locator(`[data-message-id="${id}"]`);
  let writes = 0;
  page.on('request', request => { if (request.method() === 'PUT' && request.url().endsWith(`/messages/${id}/text`)) writes++; });

  await clickMessageAction(here, 'Edit');
  for (const width of [1280, 320]) for (const theme of ['light', 'dark']) {
    await page.setViewportSize({width, height: 840});
    await page.emulateMedia({colorScheme: theme});
    await page.waitForFunction(theme => document.documentElement.dataset.theme === theme, theme);
    assert.equal(await here.locator('.message-editor > .edit-status').isVisible(), false);
    await assertEditorLayout(page);
  }
  await page.setViewportSize({width: 1280, height: 840});
  await page.emulateMedia({colorScheme: 'light'});
  await here.getByRole('textbox', {name: 'Edited text'}).fill('Cancelled draft');
  await here.getByRole('button', {name: 'Cancel', exact: true}).click();
  assert.equal(writes, 0);
  assert.equal(await here.locator('.message-text').innerText(), 'Original shared text');

  // Hold only this reader's edit feed so its Save reaches a real stale-version
  // conflict. Returning an empty page models a client that has not caught up.
  await page.route('**/api/v1/messages?*', route => {
    const query = new URL(route.request().url()).searchParams;
    return route.fulfill({json: {messages: [], retracted_ids: [], edited_messages: [], favorite_changes: [],
      next_cursor: Number(query.get('after')), next_retraction_cursor: Number(query.get('after_retraction')),
      next_edit_cursor: Number(query.get('after_edit')), next_favorite_cursor: Number(query.get('after_favorite'))}});
  });
  await clickMessageAction(here, 'Edit');
  await here.getByRole('textbox', {name: 'Edited text'}).fill('My retained edit');
  await clickMessageAction(there, 'Edit');
  await there.getByRole('textbox', {name: 'Edited text'}).fill('Peer saved first');
  await there.getByRole('button', {name: 'Save', exact: true}).click();
  await there.locator('.message-text').filter({hasText: 'Peer saved first'}).waitFor();
  const conflict = page.waitForResponse(response => response.request().method() === 'PUT' && response.status() === 409);
  await here.getByRole('button', {name: 'Save', exact: true}).click();
  await conflict;
  await here.locator('.message-editor > .edit-status').filter({hasText: 'Waiting for the latest version'}).waitFor();
  assert.equal(writes, 1);
  assert.equal(await here.getByRole('textbox', {name: 'Edited text'}).inputValue(), 'My retained edit');
  assert.equal(await here.getByRole('button', {name: 'Save', exact: true}).isDisabled(), true);
  await page.unroute('**/api/v1/messages?*');
  await here.locator('.edit-latest').filter({hasText: 'Peer saved first'}).waitFor();
  await assertEditorLayout(page);
  await here.getByRole('button', {name: 'Use this version'}).click();
  assert.equal(writes, 1, 'Review must not publish the draft');
  assert.equal(await here.getByRole('textbox', {name: 'Edited text'}).inputValue(), 'My retained edit');
  await here.getByRole('button', {name: 'Save', exact: true}).click();
  await there.locator('.message-text').filter({hasText: 'My retained edit'}).waitFor();
  assert.equal(writes, 2);
  assert.equal(await here.locator('.message-editor').count(), 0);
  assert.equal(await here.locator('.edited-by').isVisible(), true);
  assert.deepEqual(errors, []);
});

test('a late edit reply cannot replace a newer edit and deletion preserves the unsent drafts', async t => {
  const {page, peer, errors} = await startFixture(t);
  await page.locator('#text').fill('Text to revise');
  await page.locator('#send').click();
  await row(peer, 'Text to revise').waitFor();
  const id = await row(page, 'Text to revise').getAttribute('data-message-id');
  const here = page.locator(`[data-message-id="${id}"]`);
  const there = peer.locator(`[data-message-id="${id}"]`);
  let release;
  const held = new Promise(resolve => { release = resolve; });
  t.after(() => release());
  await page.route(`**/api/v1/messages/${id}/text`, async route => {
    const response = await route.fetch(); // The save commits; only its receipt is delayed.
    await held;
    try { await route.fulfill({response}); } catch { /* teardown can abort it */ }
  });
  await page.locator('#text').fill('Independent unsent composer draft');
  await clickMessageAction(here, 'Edit');
  await here.getByRole('textbox', {name: 'Edited text'}).fill('First saved edit');
  await here.getByRole('button', {name: 'Save', exact: true}).click();
  await there.locator('.message-text').filter({hasText: 'First saved edit'}).waitFor();
  await clickMessageAction(there, 'Edit');
  await there.getByRole('textbox', {name: 'Edited text'}).fill('Newer peer edit');
  await there.getByRole('button', {name: 'Save', exact: true}).click();
  await here.locator('.message-text').filter({hasText: 'Newer peer edit'}).waitFor();
  release();
  await here.locator('.edit-latest').filter({hasText: 'Newer peer edit'}).waitFor();
  assert.equal(await here.getByRole('textbox', {name: 'Edited text'}).inputValue(), 'First saved edit');
  assert.equal(await here.locator('.message-text').innerText(), 'Newer peer edit');

  await clickMessageAction(there, 'Delete');
  await peer.locator('#app-confirm-accept').click();
  await here.waitFor({state: 'detached'});
  const recovery = page.locator('.edit-recovery');
  await recovery.waitFor();
  assert.equal(await recovery.getByRole('textbox', {name: 'Edited text'}).inputValue(), 'First saved edit');
  assert.equal(await recovery.getByRole('button', {name: 'Save', exact: true}).isVisible(), false);
  assert.equal(await recovery.getByRole('button', {name: 'Copy draft'}).isVisible(), true);
  await assertEditorLayout(page);
  assert.equal(await page.locator('#text').inputValue(), 'Independent unsent composer draft');
  assert.equal(await queued(page).count(), 0);
  await recovery.getByRole('button', {name: 'Close', exact: true}).click();
  assert.deepEqual(errors, []);
});
