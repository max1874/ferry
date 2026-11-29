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
  assert.ok(await box.isHidden());
  await page.locator('#send').click();
  await label.filter({hasText: 'Sending 2 of 3: second.bin'}).waitFor();
  // The first file is confirmed: its bytes count toward the whole queue, and the bar says so.
  const value = await page.locator('#send-progress-bar').evaluate(bar => bar.value);
  assert.ok(value >= MIB / (4 * MIB + 1024) - 0.01 && value <= 1, `bar at ${value}`);
  assert.match(await page.locator('#send-progress-percent').innerText(), /^\d{1,3}%$/);
  assert.equal(await page.locator('#status').innerText(), '', 'No bare Sending text beside the bar');
  assert.ok(await page.locator('#send').isDisabled());
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, 'upload-progress.png')});
  await cancel.click();
  await box.waitFor({state: 'hidden'});
  assert.match(await page.locator('#status').innerText(), /^Sending cancelled\. Sent 1 of 3; 2 still queued\./);
  assert.deepEqual(await queued(page), ['second.bin', 'third.bin']);
  release();
  await article(page, 'first.bin').waitFor();
  assert.equal(await article(page, 'second.bin').count(), 0, 'The cancelled file was not posted');
  // The same queue goes out with another explicit Send.
  assert.ok(await page.locator('#send').isEnabled());
  await page.locator('#send').click();
  await page.locator('#status').filter({hasText: 'Sent 2 files.'}).waitFor();
  await article(page, 'second.bin').waitFor(); await article(page, 'third.bin').waitFor();
  assert.ok(await box.isHidden()); assert.deepEqual(await queued(page), []);
  assert.deepEqual(errors, []);
});
