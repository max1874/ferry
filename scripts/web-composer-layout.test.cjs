// The packaged UI must leave a useful writing area; no replacement renderer.
// FERRY_SCREENSHOTS also saves matched Light/Dark states and measured space savings.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {writeFile} = require('node:fs/promises');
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
      trailingGap: parseFloat(getComputedStyle(document.querySelector('.composer-tools-end')).columnGap),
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

function assertStacked(box) {
  const details = JSON.stringify(box);
  assert.ok(box.buttons.every(button => box.text.bottom <= button.top), `The editor must be above every tool: ${details}`);
  assert.ok(Math.abs(box.text.left - box.row.left) <= 1 && Math.abs(box.text.right - box.row.right) <= 1,
    `The upper editor must use the whole composer row: ${details}`);
  for (let n = 0; n < box.buttons.length; n++) {
    const button = box.buttons[n];
    assert.ok(button.left >= box.row.left && button.right <= box.row.right + 1, `${button.id} must fit within the composer: ${details}`);
    if (n) assert.ok(box.buttons[n - 1].right <= button.left || box.buttons[n - 1].bottom <= button.top, `Tools must not overlap: ${details}`);
  }
  assert.equal(box.overflow, false, details);
}

async function screenshot(page, filename) {
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, filename), animations: 'disabled'});
}

test('narrow composer puts writing above tools while keeping the focused draft, selection and IME editor', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 1280, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
    launchArgs: ['--no-sandbox'],
  });
  const input = page.locator('#text');
  const draft = 'Draft before resizing. This message should use the full width above the controls on a narrow screen.';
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
  for (const width of [390, 320]) {
    await page.setViewportSize({width, height: 840});
    const narrow = await geometry(page);
    assertStacked(narrow);
    assert.ok(narrow.text.height > wide.text.height, 'Wrapping must resize the same editor without another keystroke');
    assert.ok(narrow.text.height <= 180, 'The existing editor height limit must be retained');
    assert.ok(narrow.composer.bottom <= 840 && narrow.composer.bottom >= 828, 'The composer stays at the bottom');
    assert.deepEqual(await input.evaluate(element => ({
      same: element === window.originalComposerInput, focused: document.activeElement === element,
      value: element.value, start: element.selectionStart, end: element.selectionEnd, ended: window.endedCompositions,
    })), {same: true, focused: true, value: draft, start: 7, end: 25, ended: 0});
  }
  await screenshot(page, 'composer-mobile.png');
  await page.setViewportSize({width: 240, height: 840});
  const tiny = await geometry(page);
  assertStacked(tiny);
  const clock = tiny.buttons.find(button => button.id === 'expiry-button');
  const voice = tiny.buttons.find(button => button.id === 'voice-record');
  assert.ok(clock.bottom <= voice.top, 'Very narrow composers must also wrap the controls below the editor');
  await page.setViewportSize({width: 320, height: 840});
  assertStacked(await geometry(page));
  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionend', {bubbles: true, data: '文'})));

  // The existing attachment actions and their icons remain available above the
  // whole composer, not clipped to the width of the new tools group.
  await page.locator('#attach').click();
  const menu = page.locator('#attachment-menu');
  await menu.waitFor();
  const menuBox = await menu.boundingBox(), composerBox = await page.locator('#composer').boundingBox();
  assert.ok(menuBox.x >= 0 && menuBox.x + menuBox.width <= 320 && menuBox.y + menuBox.height <= composerBox.y);
  for (const id of ['choose-photos', 'choose-files']) {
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

test('available writing space reacts to the sidebar, visible controls and editor font size', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 700, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
    launchArgs: ['--no-sandbox'],
  });
  // These measurements concern the active writing area. The narrow bar
  // now folds between editing sessions, including after a toolbar action.
  const writing = async () => { await page.locator('#text').focus(); return geometry(page); };
  assertStacked(await writing());
  await page.locator('#sidebar-toggle').click();
  assertInline(await writing());
  assert.equal(page.viewportSize().width, 700, 'Sidebar changes must be handled without a viewport resize');
  await page.locator('#sidebar-toggle').click();
  assertStacked(await writing());

  // A duration label consumes more space than the unset timer at the same
  // viewport. Hiding that optional control must return its space to writing.
  await page.setViewportSize({width: 900, height: 840});
  const beforeLabel = await writing();
  assertInline(beforeLabel);
  // Locate the same usable-width boundary with either classic or overlay
  // scrollbars; do not assume the browser reserves a 15px gutter.
  const boundaryWidth = Math.ceil(900 - beforeLabel.usableWidth + 205);
  await page.setViewportSize({width: boundaryWidth, height: 840});
  assertInline(await writing());
  await page.locator('#expiry-button').click();
  await page.locator('#expiry-menu').getByRole('menuitemradio', {name: '1 week', exact: true}).click();
  await page.locator('#expiry-menu').waitFor({state: 'hidden'});
  assertStacked(await writing());
  assert.equal(page.viewportSize().width, boundaryWidth);
  await page.locator('#settings-button').click();
  await page.locator('#show-expiry').uncheck();
  await page.locator('#timeline-button').click();
  const hidden = await writing();
  assertInline(hidden);
  assert.equal(hidden.buttons.length, 3);
  await page.locator('#settings-button').click();
  await page.locator('#show-expiry').check();
  await page.locator('#timeline-button').click();
  // Changing this preference clears the one-send override. The restored
  // default timer has no duration label until the user chooses one again.
  const restoredTimer = await writing();
  assertInline(restoredTimer);
  assert.equal(restoredTimer.buttons.length, 4);
  assert.equal(await page.locator('#expiry-value').innerText(), '');
  await page.locator('#expiry-button').click();
  await page.locator('#expiry-menu').getByRole('menuitemradio', {name: '1 week', exact: true}).click();
  await page.locator('#expiry-menu').waitFor({state: 'hidden'});
  assertStacked(await writing());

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
  assertStacked(enlarged);
  assert.deepEqual(await input.evaluate(element => ({
    same: element === window.originalComposerInput, focused: document.activeElement === element,
    start: element.selectionStart, end: element.selectionEnd,
  })), {same: true, focused: true, start: 0, end: 6});
  await screenshot(page, 'composer-large-text.png');
  await input.evaluate(element => element.style.removeProperty('font-size'));
  assertInline(await writing());
  assert.deepEqual(errors, []);
});

