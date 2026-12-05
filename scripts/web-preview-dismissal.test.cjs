// Current packaged server + real browser. Publisher metadata stays inside this fixture.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText, enableLinkPreviews} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');
const row = (page, text) => page.locator('#messages article.message').filter({hasText:text});
test('preview cancellation preserves its card; Save dismisses it across peers, reload and later edits', async t => {
  const url = 'https://github.com/max1874/ferry/issues/5', title = 'Merging my changes from downstream';
  const {page, peer, errors} = await startFixture(t, undefined, route => route.fulfill({json:{title, description:'A shared notebook for all your devices.'}}));
  await enableLinkPreviews(page);
  await sendText(page, url);
  await row(page,url).locator('ferry-link-preview strong').waitFor();
  await clickMessageAction(row(page,url), 'Edit');
  await page.locator('.edit-preview-remove').click();
  assert.equal(await page.locator('.edit-preview').count(), 0);
  await page.locator('.edit-cancel').click();
  assert.equal(await row(page,url).locator('ferry-link-preview').count(), 1, 'Cancel does not dismiss the stored preview');

  await clickMessageAction(row(page,url), 'Edit');
  await page.locator('.edit-preview-remove').click();
  await page.locator('.edit-save:enabled').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  await page.waitForFunction(() => !document.querySelector('#messages ferry-link-preview'));
  await row(peer,url).waitFor();
  await peer.waitForFunction(() => [...document.querySelectorAll('#messages article.message')].some(a => a.querySelector('.edited-by')?.textContent.includes('Edited')));
  await page.reload();
  await row(page,url).waitFor();
  assert.equal(await row(page,url).locator('ferry-link-preview').count(), 0);

  const changed = url + '\nSaved for the weekend.';
  await clickMessageAction(row(page,url), 'Edit');
  await page.locator('.edit-text').fill(changed);
  await page.locator('.edit-save').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  await clickMessageAction(row(page,url), 'Edit');
  await page.locator('.edit-text').fill(url);
  await page.locator('.edit-save').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  assert.equal(await row(page,url).locator('.message-body > .message-text').innerText(), url);
  assert.equal(await row(page,url).locator('ferry-link-preview').count(), 0, 'Restoring text never restores a dismissed preview');
  assert.deepEqual(errors, []);
});


test('dismissing a repository preview hides equivalent tokens while a distinct page keeps its own preview', async t => {
  const original = 'https://github.com/Example/notes', variant = 'https://github.com/example/notes/?tab=readme';
  const distinct = 'https://github.com/example/notes/issues/5';
  const raw = [original,variant,distinct].join('\n');
  const {page, errors} = await startFixture(t, undefined, route => route.fulfill({json:{title:'Project notes',description:'Keep useful project material together.'}}));
  await enableLinkPreviews(page);
  await sendText(page, raw);
  await row(page,original).locator('ferry-link-preview strong').first().waitFor();
  assert.equal(await row(page,original).locator('ferry-link-preview').count(), 2);
  await clickMessageAction(row(page,original), 'Edit');
  await page.getByRole('button', {name:'Remove preview for ' + original, exact:true}).click();
  assert.equal(await page.locator('.edit-preview').count(), 1);
  await page.locator('.edit-save').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  await page.reload();
  await row(page,original).waitFor();
  assert.equal(await row(page,original).locator('ferry-link-preview').count(), 1);
  assert.equal(await row(page,original).locator('ferry-link-preview').evaluate(card => card.link.href), distinct);
  assert.deepEqual(errors, []);
});
