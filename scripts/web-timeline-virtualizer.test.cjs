// Real layout checks for the timeline's DOM window; no server, shared profile,
// external network, or persistent browser state participates in this fixture.
const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {readFile} = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
let browser, css, virtualizer, batches;

before(async () => {
  [css, virtualizer, batches] = await Promise.all([
    readFile(path.join(__dirname, '../internal/webui/assets/app.css'), 'utf8'),
    readFile(path.join(__dirname, '../internal/webui/assets/timeline-virtualizer.js'), 'utf8'),
    readFile(path.join(__dirname, '../internal/webui/assets/file-batches.js'), 'utf8'),
  ]);
  browser = await chromium.launch({headless: true, executablePath: process.env.FERRY_CHROMIUM});
});
after(async () => { await browser?.close(); });

async function fixture(t, {count = 120, batch = false, text = false} = {}) {
  const context = await browser.newContext({viewport: {width: 1100, height: 700}});
  t.after(() => context.close());
  const page = await context.newPage(), errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => { errors.push('Unexpected request'); return route.abort(); });
  await page.setContent('<main class="conversation"><div id="messages" class="messages"></div></main>');
  await page.addStyleTag({content: css + '\n:root{--content-left:0px}body{margin:0}.conversation{padding-bottom:100px}button{min-height:20px}'});
  await page.addScriptTag({content: virtualizer});
  await page.addScriptTag({content: `
    const currentDevice = {}, localGate = {open:true}, selectingMessages = false, editor = null;
    const createGroupActions = () => ({removed(){}, reset(){}});
    const messageContext = () => ({removed(){}, close(){}});
    const messageTags = {paintGroup(){}};
  `});
  await page.addScriptTag({content: batches});
  await page.evaluate(async ({count, batch, text}) => {
    const list = document.querySelector('#messages');
    const canvas = document.createElement('canvas'); canvas.width = 320; canvas.height = 240;
    canvas.getContext('2d').fillRect(0, 0, 320, 240);
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
    window.fixture = {rows: [], list, events: [], visible: true, enabled: true, grouping: true, blob};
    const f = window.fixture;
    f.add = index => {
      const article = document.createElement('article');
      article.className = 'message';
      article.tabIndex = -1;
      article.dataset.messageId = String(index); article.dataset.sequence = String(index);
      if (!batch) {
        article.classList.add('sender-row');
        if (index % 5 === 0) article.classList.add('run-start');
        if (index % 2 === 0) article.classList.add('is-current-device');
      }
      const head = document.createElement('div'); head.className = 'message-head';
      const sender = document.createElement('span'); sender.className = 'sender'; sender.textContent = 'Sender ' + index;
      const choice = document.createElement('input'); choice.type = 'checkbox'; choice.className = 'recall-choice';
      head.append(sender, choice);
      const body = document.createElement('div'); body.className = 'message-body';
      if (text) {
        const p = document.createElement('p'); p.className = 'message-text';
        p.textContent = ('Message ' + index + ' carries a source that must keep its exact place. ').repeat(8 + index % 3);
        body.append(p);
      } else {
        body.classList.add('has-image');
        const figure = document.createElement('figure'); figure.className = 'message-image';
        const image = document.createElement('img'); image.alt = 'Photo ' + index; image.src = URL.createObjectURL(blob);
        figure.append(image); body.append(figure);
      }
      article.append(head, body);
      const row = {article, body, message: {id:String(index), sequence:index, kind:'file', batch_id:'a'.repeat(32)}};
      f.rows.push(row);
      if (batch) f.layout.add(row); else list.append(article);
      return row;
    };
    if (batch) f.layout = fileBatchLayout(list, () => f.grouping);
    for (let i = 0; i < count; i++) f.add(i + 1);
    await Promise.all([...list.querySelectorAll('img')].map(image => image.decode()));
    f.start = () => {
      f.v = createTimelineVirtualizer(list, {
        nodes: () => f.rows.map(row => row.article), visible: () => f.visible,
        enabled: () => f.enabled, overscan: 700,
        beforeSuspend(article) {
          return {connected:article.isConnected, figures:[...article.querySelectorAll('.message-image')].map(figure => {
            const rect = figure.getBoundingClientRect(); return {width:rect.width, height:rect.height};
          })};
        },
        suspend(article, snapshot) {
          f.events.push({kind:'suspend', id:article.dataset.messageId, connected:article.isConnected, measuredConnected:snapshot.connected});
          let index = 0;
          for (const image of article.querySelectorAll('.message-image img')) {
            const figure = image.parentElement;
            // The app records this geometry before releasing the raster too.
            const measured = snapshot.figures[index++];
            if (measured.width && measured.height) { figure.style.width = measured.width + 'px'; figure.style.aspectRatio = measured.width + ' / ' + measured.height; }
            URL.revokeObjectURL(image.src); image.removeAttribute('src');
          }
        },
        resume(article) {
          f.events.push({kind:'resume', id:article.dataset.messageId, connected:article.isConnected});
          for (const image of article.querySelectorAll('.message-image img')) if (!image.hasAttribute('src')) {
            image.src = URL.createObjectURL(f.blob);
            image.onload = () => { image.parentElement.style.removeProperty('width'); image.parentElement.style.removeProperty('aspect-ratio'); };
          }
        },
      });
    };
    f.settle = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  }, {count, batch, text});
  return {page, errors};
}

