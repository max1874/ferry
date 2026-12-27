// The packaged UI must leave a useful writing area; no replacement renderer.
// FERRY_SCREENSHOTS also saves matched Light/Dark states.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

async function geometry(page) {
  await page.evaluate(async () => {
    await document.fonts.ready;
    for (let n = 0; n < 4; n++) await new Promise(requestAnimationFrame);
  });
  return page.evaluate(() => {
    const text = document.querySelector('#text'), style = getComputedStyle(text);
    const rect = element => element.getBoundingClientRect().toJSON();
    const buttons = ['attach', 'expiry-button', 'voice-record', 'send']
      .map(id => document.getElementById(id)).filter(element => element.offsetWidth && getComputedStyle(element).visibility !== 'hidden')
      .map(element => ({id: element.id, ...rect(element)}));
    return {
      text: rect(text), row: rect(text.closest('.composer-row')), composer: rect(document.querySelector('#composer')),
      usableWidth: text.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight),
      fontSize: parseFloat(style.fontSize), buttons, viewport: innerWidth, placeholder: text.placeholder,
      send: {visible: getComputedStyle(document.querySelector('#send')).visibility !== 'hidden' && !!document.querySelector('#send').offsetWidth,
        disabled: document.querySelector('#send').disabled, width: document.querySelector('#send').getBoundingClientRect().width},
      sidebar: {expanded: document.querySelector('#sidebar-toggle').getAttribute('aria-expanded'),
        width: document.querySelector('#sidebar').getBoundingClientRect().width},
      layout: document.querySelector('#composer').className,
      overflow: document.documentElement.scrollWidth > innerWidth,
    };
  });
}

function assertInline(box) {
  const details = JSON.stringify(box);
  const before = box.buttons.filter(button => ['attach', 'expiry-button'].includes(button.id));
  const after = box.buttons.filter(button => ['voice-record', 'send'].includes(button.id));
  assert.ok(before.every(button => button.right <= box.text.left), `Leading tools must not cover the editor: ${details}`);
  assert.ok(after.every(button => button.left >= box.text.right), `Trailing tools must not cover the editor: ${details}`);
  assert.ok(box.buttons.every(button => Math.abs(button.bottom - box.text.bottom) <= 1), `Tools and editor share a row: ${details}`);
  assert.ok(box.usableWidth >= Math.max(200, 12 * box.fontSize), `Inline writing area is only ${box.usableWidth}px: ${details}`);
  assert.equal(box.overflow, false, details);
}

// One field holds "+", the text and its one action, which never cover each other.
function assertCompact(box, action = 'voice-record') {
  const details = JSON.stringify(box), [attach, end] = box.buttons;
  assert.match(box.layout, /\bis-compact\b/, details);
  assert.deepEqual(box.buttons.map(button => button.id), ['attach', action], details);
  assert.ok(attach.width >= 44 && attach.height >= 44 && end.width >= 44 && end.height >= 44 && box.text.height >= 44, details);
  assert.ok(attach.left >= box.row.left && attach.right <= box.text.left, details);
  assert.ok(Math.abs(end.right - box.row.right) <= 1 && box.text.right <= end.left + 1, `The action must not cover the text: ${details}`);
  assert.ok(box.buttons.every(button => Math.abs(button.bottom - box.text.bottom) <= 1), details);
  assert.equal(box.overflow, false, details);
}

async function screenshot(page, filename) {
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}

