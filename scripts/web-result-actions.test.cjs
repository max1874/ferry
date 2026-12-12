// The packaged server owns results, versions and writes. These journeys use
// old originals outside the loaded chat, not a synthetic mirror of its rows.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture} = require('./web-test-fixture.cjs');
const {clickChatAction, clickMessageAction} = require('../internal/webui/test-actions.cjs');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');
const article = (page, root, id) => page.locator(root + ' article[data-message-id="' + id + '"]');
const roots = {favorites:'#favorites-results', search:'#search-results', tags:'#timeline-filter-results', types:'#timeline-filter-results'};

async function api(page, pathname, method = 'GET', body) {
  return page.evaluate(async ({pathname, method, body}) => {
    const response = await fetch(pathname, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
      'Content-Type':'application/json'}, ...(body === undefined ? {} : {body:JSON.stringify(body)})});
    return {status:response.status, body:await response.json()};
  }, {pathname, method, body});
}
async function seed(page) {
  const messages = [];
  for (const text of ['Crossing first: **https://crossing.example.invalid/first**', 'Crossing second: https://crossing.example.invalid/second']) {
    const result = await api(page, '/api/v1/messages/text', 'POST', {text});
    assert.equal(result.status, 201); messages.push(result.body);
  }
  const tag = await api(page, '/api/v1/tags', 'POST', {name:'Crossing', color:'teal', scope:'all'});
  assert.equal(tag.status, 201);
  assert.equal((await api(page, '/api/v1/messages/tags', 'POST', {message_ids:messages.map(m => m.id), add:[tag.body.id], remove:[]})).status, 200);
  for (const m of messages) assert.equal((await api(page, '/api/v1/messages/' + m.id + '/favorite', 'PUT', {favorite:true})).status, 200);
  const destination = await api(page, '/api/v1/timelines', 'POST', {name:'Reading later'});
  assert.equal(destination.status, 201);
  for (let n=0; n<55; n++) assert.equal((await api(page, '/api/v1/messages/text', 'POST', {text:'Recent note ' + n})).status, 201);
  await page.reload();
  await page.locator('#messages article').first().waitFor();
  for (const m of messages) assert.equal(await article(page, '#messages', m.id).count(), 0, 'The result is older than the loaded chat');
  await page.locator('#text').fill('Keep this unsent draft');
  return {messages, tag:tag.body.id, destination:destination.body.id};
}
async function openResults(page, kind, f) {
  if (kind === 'favorites') await page.locator('#chat-favorites').click();
  else if (kind === 'search') {
    await page.locator('#chat-search').click();
    await page.locator('#search-query').fill('Crossing');
    await page.locator('#search-submit').click();
  } else {
    const id = kind === 'tags' ? '#timeline-tag-filter' : '#timeline-filter';
    await page.locator(id).click();
    await page.locator(id + '-menu [data-value="' + (kind === 'tags' ? f.tag : 'link') + '"]').click();
    await page.keyboard.press('Escape');
  }
  const root = roots[kind];
  for (const m of f.messages) await article(page, root, m.id).waitFor();
  return root;
}
async function select(page, root, ids) {
  await clickChatAction(page, '#select-messages');
  for (const id of ids) await article(page, root, id).locator('.recall-choice').check();
}
async function action(page, label) {
  await page.locator('#selection-actions').click();
  await page.locator('#selection-actions-menu').getByRole('button', {name:label, exact:true}).click();
}
const feedback = (page, text) => page.locator('#recall-result').filter({hasText:text}).waitFor();
const checked = (page, root) => page.locator(root + ' .recall-choice:checked').evaluateAll(es => es.map(e => e.closest('article').dataset.messageId));

