// The transport deliberately delivers held replies after cancellation. No browser,
// network, timers or database are needed to exercise the two independent directions.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const source = name => readFileSync(join(__dirname, 'assets', name), 'utf8');
const {create, motion, anchor, editIndex} = vm.runInNewContext(source('search.js') + '\n' + source('timeline-pager.js') +
  '\n({create: createTimelinePager, motion: createHistoryPrefetch, anchor: historyAnchor, editIndex: createTimelineEdits})', {AbortController});
const message = sequence => ({id: `id-${sequence}`, sequence, kind: 'text', text: `${sequence}`});
const page = (numbers, before = 0, fields = {}) => ({messages: numbers.map(message), next_before: before, has_more: !!before,
  next_cursor: 10000, next_retraction_cursor: 111, next_edit_cursor: 222, next_favorite_cursor: 333, favorite_changes: [], ...fields});
const feed = (fields = {}) => ({messages: [], edited_messages: [], retracted_ids: [], favorite_changes: [],
  next_cursor: 10000, next_retraction_cursor: 111, next_edit_cursor: 222, next_favorite_cursor: 333, ...fields});
const latest = Array.from({length: 50}, (_, i) => 10000 - i);

function fixture(anchorAtCommit) {
  let owner = new AbortController(), favorite = 0;
  const requests = [], errors = [], pages = [], feeds = [], anchors = [];
  const pager = create({
    session: () => owner.signal, favoriteQuery: () => `&after_favorite=${favorite}`,
    read: (url, signal) => new Promise((resolve, reject) => requests.push({url, signal, resolve, reject})),
    applyHistory(p, initial) { pages.push([p, initial]); if (initial) favorite = p.next_favorite_cursor; },
    applyFeed(p, limit) { feeds.push(p); favorite = p.next_favorite_cursor; return p.favorite_changes.length === limit; },
    changed() {}, failed: (reason, back) => errors.push([reason, back]),
    captureAnchor() { anchors.push('captured'); const restore = anchorAtCommit?.(); return () => { restore?.(); anchors.push('restored'); }; },
  });
  return {pager, requests, errors, pages, feeds, anchors,
    switchSession() { owner.abort(); owner = new AbortController(); favorite = 0; pager.reset(); }};
}
const history = '/api/v1/messages?history=timeline&limit=50';
async function finish(operation, f, payload) { f.requests.at(-1).resolve(payload); await operation; }
async function opened(f) { await finish(f.pager.poll(), f, page(latest, 9951)); }

test('a single latest page seeds four independent live marks; idle polls do not browse history', async () => {
  const f = fixture();
  const opening = f.pager.poll(); void f.pager.poll(); void f.pager.more();
  assert.deepEqual(f.requests.map(r => r.url), [history]);
  await finish(opening, f, page(latest, 9951));
  const live = '/api/v1/messages?after=10000&after_retraction=111&after_edit=222&after_favorite=333&limit=200&live_only=1';
  assert.equal(f.pager.originalPath(27), '/api/v1/messages?after=26&limit=1&live_only=1');
  for (let i = 0; i < 3; i++) await finish(f.pager.poll(), f, feed());
  assert.deepEqual(f.requests.map(r => r.url), [history, live, live, live]);
  assert.equal(f.pages.length, 1); assert.equal(f.pages[0][1], true);
  assert.equal(f.pager.before, 9951); assert.deepEqual(f.anchors, []);
});

