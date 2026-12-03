// Packaged-server regression. Uses only the fixture's disposable database and browser profiles.
const {test} = require('node:test');
const {openChatView} = require('../internal/webui/test-actions.cjs');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

function seedStore(dir) {
  // One transaction makes the 10k-history case fast and deterministic, including old stars.
  execFileSync('python3', ['-c', `import sqlite3,sys
with sqlite3.connect(sys.argv[1]) as db:
 db.executemany("INSERT INTO messages(id,kind,sender_name,text_body,created_at) VALUES (?,'text','Peer',?,'2026-11-01T12:00:00Z')", ((f'{i:032x}', f'note {i:05}') for i in range(1,10001)))
 db.execute('INSERT INTO message_favorites(message_id,favorite) SELECT id,1 FROM messages WHERE sequence<=101 ORDER BY sequence')`, path.join(dir, 'ferry.db')]);
}
const rowSeqs = list => list.evaluateAll(els => els.map(el => Number(el.dataset.sequence)));
const seqs = (start, n, step=1) => Array.from({length:n}, (_,i) => start+i*step);

// Approach an edge with a real wheel gesture. Hold that HTTP request while the
// reader keeps moving; measure the same visible message before and after paint.
async function approach(page, selector, older, match) {
  const area = page.locator(selector);
  const h = await page.evaluate(()=>innerHeight);
  await area.evaluate((el, older) => {
    const edge = older ? el.getBoundingClientRect().top : el.getBoundingClientRect().bottom;
    scrollBy(0, edge - (older ? -2 : 3) * innerHeight);
  }, older);
  await page.mouse.move(900,320);
  let unlock, handled, pending = false;
  const gate = new Promise(resolve=>{ unlock=resolve; }), sent = new Promise(resolve=>{ handled=resolve; });
  const intercept = async route=>{ pending=true; await gate; try { await route.continue(); } finally { handled(); } };
  await page.route(match, intercept);
  try {
    const asked = page.waitForRequest(r=>match(new URL(r.url())),{timeout:7000});
    await page.mouse.wheel(0, (older?-1:1)*Math.round(h*1.4));
    await asked;
    await page.mouse.wheel(0,(older?-1:1)*35);
    await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
    const distance = await area.evaluate((el,older)=>older ? -el.getBoundingClientRect().top : el.getBoundingClientRect().bottom-innerHeight,older);
    assert.ok(distance>60, `Demand request must start while the edge is offscreen (${distance}px)`);
    const anchor = await area.evaluate(el=>{
      const item = [...el.querySelectorAll('article')].find(row=>{const b=row.getBoundingClientRect();return b.top>70 && b.top<innerHeight-100;});
      return {id:item.dataset.messageId,y:item.getBoundingClientRect().top};
    });
    return async () => {
      const y = await area.locator(`article[data-message-id="${anchor.id}"]`).evaluate(el=>el.getBoundingClientRect().top);
      assert.ok(Math.abs(y-anchor.y)<=2,`Offscreen load moved the visible message by ${y-anchor.y}px`);
    };
  } finally { unlock(); if (pending) await sent; await page.unroute(match,intercept); }
}