test('resizing between the wide bar and the narrow field keeps the focused draft, selection and IME editor', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 1280, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
    launchArgs: ['--no-sandbox'],
  });
  const input = page.locator('#text');
  const draft = 'Draft before resizing. This message should wrap inside the same field on a narrow screen.';
  await input.fill(draft);
  const wide = await geometry(page);
  assertInline(wide);
  await screenshot(page, 'composer-inline.png');

  await input.evaluate(element => {
    window.originalComposerInput = element;
    window.endedCompositions = 0;
    element.addEventListener('compositionend', () => window.endedCompositions++);
    element.setSelectionRange(7, 25);
    element.dispatchEvent(new CompositionEvent('compositionstart', {bubbles: true, data: '文'}));
  });
  for (const width of [390, 320, 240]) {
    await page.setViewportSize({width, height: 840});
    const narrow = await geometry(page);
    assertCompact(narrow, 'send');
    assert.ok(narrow.text.height > wide.text.height, 'Wrapping must resize the same editor without another keystroke');
    assert.ok(narrow.text.height <= 138.5, 'The field grows to five lines, then scrolls');
    assert.ok(narrow.composer.bottom <= 840 && narrow.composer.bottom >= 828, 'The composer stays at the bottom');
    assert.deepEqual(await input.evaluate(element => ({
      same: element === window.originalComposerInput, focused: document.activeElement === element,
      value: element.value, start: element.selectionStart, end: element.selectionEnd, ended: window.endedCompositions,
    })), {same: true, focused: true, value: draft, start: 7, end: 25, ended: 0});
  }
  await screenshot(page, 'composer-mobile.png');
  await page.setViewportSize({width: 320, height: 840});
  assertCompact(await geometry(page), 'send');
  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionend', {bubbles: true, data: '文'})));

  // The existing attachment actions and their icons remain available above the
  // whole composer, not clipped to the width of the new tools group.
  await page.locator('#attach').click();
  const menu = page.locator('#attachment-menu');
  await menu.waitFor();
  const menuBox = await menu.boundingBox(), composerBox = await page.locator('#composer').boundingBox();
  assert.ok(menuBox.x >= 0 && menuBox.x + menuBox.width <= 320 && menuBox.y + menuBox.height <= composerBox.y);
  for (const id of ['choose-expiry', 'choose-photos', 'choose-files']) {
    assert.equal(await menu.locator(`#${id} svg`).count(), 1);
    assert.ok(await menu.locator(`#${id}`).isVisible());
  }
  await page.keyboard.press('Escape');
  await menu.waitFor({state: 'hidden'});

  await page.setViewportSize({width: 1280, height: 840});
  const restored = await geometry(page);
  assertInline(restored);
  assert.ok(Math.abs(restored.text.height - wide.text.height) <= 1, 'Widening must shrink the editor without typing');
  assert.equal(await input.inputValue(), draft);
  await sendText(page, 'Composer layout regression check');
  assert.equal(await input.inputValue(), '');
  assert.deepEqual(errors, []);
});

test('the arrangement follows the composer width and the editor font size', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 700, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
    launchArgs: ['--no-sandbox'],
  });
  const writing = async () => { await page.locator('#text').focus(); return geometry(page); };
  assertCompact(await writing());
  await page.locator('#sidebar-toggle').click();
  assertInline(await writing());
  assert.equal(page.viewportSize().width, 700, 'Sidebar changes must be handled without a viewport resize');
  await page.locator('#sidebar-toggle').click();
  assertCompact(await writing());

  await page.setViewportSize({width: 900, height: 840});
  assertInline(await writing());
  const input = page.locator('#text');
  await input.fill('Larger text needs a comfortable writing area.');
  const standard = await writing();
  assertInline(standard);
  // Choose a larger font that exceeds the measured inline writing space,
  // regardless of sidebar state or the browser's native scrollbar width.
  const enlargedFontSize = Math.max(36, Math.ceil(standard.usableWidth / 12) + 1);
  await input.evaluate((element, fontSize) => {
    window.originalComposerInput = element;
    element.setSelectionRange(0, 6);
    // Model an accessibility text-size preference on the actual editor. Its
    // controls and container keep their real packaged dimensions.
    element.style.fontSize = `${fontSize}px`;
  }, enlargedFontSize);
  const enlarged = await writing();
  assert.equal(enlarged.fontSize, enlargedFontSize, JSON.stringify({standard, enlarged}));
  assertCompact(enlarged, 'send');
  assert.deepEqual(await input.evaluate(element => ({
    same: element === window.originalComposerInput, focused: document.activeElement === element,
    start: element.selectionStart, end: element.selectionEnd,
  })), {same: true, focused: true, start: 0, end: 6});
  await screenshot(page, 'composer-large-text.png');
  await input.evaluate(element => element.style.removeProperty('font-size'));
  assertInline(await writing());
  assert.deepEqual(errors, []);
});