test('rows keep thumbnails while rendered and release them only with an exact-height DOM detach', async t => {
  const {page, errors} = await fixture(t);
  const before = await page.evaluate(() => {
    const f = fixture, row = f.rows[60].article;
    row.scrollIntoView({block:'center'});
    const result = {top:row.getBoundingClientRect().top, height:document.documentElement.scrollHeight, url:row.querySelector('img').src};
    f.start(); return result;
  });
  await page.evaluate(() => fixture.settle());
  const initial = await page.evaluate(() => {
    const f = fixture, row = f.rows[60].article, first = f.rows[0].article;
    return {mounted:f.rows.filter(row => row.article.isConnected).length, top:row.getBoundingClientRect().top,
      height:document.documentElement.scrollHeight, url:row.querySelector('img').src, firstConnected:first.isConnected,
      firstSrc:first.querySelector('img').getAttribute('src'), spacerHeight:f.v.location(first).getBoundingClientRect().height,
      logical:f.v.articles().map(article => article.dataset.messageId), events:f.events};
  });
  assert.ok(initial.mounted > 0 && initial.mounted < 20);
  assert.equal(initial.firstConnected, false);
  assert.equal(initial.firstSrc, null);
  assert.ok(initial.spacerHeight > 200);
  assert.equal(initial.url, before.url, 'a retained row must keep the same live object URL');
  assert.ok(Math.abs(initial.height - before.height) < 1);
  assert.ok(Math.abs(initial.top - before.top) < 1);
  assert.deepEqual(initial.logical, Array.from({length:120}, (_, i) => String(i + 1)));
  assert.ok(initial.events.every(event => event.kind !== 'suspend' || (!event.connected && event.measuredConnected)));

  await page.evaluate(async () => {
    const f = fixture;
    f.v.mutate(() => { for (let i = 121; i <= 170; i++) f.add(i); });
    await f.settle();
  });
  assert.equal(await page.evaluate(() => fixture.rows[60].article.querySelector('img').src), before.url,
    'appending more images cannot evict an existing rendered thumbnail');
  assert.ok(Math.abs(await page.evaluate(() => fixture.rows[60].article.getBoundingClientRect().top) - before.top) < 1);

  await page.evaluate(async () => {
    const f = fixture, first = f.rows[0].article;
    f.v.reveal(first); first.scrollIntoView({block:'center'}); first.focus({preventScroll:true});
    await f.settle();
  });
  assert.equal(await page.evaluate(() => fixture.rows[0].article.isConnected), true);
  assert.equal(await page.evaluate(() => document.activeElement === fixture.rows[0].article), true);
  assert.ok(await page.evaluate(() => fixture.rows[0].article.querySelector('img').hasAttribute('src')));
  assert.ok(await page.evaluate(() => fixture.events.filter(e => e.kind === 'resume').every(e => e.connected)));
  assert.deepEqual(errors, []);
});