test('older and live replies may cross; only a live reply advances live marks', async () => {
  const f = fixture(); await opened(f);
  const loading = f.pager.more(), back = f.requests.at(-1);
  assert.equal(back.url, history + '&before=9951');
  void f.pager.more(); assert.equal(f.requests.length, 2);
  const live = f.pager.poll();
  await finish(live, f, feed({next_cursor: 10001, next_edit_cursor: 229, next_retraction_cursor: 112, next_favorite_cursor: 335}));
  assert.deepEqual(f.anchors, []); // Capture where the user is reading now, not when the request started.
  back.resolve(page([9949, 9946], 9946, {next_cursor: 15000, next_favorite_cursor: 991}));
  await loading; assert.deepEqual(f.anchors, ['captured', 'restored']);
  assert.equal(f.pages.at(-1)[1], false); assert.equal(f.pager.before, 9946);
  void f.pager.poll(); assert.equal(f.requests.at(-1).url, '/api/v1/messages?after=10001&after_retraction=112&after_edit=229&after_favorite=335&limit=200&live_only=1');
  const end = f.pager.more(); assert.equal(f.requests.at(-1).url, history + '&before=9946');
  await finish(end, f, page([])); await f.pager.more(); assert.equal(f.requests.length, 5);
});

test('invalid initial or non-progressing older pages fail without moving the boundary or mounting rows', async () => {
  const f = fixture();
  // A capability-advertising server must actually return a snapshot, not a legacy feed.
  await finish(f.pager.poll(), f, feed());
  await finish(f.pager.poll(), f, page([10], 10, {next_retraction_cursor: null}));
  assert.equal(f.pager.opening, true); assert.equal(f.pages.length, 0); assert.equal(f.errors.length, 2);
  await opened(f);
  for (const invalid of [page([9951], 9951), page([9949, 9950], 9950), page([9947, 9947]), page([9950], 9920)]) {
    await finish(f.pager.more(), f, invalid);
    assert.equal(f.errors.at(-1)[1], true); assert.equal(f.pager.before, 9951); assert.equal(f.pages.length, 1);
  }
  await finish(f.pager.more(), f, page([9950, 9800])); assert.equal(f.pager.before, 0);
});

test('leaving a view supersedes its page; clearing cancels both reads but keeps all live marks', async () => {
  const f = fixture(); await opened(f);
  const abandoned = f.pager.more(), a = f.requests.at(-1); f.pager.leave();
  assert.ok(a.signal.aborted); assert.equal(f.pager.before, 9951);
  const retry = f.pager.more(), b = f.requests.at(-1);
  a.resolve(page([9900])); await abandoned; assert.ok(f.pager.busy); assert.equal(f.pages.length, 1);
  const live = f.pager.poll(), c = f.requests.at(-1);
  f.pager.cleared(); assert.ok(b.signal.aborted && c.signal.aborted);
  b.resolve(page([9912])); c.reject(new Error('stale response')); await Promise.all([retry, live]);
  assert.deepEqual(f.errors, []); assert.equal(f.pager.before, 0); assert.equal(f.pages.length, 1);
  const next = f.pager.poll(); assert.match(f.requests.at(-1).url, /after=10000&after_retraction=111&after_edit=222&after_favorite=333/);
  await finish(next, f, feed());
});

test('locking or switching sessions while opening discards even a late successful reply', async () => {
  const f = fixture(); const old = f.pager.poll(), stale = f.requests.at(-1);
  f.switchSession(); const fresh = f.pager.poll(); assert.ok(stale.signal.aborted);
  stale.resolve(page(latest, 9951)); await old;
  assert.equal(f.pager.opening, true); assert.equal(f.pages.length, 0);
  await finish(fresh, f, page([])); assert.equal(f.pages.length, 1); assert.equal(f.pager.before, 0);
});

const version = m => m?.edit_sequence || 0;
const edited = (seq, v) => ({...message(seq), edit_sequence:v, text:`Edit ${v}`, edited_by:'Peer'});

