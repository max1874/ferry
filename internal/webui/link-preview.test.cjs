// Uses a mocked CDN; no third-party network access or real Ferry data.
const { test } = require('node:test');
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

const {firstSupportedLink, thumbnailJPEG} = vm.runInNewContext(
  readFileSync(path.join(__dirname, 'assets/link-preview.js'), 'utf8') + '\n;({firstSupportedLink, thumbnailJPEG})',
  {HTMLElement: class {}, customElements: {define() {}}, Blob, Uint8Array});

test('recognizes the first supported literal HTTPS token and constructs a canonical destination', () => {
  for (const url of [watch, `HTTPS://YouTube.COM:443/watch?t=1&v=${id}#x`, `https://m.youtube.com/shorts/${id}`, `https://youtu.be/${id}?t=10`]) {
    assert.equal(firstSupportedLink(url).href, watch);
    assert.equal(firstSupportedLink(`ignored https://example.test next\n${url}\t${repo}`).href, watch);
  }
  assert.equal(firstSupportedLink(`\t${repo}/?tab=readme#abc ${watch}`).href, repo);
  for (const invalid of [
    `http://youtu.be/${id}`, `https://youtube.com.evil.test/watch?v=${id}`, `https://user:pw@youtu.be/${id}`,
    `https://@youtu.be/${id}`, `https://youtu.be:8443/${id}`, `https://youtu.be\\@example.test/${id}`,
    `https://youtube.com/watch?v=${id}%2f`, `https://youtube.com/watch?v=${id}&v=${id}`, `https://youtu.be/${id}/extra`,
    `https://youtube.com/embed/${id}`, `https://youtube.com/shorts/has.a.dot!!`, `prefix${watch}`, `(see:${repo})`,
    'https://github.com/org', 'https://github.com/org/repo/issues', 'https://github.com/org/%2Fbad',
    'https://github.com/-org/name', 'https://github.com/org/..', 'https://github.com/skipped/../org/repo',
    'https://github.com/org//repo', 'https://github.com/org/unsafe<name>', 'https://github.com@elsewhere.test/a/b',
  ]) assert.equal(firstSupportedLink(invalid), null, invalid);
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

const text = `Original  text\nhttps://youtu.be/${id}?private=query`;
async function fixture(t, onThumbnail) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage();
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
  await page.route('https://**/*', async route => {
    external.push(route.request().url());
    return onThumbnail(route, external.length);
  });
  await page.route('http://localhost/**', route => {
    const name = new URL(route.request().url()).pathname;
    if (name === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (name === '/api/v1/access/join') return route.fulfill({json: {token: 'test-secret', device: {name: 'PC'}}});
    if (name === '/api/v1/messages') {
      const messages = [text, repo, 'https://example.test/not-supported'].map((text, i) => ({kind: 'text', id: String(i), text, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'}));
      return route.fulfill({json: {messages, next_cursor: 3}});
    }
    const headers = name === '/' ? {'content-security-policy': "default-src 'self'; img-src 'self' data: blob:; connect-src 'self' https://i.ytimg.com; object-src 'none'"} : {};
    return route.fulfill({headers, path: path.join(__dirname, 'assets', name === '/' ? 'index.html' : name)});
  });
  await page.goto('http://localhost/');
  const card = page.locator('.link-preview[data-provider="youtube"]');
  await card.waitFor();
  return {page, card, external};
}

const jpgResponse = {status: 200, headers: {'content-type': 'image/jpeg', 'access-control-allow-origin': '*'}, body: jpeg};

test('no request on receipt; click loads a decoded JPEG anonymously; replacement frees its object URL', async t => {
  let headers;
  const {page, card, external} = await fixture(t, async route => {
    headers = await route.request().allHeaders();
    return route.fulfill(jpgResponse);
  });
  const gh = page.locator('.link-preview[data-provider="github"] a');
  assert.equal(await gh.innerText(), 'Some-Owner/.github');
  assert.equal(await gh.getAttribute('href'), repo);
  assert.equal(await card.locator('a').getAttribute('href'), watch);
  assert.equal(await page.locator('.link-preview').count(), 2);
  const row = page.locator('article[data-message-id="0"]');
  assert.equal(await row.locator('.message-text').textContent(), text);
  await row.getByRole('button', {name: 'Copy', exact: true}).click();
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
  await card.evaluate(el => el.replaceWith(document.createElement('span')));
  assert.equal(await page.locator('body').getAttribute('data-revoked'), blobURL);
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