test('a narrow composer sets the expiry from "+" and keeps the duration on it', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
  });
  const attach = page.locator('#attach'), value = page.locator('#expiry-value'), menu = page.locator('#expiry-menu');
  const pick = async name => {
    await attach.click();
    await page.locator('#choose-expiry').click();
    await menu.getByRole('menuitemradio', {name, exact: true}).click();
    await menu.waitFor({state: 'hidden'});
    assert.equal(await page.evaluate(() => document.activeElement.id), 'attach', 'Focus returns to "+"');
  };
  assert.equal(await page.getByRole('button', {name: 'Message expiry', exact: true}).count(), 0);
  await pick('1 hour');
  assertCompact(await geometry(page));
  assert.equal(await value.innerText(), '1h');
  assert.equal(await attach.getAttribute('aria-description'), 'Message expiry: 1 hour');
  const [plus, badge, field] = await Promise.all([attach, value, page.locator('#text')].map(element => element.boundingBox()));
  assert.ok(badge.x > plus.x && badge.x + badge.width <= field.x && badge.y + badge.height <= 840, 'The duration stands between "+" and the text');
  const sent = page.waitForRequest(request => request.method() === 'POST' && request.url().endsWith('/messages/text'));
  await sendText(page, 'An hour from the narrow composer');
  assert.equal((await sent).postDataJSON().expires_in, 3600);
  await page.waitForFunction(() => document.querySelector('#expiry-value').textContent === '');

  // A reply takes no files, but it can still expire.
  const source = page.locator('#messages article.message').filter({hasText: 'An hour from the narrow composer'});
  await source.focus();
  await source.press('Shift+F10');
  await source.locator('.message-actions').getByRole('button', {name: 'Reply', exact: true}).click();
  await page.locator('#reply-quote').waitFor();
  await attach.click();
  assert.ok(await page.locator('#choose-photos').isDisabled() && await page.locator('#choose-files').isDisabled());
  assert.equal(await page.evaluate(() => document.activeElement.id), 'choose-expiry');
  await page.keyboard.press('Escape');
  await page.locator('#reply-remove').click();

  // Without expiring messages "+" offers files only.
  await page.locator('#settings-button').click();
  await page.locator('#show-expiry').uncheck();
  await page.locator('#timeline-button').click();
  await attach.click();
  assert.ok(await page.locator('#choose-expiry').isHidden());
  assert.equal(await attach.getAttribute('aria-description'), '');
  assert.deepEqual(errors, []);
});

test('background taps and Escape dismiss focus without modifying the draft', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
  });
  const input = page.locator('#text'), background = page.locator('#conversation');
  await input.evaluate(element => { window.dismissedComposerEditor = element; });
  const writes = [];
  page.on('request', request => {
    if (request.method() === 'POST' && /\/(?:messages\/(?:text|file)|interactions)$/.test(new URL(request.url()).pathname)) writes.push(request.url());
  });
  const drafts = ['', ' \t\n\u00a0 ', ' \nKeep this draft\n '];
  for (const draft of drafts) {
    for (const dismiss of ['tap', 'click', 'Escape']) {
      await input.fill(draft);
      await input.evaluate(element => element.setSelectionRange(0, Math.min(3, element.value.length)));
      if (dismiss === 'tap') await background.tap({position: {x: 4, y: 100}});
      else if (dismiss === 'click') await background.click({position: {x: 4, y: 100}});
      else await input.press('Escape');
      const box = await geometry(page);
      const state = await input.evaluate(element => ({
        same: element === window.dismissedComposerEditor, focused: document.activeElement === element,
        value: element.value, start: element.selectionStart, end: element.selectionEnd,
      }));
      assert.deepEqual(state, {same: true, focused: false, value: draft, start: 0, end: Math.min(3, draft.length)},
        dismiss + ' must remove real focus without rewriting the draft or selection');
      assertCompact(box, draft.trim() ? 'send' : 'voice-record');
    }
  }
  await page.reload();
  await page.locator('#composer-controls:enabled').waitFor({state: 'attached'});
  assert.equal(await input.inputValue(), drafts.at(-1), 'Restoration keeps the raw nonblank draft');
  assert.equal(await input.evaluate(element => document.activeElement === element), false);
  assertCompact(await geometry(page), 'send');

  // A cancelled IME composition is not an instruction to close the editor.
  await input.fill(' ');
  await input.evaluate(element => element.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Escape', isComposing: true, bubbles: true, cancelable: true,
  })));
  assert.equal(await input.evaluate(element => document.activeElement === element), true);
  await input.evaluate(element => {
    element.dispatchEvent(new CompositionEvent('compositionstart', {bubbles: true}));
    element.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
  });
  assert.equal(await input.evaluate(element => document.activeElement === element), true,
    'An active composition also protects Escape when the key event omits IME metadata');
  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionend', {bubbles: true})));
  await input.press('Escape');
  assert.equal(await input.evaluate(element => document.activeElement === element), false);

  // The same dismissal at a wide width leaves the normal inline layout intact.
  await page.setViewportSize({width: 1280, height: 840});
  await input.focus();
  await input.press('Escape');
  const wide = await geometry(page);
  assertInline(wide);
  assert.equal(wide.placeholder, 'Send to other devices');
  assert.equal(wide.send.visible, true);
  assert.deepEqual(writes, [], 'Dismissing the editor never sends');
  assert.deepEqual(errors, []);
});

