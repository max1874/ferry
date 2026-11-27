// Uses a mocked CDN; no third-party network access or real Ferry data.
const { test } = require('node:test');
const {clickMessageAction} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { chromium } = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

const id = 'jNQXAC9IVRw';
const watch = `https://www.youtube.com/watch?v=${id}`;
const thumbnail = `https://i.ytimg.com/vi/${id}/hqdefault.jpg`;
const repo = 'https://github.com/Some-Owner/.github';
const jpeg = Buffer.from('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAACAAIDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAb/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAABQf/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCfAGqc/9k=', 'base64');

const {messageLinks, thumbnailJPEG} = vm.runInNewContext(
  readFileSync(path.join(__dirname, 'assets/link-preview.js'), 'utf8') + '\n;({messageLinks, thumbnailJPEG})',
  {HTMLElement: class {}, customElements: {define() {}}, URL, Blob, Uint8Array});

const site = 'https://xalalau.com/', home = 'https://www.youtube.com/';
const lan = 'http://[::1]:8080/status?view=queue#top', extra = 'https://example.test/extra';
const mixed = `  Sites:\t(${site}), "${home}"\n${site}  ${lan}  ${extra} <img src=x> https://user:pw@example.test/`;

test('only validated literal HTTPS providers get special cards and canonical targets', () => {
  for (const url of [watch, `HTTPS://YouTube.COM:443/watch?t=1&v=${id}#x`, `https://m.youtube.com/shorts/${id}`, `https://youtu.be/${id}?t=10`]) {
    const [video, gh] = messageLinks(`${url}\t${repo}/?tab=readme#abc`);
    assert.equal(video.href, watch);
    assert.equal(video.id, id);
    assert.equal(gh.href, repo);
    assert.equal(gh.provider, 'github');
  }
  for (const url of [
    home, `http://youtu.be/${id}`, `https://youtube.com.evil.test/watch?v=${id}`, `https://youtu.be:8443/${id}`,
    `https://youtube.com/watch?v=${id}%2f`, `https://youtube.com/watch?v=${id}&v=${id}`, `https://youtu.be/${id}/extra`,
    `https://youtube.com/embed/${id}`, `https://youtube.com/shorts/has.a.dot!!`,
    'https://github.com/org', 'https://github.com/org/repo/issues', 'https://github.com/org/%2Fbad',
    'https://github.com/-org/name', 'https://github.com/org/..', 'https://github.com/skipped/../org/repo',
    'https://github.com/org/repo/..', 'https://github.com/org//repo',
  ]) assert.equal(messageLinks(url)[0].provider, 'website', url);
});

test('local URL spans preserve surrounding text and reject ambiguous or unsafe targets', () => {
  const links = messageLinks(mixed);
  const expected = [site, home, site, lan, extra];
  assert.deepEqual(Array.from(links, link => link.href), expected);
  assert.deepEqual(Array.from(links, ({start, end}) => mixed.slice(start, end)), expected);
  assert.deepEqual(Array.from(links, link => link.title), ['xalalau.com', 'www.youtube.com', 'xalalau.com', '[::1]:8080/status', 'example.test/extra']);
  const balanced = 'https://example.test/ref_(a)';
  assert.equal(messageLinks(`(${balanced}).`)[0].href, balanced);
  for (const unsafe of ['javascript:alert(1)', 'data:text/html,x', 'ftp://example.test', '//example.test',
    `prefix${watch}`, `(see:${repo})`, `https://user:pw@youtu.be/${id}`, `https://@youtu.be/${id}`,
    `https://youtu.be\\@example.test/${id}`, 'https://github.com@elsewhere.test/a/b', 'https:///example.test',
    'https://:443', 'https://example.test:99999/a', 'https://example.test/<bad>', 'https://example.test/a\x00b',
    'https://example.test/a\u202eb', 'https://elsewhere.test/"onclick="oops',
  ]) assert.equal(messageLinks(unsafe).length, 0, unsafe);
});

test('caps token length, scan size, generated anchors and generic card copy without truncating destinations', () => {
  const prefix = 'https://example.test/';
  const limit = prefix.padEnd(4096, 'a');
  assert.equal(messageLinks(limit)[0].href, limit);
  assert.ok(messageLinks(limit)[0].title.length < 100);
  assert.deepEqual(Array.from(messageLinks(`${limit}a ${site}`), link => link.href), [site]);
  assert.equal(messageLinks(site.padEnd(65536)).length, 1);
  assert.equal(messageLinks(site.padEnd(65537)).length, 0);
  assert.equal(messageLinks(Array(65).fill(site).join(' ')).length, 64);
});

