// Synthetic originals with distinct pixels and dimensions; exercise the actual mounted Web app.
const {test} = require('node:test');
const {openChatView, openView} = require('./test-actions.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {readFile} = require('node:fs/promises');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');
const id = n => n.toString(16).padStart(32, '0');
const name = n => `Harbor study ${n}.png`;
const poll = page => page.evaluate(() => dispatchEvent(new Event('gallery-test-poll')));
const limit = 8 * 1024 * 1024;

async function fixture(t, {mobile, tap, held, size = 11} = {}) {
  const browser = await chromium.launch({executablePath: process.env.FERRY_CHROMIUM});
  t.after(() => browser.close());
  const page = await browser.newPage(mobile ? {isMobile:true, hasTouch:true, viewport:{width:360,height:760}} : {viewport:{width:1100,height:740}});
  page.setDefaultTimeout(5000);
  const errors = [], requests = [], search = [], files = new Map(), state = {recalls:[], changes:[], results:[]};
  const originals = (await page.evaluate(size => Array.from({length:size}, (_, i) => {
    const n = i+1, c = document.createElement('canvas'); c.width = 540+n; c.height = 320;
    const g = c.getContext('2d'), hue = (200 + n*38) % 360;
    const fill = (s,l) => { g.fillStyle = `hsl(${hue}, ${s}%, ${l}%)`; };
    const ridge = (y,h,shade,shift) => {
      fill(30,shade); g.beginPath(); g.moveTo(0,320);
      for (let x=-30; x<c.width+30; x+=30) g.lineTo(x,y+h*(Math.cos(x/80+n+shift)+Math.sin(x/32+shift)*.3));
      g.lineTo(c.width,320); g.fill();
    };
    fill(45,80); g.fillRect(0,0,c.width,c.height);
    fill(85,94); g.beginPath(); g.arc(105+n*25,90,33,0,2*Math.PI); g.fill();
    ridge(180,28,55,0); ridge(194,28,39,2);
    fill(44,47); g.fillRect(0,211,c.width,109);
    g.fillStyle = '#faf4d8'; g.beginPath(); g.moveTo(390,153); g.lineTo(390,234); g.lineTo(351,234); g.fill();
    g.fillStyle = '#253639'; g.beginPath(); g.moveTo(343,237); g.lineTo(409,237); g.lineTo(398,247); g.lineTo(354,247); g.fill();
    // Unambiguous marker retained in the original (not necessarily visible in a cropped tile).
    g.fillStyle = `rgb(${n},17,29)`; g.fillRect(0,0,1,1);
    return c.toDataURL('image/png').split(',')[1];
  }),size)).map(b64 => Buffer.concat([Buffer.from(b64,'base64'), Buffer.from('original trailer')]));
  const messages = originals.map((original,i) => {
    const n = i+1, download_url = '/api/v1/files/' + id(n);
    const m = {id:id(n), sequence:n, kind:'file', batch_id:n<=3 ? id(1001) : '', created_at:'2026-11-01T12:00:00Z', sender_name:'Fixture',
      file:{name:name(n),size:original.length,media_type:'image/png',download_url}};
    files.set(n, original); return m;
  });
  const extraFile = (n,type,size) => ({...messages[0], id:id(n), sequence:n, file:{name:`Other ${n}`, media_type:type,size,download_url:'/api/v1/files/'+id(n)}});
  messages.push(extraFile(80,'application/pdf',73), extraFile(81,'image/png',limit+1));
  state.timeline = messages; state.results = [7,3,1];
  state.changes = [1,3,7].map((n,i) => ({id:id(n), favorite:true, sequence:i+1}));
  page.on('pageerror', err => errors.push(err.message));
  await page.addInitScript(({tap,held}) => {
    if (tap) localStorage.setItem('ferry.web.v1.images','"tap"');
    const interval = window.setInterval;
    window.setInterval = (fn,ms,...rest) => {
      if (ms !== 1500) return interval(fn,ms,...rest);
      addEventListener('gallery-test-poll',fn); return 0;
    };
    if (!held) return;
    const fetch = window.fetch;
    window.fetch = async (url,opts) => {
      const dialog = document.querySelector('dialog.image-gallery');
      if (dialog && String(url).includes('/api/v1/files/')) {
        const selected = parseInt(dialog.dataset.messageId,16), file = parseInt(String(url).split('/').at(-1),16);
        document.body.dataset.galleryReads = (document.body.dataset.galleryReads || '') + `${selected}:${file} `;
      }
      if (String(url).endsWith('/'+held) && dialog) {
        const body = document.body, index = Number(body.dataset.held || 0) + 1;
        body.dataset.held = index;
        opts.signal.addEventListener('abort', () => { body.dataset.aborted = index; });
        await new Promise(resolve => addEventListener('gallery-finish-'+index,resolve,{once:true}));
        body.dataset.delivered = index;
        // Deliberately late, *successful* bytes after abort.
        return new Response(Uint8Array.from(atob(body.dataset.stale),c=>c.charCodeAt(0)), {headers:{'content-type':'image/png'}});
      }
      return fetch(url,opts);
    };
  }, {tap,held});
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin !== 'http://localhost') { errors.push(url.href); return route.abort(); }
    if (p === '/api/v1/access') return route.fulfill({json:{password_required:false}});
    if (p === '/api/v1/access/join') return route.fulfill({json:{token:'fixture',device:{name:'Gallery fixture'}}});
    if (!p.startsWith('/api/')) return route.fulfill({path:path.join(__dirname,'assets',p === '/' ? 'index.html' : p)});
    assert.equal(req.headers().authorization,'Bearer fixture');
    if (req.method() === 'GET' && p === '/api/v1/server/storage') return route.fulfill({status:404});
    if (p === '/api/v1/messages') return route.fulfill({json:{messages: state.timeline.filter(m => m.sequence > Number(url.searchParams.get('after'))),
      next_cursor:81, favorite_changes:state.changes.filter(c=>c.sequence > Number(url.searchParams.get('after_favorite'))),
      next_favorite_cursor:state.changes.at(-1)?.sequence || 0, retracted_ids:state.recalls, next_retraction_cursor:state.recalls.length}});
    if (p === '/api/v1/search') {
      search.push(url.searchParams.get('before'));
      return route.fulfill({json:{messages:state.results.map(n => messages[n-1]),next_before:1,has_more:true}});
    }
    if (p.startsWith('/api/v1/files/')) {
      const n = parseInt(p.split('/').at(-1),16); requests.push(n);
      if (!files.has(n)) { errors.push(`Ineligible read: ${n}`); return route.abort(); }
      const reply = files.get(n);
      return route.fulfill(Buffer.isBuffer(reply) ? {contentType:'image/png',body:reply} : reply);
    }
    errors.push(p); return route.abort();
  });
  await page.goto('http://localhost');
  await page.locator(`#messages [data-message-id="${id(81)}"]`).waitFor({state:'attached'});
  if (held) await page.evaluate(b64 => {document.body.dataset.stale = b64;}, files.get(parseInt(held,16)).toString('base64'));
  t.after(() => assert.deepEqual(errors, []));
  return {page,files,state,requests,search};
}
async function open(page,n,root='#messages',touch=false) {
  const row = page.locator(`${root} article[data-message-id="${id(n)}"]`), manual = row.locator('.preview-image');
  await row.scrollIntoViewIfNeeded();
  if (await manual.count()) await manual.click();
  const img = row.locator('figure:not(.is-loading) img');
  if (touch) await img.tap(); else await img.press('Enter');
  return img;
}
async function selected(page,n,pos,total) {
  const d = page.getByRole('dialog',{name:name(n),exact:true});
  const img = d.locator('.gallery-image'); await img.waitFor();
  await page.waitForFunction(n => document.querySelector('.gallery-image')?.naturalWidth === 540+n,n);
  const tile = d.locator('[aria-current=true]');
  assert.equal(await tile.getAttribute('aria-label'),`Show ${name(n)}, ${pos} of ${total}`);
  assert.equal(await d.getAttribute('data-message-id'),id(n));
  const pixel = await img.evaluate(img => {
    const g = document.createElement('canvas').getContext('2d'); g.drawImage(img,0,0);
    return [...g.getImageData(0,0,1,1).data];
  });
  assert.deepEqual(pixel,[n,17,29,255]);
  assert.equal(await tile.locator('img').evaluate(e=>e.naturalWidth),540+n);
  const labels = await d.locator('.gallery-strip button').evaluateAll(bs=>bs.map(b=>b.getAttribute('aria-label')));
  assert.ok(labels.length <= 5);
  assert.equal(new Set(labels.map(label=>label.replace(/, \d+ of \d+$/, ''))).size, labels.length); // No cloned edge tiles.
  const geo = await d.evaluate(d => {
    const rect = s => d.querySelector(s).getBoundingClientRect(), thumb = rect('[aria-current=true]');
    const p = rect('.gallery-prev'), n = rect('.gallery-next');
    return {center:thumb.x+thumb.width/2, width:innerWidth, bottom:rect('.gallery-strip').bottom, height:innerHeight,
      touch:[p,n,thumb,rect('.gallery-close'),rect('.viewer-save')].every(r=>r.width>=44 && r.height>=44),
      lateral:p.left < 20 && innerWidth-n.right < 20 && Math.abs(p.y-n.y)<1};
  });
  assert.ok(Math.abs(geo.center-geo.width/2)<1 && Math.abs(geo.bottom-geo.height)<1, JSON.stringify(geo));
  assert.ok(geo.touch && geo.lateral, JSON.stringify(geo));
  return geo;
}
async function capture(page,label) {
  const dir = process.env.FERRY_GALLERY_CAPTURE_DIR;
  if (!dir) return;
  assert.ok(dir.endsWith('.noindex'));
  await page.screenshot({path:path.join(dir,`gallery-${label}.png`)});
}
for (const mobile of [false,true]) test(`${mobile?'touch':'desktop'}: arrows cycle, strip selects originals across groups and centers at both edges`, async t => {
  const {page,files} = await fixture(t,{mobile});
  const origin = await open(page,1,'#messages',mobile), prev = page.getByRole('button',{name:'Previous image'}), next = page.getByRole('button',{name:'Next image'});
  const activate = el => mobile ? el.tap() : el.click();
  for (const [n,action] of [[1,null],[11,()=>activate(prev)],[1,()=>activate(next)],[11,()=>page.keyboard.press('ArrowLeft')],[1,()=>page.keyboard.press('ArrowRight')],
    [3,()=>activate(page.getByRole('button',{name:'Show '+name(3)+', 3 of 11'}))],[4,()=>activate(next)]]) {
    if (action) await action();
    const geo = await selected(page,n,n,11);
    if (!action || n===4 || n===11) t.diagnostic(`original ${n}/11; selected center ${geo.center}/${geo.width}, strip bottom ${geo.bottom}/${geo.height}`);
    if (!action && mobile) await capture(page,'mobile-first');
  }
  await page.waitForFunction(()=>[...document.querySelectorAll('.gallery-strip img')].every(img=>!img.hidden && img.naturalWidth));
  await capture(page,mobile?'mobile':'desktop');
  const saving = page.waitForEvent('download'); await activate(page.getByRole('link',{name:'Save'}));
  const file = await saving; assert.equal(file.suggestedFilename(),name(4)); assert.deepEqual(await readFile(await file.path()),files.get(4));
  if (mobile) await activate(page.getByRole('button',{name:'Close image viewer'})); else await page.keyboard.press('Escape');
  assert.equal(await page.locator('.image-gallery').count(),0); assert.ok(await origin.evaluate(e=>document.activeElement===e));
});
for (const view of ['search','favorites']) test(`${view}: filtered identities only, newest first, pruning and singleton`, async t => {
  const {page,requests,state,search} = await fixture(t,{tap:true});
  assert.deepEqual(requests,[]);
  await openView(page, view);
  if (view==='search') { await page.locator('#search-query').fill('admitted'); await page.locator('#search-submit').click(); }
  const root = `#${view}-results`;
  await open(page,7,root);
  for (const [i,n] of [7,3,1].entries()) {
    if (i) await page.keyboard.press('ArrowRight');
    await selected(page,n,i+1,3);
    assert.deepEqual(requests,[7,3,1].slice(0,i+1)); // Tap mode: no speculative reads.
  }
  if (view==='search') state.recalls = [id(3),id(7)];
  else state.changes.push({id:id(3),favorite:false,sequence:4},{id:id(7),favorite:false,sequence:5});
  await poll(page);
  await page.locator('.gallery-caption').filter({hasText:'1 / 1'}).waitFor();
  assert.ok(await page.getByRole('button',{name:'Previous image'}).isDisabled());
  assert.ok(await page.getByRole('button',{name:'Next image'}).isDisabled());
  await page.keyboard.press('ArrowLeft'); await selected(page,1,1,1);
  if (view==='search') state.recalls.push(id(1));
  else state.changes.push({id:id(1),favorite:false,sequence:6});
  await poll(page); await page.locator('.image-gallery').waitFor({state:'detached'});
  assert.deepEqual(requests,[7,3,1]); assert.deepEqual(search,view==='search'?['0']:[]);
});