test('compact text sending survives held pointer activation and the keyboard path to Send', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
  });
  const input = page.locator('#text'), send = page.locator('#send');
  await input.fill('A deliberate pointer send');
  const button = await send.boundingBox();
  const posted = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/messages/text'));
  await page.mouse.move(button.x + button.width / 2, button.y + button.height / 2);
  await page.mouse.down();
  const held = await geometry(page);
  assertCompact(held, 'send');
  await page.mouse.up();
  assert.equal((await posted).status(), 201);
  await page.locator('#messages .message-text').filter({hasText: 'A deliberate pointer send'}).waitFor();
  await page.waitForFunction(() => document.querySelector('#text').value === '');

  assertCompact(await geometry(page));
  await input.fill('A deliberate keyboard send');
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'send');
  const keyboardPost = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/messages/text'));
  await page.keyboard.press('Enter');
  assert.equal((await keyboardPost).status(), 201);
  await page.locator('#messages .message-text').filter({hasText: 'A deliberate keyboard send'}).waitFor();
  await page.waitForFunction(() => document.querySelector('#text').value === '');

  await input.fill('Keep this draft after a failed send');
  await page.route('**/api/v1/messages/text', route => route.fulfill({status: 503, json: {error: {message: 'Deliberate send failure'}}}));
  await send.click();
  await page.locator('#status').filter({hasText: 'Deliberate send failure'}).waitFor();
  assert.equal(await input.inputValue(), 'Keep this draft after a failed send');
  assertCompact(await geometry(page), 'send');
  assert.equal(await send.isEnabled(), true);
  await input.fill(' \t\n ');
  assertCompact(await geometry(page));
  assert.equal(await page.getByRole('button', {name: 'Send', exact: true}).count(), 0,
    'The hidden action must also leave the accessibility tree');
  assert.equal(await input.getAttribute('aria-label'), 'Message');
  assert.deepEqual(errors, []);
});