test('only an empty narrow writing row folds at rest and nonblank drafts keep the unchanged editor open', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
    launchArgs: ['--no-sandbox'],
  });
  const input = page.locator('#text');
  await page.locator('#attach').focus();
  const folded = await geometry(page);
  assert.equal(folded.send.visible, false);
  assert.equal(folded.placeholder, 'Message');
  assert.ok(folded.buttons.every(button => Math.abs(button.bottom - folded.text.bottom) <= 1),
    'The resting narrow composer shares one row with its controls');
  assert.ok(folded.usableWidth >= 44 && folded.usableWidth < Math.max(200, 12 * folded.fontSize),
    'The short field remains an activation target, without claiming enough room for writing');
  assert.equal(await input.evaluate(element => element.scrollHeight <= element.clientHeight), true,
    'The empty hint must remain on one line in the resting narrow field');
  await input.evaluate(element => { window.foldedComposerEditor = element; });
  await input.click();
  assertStacked(await geometry(page));

  const draft = 'Keep the draft.\nKeep this selection.\nDo not send when the composer folds.';
  await input.fill(draft);
  await input.evaluate(element => element.setSelectionRange(5, 14));
  const expanded = await geometry(page);
  assertStacked(expanded);
  await page.locator('#attach').focus();
  const restingDraft = await geometry(page);
  assertStacked(restingDraft);
  assert.ok(Math.abs(restingDraft.text.height - expanded.text.height) <= 1,
    'An unfocused nonblank draft retains the complete writing area');
  assert.equal(restingDraft.send.visible, true);
  assert.equal(await input.inputValue(), draft);
  await input.focus();
  const restored = await geometry(page);
  assertStacked(restored);
  assert.deepEqual(await input.evaluate(element => ({
    same: element === window.foldedComposerEditor, value: element.value,
    start: element.selectionStart, end: element.selectionEnd,
  })), {same: true, value: draft, start: 5, end: 14});
  assert.ok(Math.abs(restored.text.height - expanded.text.height) <= 1);

  await page.setViewportSize({width: 1280, height: 840});
  const wideFocused = await geometry(page);
  assertInline(wideFocused);
  await page.locator('#attach').focus();
  const wideResting = await geometry(page);
  assertInline(wideResting);
  assert.equal(wideResting.send.visible, true);
  assert.equal(wideResting.placeholder, 'Send to other devices');
  assert.ok(Math.abs(wideResting.text.height - wideFocused.text.height) <= 1,
    'A composer with enough inline writing space never folds its multiline draft');
  assert.equal(await input.inputValue(), draft);
  assert.deepEqual(errors, []);
});