test('10k edited old originals: floors only; ahead-of-creation overlap is bounded and released', () => {
  const index = editIndex(version, () => null, new Set());
  for (let id = 1; id <= 10000; id++) index.observe(edited(id, id), 10000);
  for (let id = 1; id <= 10000; id++) {
    assert.equal(index.floor(`id-${id}`), id); assert.equal(index.pending(`id-${id}`), undefined);
  }
  for (let i = 10001; i <= 10100; i++) index.observe(edited(i, i), 10000);
  assert.equal(index.pending('id-10050'), undefined); assert.equal(index.floor('id-10050'), 10050);
  assert.equal(index.pending('id-10051').text, 'Edit 10051');
  const raw = {...message(10051), sender_name:'Original'};
  const p = {messages:[raw]}; index.commit(p); assert.equal(p.messages[0].text,'Edit 10051');
  assert.equal(p.messages[0].sender_name,'Original'); assert.equal(raw.text,'10051');
  index.advanced(10100); assert.equal(index.pending('id-10100'), undefined);
  index.forget('id-10051'); assert.equal(index.floor('id-10051'),0);
  index.clear(); assert.equal(index.floor('id-1'),0);
});

test('overlapped unseen edit: re-read the same page once, never drop a stale member or advance past it', async () => {
  const rows = new Map(), recalled = new Set(), index = editIndex(version, id => rows.get(id), recalled);
  const signal = new AbortController().signal;
  let count = 0, finish;
  const p = index.read(() => ++count === 1 ? new Promise(done => finish=done) : {messages:[message(5),edited(4,7)]}, signal);
  index.observe(edited(4,7),10000); finish({messages:[message(5),message(4)]});
  const result = await p; index.commit(result); assert.equal(count,2); assert.equal(result.messages[1].text,'Edit 7');
  // An even newer poll between JSON completion and admission invalidates the
  // whole page, before its first member is installed or its boundary consumed.
  index.observe(edited(4,9),10000); const original = result.messages;
  assert.throws(() => index.commit(result),/Retry/); assert.equal(result.messages,original);
  count=0; await assert.rejects(index.read(() => {count++; return result;},signal),/Retry/); assert.equal(count,2);
  rows.set('id-4',edited(4,10)); index.commit(result); assert.equal(result.messages[1].text,'Edit 10');
  // A recall is authoritative even against an old/stale creation in the same feed.
  rows.clear(); recalled.add('id-4'); assert.doesNotThrow(() => index.commit({messages:[message(4)]}));
  recalled.clear(); assert.doesNotThrow(() => index.commit({messages:[message(4)], retracted_ids:['id-4']}));
  const simultaneous={messages:[message(4)],edited_messages:[edited(4,12)]}; index.commit(simultaneous);
  assert.equal(simultaneous.messages[0].text,'Edit 12');
});

test('agent file menu deltas fence stale pages without changing file identity or granting a keyboard to another file', () => {
  const index = editIndex(version, () => null, new Set());
  const original = {id:'artifact',sequence:10,kind:'file',agent:true,file:{name:'original'},batch_id:'batch',reply_markup:{inline_keyboard:[[{text:'Old'}]]}};
  const replacement = {...original,edit_sequence:1,file:{name:'other'},batch_id:'other',reply_markup:{inline_keyboard:[[{text:'New'}]]}};
  const merge = row => {const page={messages:[row]}; index.commit(page); return page.messages[0];};
  index.observe(replacement,9); const updated = merge(original);
  assert.equal(updated.reply_markup,replacement.reply_markup); assert.equal(updated.file,original.file); assert.equal(updated.batch_id,'batch');
  assert.equal(merge({...original,agent:false,reply_markup:undefined}).reply_markup,undefined);
  index.observe({...replacement,edit_sequence:2,reply_markup:undefined},9);
  assert.equal(merge(updated).reply_markup,undefined); index.advanced(10);
  assert.throws(()=>merge(original),/Retry/, 'an evicted delta is a version floor, not permission to resurrect an old menu');
});

test('cancelled stale read cannot refetch into the next session', async () => {
  const owner = new AbortController(), index = editIndex(version, () => null, new Set()); let count = 0, finish;
  const task=index.read(() => {count++; return new Promise(done => finish=done);},owner.signal);
  index.observe(edited(1,3),4); owner.abort(); index.clear(); finish({messages:[message(1)]});
  await assert.rejects(task,{name:'AbortError'}); assert.equal(count,1);
});