test('every attachment entry offers Send without sending or changing the draft', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
    launchArgs: ['--use-fake-device-for-media-stream'], channel: 'chromium',
  });
  await page.bringToFront();
  await page.context().grantPermissions(['microphone'], {origin: new URL(page.url()).origin});
  const input = page.locator('#text'), send = page.locator('#send'), queue = page.locator('#attachment-queue .file-chip');
  const writes = [];
  page.on('request', request => {
    if (request.method() === 'POST' && /\/(?:messages\/(?:text|file)|interactions)$/.test(new URL(request.url()).pathname)) writes.push(request.url());
  });
  const textFile = name => ({name, mimeType: 'text/plain', buffer: Buffer.from('Queued locally')});
  const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1sAAAAASUVORK5CYII=';
  async function review(label, expectedDraft = '') {
    await queue.waitFor();
    await page.locator('#attach').focus();
    const box = await geometry(page);
    assertCompact(box, 'send');
    const tile = await queue.boundingBox();
    assert.ok(tile.x >= box.composer.left && tile.y >= box.composer.top && tile.y + tile.height <= box.row.top + 1, label + ' sits inside the field, above the text');
    assert.equal(await send.isEnabled(), true, label);
    assert.equal(box.placeholder, 'Message', label);
    assert.equal(await input.inputValue(), expectedDraft, label);
    assert.deepEqual(writes, [], label + ' must only queue');
    await queue.locator('.remove-file').click();
    await queue.waitFor({state: 'detached'});
    await page.locator('#attach').focus();
    assertCompact(await geometry(page), expectedDraft.trim() ? 'send' : 'voice-record');
  }

  await page.locator('#file').setInputFiles(textFile('picker.txt'));
  await review('File picker');
  await page.locator('#photo').setInputFiles({name: 'photo.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64')});
  await review('Photo picker');
  const dropped = await page.locator('#conversation').evaluate(element => {
    const dataTransfer = new DataTransfer();
    dataTransfer.items.add(new File(['Dropped locally'], 'drop.txt', {type: 'text/plain'}));
    const event = new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer});
    element.dispatchEvent(event);
    return event.defaultPrevented;
  });
  assert.equal(dropped, true);
  await review('Desktop drop');

  const draft = 'Keep my text draft while reviewing an attachment';
  await input.fill(draft);
  const pasteFocus = await input.evaluate((element, png) => {
    const before = document.activeElement.id;
    const bytes = Uint8Array.from(atob(png), ch => ch.charCodeAt(0));
    const clipboardData = new DataTransfer();
    clipboardData.items.add(new File([bytes], 'paste.png', {type: 'image/png'}));
    element.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData}));
    return {before, after: document.activeElement.id};
  }, png);
  assert.deepEqual(pasteFocus, {before: 'text', after: 'text'}, 'The text can go on under a pasted image');
  await review('Image paste', draft);

  await page.locator('#settings-button').click();
  await page.locator('#long-paste').selectOption('queue');
  await page.locator('#timeline-button').click();
  await input.focus();
  await input.evaluate(element => {
    const clipboardData = new DataTransfer();
    clipboardData.setData('text/plain', 'Long text for a local file.\n'.repeat(3000));
    element.dispatchEvent(new ClipboardEvent('paste', {bubbles: true, cancelable: true, clipboardData}));
  });
  await review('Long text pasted as a file', draft);

  // The microphone returns once the field is empty.
  await input.fill('');
  await page.locator('#voice-record').click();
  await page.locator('#voice-state').filter({hasText: 'Recording'}).waitFor();
  await page.locator('#voice-time').filter({hasText: /0:0[1-9]/}).waitFor();
  await page.locator('#voice-stop').click();
  await queue.locator('.file-name').filter({hasText: /^Voice-/}).waitFor();
  await review('Recorded audio capture');
  assert.deepEqual(errors, []);
});

