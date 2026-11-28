const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');

for (const [theme, width] of [['light', 1080], ['dark', 320]]) {
  test(`Delete uses a themed, keyboard-accessible Ferry dialog at ${width}px (${theme})`, async t => {
    const {page, peer, errors} = await startFixture(t, null, null, {
      contextOptions: {viewport: {width, height: 680}, colorScheme: theme, hasTouch: width === 320}
    });
    const native = [], writes = [];
    page.on('dialog', d => { native.push(d.message()); return d.dismiss(); });
    page.on('request', r => { if (r.method() === 'DELETE') writes.push(r.url()); });
    await sendText(page, 'Keep the harbor map until Friday.');
    const row = page.locator('#messages article.message'), peerRow = peer.locator('#messages article.message');
    await peerRow.waitFor();
    const dialog = page.getByRole('alertdialog');
    const cancel = dialog.getByRole('button', {name: 'Cancel', exact: true});
    await clickMessageAction(row, 'Delete');
    await cancel.waitFor();
    assert.ok(await dialog.evaluate(el => el.matches(':modal')));
    assert.ok(await cancel.evaluate(el => document.activeElement === el));
    assert.ok(await dialog.locator('h2').innerText());
    assert.match(await dialog.locator('p').innerText(), /all devices/i);
    const box = await dialog.boundingBox();
    assert.ok(box.x >= 0 && box.x + box.width <= width && box.y >= 0 && box.y + box.height <= 680);
    assert.ok((await cancel.boundingBox()).height >= 44);
    if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path: path.join(process.env.FERRY_SCREENSHOTS, `delete-${theme}.png`)});
    await page.keyboard.press('Tab');
    assert.equal(await page.evaluate(() => document.activeElement.id), 'app-confirm-accept');
    assert.deepEqual(writes, []);
    await page.keyboard.press('Escape');
    await dialog.waitFor({state: 'hidden'});
    assert.ok(await row.evaluate(el => document.activeElement === el));
    assert.deepEqual(writes, []);
    await clickMessageAction(row, 'Delete');
    await page.keyboard.press('Enter'); // Default is Cancel, not the destructive action.
    await dialog.waitFor({state: 'hidden'});
    assert.deepEqual(writes, []);
    await clickMessageAction(row, 'Delete');
    const accept = dialog.locator('#app-confirm-accept');
    if (width === 320) await accept.tap(); else await accept.click();
    await row.waitFor({state: 'detached'});
    await peerRow.waitFor({state: 'detached'});
    assert.equal(writes.length, 1);
    assert.deepEqual(native, []);
    assert.deepEqual(errors, []);
  });
}

test('another request cannot replace a pending choice or inherit a late close event', async t => {
  const {page} = await startFixture(t);
  await sendText(page, 'First message');
  await sendText(page, 'Second message');
  const rows = page.locator('#messages article.message');
  const [first, second] = await rows.evaluateAll(els => els.map(el => el.dataset.messageId));
  const deleted = [];
  page.on('request', r => { if (r.method() === 'DELETE') deleted.push(new URL(r.url()).pathname.split('/').pop()); });
  await clickMessageAction(rows.first(), 'Delete');
  const dialog = page.getByRole('alertdialog');
  await dialog.waitFor();
  // Inject a competing activation behind the top layer; consent is still for the first item only.
  await rows.last().locator('button[aria-label="Delete"]').evaluate(el => el.click());
  await dialog.locator('#app-confirm-accept').click();
  await page.locator(`article[data-message-id="${first}"]`).waitFor({state: 'detached'});
  assert.deepEqual(deleted, [first]);
  await clickMessageAction(rows.last(), 'Delete');
  const reopened = await dialog.evaluate(async el => {
    const closed = new Promise(resolve => el.addEventListener('close', resolve, {once: true}));
    el.querySelector('#app-confirm-cancel').click();
    document.querySelector('#messages button[aria-label="Delete"]').click();
    await closed; // The previous dialog's delayed close must not cancel the new one.
    return el.open;
  });
  assert.ok(reopened);
  await dialog.locator('#app-confirm-accept').click();
  await rows.waitFor({state: 'detached'});
  assert.deepEqual(deleted, [first, second]);
});