test('error, retry, original URL release, and deliberately late reads on close, view change and recall', async t => {
  const {page,files,state} = await fixture(t,{tap:true,held:id(2)});
  await open(page,1); await selected(page,1,1,11);
  const valid = files.get(3);
  for (const [reply,reason] of [[{status:503,body:'Busy'},'503'],[{contentType:'text/plain',body:valid},'Not an image'],
    // Both mismatches still decode as PNG; only the exact declared file is saveable.
    [{contentType:'image/png',body:valid.subarray(0,-1)},'Incomplete image file'],
    [{contentType:'image/png',body:Buffer.concat([valid,Buffer.from([0])])},'large'],
    [{contentType:'image/png',body:Buffer.alloc(valid.length)},'preview image']]) {
    files.set(3,reply);
    const retry = page.getByRole('button',{name:'Retry'});
    if (await retry.isVisible()) await retry.click(); else await page.getByRole('button',{name:'Show '+name(3)+', 3 of 11'}).click();
    await page.locator('.gallery-notice').filter({hasText:reason}).waitFor();
    assert.equal(await page.locator('.viewer-save').getAttribute('href'),null);
    assert.equal(await page.locator('.gallery-image').isVisible(),false);
  }
  files.set(3,valid); await page.getByRole('button',{name:'Retry'}).click(); await selected(page,3,3,11);
  const owned = await page.locator('.gallery-image').getAttribute('src');
  // Exercise a second active gallery while the first one's success is in flight.
  for (const [i,why] of ['close','source','recall'].entries()) {
    if (i) await open(page,1);
    await page.getByRole('button',{name:new RegExp('^Show Harbor study 2\\.png,')}).click();
    await page.waitForFunction(n=>Number(document.body.dataset.held)===n,i+1);
    if (why==='recall') {state.recalls=[id(2)]; await poll(page);}
    else if (why==='source') await openChatView(page, 'favorites', 'evaluate');
    else await page.getByRole('button',{name:'Close image viewer'}).click();
    await page.waitForFunction(n=>Number(document.body.dataset.aborted)===n,i+1);
    assert.equal(await page.locator('.image-gallery').count(),0);
    if (why==='source') await page.locator('#timeline-button').click();
    await open(page,1);
    await page.evaluate(n=>dispatchEvent(new Event('gallery-finish-'+n)),i+1);
    await page.waitForFunction(n=>Number(document.body.dataset.delivered)===n,i+1);
    await selected(page,1,1,why==='recall'?10:11); await page.keyboard.press('Escape');
    if (why==='close') assert.equal(await page.evaluate(src=>fetch(src).then(()=>true,()=>false),owned),false);
  }
});