test('compact placeholder names a reply, the Agent or a caption, and is otherwise short', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
  });
  const input = page.locator('#text');
  await sendText(page, 'A source for the reply hint');
  const source = page.locator('#messages article.message').filter({hasText: 'A source for the reply hint'});
  await source.focus();
  await source.press('Shift+F10');
  await source.locator('.message-actions').getByRole('button', {name: 'Reply', exact: true}).click();
  await page.locator('#reply-quote').waitFor();
  assertCompact(await geometry(page));
  assert.equal(await input.getAttribute('placeholder'), 'Write your reply');
  await page.locator('#reply-remove').click();
  assert.equal((await geometry(page)).placeholder, 'Message');

  async function api(route, method = 'GET', body) {
    return page.evaluate(async ({route, method, body}) => {
      const response = await fetch(route, {method, headers: {
        Authorization: 'Bearer ' + localStorage.getItem('ferry_device_token'), 'Content-Type': 'application/json',
      }, body: body === undefined ? undefined : JSON.stringify(body)});
      return {status: response.status, body: await response.json()};
    }, {route, method, body});
  }
  const settings = await api('/api/v1/settings/local-ai');
  assert.equal(settings.status, 200);
  const enabled = await api('/api/v1/settings/local-ai', 'PUT', {enabled: true, revision: settings.body.revision});
  assert.equal(enabled.status, 200);
  const bridge = await api('/api/v1/settings/integrations', 'POST', {name: 'Composer fixture', scope: 'ai_bridge', timeline_id: enabled.body.timeline_id});
  assert.equal(bridge.status, 201);
  const claim = await fetch(new URL('/api/v1/ai/claim', page.url()), {
    method: 'POST', headers: {Authorization: 'Bearer ' + bridge.body.token, 'Content-Type': 'application/json'},
    body: JSON.stringify({client_id: '1'.repeat(32), busy: false, controls_version: 2, media_version: 1}),
  });
  assert.equal(claim.status, 200);
  assert.equal((await claim.json()).job, null);
  const agentURL = new URL(page.url());
  agentURL.searchParams.set('timeline', enabled.body.timeline_id);
  await page.goto(agentURL.href);
  await page.locator('#composer-controls:enabled').waitFor({state: 'attached'});
  await page.waitForURL(url => url.searchParams.get('timeline') === enabled.body.timeline_id);
  await input.focus();
  await page.waitForFunction(() => document.querySelector('#text').placeholder === 'Message the AI connector');
  await page.locator('#file').setInputFiles({name: 'caption.txt', mimeType: 'text/plain', buffer: Buffer.from('Optional caption fixture')});
  assert.equal((await geometry(page)).placeholder, 'Optional caption');
  await page.setViewportSize({width: 1280, height: 840});
  const wide = await geometry(page);
  assertInline(wide);
  assert.equal(wide.placeholder, 'Optional caption');
  assert.deepEqual(errors, []);
});

test('Light and Dark show the resting, focused, draft, attachment and wide composers', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
  });
  await sendText(peer, 'The route notes are ready for the next crossing.');
  await page.locator('#messages .message-text').filter({hasText: 'The route notes are ready for the next crossing.'}).waitFor();
  await page.bringToFront();
  const input = page.locator('#text');
  const rest = async () => {
    await page.locator('#conversation').tap({position: {x: 4, y: 100}});
    assert.equal(await input.evaluate(element => document.activeElement === element), false,
      'Tapping the timeline background must remove the editor focus');
  };
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({width: 390, height: 840});
    await page.locator('#settings-button').click();
    await page.locator('#theme').selectOption(theme);
    await page.locator('#timeline-button').click();
    await page.waitForFunction(theme => getComputedStyle(document.body).backgroundColor ===
      (theme === 'light' ? 'rgb(245, 245, 247)' : 'rgb(24, 25, 28)'), theme);
    await rest();
    const compact = await geometry(page);
    assertCompact(compact);
    assert.equal(compact.placeholder, 'Message');
    await screenshot(page, 'composer-' + theme + '-compact.png');

    await input.focus();
    const focused = await geometry(page);
    assertCompact(focused);
    assert.deepEqual(focused.composer, compact.composer, 'Focus must not rearrange or resize the composer');
    await screenshot(page, 'composer-' + theme + '-focused.png');

    await input.fill('A preserved draft\nwith another line');
    await rest();
    assertCompact(await geometry(page), 'send');
    assert.equal(await input.inputValue(), 'A preserved draft\nwith another line');
    await screenshot(page, 'composer-' + theme + '-draft.png');

    await input.fill('');
    await rest();
    await page.locator('#file').setInputFiles({name: 'Crossing-notes.txt', mimeType: 'text/plain', buffer: Buffer.from('Review before Send.')});
    const attachment = await geometry(page);
    assertCompact(attachment, 'send');
    assert.equal(attachment.send.disabled, false);
    await screenshot(page, 'composer-' + theme + '-attachment.png');

    await page.locator('#attachment-queue .remove-file').click();
    await page.setViewportSize({width: 1280, height: 840});
    await rest();
    const wide = await geometry(page);
    assertInline(wide);
    assert.equal(wide.send.visible, true);
    assert.equal(wide.send.disabled, true);
    assert.equal(wide.placeholder, 'Send to other devices');
    await screenshot(page, 'composer-' + theme + '-wide.png');
  }
  assert.deepEqual(errors, []);
});
