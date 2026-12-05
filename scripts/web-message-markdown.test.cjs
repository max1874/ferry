// Ordinary-message integration: every reading surface uses the same Markdown
// body, while source-bearing actions keep the exact posted text.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {startFixture, sendText, enableLinkPreviews} = require('./web-test-fixture.cjs');
const {clickMessageAction, openChatView} = require('../internal/webui/test-actions.cjs');

test('ordinary Markdown survives edit, quotes, Copy and Forward across all reading surfaces', async t => {
  const {page, errors, previewRequests} = await startFixture(t);
  const raw = ['# Shared **plan**', '', '> Notes for *tomorrow*', '', '- [x] Reviewed', '- [ ] Pack', '',
    '| Item | State |', '| --- | --- |', '| ~~old~~ | **ready** |', '', '[Guide][guide]', '',
    '[guide]: https://docs.example.org/guide', '', 'Literal: \\*star\\*'].join('\n');
  await page.locator('#text').fill(raw);
  assert.equal(await page.locator('#text').inputValue(), raw);
  await sendText(page, raw);
  const message = page.locator('#messages article.message'), id = await message.getAttribute('data-message-id');
  const original = page.locator('#messages article[data-message-id="' + id + '"]');
  async function rich(row) {
    await row.getByRole('heading', {name:'Shared plan'}).waitFor();
    assert.equal(await row.locator('blockquote em').textContent(), 'tomorrow');
    assert.equal(await row.locator('input[type=checkbox]:disabled').count(), 2);
    assert.equal(await row.locator('td del').textContent(), 'old');
    assert.equal(await row.getByRole('link', {name:'Guide', exact:true}).getAttribute('href'), 'https://docs.example.org/guide');
  }
  await rich(original);
  await page.evaluate(() => {
    document.execCommand = () => {
      if (document.body.dataset.denyCopy) return false;
      document.body.dataset.copied = document.activeElement.value; return true;
    };
  });
  await clickMessageAction(original, 'Copy');
  assert.equal(await page.locator('body').getAttribute('data-copied'), raw);
  await page.locator('body').evaluate(el => { el.dataset.denyCopy = '1'; });
  await clickMessageAction(original, /^(Copy|Copied)$/);
  assert.equal(await page.evaluate(() => getSelection().toString()), raw);
  await page.locator('#text').focus(); await rich(original);

  await clickMessageAction(original, 'Edit');
  assert.equal(await original.locator('.edit-text').inputValue(), raw);
  const edited = raw + '\n\n**Saved revision**';
  await original.locator('.edit-text').fill(edited); await original.locator('.edit-save').click();
  await original.locator('.message-editor').waitFor({state:'detached'});
  await original.locator('.message-text strong').filter({hasText:'Saved revision'}).waitFor();
  await clickMessageAction(original, 'Edit');
  assert.equal(await original.locator('.edit-text').inputValue(), edited);
  await original.locator('.edit-cancel').click();
  await clickMessageAction(original, 'Reply');
  assert.equal(await page.locator('#reply-excerpt').textContent(), edited);
  await sendText(page, '**Acknowledged**');
  const reply = page.locator('#messages article.message').filter({has:page.locator('.reply-ref')});
  assert.equal(await reply.locator('.reply-ref-excerpt').textContent(), edited);
  assert.equal(await reply.locator('.message-text strong').textContent(), 'Acknowledged');

  await clickMessageAction(original, 'Add to favorites');
  await openChatView(page, 'search'); await page.locator('#search-query').fill('**plan**');
  await page.locator('#search-submit').click();
  await rich(page.locator('#search-results article[data-message-id="' + id + '"]'));
  await openChatView(page, 'favorites');
  const favorite = page.locator('#favorites-results article[data-message-id="' + id + '"]');
  await rich(favorite);
  for (const theme of ['light', 'dark']) {
    await page.emulateMedia({colorScheme:theme}); await page.setViewportSize({width:360,height:760});
    assert.ok(await favorite.locator('.message-body, .message-markdown > *, .markdown-table').evaluateAll(nodes =>
      nodes.every(node => node.getBoundingClientRect().right <= innerWidth + 1)));
  }
  await page.setViewportSize({width:1280,height:840});
  await page.locator('#timeline-button').click(); await page.locator('#timeline-filter').click();
  await page.locator('#timeline-filter-menu [data-value="link"]').click(); await page.keyboard.press('Escape');
  await rich(page.locator('#timeline-filter-results article[data-message-id="' + id + '"]'));
  await page.locator('#timeline-filter-reset').click();

  async function api(path, method = 'GET', body) {
    return page.evaluate(async ({path, method, body}) => {
      const response = await fetch(path, {method, headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'),
        ...(body ? {'Content-Type':'application/json'} : {})}, ...(body ? {body:JSON.stringify(body)} : {})});
      if (!response.ok) throw new Error('Fixture API failed: ' + response.status);
      return response.json();
    }, {path, method, body});
  }
  const room = await api('/api/v1/timelines', 'POST', {name:'Reading notes'});
  await page.evaluate(() => timelines.refresh(true));
  await page.locator('#text').fill('**Unsent source**');
  await clickMessageAction(original, 'Forward'); await page.locator('#forward-send:enabled').click();
  await page.locator('#forward-dialog').waitFor({state:'hidden'});
  assert.equal(await page.locator('#text').inputValue(), '**Unsent source**');
  const destination = await api('/api/v1/timelines/' + room.id + '/messages?history=timeline&limit=50');
  assert.deepEqual(destination.messages.map(m => m.text), [edited]);
  // This baseline has no persistent composer drafts. Finish the draft whose
  // preservation was just checked before deliberately navigating away.
  await page.locator('#text').fill('');
  await page.goto(new URL('/?timeline=' + room.id, page.url()).href);
  await rich(page.locator('#messages article.message'));
  const nested = Array.from({length:12}, (_, i) => '  '.repeat(i) + '- Level ' + (i + 1)).join('\n');
  await sendText(page, nested); await page.setViewportSize({width:360,height:760});
  const deep = page.locator('#messages article.message').last();
  assert.equal(await deep.locator('li').count(), 12, 'visual indentation never drops nested content');
  assert.ok(await deep.locator('.message-body, ul, li').evaluateAll(nodes => nodes.every(node => {
    const box = node.getBoundingClientRect(); return box.width > 0 && box.left >= 0 && box.right <= innerWidth + 1;
  })), 'twelve valid nesting levels fit a narrow viewport');
  assert.equal(previewRequests.length, 0, 'Markdown does not enable previews or image downloads');
  assert.deepEqual(errors, []);
});