test('background taps and Escape dismiss focus, folding only trimmed-empty drafts without modifying them', async t => {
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
      assertStacked(await geometry(page));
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
      if (draft.trim()) {
        assertStacked(box);
        assert.equal(box.send.visible, true);
        assert.equal(box.placeholder, 'Send to other devices');
      } else {
        assert.match(box.layout, /\bis-collapsed\b/);
        assert.equal(box.send.visible, false);
        assert.equal(box.placeholder, 'Message');
      }
    }
  }
  await page.reload();
  await page.locator('#composer-controls:enabled').waitFor({state: 'attached'});
  assert.equal(await input.inputValue(), drafts.at(-1), 'Restoration keeps the raw nonblank draft');
  assert.equal(await input.evaluate(element => document.activeElement === element), false);
  assertStacked(await geometry(page));

  // A cancelled IME composition is not an instruction to close the editor.
  await input.fill(' ');
  await input.evaluate(element => element.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Escape', isComposing: true, bubbles: true, cancelable: true,
  })));
  assert.equal(await input.evaluate(element => document.activeElement === element), true);
  assertStacked(await geometry(page));
  await input.evaluate(element => {
    element.dispatchEvent(new CompositionEvent('compositionstart', {bubbles: true}));
    element.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
  });
  assert.equal(await input.evaluate(element => document.activeElement === element), true,
    'An active composition also protects Escape when the key event omits IME metadata');
  assertStacked(await geometry(page));
  await input.evaluate(element => element.dispatchEvent(new CompositionEvent('compositionend', {bubbles: true})));
  await input.press('Escape');
  assert.match((await geometry(page)).layout, /\bis-collapsed\b/);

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

test('the full control budget stays stable when the compact field gains the hidden Send width', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 900, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
  });
  const input = page.locator('#text');
  await input.focus();
  const wide = await geometry(page);
  assertInline(wide);
  const minimum = Math.max(200, 12 * wide.fontSize);
  const boundary = Math.floor(900 - wide.usableWidth + minimum - 10);
  await page.setViewportSize({width: boundary, height: 840});
  assertStacked(await geometry(page));
  await input.evaluate(element => element.blur());
  const folded = await geometry(page);
  assert.match(folded.layout, /\bis-collapsed\b/);
  assert.equal(folded.send.visible, false);
  assert.equal(folded.placeholder, 'Message');
  assert.ok(folded.usableWidth >= minimum, 'Freed Send space must not reclassify a narrow preview as a wide composer');
  const states = await page.evaluate(async () => {
    const composer = document.querySelector('#composer'), input = document.querySelector('#text'), states = [];
    for (let n = 0; n < 24; n++) {
      await new Promise(requestAnimationFrame);
      states.push({layout: composer.className, width: input.getBoundingClientRect().width});
    }
    return states;
  });
  assert.ok(states.every(state => state.layout === folded.layout && Math.abs(state.width - folded.text.width) <= 1),
    'Hiding Send must settle without alternating layouts: ' + JSON.stringify(states));
  await page.setViewportSize({width: boundary + 24, height: 840});
  const restored = await geometry(page);
  assertInline(restored);
  assert.equal(restored.send.visible, true);
  assert.equal(restored.placeholder, 'Send to other devices');
  await page.setViewportSize({width: boundary, height: 840});
  const again = await geometry(page);
  assert.equal(again.layout, folded.layout);
  assert.ok(Math.abs(again.usableWidth - folded.usableWidth) <= 1);
  assert.deepEqual(errors, []);
});