for (const kind of ['favorites','search','tags','types']) test(kind + ': right-click and selection act on older result originals in conversation order', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, kind, f);
  const row = article(page, root, f.messages[1].id);
  await row.locator('.message-body').click({button:'right'});
  const menu = row.getByRole('group', {name:'Message actions'});
  await menu.waitFor();
  for (const label of ['Reply','Copy','Forward','Remove from favorites','Tags','Edit','Delete','Select messages']) {
    assert.equal(await menu.getByRole('button', {name:label, exact:true}).isVisible(), true, label);
  }
  await menu.getByRole('button', {name:'Select messages', exact:true}).click();
  assert.equal(await page.locator('#selection-count').innerText(), '1 selected');
  await article(page, root, f.messages[0].id).locator('.recall-choice').check();
  assert.deepEqual(await checked(page, root), [f.messages[1].id, f.messages[0].id], 'Display remains newest first');
  await page.evaluate(() => {
    document.execCommand = command => {
      if (command !== 'copy') return false;
      window.copiedResults = [...document.querySelectorAll('textarea')].find(e => e.style.top === '-1000px')?.value;
      return true;
    };
  });
  await action(page, 'Copy');
  assert.equal(await page.evaluate(() => window.copiedResults), f.messages.map(m => m.text).join('\n\n'));
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft');
  assert.equal(await page.locator('#composer').isHidden(), true);
  for (const m of f.messages) assert.equal(await article(page, '#messages', m.id).count(), 0);
  const writes = [];
  await page.route('**/api/v1/timelines/' + f.destination + '/messages/forward', route => {
    writes.push(route.request().postDataJSON().source_message_id); return route.continue();
  });
  await action(page, 'Forward');
  await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.deepEqual(writes, f.messages.map(m => m.id));
  assert.deepEqual(await checked(page, root), []);
  assert.equal(await page.locator('#cancel-selection').isVisible(), true);
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft');
  assert.deepEqual(errors, []);
});

test('Favorites counts acknowledged removals even when every selected row leaves the view', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'favorites', f);
  await select(page, root, f.messages.map(m => m.id));
  await action(page, 'Remove from favorites');
  await decideConfirmation(page);
  await feedback(page, 'Updated favorites for 2 of 2 messages.');
  assert.equal(await page.locator(root + ' article').count(), 0);
  assert.equal(await page.locator('#selection-count').innerText(), '0 selected');
  assert.equal(await page.locator('#cancel-selection').isVisible(), true);
  assert.equal(await page.locator('#selection-feedback').isVisible(), true);
  for (const m of f.messages) assert.equal((await api(page, '/api/v1/messages?history=timeline&before=' + (m.sequence+1) + '&limit=1')).body.messages[0].id, m.id);
  assert.deepEqual(errors, []);
});

test('removing the matched tag reconciles result selection after the atomic acknowledgement', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'tags', f);
  await select(page, root, f.messages.map(m => m.id));
  await action(page, 'Tags');
  const pending = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname.endsWith('/messages/tags'));
  await page.locator('#selection-actions-menu').getByRole('button', {name:'Remove Crossing', exact:true}).click();
  const response = await pending;
  assert.deepEqual(response.request().postDataJSON().message_ids, f.messages.map(m => m.id));
  await feedback(page, 'Updated tags for 2 selected messages.');
  assert.equal(await page.locator(root + ' article').count(), 0);
  assert.equal(await page.locator('#selection-count').innerText(), '0 selected');
  assert.equal(await page.locator('#selection-feedback').isVisible(), true);
  assert.deepEqual(errors, []);
});

test('a new search retires a delete decision and an old row control cannot write through the hidden chat', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'search', f);
  const first = article(page, root, f.messages[0].id);
  await first.evaluate(row => { window.oldResultDelete = row.querySelector('[aria-label="Delete"]'); });
  await select(page, root, [f.messages[0].id]);
  await page.locator('#recall-selected').click();
  await page.locator('#app-confirm-dialog').waitFor();
  // A queued form submission can arrive while a confirmation is being retired.
  await page.evaluate(() => {
    document.getElementById('search-query').value = 'Recent';
    document.getElementById('search-form').requestSubmit();
  });
  await page.locator('#app-confirm-dialog').waitFor({state:'hidden'});
  await page.locator('#search-heading').filter({hasText:'Recent'}).waitFor();
  assert.equal(await page.locator('#cancel-selection').isHidden(), true);
  const writes = [];
  page.on('request', r => { if (r.method() === 'DELETE') writes.push(r.url()); });
  await page.evaluate(() => window.oldResultDelete.click());
  assert.equal(await page.locator('#app-confirm-dialog').isHidden(), true);
  assert.deepEqual(writes, []);
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft');
  assert.deepEqual(errors, []);
});