test('editing code, HTML and image URLs cannot bypass Markdown preview eligibility before Save', async t => {
  const {page, errors, previewRequests} = await startFixture(t, undefined,
    route => route.fulfill({json:{title:'Posted guide preview'}}));
  await enableLinkPreviews(page);
  const url = 'https://docs.example.org/guide', fence = String.fromCharCode(96).repeat(3);
  const source = [fence, url, fence, '', '<div>', 'https://html.example.org/inert', '</div>', '',
    '![Photo](https://images.example.org/no-fetch.png)'].join('\n');
  await sendText(page, source);
  const row = page.locator('#messages article.message');
  assert.equal(await row.locator('ferry-link-preview').count(), 0);
  await clickMessageAction(row, 'Edit');
  assert.equal(await row.locator('.edit-text').inputValue(), source);
  assert.equal(await row.locator('.edit-preview').count(), 0);
  assert.equal(previewRequests.length, 0);
  await row.locator('.edit-text').fill(url + '\n' + '*a* '.repeat(8000));
  assert.equal(await row.locator('.edit-preview').count(), 0, 'bounded fallback cannot prepare a preview');
  await row.locator('.edit-text').fill(url);
  assert.equal(await row.locator('.edit-preview').count(), 1);
  assert.equal(await row.locator('.edit-preview ferry-link-preview').count(), 0,
    'a URL becoming prose in this draft is not yet a posted visible link');
  assert.equal(previewRequests.length, 0);
  await row.locator('.edit-save').click();
  await row.locator('.message-editor').waitFor({state:'detached'});
  await row.locator('ferry-link-preview').getByRole('link', {name:'Posted guide preview',exact:true}).waitFor();
  assert.deepEqual(previewRequests.filter(r => r.frame().page() === page).map(r => r.postDataJSON().url), [url]);
  assert.ok(previewRequests.every(r => r.postDataJSON().url === url));
  assert.deepEqual(errors, []);
});