test('auto mode only reads the moving window; eviction aborts a slow neighbor and revokes owned bytes', async t => {
  const {page} = await fixture(t,{size:35,held:id(10)});
  await open(page,1);
  for (let i=2; i<=8; i++) { await page.keyboard.press('ArrowRight'); await selected(page,i,i,35); }
  const owned = await page.locator('.gallery-image').getAttribute('src');
  await page.waitForFunction(()=>document.body.dataset.held==='1');
  await page.keyboard.press('ArrowLeft'); await selected(page,7,7,35);
  await page.waitForFunction(()=>document.body.dataset.aborted==='1');
  await page.evaluate(()=>dispatchEvent(new Event('gallery-finish-1')));
  await page.waitForFunction(()=>document.body.dataset.delivered==='1');
  await selected(page,7,7,35);
  for (let i=6; i>=5; i--) { await page.keyboard.press('ArrowLeft'); await selected(page,i,i,35); }
  const reads = (await page.locator('body').getAttribute('data-gallery-reads')).trim().split(' ').map(pair=>pair.split(':').map(Number));
  assert.ok(reads.some(([,n])=>n===8));
  assert.ok(reads.every(([selected,n])=>Math.abs(n-selected)<=2),JSON.stringify(reads));
  assert.equal(await page.evaluate(src=>fetch(src).then(()=>true,()=>false),owned),false);
  t.diagnostic('gallery file reads (selected:requested): '+reads.map(([s,n])=>`${s}:${n}`).join(' '));
});