test('large mosaics window individual cells, retain logical gallery order, and regroup original articles safely', async t => {
  const {page, errors} = await fixture(t, {count:180, batch:true});
  const before = await page.evaluate(() => {
    const f = fixture;
    f.rows[90].article.scrollIntoView({block:'center'});
    const height = document.documentElement.scrollHeight;
    f.start(); return height;
  });
  await page.evaluate(() => fixture.settle());
  const result = await page.evaluate(() => {
    const f = fixture;
    return {mounted:f.rows.filter(row => row.article.isConnected).length, height:document.documentElement.scrollHeight,
      count:f.list.querySelector('summary strong').textContent, cells:f.list.querySelector('.batch-photos').childElementCount,
      logical:f.v.articles().map(article => article.dataset.messageId), summary:f.list.querySelector('summary').isConnected};
  });
  assert.ok(result.mounted > 0 && result.mounted < 90, 'one tall batch cannot pin all of its image members: ' + JSON.stringify(result));
  assert.ok(Math.abs(result.height - before) < 1);
  assert.equal(result.count, '180 files');
  assert.equal(result.cells, 180);
  assert.equal(result.summary, true);
  assert.deepEqual(result.logical, Array.from({length:180}, (_, i) => String(i + 1)));

  await page.evaluate(async () => {
    fixture.list.querySelector('.file-batch').classList.add('context-target');
    fixture.v.refresh(); await fixture.settle();
  });
  assert.equal(await page.evaluate(() => fixture.rows.every(row => row.article.isConnected)), true,
    'opening group actions pins even members whose logical location was a spacer');
  await page.evaluate(async () => {
    fixture.list.querySelector('.file-batch').classList.remove('context-target');
    document.body.dispatchEvent(new Event('ferry-menu-closed')); await fixture.settle();
  });
  assert.ok(await page.evaluate(() => fixture.rows.filter(row => row.article.isConnected).length < 90));

  const mutated = await page.evaluate(async () => {
    const f = fixture, oldSuspends = f.events.filter(e => e.kind === 'suspend' && e.id === '2').length;
    f.v.mutate(() => {
      const removed = f.rows.shift(); removed.article.remove(); f.layout.removed(removed); f.add(181);
      if (f.list.querySelector('[data-timeline-spacer]')) throw Error('Batch mutation saw a spacer');
      if (!f.v.isSuspended(f.rows[0].article)) throw Error('Metadata mount activated an offscreen row');
    });
    await f.settle();
    return {count:f.list.querySelector('summary strong').textContent, first:f.v.articles()[0].dataset.messageId,
      oldSuspends, newSuspends:f.events.filter(e => e.kind === 'suspend' && e.id === '2').length,
      metadata:f.list.querySelector('.batch-meta .sender').textContent};
  });
  assert.equal(mutated.count, '180 files');
  assert.equal(mutated.first, '2');
  assert.equal(mutated.metadata, 'Sender 2');
  assert.equal(mutated.newSuspends, mutated.oldSuspends, 'a metadata-only remount must not reacquire/release image bytes');

  await page.evaluate(async () => {
    const f = fixture;
    f.v.mutate(() => { f.grouping = false; f.layout.refresh(); });
    await f.settle();
  });
  assert.equal(await page.locator('.file-batch').count(), 0);
  assert.deepEqual(await page.evaluate(() => fixture.v.articles().map(a => a.dataset.messageId)),
    Array.from({length:180}, (_, i) => String(i + 2)));
  await page.evaluate(async () => {
    const f = fixture;
    f.v.mutate(() => { f.grouping = true; f.layout.refresh(); });
    await f.settle();
    const details = f.list.querySelector('details'); details.open = false;
    await f.settle();
    const last = f.rows.at(-1).article;
    f.v.reveal(last); f.layout.reveal(last); last.scrollIntoView({block:'center'});
    await f.settle();
  });
  assert.equal(await page.evaluate(() => fixture.list.querySelector('details').open), true);
  assert.equal(await page.evaluate(() => fixture.rows.at(-1).article.isConnected), true);
  assert.equal(await page.evaluate(() => fixture.v.articles().length), 180);
  assert.deepEqual(errors, []);
});

