// Forwarding against the packaged server and a real browser.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText} = require('./web-test-fixture.cjs');
const {clickMessageAction} = require('../internal/webui/test-actions.cjs');
const row = (page, text) => page.locator('#messages article.message').filter({hasText:text});
async function api(page, path, method = 'GET', body) {
  return page.evaluate(async ({path, method, body}) => {
    const response = await fetch(path, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      ...(body ? {'Content-Type':'application/json'} : {})}, ...(body ? {body:JSON.stringify(body)} : {})});
    return {status:response.status, body:await response.json()};
  }, {path, method, body});
}

test('Forward appears with another timeline, copies only to its chosen destination and keeps the current draft', async t => {
  const {page, errors} = await startFixture(t);
  const original = 'Take this note to the project timeline.';
  await sendText(page, original);
  assert.equal(await row(page,original).locator('.forward-action').isHidden(), true);
  const created = await api(page, '/api/v1/timelines', 'POST', {name:'Weekend plans'});
  assert.equal(created.status, 201);
  await page.evaluate(() => timelines.refresh(true));
  await page.locator('#text').fill('Keep this unsent draft.');
  await clickMessageAction(row(page,original), 'Forward');
  assert.deepEqual(await page.locator('#forward-timeline option').evaluateAll(options => options.map(o=>o.value)), [created.body.id]);
  assert.equal((await page.locator('#forward-dialog').innerText()).includes(original), false);
  await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft.');
  assert.equal(await row(page,original).count(), 1);
  const destination = await api(page, '/api/v1/timelines/' + created.body.id + '/messages?history=timeline&limit=50');
  assert.equal(destination.status, 200);
  assert.deepEqual(destination.body.messages.map(m=>m.text), [original]);
  assert.deepEqual(errors, []);
});