test('a collapsed timeline batch is neither admitted nor fetched by the open gallery', async t => {
  const {page,requests} = await fixture(t,{tap:true});
  const header = page.locator('#messages details.file-batch > summary'); await header.press('Enter');
  await page.locator('#messages details.file-batch:not([open])').waitFor();
  await open(page,4); await selected(page,4,1,8);
  await page.keyboard.press('ArrowLeft'); await selected(page,11,8,8);
  assert.deepEqual(requests,[4,11]);
});

test('a local lock closes the modal and invalidates even a late successful file read', async t => {
  const {page} = await fixture(t,{tap:true,held:id(2)});
  await open(page,1); await page.keyboard.press('ArrowRight');
  await page.waitForFunction(()=>document.body.dataset.held==='1');
  await page.evaluate(()=>{
    const key='ferry.local-lock.v1'; localStorage.setItem(key,'configured'); dispatchEvent(new StorageEvent('storage',{key,storageArea:localStorage}));
  });
  await page.locator('#local-gate').waitFor();
  await page.waitForFunction(()=>document.body.dataset.aborted==='1');
  await page.evaluate(()=>dispatchEvent(new Event('gallery-finish-1')));
  await page.waitForFunction(()=>document.body.dataset.delivered==='1');
  assert.equal(await page.locator('.image-gallery, #messages article').count(),0);
});
