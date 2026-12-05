// Current packaged server + real browser. Publisher metadata stays inside this fixture.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');
const row = (page, text) => page.locator('#messages article.message').filter({hasText:text});
async function openEditHistory(page, message) {
  assert.equal(await message.locator('.history-action').count(), 0, 'History stays inside the editor without a separate message action');
  await clickMessageAction(message, 'Edit');
  await page.locator('.edit-history summary').click();
}
async function api(page, path, method = 'GET', body) {
  return page.evaluate(async ({path, method, body}) => {
    const response = await fetch(path, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      ...(body ? {'Content-Type':'application/json'} : {})}, ...(body ? {body:JSON.stringify(body)} : {})});
    return {status:response.status, body:await response.json()};
  }, {path, method, body});
}

test('history restores an older version only to the draft and publishes it as a new edit on Save', async t => {
  const {page, peer, errors} = await startFixture(t);
  const original = 'Weekend checklist', changed = original + '\nBring a camera.';
  await sendText(page, original);
  await clickMessageAction(row(page,original), 'Edit');
  await page.locator('.edit-text').fill(changed);
  await page.locator('.edit-save').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  await openEditHistory(page, row(page,original));
  await page.locator('.edit-history-list li').filter({hasText:'Original version'}).getByRole('button', {name:'Restore to editor'}).click();
  assert.equal(await page.locator('.edit-text').inputValue(), original);
  assert.equal(await row(page,original).locator('.message-body > .message-text').innerText(), changed);
  await page.locator('.edit-cancel').click();
  assert.equal(await row(page,original).locator('.message-body > .message-text').innerText(), changed);
  await openEditHistory(page, row(page,original));
  await page.locator('.edit-history-list li').filter({hasText:'Original version'}).getByRole('button', {name:'Restore to editor'}).click();
  await page.locator('.edit-save').click();
  await page.locator('.message-editor').waitFor({state:'detached'});
  assert.equal(await row(page,original).locator('.message-body > .message-text').innerText(), original);
  const id = await row(page,original).getAttribute('data-message-id');
  const history = await api(page, '/api/v1/messages/' + id + '/text-history');
  assert.deepEqual(history.body.revisions.map(r => r.text), [original, changed, original]);
  assert.ok(history.body.revisions[0].edit_sequence > history.body.revisions[1].edit_sequence);
  await row(peer,original).waitFor();
  assert.deepEqual(errors, []);
});

test('a failed or late history read cannot replace a draft or publish a restored version', async t => {
  const {page, errors} = await startFixture(t);
  await sendText(page, 'First saved note');
  await sendText(page, 'Second saved note');
  const firstID = await row(page,'First saved note').getAttribute('data-message-id');
  const path = '**/messages/' + firstID + '/text-history?*';
  await page.route(path, route => route.fulfill({status:404, json:{error:{code:'not_found',message:'History unavailable'}}}));
  await openEditHistory(page, row(page,'First saved note'));
  await page.locator('.edit-history .edit-status').filter({hasText:'Could not read edit history'}).waitFor();
  await page.locator('.edit-text').fill('My unsaved first draft');
  assert.equal(await page.locator('.edit-save').isEnabled(), true, 'History failure does not block an ordinary edit');
  await page.locator('.edit-cancel').click();
  await page.unroute(path);
  let release, reached;
  const held = new Promise(resolve => { release = resolve; });
  const started = new Promise(resolve => { reached = resolve; });
  await page.route(path, async route => {
    reached();
    await held;
    await route.fulfill({json:{message_id:firstID,current_edit_sequence:0,
      revisions:[{edit_sequence:0,text:'First saved note',edited_by:'Device'}],has_more:false,next_before:0}}).catch(()=>{});
  });
  await openEditHistory(page, row(page,'First saved note'));
  await started;
  await page.locator('.edit-cancel').click();
  await clickMessageAction(row(page,'Second saved note'), 'Edit');
  await page.locator('.edit-text').fill('My second draft stays here');
  release();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  assert.equal(await page.locator('.edit-text').inputValue(), 'My second draft stays here');
  assert.equal(await page.locator('.edit-history-list li').count(), 0);
  const history = await api(page, '/api/v1/messages/' + firstID + '/text-history');
  assert.equal(history.body.revisions[0].text, 'First saved note');
  assert.deepEqual(errors, []);
});
