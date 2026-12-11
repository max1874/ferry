const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

// Read painted CSS colors over the actual ancestor surfaces. No rounding before
// the assertions; disabled controls and image pixels are not text-contrast probes.
async function contrast(page, selectors, {tags = false, outline = false} = {}) {
  return page.evaluate(({selectors, tags, outline}) => {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 1;
    const ctx = canvas.getContext('2d', {willReadFrequently: true});
    const luminance = rgb => rgb.slice(0, 3).map(v => v / 255)
      .map(v => v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4)
      .reduce((sum, v, i) => sum + v * [.2126, .7152, .0722][i], 0);
    const ratio = (a, b) => (Math.max(luminance(a), luminance(b)) + .05) /
      (Math.min(luminance(a), luminance(b)) + .05);
    const paint = color => { ctx.fillStyle = color; ctx.fillRect(0, 0, 1, 1); };
    const pixel = () => [...ctx.getImageData(0, 0, 1, 1).data];
    function background(element) {
      const ancestors = [];
      for (let current = element; current; current = current.parentElement) ancestors.unshift(current);
      ctx.clearRect(0, 0, 1, 1);
      for (const ancestor of ancestors) paint(getComputedStyle(ancestor).backgroundColor);
      return pixel();
    }
    function sample(element, label) {
      const style = getComputedStyle(element), back = background(outline ? element.parentElement : element);
      const color = outline ? style.outlineColor : style.color;
      paint(color);
      const value = ratio(pixel(), back);
      const ancestors = [];
      if (value < (outline ? 3 : 4.5)) {
        for (let current = element; current; current = current.parentElement) {
          const ancestor = getComputedStyle(current);
          ancestors.push({element: current.id || current.tagName,
            color: ancestor.color, background: ancestor.backgroundColor,
            textToken: ancestor.getPropertyValue('--text').trim()});
        }
      }
      return {label, ratio: value, color, background: back,
        outlineWidth: outline ? parseFloat(style.outlineWidth) : undefined,
        ancestors: ancestors.length ? ancestors : undefined};
    }
    const samples = [];
    const colors = [...document.querySelectorAll('#tag-editor input[name="tag-color"]')].map(input => input.value);
    for (const selector of selectors) {
      const element = document.querySelector(selector);
      if (!element || !element.getClientRects().length) throw Error('Missing visible contrast target: ' + selector);
      if (!tags) { samples.push(sample(element, selector)); continue; }
      if (colors.length !== 27) throw Error('Expected the 27 tag choices');
      // Use the shipped pill styles on real rendered parents; these temporary
      // probes are removed before any screenshot or subsequent interaction.
      for (const color of [...colors, '']) {
        const pill = document.createElement('span');
        pill.className = 'tag-pill ' + (color ? 'tag-color-' + color : 'tag-more');
        pill.textContent = 'Tag';
        element.append(pill);
        try { samples.push(sample(pill, selector + ' / ' + (color || '+N'))); }
        finally { pill.remove(); }
      }
    }
    return samples;
  }, {selectors, tags, outline});
}

function readable(samples, minimum = 4.5) {
  const failures = samples.filter(sample => sample.ratio < minimum);
  assert.deepEqual(failures, [], 'Insufficient rendered contrast: ' + JSON.stringify(failures));
  return samples.reduce((a, b) => a.ratio < b.ratio ? a : b);
}

async function theme(page, value) {
  // A cross-tab storage event can precede the target tab's next paint.
  await page.bringToFront();
  const canvas = value === 'dark' ? 'rgb(24, 25, 28)' : 'rgb(245, 245, 247)';
  await page.waitForFunction(({value, canvas}) =>
    document.documentElement.dataset.theme === value && getComputedStyle(document.body).backgroundColor === canvas,
  {value, canvas});
  await settledLayout(page);
}

async function settledLayout(page) {
  await page.evaluate(async () => {
    await document.fonts.ready;
    for (let frame = 0; frame < 4; frame++) await new Promise(requestAnimationFrame);
  });
  return page.evaluate(() => ({
    width: innerWidth, scrollWidth: document.documentElement.scrollWidth,
    overflow: document.documentElement.scrollWidth > innerWidth,
    boxes: [...document.querySelectorAll('#sidebar, #conversation, #composer-shell, #composer, #text, #messages, #recall-toolbar, .message-body')]
      .filter(element => element.getClientRects().length).map(element => {
        const box = element.getBoundingClientRect();
        return {id: element.id || element.className, left: box.left, right: box.right,
          width: box.width, scrollWidth: element.scrollWidth, clientWidth: element.clientWidth};
      }),
  }));
}

