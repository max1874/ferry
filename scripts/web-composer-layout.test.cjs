// The packaged UI must leave a useful writing area; no replacement renderer.
// FERRY_SCREENSHOTS optionally saves the inline, narrow and large-text states.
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
      .map(id => document.getElementById(id)).filter(element => element.offsetWidth)
      .map(element => ({id: element.id, ...rect(element)}));
    return {
      text: rect(text), row: rect(text.closest('.composer-row')), composer: rect(document.querySelector('#composer')),
      usableWidth: text.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight),
      fontSize: parseFloat(style.fontSize), buttons, viewport: innerWidth,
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

test('only a narrow writing row folds at rest and reveals the unchanged editor on activation', async t => {
  const {page, errors} = await startFixture(t, null, null, {
    contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
    launchArgs: ['--no-sandbox'],
  });
  const input = page.locator('#text');
  await page.locator('#attach').focus();
  const folded = await geometry(page);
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
  const foldedDraft = await geometry(page);
  assert.ok(Math.abs(foldedDraft.text.height - folded.text.height) <= 1, 'An unfocused narrow draft folds to the same single-row height');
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
  assert.ok(Math.abs(wideResting.text.height - wideFocused.text.height) <= 1,
    'A composer with enough inline writing space never folds its multiline draft');
  assert.equal(await input.inputValue(), draft);
  assert.deepEqual(errors, []);
});
