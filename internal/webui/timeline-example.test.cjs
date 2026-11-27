// Real Settings controls; one synthetic, empty session. No live server or remote assets.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

test('timeline example follows local settings at 320px without navigation or requests', async t => {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const ctx = await browser.newContext({viewport: {width: 560, height: 950}, deviceScaleFactor: 2, colorScheme: 'light'});
  const origin = 'http://localhost', traffic = [], unexpected = [];
  const api = {
    '/api/v1/session': {device: {id: 'me', name: 'Example browser'}},
    '/api/v1/messages': {messages: [], next_cursor: 0},
    '/api/v1/settings/access': {password_required: false},
  };
  await ctx.route('**/*', route => {
    const req = route.request(), url = new URL(req.url());
    traffic.push(req.url());
    if (url.origin === origin && req.method() === 'GET') {
      if (api[url.pathname]) return route.fulfill({json: api[url.pathname]});
      if (url.pathname === '/' || /^\/[\w.-]+\.(js|css|png)$/.test(url.pathname)) {
        return route.fulfill({path: path.join(__dirname, 'assets', url.pathname === '/' ? 'index.html' : url.pathname)});
      }
    }
    unexpected.push(req.url()); return route.abort();
  });
  await ctx.addInitScript(() => {
    localStorage.setItem('ferry_device_token', 'synthetic');
    const interval = window.setInterval;
    // Only silence the unrelated conversation poll, not timers used by previews.
    window.setInterval = (fn, ms, ...args) => ms === 1500 ? 0 : interval(fn, ms, ...args);
  });
  const page = await ctx.newPage();
  page.on('pageerror', e => unexpected.push(e.message));
  await page.goto(origin);
  await page.locator('#welcome-guide').waitFor();
  // Initial settings hydration may draw the hidden example before the tab opens.
  assert.deepEqual(traffic.map(s => new URL(s).pathname).filter(p => p.startsWith('/api/')),
    ['/api/v1/session', '/api/v1/messages']);
  const boot = traffic.length;
  await page.getByRole('button', {name: 'Settings', exact: true}).click();
  await page.locator('#access-settings-status').filter({hasText: 'No password'}).waitFor();
  const section = page.getByRole('region', {name: 'Timeline content'});
  const example = section.getByRole('figure', {name: 'Sample send · 2 photos'});
  const photos = example.locator('.example-bubble:not(.example-link)'), link = example.locator('.example-link');
  assert.equal(await example.getByRole('img').count(), 3);
  const captures = process.env.FERRY_TIMELINE_EXAMPLE_CAPTURES;
  if (captures) await section.screenshot({path: path.join(captures, 'timeline-content.png')});
  await page.setViewportSize({width: 320, height: 800});
  if (captures) await section.screenshot({path: path.join(captures, 'timeline-content-320.png')});

  for (const grouped of [true, false]) {
    await section.getByLabel('Group files from the same send').setChecked(grouped);
    for (const images of ['auto', 'tap']) {
      await section.getByLabel('Inline images').selectOption(images);
      for (const automatic of [true, false]) {
        await section.getByLabel('Supported links').selectOption('card');
        const youtube = section.getByLabel('Load YouTube thumbnails automatically');
        await youtube.setChecked(automatic);
        for (const mode of ['card', 'address']) {
          await section.getByLabel('Supported links').selectOption(mode);
          assert.equal(await photos.count(), grouped ? 1 : 2);
          assert.equal(await example.getByRole('group', {name: 'Grouped photos'}).count(), +grouped);
          for (const [i, name] of ['Pier.jpg', 'Cove.jpg'].entries()) {
            const photo = photos.nth(grouped ? 0 : i);
            assert.equal(await photo.getByRole('img', {name: new RegExp(name)}).count(), +(images === 'auto'));
            assert.equal(await photo.getByText(`${name} · Preview on tap`, {exact: true}).count(), +(images === 'tap'));
          }
          assert.equal(await youtube.isDisabled(), mode === 'address');
          assert.equal(await link.getByRole('img', {name: /Sample video thumbnail/}).count(), +(mode === 'card' && automatic));
          assert.equal(await link.getByText('Thumbnail on tap').count(), +(mode === 'card' && !automatic));
          assert.equal(await link.getByText('Harbor tour', {exact: true}).count(), +(mode === 'card'));
          assert.equal(await link.getByText('youtu.be/HarborTour01', {exact: true}).count(), +(mode === 'address'));
          assert.equal(await example.locator('a,button,input,[tabindex],[src],[href]').count(), 0);
          const bounds = await example.evaluate(el => {
            const {left, right, height} = el.getBoundingClientRect();
            const fits = [...el.querySelectorAll('.example-bubble, svg, span, strong')].every(node => {
              const r = node.getBoundingClientRect(); return r.width > 0 && r.left >= left && r.right <= right;
            });
            return {left, right, height, fits};
          });
          assert.ok(bounds.left >= 0 && bounds.right <= 320 && bounds.height < 225 && bounds.fits,
            `320px: ${[grouped, images, automatic, mode]} ${JSON.stringify(bounds)}`);
        }
      }
    }
  }
  await link.getByText('youtu.be/HarborTour01').click();
  assert.equal(ctx.pages().length, 1);
  assert.equal(page.url(), origin + '/');
  assert.deepEqual(traffic.slice(boot), [origin + '/api/v1/settings/access']);
  assert.deepEqual(unexpected, []);
});