test('approaching from above the 1.5-viewport band prefetches before the top, including fast input and native scrolling', () => {
  for (const viewport of [480, 960]) {
    let y = 3 * viewport, extent = 10000, reads = 0, busy = false;
    const track = motion({measure: () => ({y, viewport, extent}), canLoad: () => !busy, load() { busy = true; ++reads; }});
    track.sync(); track.scrolled(); track.upward(-20); track.upward(20);
    assert.equal(reads, 0);
    y = 1.6 * viewport; track.scrolled(); assert.equal(reads, 0);
    track.upward(0.2 * viewport); assert.equal(reads, 1); // Wheel/PageUp projects across the band, before its default scroll.
    y = 1.4 * viewport; track.scrolled(); track.upward(48); assert.equal(reads, 1);
    busy = false; extent += 2000; y += 2000; track.sync(); // Prepend and compensate.
    track.scrolled(); assert.equal(reads, 1);
    y = 1.49 * viewport; track.scrolled(); assert.equal(reads, 2); // Native scrollbar or phone momentum, no wheel event.
    busy = false; track.sync(); track.scrolled(); assert.equal(reads, 2); // No idle chain inside the band.
    y = 0; track.sync(); track.scrolled(); assert.equal(reads, 2); // Programmatic result jump.
    y = 2000; track.scrolled(); y = viewport; extent -= 1000; track.scrolled(); assert.equal(reads, 2); // Layout, not travel.
    y = 3 * viewport; track.scrolled(); track.upward(Infinity); assert.equal(reads, 3); // Home / large flick.
  }
});

test('late prepend preserves the exact currently read offset, compensating only what the browser did not', async () => {
  for (const nativeShift of [0, 751.5, 2048.25]) {
    let y = 1800, inserted = 0, priorTop, chosen, adjustments = [];
    const tile = (offset, height) => ({isConnected: true, getBoundingClientRect() {
      const top = offset + inserted - y; return {top, bottom: top + height, height};
    }});
    const above = tile(1000, 110), hiddenTile = tile(1140, 0), reading = tile(1147.5, 220), later = tile(1460, 240);
    const f = fixture(() => {
      const a = anchor([above, hiddenTile, reading, later], 50, delta => { adjustments.push(delta); y += delta; });
      chosen = a.node; priorTop = chosen.getBoundingClientRect().top;
      return () => { inserted = 2048.25; y += nativeShift; a.restore(); };
    });
    await opened(f);
    const slow = f.pager.more(); y = 1200; // Further scroll while the older response is still in flight.
    await finish(slow, f, page([9950, 9949]));
    assert.equal(chosen, reading); assert.equal(priorTop, -52.5);
    assert.equal(reading.getBoundingClientRect().top, priorTop);
    assert.deepEqual(adjustments, nativeShift === inserted ? [] : [inserted - nativeShift]);
  }
});

test('legacy servers: no history probe, bounded forward pages only on demand until caught up', async () => {
  const f = fixture(); f.pager.reset(false);
  assert.equal(f.pager.originalPath(27), '/api/v1/messages?after=26&limit=1');
  const first = f.pager.poll();
  assert.equal(f.requests.at(-1).url, '/api/v1/messages?after=0&after_retraction=0&after_edit=0&after_favorite=0&limit=50');
  await finish(first, f, feed({messages: Array.from({length: 50}, (_,i) => message(i+1)), next_cursor: 50}));
  assert.ok(f.pager.paused); await f.pager.poll(); await f.pager.poll(); assert.equal(f.requests.length, 1);
  const manual = f.pager.more(); await f.pager.poll(); await f.pager.more(); assert.equal(f.requests.length, 2);
  assert.match(f.requests.at(-1).url, /after=50&.*limit=50$/);
  await finish(manual, f, feed({messages: [message(53)], next_cursor: 53}));
  assert.ok(!f.pager.paused); await finish(f.pager.poll(), f, feed({next_cursor: 53}));
  assert.match(f.requests.at(-1).url, /after=53&.*limit=200$/); assert.equal(f.pages.length, 0);
});