test('focus, drafts, checked rows, text selections and embedded media stay pinned; hidden views and reset cannot resurrect rows', async t => {
  const {page, errors} = await fixture(t, {count:80, text:true});
  await page.evaluate(async () => {
    const f = fixture;
    const input = document.createElement('input'); f.rows[0].article.append(input); input.focus({preventScroll:true});
    const editor = document.createElement('form'); editor.className = 'message-editor'; f.rows[1].article.append(editor);
    f.rows[2].article.querySelector('.recall-choice').checked = true;
    const range = document.createRange(); range.selectNodeContents(f.rows[3].body);
    document.getSelection().removeAllRanges(); document.getSelection().addRange(range);
    if (document.getSelection().isCollapsed) throw Error('Fixture text selection did not start');
    f.rows[4].article.classList.add('context-target');
    const embedded = document.createElement('iframe'); embedded.title = 'Explicit embedded media'; f.rows[5].article.append(embedded);
    f.rows.at(-1).article.scrollIntoView({block:'end'});
    f.start(); await f.settle();
  });
  assert.deepEqual(await page.evaluate(() => fixture.rows.slice(0, 6).map(row => row.article.isConnected)),
    [true, true, true, true, true, true]);
  await page.evaluate(async () => {
    const f = fixture;
    document.activeElement.blur(); f.rows[1].article.querySelector('form').remove();
    f.rows[2].article.querySelector('.recall-choice').checked = false;
    document.getSelection().removeAllRanges(); f.rows[4].article.classList.remove('context-target');
    f.rows[5].article.querySelector('iframe').remove();
    f.v.refresh(); await f.settle();
  });
  assert.deepEqual(await page.evaluate(() => fixture.rows.slice(0, 6).map(row => row.article.isConnected)),
    [false, false, false, false, false, false]);
  await page.evaluate(async () => { fixture.enabled = false; fixture.v.refresh(); await fixture.settle(); });
  assert.equal(await page.evaluate(() => fixture.rows.every(row => row.article.isConnected)), true,
    'bulk-selection mode can materialize every existing checkbox without losing its state');
  const hidden = await page.evaluate(async () => {
    const f = fixture;
    f.enabled = true; f.visible = false; f.list.hidden = true;
    const before = f.events.length;
    f.v.refresh({measure:true}); await f.settle();
    return {before, after:f.events.length};
  });
  assert.equal(hidden.after, hidden.before, 'a hidden view must never be remeasured as zero-height spacers');
  await page.evaluate(async () => {
    const f = fixture;
    f.visible = true; f.list.hidden = false; f.v.refresh({measure:true}); await f.settle();
    f.v.reset(); f.rows = []; f.list.replaceChildren(); f.add(900); f.v.refresh(); await f.settle();
  });
  assert.deepEqual(await page.evaluate(() => fixture.v.articles().map(article => article.dataset.messageId)), ['900']);
  assert.equal(await page.evaluate(() => fixture.list.querySelectorAll('[data-timeline-spacer]').length), 0);
  assert.deepEqual(errors, []);
});

test('viewport remeasurement preserves responsive row heights and removes stale placeholders after deletion', async t => {
  const {page, errors} = await fixture(t, {count:100, text:true});
  await page.evaluate(async () => {
    const f = fixture; f.rows[60].article.scrollIntoView({block:'center'}); f.start(); await f.settle();
  });
  await page.setViewportSize({width:390, height:700});
  await page.evaluate(() => fixture.settle());
  const geometry = await page.evaluate(async () => {
    const f = fixture;
    const virtual = document.documentElement.scrollHeight;
    let full;
    f.v.mutate(() => { full = document.documentElement.scrollHeight; });
    await f.settle();
    const missing = f.rows[0], id = missing.article.dataset.messageId;
    f.rows.shift(); missing.article.remove(); f.v.refresh(); await f.settle();
    return {virtual, full, overflow:document.documentElement.scrollWidth > innerWidth,
      stale:f.list.querySelector('[data-message-id="' + id + '"]') !== null,
      logical:f.v.articles().length};
  });
  assert.ok(Math.abs(geometry.full - geometry.virtual) <= 1, 'cached heights must follow the actual narrow text layout');
  assert.equal(geometry.overflow, false);
  assert.equal(geometry.stale, false);
  assert.equal(geometry.logical, 99);
  assert.deepEqual(errors, []);
});
