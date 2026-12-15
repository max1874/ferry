// Capture the untouched upstream composer with the same fixture as the PR's
// Light/Dark space test. Build ce377d07 separately; never substitute a PR revision.
// FERRY_BIN=/tmp/ferry-before FERRY_CAPTURE_SOURCE=/path/to/upstream \
// FERRY_SCREENSHOTS=/tmp/composer-before FERRY_CHROMIUM=/path/to/chromium \
// FERRY_BROWSER_DRIVER=/path/to/playwright node scripts/capture-composer-before.cjs
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {createHash} = require('node:crypto');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

const baseline = 'ce377d0795f7665b83c8f5d5a668a06484d04855';
const baselineAssetsSha256 = 'a53dc19539364146dc82179e8c85eb8dc7282e73b2a1a6eed548f6473fa093a0';
const output = process.env.FERRY_SCREENSHOTS, source = process.env.FERRY_CAPTURE_SOURCE;
assert.ok(output && source && process.env.FERRY_BIN, 'Set FERRY_SCREENSHOTS, FERRY_CAPTURE_SOURCE and FERRY_BIN');
const digest = bytes => createHash('sha256').update(bytes).digest('hex');

(async () => {
  await fs.mkdir(output, {recursive: true});
  const cleanup = [];
  try {
    const {page, peer, errors} = await startFixture({after: callback => cleanup.push(callback)}, null, null, {
      contextOptions: {viewport: {width: 390, height: 840}, reducedMotion: 'reduce', locale: 'en-US', hasTouch: true},
    });
    const assets = [];
    async function visit(directory) {
      for (const entry of await fs.readdir(directory, {withFileTypes: true})) {
        const filename = path.join(directory, entry.name);
        if (entry.isDirectory()) await visit(filename);
        else if (entry.isFile()) assets.push({path: path.relative(source, filename).split(path.sep).join('/'),
          sha256: digest(await fs.readFile(filename))});
      }
    }
    await visit(path.join(source, 'internal/webui/assets'));
    assets.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
    const assetsSha256 = digest(assets.map(file => file.path + '\0' + file.sha256 + '\n').join(''));
    assert.equal(assetsSha256, baselineAssetsSha256, 'FERRY_CAPTURE_SOURCE must contain the untouched ce377d07 assets');
    // Prove the server serves this checkout's composer assets, without overlays.
    for (const name of ['app.css', 'composer-layout.js', 'timeline-interactions.js']) {
      const response = await page.request.get(new URL('/' + name, page.url()).href);
      assert.equal(response.status(), 200);
      assert.equal(digest(await response.body()), digest(await fs.readFile(path.join(source, 'internal/webui/assets', name))));
    }
    await sendText(peer, 'The route notes are ready for the next crossing.');
    await page.locator('#messages .message-text').filter({hasText: 'The route notes are ready for the next crossing.'}).waitFor();
    await page.bringToFront();
    const records = [];
    for (const theme of ['light', 'dark']) {
      await page.setViewportSize({width: 390, height: 840});
      await page.locator('#settings-button').click();
      await page.locator('#theme').selectOption(theme);
      await page.locator('#timeline-button').click();
      await page.waitForFunction(theme => getComputedStyle(document.body).backgroundColor ===
        (theme === 'light' ? 'rgb(245, 245, 247)' : 'rgb(24, 25, 28)'), theme);
      for (const width of [390, 1280]) {
        await page.setViewportSize({width, height: 840});
        await page.locator('#composer').evaluate(form => {
          if (form.contains(document.activeElement)) document.activeElement.blur();
        });
        await page.evaluate(async () => {
          await document.fonts.ready;
          for (let n = 0; n < 4; n++) await new Promise(requestAnimationFrame);
        });
        assert.equal(await page.locator('#text').inputValue(), '');
        assert.equal(await page.locator('#text').getAttribute('placeholder'), 'Send to other devices');
        assert.equal(await page.locator('#send').isVisible(), true);
        const state = width === 390 ? 'resting-narrow' : 'wide';
        const file = 'composer-' + theme + '-' + state + '.png';
        await page.screenshot({path: path.join(output, file), animations: 'disabled'});
        const geometry = await page.evaluate(() => {
          const input = document.querySelector('#text'), composer = document.querySelector('#composer'), style = getComputedStyle(input);
          return {layout: composer.className, viewport: {width: innerWidth, height: innerHeight},
            composer: composer.getBoundingClientRect().toJSON(), editor: input.getBoundingClientRect().toJSON(),
            usableWidth: input.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight),
            placeholder: input.placeholder, focused: document.activeElement === input,
            send: document.querySelector('#send').getBoundingClientRect().toJSON()};
        });
        const bytes = await fs.readFile(path.join(output, file));
        records.push({file, theme, state, geometry, bytes: bytes.length, sha256: digest(bytes)});
        console.log('Captured ' + file);
      }
    }
    assert.deepEqual(errors, []);
    await fs.writeFile(path.join(output, 'manifest.json'), JSON.stringify({
      source: baseline, renderer: await page.context().browser().version(),
      binarySha256: digest(await fs.readFile(process.env.FERRY_BIN)),
      assetsSha256,
      assets, records,
    }, null, 2) + '\n');
  } finally {
    for (const close of cleanup.reverse()) await close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