test('balanced themes preserve local choices and drafts with readable surfaces, focus and tag composites', async t => {
  const {page, peer, errors} = await startFixture(t, null, null, {
    contextOptions: {colorScheme: 'light', reducedMotion: 'reduce', locale: 'en-US'},
  });
  await sendText(page, 'My Ferry note with a [sample link](https://example.invalid/ferry).');
  await sendText(peer, 'Another device: a short note with **clear hierarchy**.');
  await page.locator('#messages article:not(.is-current-device)').waitFor();
  const sibling = await page.context().newPage();
  await sibling.goto(page.url());
  await sibling.locator('#composer').waitFor();
  await sibling.locator('#settings-button').click();

  const draft = 'Keep this unsent draft.\nNo theme change should send it.';
  await page.locator('#text').fill(draft);
  const results = [];
  for (const mode of ['light', 'dark']) {
    await page.keyboard.press('Tab');
    await page.locator('#text').focus();
    await page.locator('#text').evaluate(element => {
      window.themeDraftEditor = element;
      element.setSelectionRange(5, 12);
    });
    // A real preference event from another tab must repaint without replacing
    // the focused editor. The independent peer must retain its own preference.
    await sibling.locator('#theme').selectOption(mode);
    await theme(page, mode);
    assert.deepEqual(await page.locator('#text').evaluate(element => ({
      same: element === window.themeDraftEditor, focused: document.activeElement === element,
      start: element.selectionStart, end: element.selectionEnd, value: element.value,
    })), {same: true, focused: true, start: 5, end: 12, value: draft});
    assert.equal(await peer.evaluate(() => document.documentElement.dataset.theme), 'light');

    const surfaces = await page.evaluate(() => {
      const color = selector => getComputedStyle(document.querySelector(selector)).backgroundColor;
      return {canvas: color('body'), navigation: color('#sidebar'), composer: color('#composer'),
        incoming: color('#messages article:not(.is-current-device) .message-body'),
        outgoing: color('#messages article.is-current-device .message-body')};
    });
    assert.deepEqual(surfaces, mode === 'dark' ? {
      canvas: 'rgb(24, 25, 28)', navigation: 'rgb(19, 20, 22)', composer: 'rgb(21, 22, 25)',
      incoming: 'rgb(34, 36, 40)', outgoing: 'rgb(41, 46, 57)',
    } : {
      canvas: 'rgb(245, 245, 247)', navigation: 'rgb(235, 236, 239)', composer: 'rgb(255, 255, 255)',
      incoming: 'rgb(255, 255, 255)', outgoing: 'rgb(233, 237, 245)',
    }, mode + ': rendered semantic surfaces');
    assert.notEqual(surfaces.canvas, surfaces.navigation, mode + ': navigation and canvas');
    assert.notEqual(surfaces.canvas, surfaces.incoming, mode + ': incoming panel and canvas');
    assert.notEqual(surfaces.incoming, surfaces.outgoing, mode + ': incoming and outgoing');
    const text = readable(await contrast(page, [
      '#text', '#messages article:not(.is-current-device) .message-text',
      '#messages article.is-current-device .message-text', '#messages .message-head',
      '#messages article.is-current-device .message-text a',
    ]));

    await page.locator('#attach').click();
    await page.locator('#choose-files').hover();
    await settledLayout(page);
    const attachment = readable(await contrast(page, ['#choose-files strong', '#choose-files small']));
    await page.locator('#attach').click();

    await page.locator('#chat-more').click();
    await page.locator('#select-messages').hover();
    await settledLayout(page);
    const menus = readable(await contrast(page, ['#select-messages', '#clear-history']));
    const tags = readable(await contrast(page, [
      '#messages article:not(.is-current-device) .message-body',
      '#messages article.is-current-device .message-body', '#messages .message-head', '#select-messages',
    ], {tags: true}));
    await page.locator('#chat-more').click();
    await page.locator('#settings-button').hover();
    await settledLayout(page);
    const states = await page.evaluate(() => ({
      selected: getComputedStyle(document.querySelector('#timeline-button')).backgroundColor,
      hover: getComputedStyle(document.querySelector('#settings-button')).backgroundColor,
    }));
    assert.deepEqual(states, mode === 'dark' ? {
      selected: 'rgb(54, 59, 73)', hover: 'rgb(52, 54, 60)',
    } : {
      selected: 'rgb(205, 215, 232)', hover: 'rgb(226, 228, 233)',
    }, mode + ': painted navigation states');
    assert.notEqual(states.selected, states.hover, mode + ': selected navigation differs from hover');

    const active = await page.locator('#timeline-button').evaluate(element => ({
      current: element.getAttribute('aria-current'),
      shadow: getComputedStyle(element).boxShadow,
      leadingBorder: getComputedStyle(element).borderInlineStartWidth,
    }));
    assert.deepEqual(active, {current: 'page', shadow: 'none', leadingBorder: '0px'},
      mode + ': selected navigation uses the whole surface without a side stripe');
    await page.locator('#expiry-button').click();
    const selectedOption = page.locator('#expiry-menu [aria-checked="true"]').first();
    await selectedOption.hover();
    assert.equal(await selectedOption.evaluate(element => getComputedStyle(element).backgroundColor),
      states.selected, mode + ': hover preserves the selected menu fill');
    await selectedOption.focus();
    assert.equal(await selectedOption.evaluate(element => getComputedStyle(element).backgroundColor),
      states.selected, mode + ': keyboard focus preserves the selected menu fill');
    readable(await contrast(page, ['#expiry-menu [aria-checked="true"]'], {outline: true}), 3);
    await page.locator('#expiry-button').click();
    await page.locator('#text').focus();
    const editorBoundary = await page.locator('#text').evaluate(element => ({
      border: getComputedStyle(element).borderTopWidth,
      shadow: getComputedStyle(element).boxShadow,
      outerOutline: parseFloat(getComputedStyle(element.closest('.composer')).outlineWidth),
    }));
    assert.equal(editorBoundary.border, '0px', 'The composer has no nested field border');
    assert.equal(editorBoundary.shadow, 'none', 'The composer has no nested field shadow');
    assert.ok(editorBoundary.outerOutline >= 1, 'The outer composer retains visible focus');

    await page.locator('#settings-button').click();
    await page.locator('#profile-name:enabled').waitFor();
    assert.equal(await page.locator('#theme').inputValue(), mode);
    const settings = readable(await contrast(page, [
      '#settings-personal', '#device-preferences .settings-scope', '#theme', '#profile-name',
      '#device-preferences .appearance-preview figcaption',
    ]));
    await page.keyboard.press('Tab');
    await page.locator('#theme').focus();
    await settledLayout(page);
    const focus = await contrast(page, ['#theme'], {outline: true});
    assert.ok(focus.every(sample => sample.outlineWidth >= 2), 'Theme choice keeps a visible focus outline');
    readable(focus, 3);
    await page.locator('#text-size').selectOption('large');
    await page.locator('#density').selectOption('compact');
    await page.locator('#timeline-button').click();
    assert.equal(await page.locator('#text').inputValue(), draft);
    await page.setViewportSize({width: 320, height: 760});
    const mobile = await settledLayout(page);
    assert.equal(mobile.overflow, false, mode + ': ' + JSON.stringify(mobile));
    assert.equal(await page.locator('#text').inputValue(), draft);
    await page.setViewportSize({width: 1280, height: 840});
    await settledLayout(page);

    await page.locator('#tags-button').click();
    await page.locator('#tag-add').click();
    await page.locator('#tag-name').fill('Temporary theme sample');
    const dialog = readable(await contrast(page, ['#tag-editor-title', '#tag-name', '#tag-scope-note']));
    await page.keyboard.press('Tab');
    await page.locator('#tag-name').focus();
    await settledLayout(page);
    readable(await contrast(page, ['#tag-name'], {outline: true}), 3);
    await page.locator('#tag-editor-cancel').click();
    await page.locator('#timeline-button').click();

    await page.reload();
    await page.locator('#composer').waitFor();
    await theme(page, mode);
    assert.equal(await page.locator('#text').inputValue(), draft);
    assert.equal(await page.evaluate(() => document.documentElement.dataset.textSize), 'large');
    assert.equal(await page.evaluate(() => document.documentElement.dataset.density), 'compact');
    results.push({mode, surfaces, minimumText: text, minimumAttachment: attachment,
      minimumMenu: menus, minimumTag: tags, minimumSettings: settings, minimumDialog: dialog,
      minimumFocus: focus[0]});
  }

  await sibling.locator('#theme').selectOption('system');
  await page.emulateMedia({colorScheme: 'dark'});
  await theme(page, 'dark');
  await page.emulateMedia({colorScheme: 'light'});
  await theme(page, 'light');
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.theme')), null);
  assert.equal(await page.locator('#text').inputValue(), draft);
  t.diagnostic(JSON.stringify(results));
  assert.deepEqual(errors, []);
});