test('compact text sending survives held pointer activation and the keyboard path through Voice to Send', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US'},
  });
  const input = page.locator('#text'), send = page.locator('#send');
  await input.fill('A deliberate pointer send');
  assertStacked(await geometry(page));
  const button = await send.boundingBox();
  const posted = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/messages/text'));
  await page.mouse.move(button.x + button.width / 2, button.y + button.height / 2);
  await page.mouse.down();
  const held = await geometry(page);
  assertStacked(held);
  assert.equal(held.send.visible, true, 'Blur must not hide a pressed Send before click');
  await page.mouse.up();
  assert.equal((await posted).status(), 201);
  await page.locator('#messages .message-text').filter({hasText: 'A deliberate pointer send'}).waitFor();
  await page.waitForFunction(() => document.querySelector('#text').value === '');

  await page.locator('#conversation').click({position: {x: 4, y: 100}});
  assert.match((await geometry(page)).layout, /\bis-collapsed\b/,
    'The confirmed send clears the draft, so leaving Send can fold it again');

  await input.fill('A deliberate keyboard send');
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'voice-record');
  assertStacked(await geometry(page));
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'send');
  assertStacked(await geometry(page));
  const keyboardPost = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/messages/text'));
  await page.keyboard.press('Enter');
  assert.equal((await keyboardPost).status(), 201);
  await page.locator('#messages .message-text').filter({hasText: 'A deliberate keyboard send'}).waitFor();
  await page.waitForFunction(() => document.querySelector('#text').value === '');

  await input.focus();
  assertStacked(await geometry(page));
  assert.equal(await send.isVisible(), true, 'Expanded empty composers retain their disabled Send');
  assert.equal(await send.isDisabled(), true);
  await input.fill('Keep this draft after a failed send');
  await page.route('**/api/v1/messages/text', route => route.fulfill({status: 503, json: {error: {message: 'Deliberate send failure'}}}));
  await send.click();
  await page.locator('#status').filter({hasText: 'Deliberate send failure'}).waitFor();
  assert.equal(await input.inputValue(), 'Keep this draft after a failed send');
  await input.focus();
  assertStacked(await geometry(page));
  assert.equal(await send.isVisible(), true);
  assert.equal(await send.isEnabled(), true);
  await page.locator('#attach').focus();
  const retained = await geometry(page);
  assertStacked(retained);
  assert.equal(retained.send.visible, true, 'A failed nonblank draft stays expanded after focus leaves');
  await input.fill(' \t\n ');
  await input.press('Escape');
  const resting = await geometry(page);
  assert.match(resting.layout, /\bis-collapsed\b/);
  assert.equal(resting.send.visible, false, 'Leaving a whitespace-only draft restores the compact bar');
  assert.equal(await page.getByRole('button', {name: 'Send', exact: true}).count(), 0,
    'The hidden action must also leave the accessibility tree');
  assert.equal(await input.getAttribute('aria-label'), 'Message');
  assert.deepEqual(errors, []);
});

test('every attachment entry preserves Send and leaves nonblank drafts expanded without sending', async t => {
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
    if (expectedDraft.trim()) assertStacked(box);
    else assert.match(box.layout, /\bis-collapsed\b/, label);
    assert.equal(box.send.visible, true, label);
    assert.equal(await send.isEnabled(), true, label);
    assert.equal(box.placeholder, expectedDraft.trim() ? 'Send to other devices' : 'Message', label);
    assert.equal(await input.inputValue(), expectedDraft, label);
    assert.deepEqual(writes, [], label + ' must only queue');
    await queue.locator('.remove-file').click();
    await queue.waitFor({state: 'detached'});
    await page.locator('#attach').focus();
    assert.equal((await geometry(page)).send.visible, Boolean(expectedDraft.trim()),
      label + ' removal hides Send only with a blank, unfocused draft');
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
  assert.deepEqual(pasteFocus, {before: 'text', after: 'send'},
    'Pasting must synchronously hand focus to Send when it disables the editor, including under reduced motion');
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

  await page.locator('#voice-record').click();
  await page.locator('#voice-state').filter({hasText: 'Recording'}).waitFor();
  await page.locator('#voice-time').filter({hasText: /0:0[1-9]/}).waitFor();
  await page.locator('#voice-stop').click();
  await queue.locator('.file-name').filter({hasText: /^Voice-/}).waitFor();
  await review('Recorded audio capture', draft);
  assert.equal(await input.inputValue(), draft);
  assert.deepEqual(errors, []);
});