test('thumbnail validation bounds actual streamed bytes and requires a JPEG', async () => {
  const response = (data, headers = {}) => new Response(data, {headers: {'content-type': 'image/jpeg', ...headers}});
  assert.equal((await thumbnailJPEG(response(jpeg))).size, jpeg.length);
  await assert.rejects(thumbnailJPEG(response(jpeg, {'content-length': '524289'})));
  const chunk = new Uint8Array(300000);
  const stream = new ReadableStream({start(c) {c.enqueue(chunk); c.enqueue(chunk); c.close();}});
  await assert.rejects(thumbnailJPEG(response(stream)), /too large/);
  await assert.rejects(thumbnailJPEG(response(jpeg, {'content-type': 'text/html'})));
  await assert.rejects(thumbnailJPEG(response('not a JPEG')));
});

const text = `Original  ${site}\nhttps://youtu.be/${id}?private=query`;
async function fixture(t, onExternal) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  // Keep this small timeline in view: these tests exercise links, not scrolling
  // (the message action menu deliberately dismisses itself on a scroll).
  const page = await browser.newPage({viewport: {width: 1280, height: 1080}});
  await page.addInitScript(() => {
    document.execCommand = command => {
      if (command !== 'copy') return false;
      document.body.dataset.copied = document.activeElement.value;
      return true;
    };
    const revoke = URL.revokeObjectURL;
    URL.revokeObjectURL = url => { document.body.dataset.revoked = url; revoke.call(URL, url); };
    const fetchOriginal = window.fetch;
    window.fetch = (url, options) => {
      if (url.startsWith('https://')) {
        options.signal.addEventListener('abort', () => { document.body.dataset.thumbnailAborted = 'yes'; }, {once: true});
        const {mode, credentials, redirect, referrerPolicy} = options;
        document.body.dataset.externalOptions = JSON.stringify({mode, credentials, redirect, referrerPolicy});
      }
      return fetchOriginal(url, options);
    };
  });
  const external = [];
  await page.context().route(/^https?:\/\/(?!localhost\/)/, async route => {
    external.push(route.request().url());
    return onExternal(route, external.length);
  });
  await page.route('http://localhost/**', route => {
    const {pathname: name, searchParams} = new URL(route.request().url());
    if (name === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (name === '/api/v1/access/join') return route.fulfill({json: {token: 'test-secret', device: {name: 'PC'}}});
    if (name === '/api/v1/messages') {
      const messages = [text, repo, mixed].map((text, i) => ({kind: 'text', id: String(i), text, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'}));
      return route.fulfill({json: {messages: searchParams.get('after') === '0' ? messages : [], next_cursor: 3, next_edit_cursor: 0}});
    }
    if (name === '/api/v1/messages/0/text' && route.request().method() === 'PUT') {
      return route.fulfill({json: {kind: 'text', id: '0', edit_sequence: 1, text: route.request().postDataJSON().text}});
    }
    if (name === '/api/v1/settings/access') return route.fulfill({json: {password_required: false}});
    const headers = name === '/' ? {'content-security-policy': "default-src 'self'; img-src 'self' data: blob:; connect-src 'self' https://i.ytimg.com; object-src 'none'"} : {};
    return route.fulfill({headers, path: path.join(__dirname, 'assets', name === '/' ? 'index.html' : name)});
  });
  await page.goto('http://localhost/');
  const card = page.locator('.link-preview[data-provider="youtube"]');
  await card.waitFor();
  return {page, card, external};
}

const jpgResponse = {status: 200, headers: {'content-type': 'image/jpeg', 'access-control-allow-origin': '*'}, body: jpeg};

test('no request on receipt; explicit thumbnail load is anonymous; editing replaces links and releases the blob', async t => {
  let headers;
  const {page, card, external} = await fixture(t, async route => {
    headers = await route.request().allHeaders();
    return route.fulfill(jpgResponse);
  });
  const gh = page.locator('.link-preview[data-provider="github"] a');
  assert.equal(await gh.innerText(), 'Some-Owner/.github');
  assert.equal(await gh.getAttribute('href'), repo);
  assert.equal(await card.locator('a').getAttribute('href'), watch);
  const row = page.locator('article[data-message-id="0"]');
  assert.equal(await row.locator('.message-text').textContent(), text);
  assert.equal(await row.locator('.message-text a').last().getAttribute('href'), watch);
  await clickMessageAction(row, 'Copy');
  assert.equal(await page.locator('body').getAttribute('data-copied'), text);
  assert.deepEqual(external, []);
  await card.getByRole('button', {name: 'Load thumbnail'}).click();
  const image = card.locator('.link-thumbnail');
  await image.waitFor();
  assert.ok(await image.evaluate(el => el.complete && el.naturalWidth === 2));
  assert.deepEqual(external, [thumbnail]);
  for (const key of ['cookie', 'authorization', 'referer']) assert.equal(headers[key], undefined);
  assert.deepEqual(JSON.parse(await page.locator('body').getAttribute('data-external-options')), {
    mode: 'cors', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer',
  });
  const blobURL = await image.getAttribute('src');
  assert.match(blobURL, /^blob:/);
  const draft = `Revised  (${extra}),\n${home}\t`;
  await page.locator('#text').fill('unsent draft');
  await clickMessageAction(row, 'Edit');
  const input = row.getByLabel('Edit message');
  assert.equal(await input.inputValue(), text);
  await input.fill(draft);
  await row.getByRole('button', {name: 'Save', exact: true}).click();
  await input.waitFor({state: 'detached'});
  assert.equal(await row.locator('.message-text').textContent(), draft);
  assert.deepEqual(await row.locator('.link-preview a').evaluateAll(as => as.map(a => a.href)), [extra, home]);
  assert.equal(await page.locator('#text').inputValue(), 'unsent draft');
  assert.equal(await page.locator('body').getAttribute('data-revoked'), blobURL);
  assert.deepEqual(external, [thumbnail]);
});

test('distinct local cards are capped; address mode keeps every safe anchor and opens only on activation', async t => {
  const {page, external} = await fixture(t, route => route.fulfill({contentType: 'text/plain', body: 'Mock destination'}));
  const row = page.locator('article[data-message-id="2"]');
  const paragraph = row.locator('.message-text'), anchors = paragraph.locator('a');
  const expected = [site, home, site, lan, extra];
  const cards = () => row.locator('.link-preview a').evaluateAll(as => as.map(a => a.href));
  assert.deepEqual(await cards(), [site, home, lan]);
  assert.equal(await row.locator('img, .link-preview button').count(), 0);
  await page.locator('#settings-button').click();
  await page.locator('#links').selectOption('address');
  await page.locator('#timeline-button').click();
  assert.equal(await page.locator('ferry-link-preview').count(), 0);
  assert.equal(await paragraph.textContent(), mixed);
  assert.deepEqual(await anchors.allTextContents(), expected);
  assert.deepEqual(await anchors.evaluateAll(as => as.map(a => a.href)), expected);
  assert.ok(await anchors.evaluateAll(as => as.every(a => a.target === '_blank' && a.relList.contains('noopener') && a.relList.contains('noreferrer'))));
  assert.deepEqual(external, []);
  const opened = page.waitForEvent('popup');
  await anchors.first().click();
  const popup = await opened;
  await popup.waitForLoadState();
  assert.equal(popup.url(), site);
  assert.deepEqual(await popup.evaluate(() => [window.opener, document.referrer]), [null, '']);
  await popup.close();
  await page.locator('#settings-button').click();
  await page.locator('#links').selectOption('card');
  await page.locator('#timeline-button').click();
  assert.deepEqual(await cards(), [site, home, lan]);
  assert.deepEqual(external, [site]);
});

test('removing a card aborts an in-flight thumbnail and does not recreate the card', async t => {
  let release;
  const pending = new Promise(resolve => { release = resolve; });
  const {page, card, external} = await fixture(t, async route => {
    await pending;
    return route.fulfill(jpgResponse);
  });
  const started = page.waitForRequest(thumbnail);
  await card.getByRole('button', {name: 'Load thumbnail'}).click();
  await started;
  const failed = page.waitForEvent('requestfailed', r => r.url() === thumbnail);
  await card.evaluate(el => el.closest('article').remove());
  assert.equal(await page.locator('body').getAttribute('data-thumbnail-aborted'), 'yes');
  release();
  await failed;
  assert.equal(await page.locator('.link-thumbnail').count(), 0);
  assert.deepEqual(external, [thumbnail]);
});

test('a redirect fails without following it; the video link remains usable and retry is explicit', async t => {
  const {card, external} = await fixture(t, (route, attempt) => route.fulfill(attempt === 1 ? {
    status: 302, headers: {location: 'https://i.ytimg.com/vi/other/hqdefault.jpg', 'access-control-allow-origin': '*'},
  } : jpgResponse));
  await card.getByRole('button', {name: 'Load thumbnail'}).click();
  await card.getByText(/Thumbnail unavailable/).waitFor();
  assert.deepEqual(external, [thumbnail]);
  assert.equal(await card.locator('img').count(), 0);
  assert.equal(await card.locator('a').getAttribute('href'), watch);
  await card.getByRole('button', {name: 'Retry thumbnail'}).click();
  await card.locator('.link-thumbnail').waitFor();
  assert.deepEqual(external, [thumbnail, thumbnail]);
});