// Count the real HTTP requests and the actual published DOM, not a mock repository's calls.
test('10,000 messages: open only the latest 50, read older on demand and keep live updates', async t => {
  const {page: first, peer, errors} = await startFixture(t, null, null, {seedStore});
  const page = await first.context().newPage();
  const reads = [];
  page.on('request', r => { const u = new URL(r.url()); if (r.method()==='GET' && u.pathname.endsWith('/messages')) reads.push(u.searchParams); });
  const nextPoll = () => page.waitForResponse(r => {
    const u = new URL(r.url()); return u.pathname.endsWith('/messages') && u.searchParams.has('after_edit') && !u.searchParams.has('history');
  });
  await page.bringToFront(); await page.goto(first.url());
  const chat = page.locator('#messages article.message');
  await chat.nth(49).waitFor({state:'attached'});
  for (let i=0;i<2;i++) await nextPoll();
  assert.deepEqual(await rowSeqs(chat), seqs(9951,50));
  assert.deepEqual(reads.filter(q=>q.has('history')).map(q=>[q.get('history'),q.get('limit'),Number(q.get('before'))]), [['timeline','50',0]]);
  assert.ok(reads.filter(q=>q.has('after')).every(q=>Number(q.get('after')) >= 10000), 'Idle polls must not replay old messages');
  assert.ok(await page.evaluate(() => innerHeight+scrollY >= document.body.offsetHeight-140), 'Chat should open at the newest message');
  const older = page.locator('#conversation').getByRole('button',{name:/older|earlier|previous 50/i});
  await older.focus();
  const original = chat.first(), firstID = await original.getAttribute('data-message-id');
  const anchored = page.locator(`#messages article[data-message-id="${firstID}"]`);
  const beforeY = (await anchored.boundingBox()).y;
  await older.press('Enter');
  await chat.nth(99).waitFor({state:'attached'});
  assert.deepEqual(await rowSeqs(chat),seqs(9901,100));
  assert.ok(Math.abs((await anchored.boundingBox()).y - beforeY) <= 2, 'Prepending must preserve the original reading position');
  const historyPage = (kind,before) => u=>u.pathname.endsWith('/messages') && u.searchParams.get('history')===kind && Number(u.searchParams.get('before'))===before;
  const steadyChat = await approach(page,'#messages',true,historyPage('timeline',9901));
  await chat.nth(149).waitFor({state:'attached'}); await steadyChat();
  assert.deepEqual(await rowSeqs(chat),seqs(9851,150));
  assert.deepEqual(reads.filter(q=>q.get('history')==='timeline').map(q=>Number(q.get('before'))),[0,9951,9901]);
  await sendText(peer, 'live after paging'); await page.bringToFront();
  await chat.filter({hasText:'live after paging'}).waitFor({state:'attached'});
  assert.deepEqual(await rowSeqs(chat),seqs(9851,151));

  await page.locator('#text').fill('keep my draft');
  await openChatView(page, 'favorites');
  const favorites = page.locator('#favorites-results article');
  await favorites.nth(49).waitFor({state:'attached'});
  assert.deepEqual(await rowSeqs(favorites),seqs(101,50,-1));
  const steadyStars = await approach(page,'#favorites-results',false,historyPage('favorites',52));
  await favorites.nth(99).waitFor({state:'attached'}); await steadyStars();
  assert.deepEqual(await rowSeqs(favorites),seqs(101,100,-1));
  assert.deepEqual(reads.filter(q=>q.get('history')==='favorites').map(q=>[q.get('limit'),Number(q.get('before'))]),[['50',0],['50',52]]);
  assert.equal(await chat.count(),151, 'Fetching old favorites must not populate the chat');
  await favorites.last().getByRole('button',{name:'Go to message'}).click();
  await page.locator('#messages article[data-sequence="2"]:focus').waitFor();
  assert.equal(await page.locator('#text').inputValue(), 'keep my draft');
  await openChatView(page, 'search'); await page.locator('#search-query').fill('note');
  await page.locator('#search-submit').click();
  const matches = page.locator('#search-results article');
  await matches.nth(49).waitFor({state:'attached'});
  assert.deepEqual(await rowSeqs(matches),seqs(10000,50,-1));
  const steadyHits = await approach(page,'#search-results',false,u=>u.pathname.endsWith('/search') && u.searchParams.get('before')==='9951');
  await matches.nth(99).waitFor({state:'attached'}); await steadyHits();
  assert.deepEqual(await rowSeqs(matches),seqs(10000,100,-1));
  assert.deepEqual(errors, []);
});

// A tap during an inertial fling stops scrolling instead of activating a control.
function waitForScrollToSettle(page) {
  return page.evaluate(() => new Promise(resolve => {
    let last = scrollY, stable = 0;
    function check() {
      stable = last === scrollY ? stable + 1 : 0; last = scrollY;
      if (stable >= 6) resolve(); else requestAnimationFrame(check);
    }
    requestAnimationFrame(check);
  }));
}

test('a mobile web reader can page chat and results by touch without reaching the list edge', async t => {
  const {page,errors} = await startFixture(t,null,null,{seedStore,contextOptions:{viewport:{width:390,height:780},hasTouch:true,isMobile:true}});
  await page.bringToFront();
  const cdp = await page.context().newCDPSession(page);
  async function drag(selector, older) {
    const list = page.locator(selector), rows = list.locator('article');
    await rows.nth(49).waitFor({state:'attached'});
    await list.evaluate((el,older)=>{
      const edge = el.getBoundingClientRect()[older?'top':'bottom'];
      scrollBy(0,edge-(older?-1.6:2.6)*innerHeight);
    },older);
    const y0 = older?160:630, delta = older?80:-80;
    await cdp.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:210,y:y0}]});
    try {
      for(let i=1;i<=6;i++) await cdp.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x:210,y:y0+i*delta}]});
      await rows.nth(99).waitFor({state:'attached',timeout:8000});
    } finally { await cdp.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]}); }
    await waitForScrollToSettle(page);
    assert.equal(await rows.count(),100);
  }
  await drag('#messages',true);
  // Switch fixtures by keyboard: a tap can be consumed by Chromium to end the
  // preceding synthetic fling. The page requests themselves must all be driven by touch.
  await openChatView(page, 'favorites', 'press'); await page.locator('#favorites-page').waitFor(); await drag('#favorites-results',false);
  await openChatView(page, 'search', 'press'); await page.locator('#search-query').fill('note');
  await page.locator('#search-submit').press('Enter'); await drag('#search-results',false);
  assert.deepEqual(errors,[]);
});