test('compact placeholder restores ordinary, reply and Agent hints only when there is writing space', async t => {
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
  assertStacked(await geometry(page));
  assert.equal(await input.getAttribute('placeholder'), 'Write your reply');
  // Reply owns attachment availability; blur the editor without focusing its disabled Add button.
  await input.evaluate(element => element.blur());
  assert.equal((await geometry(page)).placeholder, 'Message');
  await input.focus();
  assert.equal((await geometry(page)).placeholder, 'Write your reply');
  await page.locator('#reply-remove').click();
  await input.focus();
  assert.equal((await geometry(page)).placeholder, 'Send to other devices');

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
  await page.locator('#attach').focus();
  assert.equal((await geometry(page)).placeholder, 'Message');
  await input.focus();
  assert.equal((await geometry(page)).placeholder, 'Message the AI connector');
  await page.locator('#file').setInputFiles({name: 'caption.txt', mimeType: 'text/plain', buffer: Buffer.from('Optional caption fixture')});
  await input.focus();
  assert.equal((await geometry(page)).placeholder, 'Optional caption');
  await page.locator('#attach').focus();
  assert.equal((await geometry(page)).placeholder, 'Message');
  await page.setViewportSize({width: 1280, height: 840});
  const wide = await geometry(page);
  assertInline(wide);
  assert.equal(wide.placeholder, 'Optional caption');
  assert.deepEqual(errors, []);
});

test('Light and Dark show the space reclaimed by compact, expanded, attachment and wide composers', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
  });
  await sendText(peer, 'The route notes are ready for the next crossing.');
  await page.locator('#messages .message-text').filter({hasText: 'The route notes are ready for the next crossing.'}).waitFor();
  await page.bringToFront();
  const input = page.locator('#text');
  const records = [];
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
    assert.match(compact.layout, /\bis-collapsed\b/);
    assert.equal(compact.placeholder, 'Message');
    assert.equal(compact.send.visible, false);
    assert.equal(compact.overflow, false);
    await screenshot(page, 'composer-' + theme + '-compact.png');

    await input.focus();
    const expanded = await geometry(page);
    assertStacked(expanded);
    assert.equal(expanded.placeholder, 'Send to other devices');
    assert.equal(expanded.send.visible, true);
    assert.equal(expanded.send.disabled, true);
    assert.ok(expanded.composer.height > compact.composer.height + 40, 'The resting bar gives the timeline another row');
    await screenshot(page, 'composer-' + theme + '-expanded.png');

    const draft = 'A preserved draft\nwith another line';
    await input.fill(draft);
    await rest();
    const unfocusedDraft = {
      ...await geometry(page),
      focused: await input.evaluate(element => document.activeElement === element),
      draft: await input.inputValue(),
    };
    assertStacked(unfocusedDraft);
    assert.equal(unfocusedDraft.focused, false);
    assert.equal(unfocusedDraft.draft, draft);
    assert.equal(unfocusedDraft.send.visible, true);
    await screenshot(page, 'composer-' + theme + '-unfocused-draft.png');

    await input.fill('');
    await rest();
    await page.locator('#file').setInputFiles({name: 'Crossing-notes.txt', mimeType: 'text/plain', buffer: Buffer.from('Review before Send.')});
    await rest();
    const attachment = await geometry(page);
    assert.match(attachment.layout, /\bis-collapsed\b/);
    assert.equal(attachment.send.visible, true);
    assert.equal(attachment.send.disabled, false);
    assert.equal(attachment.placeholder, 'Message');
    const reclaimed = compact.usableWidth - attachment.usableWidth;
    assert.ok(Math.abs(reclaimed - attachment.send.width - attachment.trailingGap) <= 1,
      'The compact field receives the entire Send width and gap: ' + JSON.stringify({compact, attachment}));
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
    records.push({theme, compact, expanded, unfocusedDraft, attachment, wide,
      reclaimedInlinePixels: reclaimed, reclaimedHeightPixels: expanded.composer.height - compact.composer.height});
  }
  if (process.env.FERRY_SCREENSHOTS) {
    await writeFile(path.join(process.env.FERRY_SCREENSHOTS, 'composer-space-metrics.json'), JSON.stringify(records, null, 2) + '\n');
  }
  assert.deepEqual(errors, []);
});
