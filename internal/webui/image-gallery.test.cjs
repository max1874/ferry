// The real gallery, image queue and cache cooperate in a browser; only the
// authenticated thumbnail transport is held so cancellation order is deterministic.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

test('a new gallery selection passes stalled strip reads and preserves completed thumbnails', async t => {
  const browser = await chromium.launch({executablePath:process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const html = await readFile(path.join(__dirname, 'assets/index.html'), 'utf8');
  const template = html.match(/<template id="image-gallery-template">[\s\S]*?<\/template>/)?.[0];
  assert.ok(template);
  await page.setContent('<main id="app-shell"><button id="trigger">Open image</button></main>' + template);
  const assets = ['raster-header.js','preview-bytes.js','image-limit.js','image-cache.js',
    ...(html.includes('src="/image-zoom.js"') ? ['image-zoom.js'] : []), 'image-gallery.js'];
  for (const file of assets) {
    await page.addScriptTag({path:path.join(__dirname, 'assets', file)});
  }
  await page.evaluate(async () => {
    globalThis.localGate = {open:true};
    const canvas = document.createElement('canvas'); canvas.width = 128; canvas.height = 96;
    const context = canvas.getContext('2d'); context.fillStyle = '#245c6b'; context.fillRect(0,0,128,96);
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg'));
    const owner = new AbortController(), disk = new Map(), events = [], reads = [];
    const id = number => number.toString(16).padStart(32, '0');
    let stalled = false, release;
    const request = async (url, {signal, body} = {}) => {
      if (url.endsWith('/validate')) return new Response(JSON.stringify({valid_ids:JSON.parse(body).ids}));
      const number = Number.parseInt(url.split('/').at(-2), 16);
      events.push('thumbnail ' + number);
      if (number === 2 && !stalled) {
        stalled = true;
        signal.addEventListener('abort', () => events.push('aborted thumbnail 2'), {once:true});
        // Deliberately ignore AbortSignal in this fake transport. The caller
        // must leave the queue promptly and fence its eventual response.
        await new Promise(resolve => { release = resolve; });
      }
      return new Response(blob, {headers:{'Content-Type':'image/jpeg','X-Ferry-Preview-Max-Age':'600','X-Ferry-Preview-Expires-At':new Date(Date.now()+600000).toISOString()}});
    };
    const cache = createImagePreviewCache({request, session:() => owner.signal,
      storage:{list:async () => [...disk.values()], get:async key => disk.get(key),
        put:async entry => disk.set(entry.key,entry), remove:async keys => keys.forEach(key => disk.delete(key))}});
    cache.connect('gallery-fixture',true);
    const entries = Array.from({length:5}, (_,i) => ({body:document.createElement('div'),
      message:{id:id(i+1),file:{name:'photo-'+(i+1)+'.jpg',download_url:'/api/v1/files/'+id(i+1)}}}));
    const gallery = showImageGallery({origin:'timeline',entries,initial:1,trigger:document.querySelector('#trigger'),
      read:async message => { const number=Number.parseInt(message.id,16); events.push('original '+number); reads.push(number); return blob; },
      thumbnail:(message,controller) => cache.read(message,controller.signal), cached:() => null,
      download:async () => {}, automatic:true, schedule:createImagePreviewQueue(), onClose:() => {}});
    globalThis.fixture = {events,reads,entries,gallery,cache,disk,release:() => release()};
  });
  await page.waitForFunction(() => fixture.events.includes('thumbnail 2'));
  await page.waitForFunction(() => document.querySelector('.gallery-strip button[aria-label^="Show photo-1"] img')?.hidden === false);
  await page.evaluate(() => {
    fixture.completed = document.querySelector('.gallery-strip button[aria-label^="Show photo-1"]');
    fixture.completedURL = fixture.completed.querySelector('img').src;
  });

  await page.locator('.gallery-next').click();
  await page.waitForFunction(() => fixture.reads.includes(3));
  await page.waitForFunction(() => !document.querySelector('.gallery-image').hidden &&
    document.querySelector('.image-gallery').dataset.messageId === '3'.padStart(32,'0'));
  const selected = await page.evaluate(() => ({
    events:fixture.events.slice(), reads:fixture.reads.slice(),
    retained:fixture.completed === document.querySelector('.gallery-strip button[aria-label^="Show photo-1"]'),
    retainedURL:fixture.completedURL === fixture.completed.querySelector('img').src,
  }));
  assert.deepEqual(selected.reads,[2,3]);
  assert.ok(selected.events.indexOf('aborted thumbnail 2') < selected.events.indexOf('original 3'));
  assert.ok(selected.events.indexOf('original 3') < selected.events.lastIndexOf('thumbnail 2'),
    'the replacement original starts before the cancelled strip work is requeued');
  assert.equal(selected.retained,true);
  assert.equal(selected.retainedURL,true);

  const unchanged = await page.evaluate(async () => {
    const photo = document.querySelector('.gallery-image'), previousURL = photo.src;
    fixture.gallery.removed(fixture.entries.at(-1).body);
    fixture.release();
    await new Promise(resolve => setTimeout(resolve,0));
    return {reads:fixture.reads.slice(),sameOriginal:photo.src === previousURL,
      retained:fixture.completed === document.querySelector('.gallery-strip button[aria-label^="Show photo-1"]')};
  });
  assert.deepEqual(unchanged.reads,[2,3],'recalling a neighboring message cannot refetch the selected original');
  assert.equal(unchanged.sameOriginal,true);
  assert.equal(unchanged.retained,true);
  await page.locator('.gallery-close').click();
  assert.deepEqual(errors,[]);
});
