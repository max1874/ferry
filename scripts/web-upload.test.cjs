// Upload progress and Cancel in an ordinary timeline, against the packaged server (FERRY_BIN).
// node --test scripts/web-upload.test.cjs
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');

const MIB = 1024 * 1024;
const file = (name, size) => ({name, mimeType: 'application/octet-stream', buffer: Buffer.alloc(size, 7)});
const article = (p, text) => p.locator('#messages article.message').filter({hasText: text});
const queued = p => p.locator('#attachment-queue .file-name').allTextContents();

test('a file send shows its progress and can be cancelled; the rest stays queued for another Send', async t => {
  const {page, errors} = await startFixture(t);
  // Hold the second upload so the bar can be read and cancelled mid-send. The held request never
  // reaches the server, as when a cancelled upload's connection closes before its body is complete.
  let uploads = 0, release = () => {};
  await page.route('**/api/v1/messages/file', async route => {
    if (++uploads !== 2) return route.continue();
    await new Promise(resolve => { release = resolve; });
    try { await route.abort(); } catch { /* The page already cancelled this request. */ }
  });
  await page.locator('#file').setInputFiles([file('first.bin', MIB), file('second.bin', 3 * MIB), file('third.bin', 1024)]);
  assert.deepEqual(await queued(page), ['first.bin', 'second.bin', 'third.bin']);
  const box = page.locator('#send-progress'), label = page.locator('#send-progress-label'), cancel = page.locator('#send-cancel');
  assert.ok(await box.isHidden()); assert.ok(await cancel.isHidden());
  await page.locator('#text').fill('Words for all three');
  await page.locator('#send').click();
  await label.filter({hasText: 'Sending 2 of 3: second.bin'}).waitFor();
  assert.equal(await page.evaluate(() => tilePreviews.size), 2, 'A confirmed file keeps no preview');
  // The first file is confirmed and gone; the ring lies on the one in flight and no other.
  const ring = page.locator('#attachment-queue .file-progress').filter({visible: true});
  assert.equal(await ring.count(), 1); assert.deepEqual(await queued(page), ['second.bin', 'third.bin']);
  assert.match(await ring.getAttribute('aria-valuenow'), /^\d{1,3}$/);
  assert.equal(await page.locator('#status').innerText(), '', 'No bare Sending text beside the tiles');
  assert.ok(await page.locator('#send').isDisabled()); assert.ok(await page.locator('#text').isDisabled());
  const [stop, send] = await page.evaluate(() => ['#send-cancel', '#send'].map(id => document.querySelector(id).getBoundingClientRect().toJSON()));
  assert.ok(Math.abs(stop.x - send.x) <= 1 && Math.abs(stop.y - send.y) <= 1, 'Stop takes the place of Send');
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'upload-progress.png')});
  await cancel.click();
  await box.waitFor({state: 'hidden'});
  assert.match(await page.locator('#status').innerText(), /^Sending cancelled\. Sent 1 of 3; 2 still queued\./);
  assert.deepEqual(await queued(page), ['second.bin', 'third.bin']);
  assert.equal(await page.locator('#text').inputValue(), 'Words for all three', 'The text waits for its files');
  release();
  await article(page, 'first.bin').waitFor();
  assert.equal(await article(page, 'second.bin').count(), 0, 'The cancelled file was not posted');
  // The same queue goes out with another explicit Send.
  assert.ok(await page.locator('#send').isEnabled());
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Sent 2 files.'}).waitFor();
  await article(page, 'second.bin').waitFor(); await article(page, 'third.bin').waitFor();
  assert.ok(await box.isHidden()); assert.deepEqual(await queued(page), []);
  await article(page, 'Words for all three').waitFor();
  assert.equal(await page.locator('#text').inputValue(), '');
  assert.deepEqual(errors, []);
});

test('the text follows its files; refused, it stays for a retry that sends nothing twice', async t => {
  const {page, errors} = await startFixture(t);
  const writes = [];
  let refuse = true;
  page.on('request', request => { if (request.method() === 'POST' && request.url().includes('/api/v1/messages/')) writes.push(new URL(request.url()).pathname.split('/').pop()); });
  await page.route('**/api/v1/messages/text', route => refuse ? route.fulfill({status: 503, json: {error: {code: 'unavailable', message: 'Disk busy'}}}) : route.continue());
  const input = page.locator('#text'), files = [file('one.bin', 1024), file('two.bin', 1024)];

  // Text the server must refuse holds its files back.
  await page.locator('#file').setInputFiles(files);
  await input.fill('x'.repeat(65537)); await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Text is limited to 64 KiB'}).waitFor();
  assert.deepEqual(writes, []); assert.equal((await queued(page)).length, 2);

  await input.fill('After both'); await input.press('Enter');
  await page.locator('#status').filter({hasText: 'The files were sent, but not your text: Disk busy'}).waitFor();
  assert.deepEqual(writes, ['file', 'file', 'text']); assert.deepEqual(await queued(page), []);
  assert.equal(await input.inputValue(), 'After both');
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'text', 'Typing goes on where it was');
  refuse = false;
  await input.press('Enter');
  await article(page, 'After both').waitFor();
  assert.deepEqual(writes, ['file', 'file', 'text', 'text']); assert.equal(await input.inputValue(), '');
  assert.deepEqual(errors, []);
});