test('filtered Delete retry uses only failed originals and retains the results context', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'types', f);
  const ids = f.messages.map(m => m.id), writes = [];
  let reject = true;
  await page.route(url => /\/messages\/[a-f0-9]{32}$/.test(url.pathname), route => {
    if (route.request().method() !== 'DELETE') return route.continue();
    const id = new URL(route.request().url()).pathname.split('/').at(-1); writes.push(id);
    if (id === ids[1] && reject) { reject = false; return route.fulfill({status:500,json:{error:{message:'Try this original again'}}}); }
    return route.continue();
  });
  await select(page, root, ids);
  await page.locator('#recall-selected').click(); await decideConfirmation(page);
  await feedback(page, 'Deleted 1 of 2. 1 failed.');
  assert.deepEqual(await checked(page, root), [ids[1]]);
  assert.equal(await page.locator('#recall-selected').innerText(), 'Retry');
  await page.locator('#recall-selected').click(); await decideConfirmation(page);
  await feedback(page, 'Deleted 1 of 1.');
  assert.deepEqual(writes, [ids[0], ids[1], ids[1]]);
  assert.equal(await page.locator('#timeline-filter-panel').isVisible(), true);
  assert.equal(await page.locator('#selection-count').innerText(), '0 selected');
  assert.deepEqual(errors, []);
});

test('result Edit and Reply deliberately open the original while preserving the composer draft', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'favorites', f);
  await clickMessageAction(article(page, root, f.messages[0].id), 'Edit');
  const original = article(page, '#messages', f.messages[0].id);
  await original.locator('.message-editor').waitFor();
  assert.equal(await original.locator('textarea').inputValue(), f.messages[0].text);
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft');
  await original.locator('.edit-cancel').click();
  await openResults(page, 'search', f);
  await clickMessageAction(article(page, '#search-results', f.messages[1].id), 'Reply');
  await page.locator('#reply-quote').waitFor();
  assert.equal(await page.locator('#reply-excerpt').innerText(), f.messages[1].text);
  assert.equal(await page.locator('#text').inputValue(), 'Keep this unsent draft');
  assert.equal(await page.locator('#conversation').isVisible(), true);
  assert.deepEqual(errors, []);
});

test('320px result selection keeps keyboard and touch controls inside the viewport', async t => {
  const {page, errors} = await startFixture(t, null, null, {contextOptions:{viewport:{width:320,height:640},hasTouch:true,isMobile:true}});
  const f = await seed(page), root = await openResults(page, 'favorites', f);
  await article(page, root, f.messages[0].id).press('Shift+F10');
  await article(page, root, f.messages[0].id).getByRole('button', {name:'Select messages', exact:true}).tap();
  await page.locator('#selection-actions').tap();
  for (const id of ['selection-count','cancel-selection','selection-actions','recall-selected','selection-actions-menu']) {
    const rect = await page.locator('#' + id).boundingBox();
    assert.ok(rect && rect.x >= 0 && rect.x + rect.width <= 320 && rect.y >= 0 && rect.y + rect.height <= 640, id + ': ' + JSON.stringify(rect));
  }
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.keyboard.press('Escape');
  await page.locator('#cancel-selection').tap();
  assert.equal(await page.locator('#favorites-back').isVisible(), true);
  assert.deepEqual(errors, []);
});

const deferred = () => { let resolve; const promise = new Promise(r => {resolve=r;}); return {promise,resolve}; };

test('an individual Forward settles its acknowledged write after the source leaves Favorites', async t => {
  const {page, peer, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'favorites', f);
  const held = deferred(), release = deferred();
  t.after(() => release.resolve());
  let writes = 0;
  await page.route('**/api/v1/timelines/' + f.destination + '/messages/forward', async route => {
    writes++;
    const response = await route.fetch(); held.resolve(); await release.promise;
    return route.fulfill({response});
  });
  await clickMessageAction(article(page, root, f.messages[0].id), 'Forward');
  await page.locator('#forward-send:enabled').click(); await held.promise;
  assert.equal((await api(peer, '/api/v1/messages/' + f.messages[0].id + '/favorite', 'PUT', {favorite:false})).status, 200);
  await page.evaluate(() => pager.refresh());
  await article(page, root, f.messages[0].id).waitFor({state:'detached'});
  release.resolve();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  await feedback(page, 'Forwarded to Reading later.');
  assert.equal(writes, 1);
  assert.deepEqual(errors, []);
});

