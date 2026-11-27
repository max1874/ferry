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

const {messageLinks, thumbnailJPEG, sitePreviewImage} = vm.runInNewContext(
  ['link-preview.js', 'site-preview.js'].map(file => readFileSync(path.join(__dirname, 'assets', file), 'utf8')).join('\n') +
  '\n;({messageLinks, thumbnailJPEG, sitePreviewImage})', {HTMLElement: class {}, customElements: {define() {}}, URL, Blob, Uint8Array, atob, btoa});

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
  ]) assert.equal(messageLinks(url)[0].provider, undefined, url); // Still an inline address, not a provider card.
});

test('local URL spans preserve surrounding text and reject ambiguous or unsafe targets', () => {
  const links = messageLinks(mixed);
  const expected = [site, home, site, lan, extra];
  assert.deepEqual(Array.from(links, link => link.href), expected);
  assert.deepEqual(Array.from(links, ({start, end}) => mixed.slice(start, end)), expected);
  assert.ok(links.every(link => !link.provider));
  for (const local of [lan, extra, 'http://router/', 'http://printer.local/path', 'http://10.0.0.1/', 'http://example.com:81/']) {
    assert.equal(messageLinks(local)[0].siteToken, null);
  }
  const balanced = 'https://example.test/ref_(a)';
  assert.equal(messageLinks(`(${balanced}).`)[0].href, balanced);
  for (const unsafe of ['javascript:alert(1)', 'data:text/html,x', 'ftp://example.test', '//example.test',
    `prefix${watch}`, `(see:${repo})`, `https://user:pw@youtu.be/${id}`, `https://@youtu.be/${id}`,
    `https://youtu.be\\@example.test/${id}`, 'https://github.com@elsewhere.test/a/b', 'https:///example.test',
    'https://:443', 'https://example.test:99999/a', 'https://example.test/<bad>', 'https://example.test/a\x00b',
    'https://example.test/a\u202eb', 'https://elsewhere.test/"onclick="oops',
  ]) assert.equal(messageLinks(unsafe).length, 0, unsafe);
});

