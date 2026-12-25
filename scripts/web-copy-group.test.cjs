// A group of images is copied in one action; what the browser would put on the clipboard is read back.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture} = require('./web-test-fixture.cjs');

// 3 × 2 pixels.
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAMAAAACCAIAAAASFvFNAAAAFUlEQVR4nGNUyahgYGBgYGBgYoABABIwAQik+6jsAAAAAElFTkSuQmCC', 'base64');

test('a group copies its images together, as one picture where the browser takes one item', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions: {reducedMotion: 'reduce', locale: 'en-US'}});
  await page.evaluate(() => {
    window.copied = []; window.itemLimit = 1;
    navigator.clipboard.write = async items => {
      if (items.length > window.itemLimit) throw new DOMException('Support for multiple ClipboardItems is not implemented.', 'NotAllowedError');
      const sizes = [];
      for (const item of items) {
        const image = await createImageBitmap(await item.getType('image/png'));
        sizes.push([image.width, image.height]);
      }
      window.copied.push(sizes);
    };
  });
  await page.locator('#file').setInputFiles([
    {name: 'one.png', mimeType: 'image/png', buffer: png}, {name: 'two.png', mimeType: 'image/png', buffer: png},
    {name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('Not an image')}]);
  await page.locator('#send').click();
  const group = page.locator('#messages details.file-batch');
  await group.locator('article.message').nth(2).waitFor();
  const copy = async () => {
    await group.locator('summary').click({button: 'right'});
    const menu = page.getByRole('group', {name: 'Group actions', exact: true});
    assert.equal(await menu.getByRole('button').first().getAttribute('aria-label'), 'Copy 2 images');
    await menu.getByRole('button', {name: 'Copy 2 images', exact: true}).click();
  };
  const feedback = page.locator('.group-feedback');

  await copy();
  await feedback.filter({hasText: '2 images copied as one picture.'}).waitFor();
  assert.deepEqual(await page.evaluate(() => window.copied), [[[3, 16]]], 'Both images, 12 px apart');
  await feedback.waitFor({state: 'detached'});

  await page.evaluate(() => { window.copied = []; window.itemLimit = Infinity; });
  await copy();
  await feedback.filter({hasText: '2 images copied.'}).waitFor();
  assert.deepEqual(await page.evaluate(() => window.copied), [[[3, 2], [3, 2]]]);
  await feedback.waitFor({state: 'detached'});

  // Leaving the view while the images are still coming leaves the clipboard alone.
  let release;
  const held = new Promise(resolve => { release = resolve; });
  await page.route('**/api/v1/files/*', async route => { await held; await route.continue().catch(() => {}); });
  await page.evaluate(() => { window.copied = []; window.itemLimit = 1; });
  const asked = page.waitForRequest('**/api/v1/files/*');
  await copy();
  await asked;
  await page.locator('#settings-button').click();
  release();
  await page.unroute('**/api/v1/files/*');
  await page.locator('#timeline-button').click();
  assert.equal(await feedback.count(), 0);
  assert.deepEqual(await page.evaluate(() => window.copied), []);

  await page.evaluate(() => { window.itemLimit = 0; });
  await copy();
  await feedback.filter({hasText: "Couldn't copy the 2 images. Save the group instead."}).waitFor();
  assert.deepEqual(errors, []);
});