test('background stops a confirmed Delete after its current receipt and leaves remaining result IDs retryable', async t => {
  const {page, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'types', f);
  const held = deferred(), release = deferred(), writes = [];
  t.after(() => release.resolve());
  await page.route(url => /\/messages\/[a-f0-9]{32}$/.test(url.pathname), async route => {
    if (route.request().method() !== 'DELETE') return route.continue();
    writes.push(new URL(route.request().url()).pathname.split('/').at(-1));
    const response = await route.fetch(); held.resolve(); await release.promise;
    return route.fulfill({response});
  });
  await select(page, root, f.messages.map(m => m.id));
  await page.locator('#recall-selected').click(); await decideConfirmation(page); await held.promise;
  // Exercise the same lifecycle event with a deterministic in-flight response.
  await page.evaluate(() => { Object.defineProperty(document,'hidden',{configurable:true,value:true}); document.dispatchEvent(new Event('visibilitychange')); });
  release.resolve();
  await feedback(page, 'Deleted 1 of 2. 1 not sent.');
  await page.evaluate(() => { delete document.hidden; document.dispatchEvent(new Event('visibilitychange')); });
  assert.deepEqual(writes, [f.messages[0].id]);
  assert.equal(await page.locator('#recall-selected').isEnabled(), true);
  assert.equal(await page.locator('#cancel-selection').innerText(), 'Cancel');
  assert.deepEqual(await checked(page, root), [f.messages[1].id]);
  assert.deepEqual(errors, []);
});

test('filter refresh ends selection and retires its context while keeping the query', async t => {
  const {page, peer, errors} = await startFixture(t);
  const f = await seed(page), root = await openResults(page, 'types', f);
  await select(page, root, [f.messages[0].id]);
  assert.equal((await api(peer, '/api/v1/messages/text', 'POST', {text:'New crossing https://crossing.example.invalid/new'})).status, 201);
  await page.evaluate(() => pager.refresh());
  await page.locator('#timeline-filter-refresh').click();
  await article(page, root, f.messages[0].id).waitFor();
  assert.equal(await page.locator('#cancel-selection').isHidden(), true);
  assert.deepEqual(await checked(page, root), []);
  assert.equal(await page.locator('#timeline-filter-panel').isVisible(), true);
  assert.deepEqual(errors, []);
});

test('a result group selects only the represented matching files and never its hidden chat siblings', async t => {
  const {page, errors} = await startFixture(t);
  const batch = 'ac'.repeat(16), messages = [];
  const origin = new URL(page.url()).origin;
  const token = await page.evaluate(() => localStorage.getItem('ferry_device_token'));
  for (const name of ['Crossing one.txt','Unrelated sibling.txt','Crossing two.txt']) {
    const r = await page.request.post(origin + '/api/v1/messages/file', {
      headers:{Authorization:'Bearer ' + token,'X-Ferry-Batch-ID':batch},
      multipart:{file:{name,mimeType:'text/plain',buffer:Buffer.from(name)}},
    });
    assert.equal(r.status(),201); messages.push(await r.json());
  }
  await page.evaluate(() => pager.refresh());
  await page.locator('#chat-search').click();
  await page.locator('#search-query').fill('Crossing');
  await page.locator('#search-submit').click();
  const root = '#search-results', group = page.locator(root + ' .file-batch');
  await group.waitFor();
  assert.equal(await group.locator('article.message').count(),2);
  await group.locator('summary').click({button:'right'});
  await page.getByRole('group',{name:'Group actions',exact:true}).getByRole('button',{name:'Select messages',exact:true}).click();
  assert.deepEqual(new Set(await checked(page,root)), new Set([messages[0].id,messages[2].id]));
  assert.equal(await page.locator('#selection-count').innerText(),'2 selected');
  assert.equal(await page.locator('#messages .recall-choice:checked').count(),0);
  assert.deepEqual(errors,[]);
});