test('caps token length, scan size and generated anchors without truncating destinations', () => {
  const prefix = 'https://example.test/';
  const limit = prefix.padEnd(4096, 'a');
  assert.equal(messageLinks(limit)[0].href, limit);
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

const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1owAAAAASUVORK5CYII=', 'base64');
test('site preview images require canonical raster bytes, bounded before decode', () => {
  const image = (type, data) => sitePreviewImage({type, data});
  assert.equal(image('image/png', png.toString('base64')).size, png.length);
  const exact = Buffer.alloc(256 * 1024); jpeg.copy(exact);
  assert.equal(image('image/jpeg', exact.toString('base64')).size, exact.length);
  // Boundary + 1 and boundary have the same encoded length; check decoded bytes too.
  assert.throws(() => image('image/jpeg', Buffer.concat([exact, Buffer.from([1])]).toString('base64')));
  assert.throws(() => image('image/png', 'A'.repeat(400000)));
  assert.throws(() => image('image/jpeg', png.toString('base64')));
  assert.throws(() => image('image/svg+xml', png.toString('base64')));
  assert.throws(() => image('image/png', png.toString('base64') + '\n'));
  const huge = Buffer.from(png); huge.writeUInt32BE(33000, 16);
  assert.throws(() => image('image/png', huge.toString('base64')));
});

const text = `Original  ${site}\nhttps://youtu.be/${id}?private=query`;
async function fixture(t, onExternal, {before, texts = [text, repo, mixed], onPreview} = {}) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  // Keep this small timeline in view: these tests exercise links, not scrolling
  // (the message action menu deliberately dismisses itself on a scroll).
  const page = await browser.newPage({viewport: {width: 1280, height: 1080}});
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => assert.deepEqual(errors, []));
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
        const {mode, credentials, redirect, referrerPolicy, cache} = options;
        document.body.dataset.externalOptions = JSON.stringify({mode, credentials, redirect, referrerPolicy, cache});
      }
      if (url.endsWith('/link-preview')) options.signal.addEventListener('abort', () => {
        document.body.dataset.siteAborted = 'yes';
      }, {once: true});
      return fetchOriginal(url, options);
    };
  });
  if (before) await page.addInitScript(before);
  const external = [], previews = [];
  await page.context().route(u => /^https?:$/.test(u.protocol) && u.origin !== 'http://localhost', async route => {
    external.push(route.request().url());
    return onExternal(route, external.length);
  });
  await page.route('http://localhost/**', route => {
    const {pathname: name, searchParams} = new URL(route.request().url());
    if (name === '/api/v1/access') return route.fulfill({json: {password_required: false}});
    if (name === '/api/v1/access/join' || name === '/api/v1/session') return route.fulfill({json: {token: 'test-secret', device: {name: 'PC'}}});
    if (name === '/api/v1/messages') {
      const messages = texts.map((text, i) => ({kind: 'text', id: String(i), text, sender_name: 'Peer', created_at: '2026-11-01T12:00:00Z'}));
      return route.fulfill({json: {messages: searchParams.get('after') === '0' ? messages : [], next_cursor: messages.length, next_edit_cursor: 0}});
    }
    if (name.endsWith('/link-preview')) {
      previews.push(route.request());
      return onPreview ? onPreview(route, previews.length) : route.fulfill({status:404, body:'Not found'});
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
  await page.locator('article.message').first().waitFor({state: 'attached'});
  return {page, card, external, previews};
}

const jpgResponse = {status: 200, headers: {'content-type': 'image/jpeg', 'access-control-allow-origin': '*'}, body: jpeg};

test('upgraded preferences default to anonymous automatic thumbnails; editing releases the blob', async t => {
  let headers;
  const {page, card, external} = await fixture(t, async route => {
    headers = await route.request().allHeaders();
    return route.fulfill(jpgResponse);
  }, {before: () => localStorage.setItem('ferry.web.v1.images', '"tap"')});
  const gh = page.locator('.link-preview[data-provider="github"] a');
  assert.equal(await gh.innerText(), 'Some-Owner/.github');
  assert.equal(await gh.getAttribute('href'), repo);
  assert.equal(await card.locator('a').getAttribute('href'), watch);
  const row = page.locator('article[data-message-id="0"]');
  assert.equal(await row.locator('.message-text').textContent(), text);
  assert.equal(await row.locator('.message-text a').last().getAttribute('href'), watch);
  await clickMessageAction(row, 'Copy');
  assert.equal(await page.locator('body').getAttribute('data-copied'), text);
  const image = card.locator('.link-thumbnail');
  await image.waitFor();
  assert.ok(await image.evaluate(el => el.complete && el.naturalWidth === 2));
  assert.deepEqual(external, [thumbnail]);
  for (const key of ['cookie', 'authorization', 'referer']) assert.equal(headers[key], undefined);
  assert.deepEqual(JSON.parse(await page.locator('body').getAttribute('data-external-options')), {
    mode: 'cors', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer', cache: 'no-store',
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
  assert.equal(await row.locator('.link-preview').count(), 0);
  assert.deepEqual(await row.locator('.message-text a').evaluateAll(as => as.map(a => a.href)), [extra, home]);
  assert.equal(await page.locator('#text').inputValue(), 'unsent draft');
  assert.equal(await page.locator('body').getAttribute('data-revoked'), blobURL);
  assert.deepEqual(external, [thumbnail]);
});

test('address mode keeps inline links without any requests; only supported cards return in card mode', async t => {
  const {page, card, external, previews} = await fixture(t, route => route.fulfill(route.request().url() === thumbnail ? jpgResponse :
    {contentType: 'text/plain', body: 'Mock destination'}), {before: () => localStorage.setItem('ferry.web.v1.links', '"address"')});
  const row = page.locator('article[data-message-id="2"]');
  const paragraph = row.locator('.message-text'), anchors = paragraph.locator('a');
  const expected = [site, home, site, lan, extra];
  assert.equal(await page.locator('#auto-youtube-thumbnails').isChecked(), true);
  assert.equal(await page.locator('#auto-youtube-thumbnails').isDisabled(), true);
  assert.equal(await page.locator('ferry-link-preview, ferry-site-preview').count(), 0);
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
  await card.locator('.link-thumbnail').waitFor();
  assert.equal(await row.locator('.link-preview').count(), 0);
  assert.deepEqual(external, [site, thumbnail]);
  assert.deepEqual(previews, []);
});

test('both homepages and wrapped raw URLs offer compact explicit lookups; only useful inert details are rendered', async t => {
  const token = 'HTTPS://Example.ORG:443/%70age?x=%26#note';
  const raw = `Read (${token}), ${site} or ${home} or ${site} or https://example.net/fourth`;
  const titles = new Map([[token, 'Harbor visitor guide'], [site, 'Project notebook'], [home, 'Video directory']]);
  const desc = 'An inert description: <img src=https://should-not-load.example.com/x>';
  const {page, external, previews} = await fixture(t, route => route.abort(), {texts: [raw], onPreview: route => route.fulfill({json:{
    title: titles.get(route.request().postDataJSON().url), description: desc,
    image: route.request().postDataJSON().url === home ? {type:'image/png', data:png.toString('base64')} : {type:'image/jpeg', data:jpeg.toString('base64')},
  }})});
  const row = page.locator('article.message');
  const controls = row.locator('ferry-site-preview');
  assert.equal(await controls.count(), 3);
  assert.equal(await row.locator('.link-preview').count(), 0);
  assert.deepEqual(previews, []);
  for (const [i, url] of [token, site, home].entries()) {
    await controls.nth(i).getByRole('button', {name:'Load preview'}).click();
    const panel = row.locator('.site-metadata').nth(i);
    await panel.getByText(titles.get(url), {exact:true}).waitFor();
    assert.equal(await panel.locator('span').textContent(), desc);
    assert.ok(await panel.locator('img').evaluate((img, width) => img.src.startsWith('blob:') && img.complete && img.naturalWidth === width, url === home ? 1 : 2));
    const req = previews[i];
    assert.equal(req.method(), 'POST'); assert.equal(req.url(), 'http://localhost/api/v1/messages/0/link-preview');
    assert.deepEqual(req.postDataJSON(), {url}); assert.equal(req.headers().authorization, 'Bearer test-secret');
  }
  assert.equal(await row.locator('.message-text').textContent(), raw);
  assert.deepEqual(external, []);
  const lastBlob = await row.locator('.site-metadata img').last().getAttribute('src');
  await page.locator('#settings-button').click();
  assert.equal(await page.locator('body').getAttribute('data-revoked'), lastBlob);
  await page.locator('#timeline-button').click();
  assert.equal(await row.locator('.site-metadata').count(), 0);
  assert.equal(previews.length, 3);
});

test('a missing endpoint or unsafe payload leaves a usable address; an edit aborts a pending retry', async t => {
  let held;
  const {page, external, previews} = await fixture(t, route => route.abort(), {texts:[home], onPreview(route, n) {
    if (n === 1) return route.fulfill({status:404, body:'No endpoint'});
    if (n === 2) return route.fulfill({json:{title:'Bad', description:'', image:{type:'image/png', data:'https://cdn.example.com/file'}}});
    if (n === 3) return route.fulfill({json:{title:'www.youtube.com', description:home, image:null}});
    held = route;
  }});
  const row = page.locator('article.message'), retry = row.getByRole('button', {name:'Retry preview'});
  await row.getByRole('button', {name:'Load preview'}).click();
  for (let i = 0; i < 3; i++) {
    await retry.waitFor();
    assert.equal(await row.locator('.site-metadata').count(), 0);
    assert.equal(await row.locator('a').getAttribute('href'), home);
    await retry.click();
  }
  await clickMessageAction(row, 'Edit');
  await row.getByLabel('Edit message').fill('Changed');
  await row.getByRole('button', {name:'Save', exact:true}).click();
  await row.locator('.message-text').filter({hasText:'Changed'}).waitFor();
  assert.equal(await page.locator('body').getAttribute('data-site-aborted'), 'yes');
  await held.fulfill({json:{title:'Late', description:'', image:null}});
  assert.equal(await row.locator('.link-preview, ferry-site-preview').count(), 0);
  assert.deepEqual(external, []); assert.equal(previews.length, 4);
});

test('removing a card aborts an in-flight thumbnail and does not recreate the card', async t => {
  let release;
  const pending = new Promise(resolve => { release = resolve; });
  const {page, card, external} = await fixture(t, async route => {
    await pending;
    return route.fulfill(jpgResponse);
  });
  await card.getByRole('button', {name: 'Loading…'}).waitFor();
  const failed = page.waitForEvent('requestfailed', r => r.url() === thumbnail);
  await card.evaluate(el => el.closest('article').remove());
  assert.equal(await page.locator('body').getAttribute('data-thumbnail-aborted'), 'yes');
  release();
  await failed;
  assert.equal(await page.locator('.link-thumbnail').count(), 0);
  assert.deepEqual(external, [thumbnail]);
});

test('opting out in Settings survives reopening; Load and Retry remain explicit', async t => {
  const {page, card, external} = await fixture(t, (route, attempt) =>
    attempt === 2 ? route.abort() : route.fulfill(jpgResponse));
  await card.locator('.link-thumbnail').waitFor();
  await page.locator('#settings-button').click();
  const automatic = page.getByLabel('Load YouTube thumbnails automatically');
  assert.ok(await automatic.isChecked());
  await automatic.uncheck();
  await page.reload();
  await card.getByRole('button', {name: 'Load thumbnail'}).waitFor();
  await page.locator('#settings-button').click();
  assert.equal(await automatic.isChecked(), false);
  await page.locator('#timeline-button').click();
  assert.deepEqual(external, [thumbnail]);
  await card.getByRole('button', {name: 'Load thumbnail'}).click();
  await card.getByRole('button', {name: 'Retry thumbnail'}).click();
  const image = card.locator('.link-thumbnail');
  await image.waitFor();
  assert.ok(await image.evaluate(img => img.complete && img.naturalWidth === 2));
  assert.deepEqual(external, Array(3).fill(thumbnail));
});

test('scrolling a backlog loads only visible cards, once per appearance without re-fetching decoded cards', async t => {
  const other = 'abcdefghijk';
  const texts = [text, 'spacer\n'.repeat(100), `https://youtu.be/${other}`];
  const {page, external} = await fixture(t, route => route.fulfill(jpgResponse), {texts});
  const cards = page.locator('.link-preview[data-provider="youtube"]');
  const src = card => card.locator('.link-thumbnail');
  await src(cards.last()).waitFor(); // Initial history opens at the bottom.
  const otherURL = thumbnail.replace(id, other);
  assert.deepEqual(external, [otherURL]);
  await cards.first().scrollIntoViewIfNeeded();
  await src(cards.first()).waitFor();
  await cards.last().scrollIntoViewIfNeeded();
  assert.ok(await src(cards.last()).evaluate(img => img.complete && img.naturalWidth === 2));
  assert.deepEqual(external, [otherURL, thumbnail]);
});

test('a backgrounded document makes no preview requests and becoming visible arms only YouTube', async t => {
  const {page, card, external, previews} = await fixture(t, route => route.fulfill(jpgResponse), {before: () => {
    // Headless tabs can all be foreground. Drive the Page Visibility API boundary explicitly.
    Object.defineProperty(document, 'hidden', {get: () => !document.documentElement.hasAttribute('data-foreground')});
  }});
  const foreground = value => page.evaluate(v => {
    document.documentElement.toggleAttribute('data-foreground', v);
    document.dispatchEvent(new Event('visibilitychange'));
  }, value);
  await card.waitFor();
  await page.evaluate(() => document.querySelector('ferry-site-preview input').click());
  assert.deepEqual(external, []); assert.deepEqual(previews, []);
  await foreground(true);
  const image = card.locator('.link-thumbnail'); await image.waitFor();
  const blob = await image.getAttribute('src');
  await foreground(false);
  assert.equal(await page.locator('body').getAttribute('data-revoked'), blob);
  assert.equal(await image.count(), 0);
  await foreground(true); await image.waitFor();
  assert.deepEqual(external, [thumbnail, thumbnail]); assert.deepEqual(previews, []);
});

test('leaving aborts pending work, returning re-arms visible cards, and locking releases the new request', async t => {
  const held = [];
  const {page, card, external} = await fixture(t, route => { held.push(route); });
  const loading = card.getByRole('button', {name: 'Loading…'});
  await loading.waitFor();
  await page.locator('#settings-button').click();
  assert.equal(await page.locator('body').getAttribute('data-thumbnail-aborted'), 'yes');
  await page.locator('#lock-new').fill('local-only');
  await page.locator('#lock-save').click();
  await page.locator('#lock-status').filter({hasText:'saved'}).waitFor();
  assert.deepEqual(external, [thumbnail]);
  await page.evaluate(() => delete document.body.dataset.thumbnailAborted);
  await page.locator('#timeline-button').click();
  await loading.waitFor();
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', {persisted:true})));
  assert.equal(await page.locator('body').getAttribute('data-thumbnail-aborted'), 'yes');
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted:true})));
  await page.locator('#local-gate').waitFor();
  for (const route of held) await route.fulfill(jpgResponse);
  assert.equal(await card.count(), 0);
  assert.deepEqual(external, [thumbnail, thumbnail]);
});

test('a redirect fails without following it; the video link remains usable and retry is explicit', async t => {
  const {page, card, external} = await fixture(t, (route, attempt) => route.fulfill(attempt === 1 ? {
    status: 302, headers: {location: 'https://i.ytimg.com/vi/other/hqdefault.jpg', 'access-control-allow-origin': '*'},
  } : jpgResponse));
  await card.getByText(/Thumbnail unavailable/).waitFor();
  await page.locator('#settings-button').click();
  await page.locator('#timeline-button').click();
  await card.getByRole('button', {name: 'Retry thumbnail'}).waitFor();
  assert.deepEqual(external, [thumbnail]);
  assert.equal(await card.locator('img').count(), 0);
  assert.equal(await card.locator('a').getAttribute('href'), watch);
  await card.getByRole('button', {name: 'Retry thumbnail'}).click();
  await card.locator('.link-thumbnail').waitFor();
  assert.deepEqual(external, [thumbnail, thumbnail]);
});
