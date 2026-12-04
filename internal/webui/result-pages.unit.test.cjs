// Exercise the real result controllers without a browser or a polling clock.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path'), vm = require('node:vm');
const scripts = ['result-pages', 'current-edits', 'search', 'favorites', 'timeline-pager'].map(n => readFileSync(path.join(__dirname, 'assets', n+'.js'), 'utf8')).join('\n');
const turn = () => new Promise(resolve => setImmediate(resolve));
function deferred() { let resolve, reject; const promise = new Promise((ok,no) => { resolve=ok; reject=no; }); return {promise,resolve,reject}; }
const msg = sequence => ({id:'m'+sequence, sequence, kind:'text', text:'Message '+sequence});
const star = (n, version, on = true) => ({id:'m'+n, sequence:version, favorite:on});
const range = (start,n) => Array.from({length:n}, (_,i)=>start-i);
const history = (ns, high, next = 0) => ({messages:ns.map(msg), has_more:next !== 0, next_before:next,
  favorite_changes:ns.map(n=>star(n,n)),next_cursor:10000,next_edit_cursor:10,next_retraction_cursor:10,next_favorite_cursor:high});
const feed = (c, n) => ({favorite_changes:c, next_favorite_cursor:n});
function fixture(afterRead = () => {}, requestConfirmation = async () => true) {
  const elements = new Map(), lists = new Map(), reads = [], searches = [], writes = [], jumps = [];
  const chat = new Map(), recalled = new Set();
  let session = new AbortController();
  function el() {
    const handlers = new Map();
    return {classList:{add(){},remove(){},toggle(){}}, addEventListener(name,fn) { handlers.set(name,[...(handlers.get(name)||[]),fn]); },
      fire(name,event={}) { for(const fn of handlers.get(name)||[]) fn({preventDefault(){},target:this,...event}); }, contains(target){return target===this;},
      getBoundingClientRect(){return {bottom:10000};}, setAttribute(k,v){this[k]=v;},
      querySelector(){return null;},querySelectorAll(){return [];},append(){},focus(){},reset(){}};
  }
  function get(key) { if (!elements.has(key)) elements.set(key,el()); return elements.get(key); }
  function createResultList(node) {
    const rows = new Map(); lists.set(node,rows);
    return {rows, add(message,go) { const row = {message,go,article:el(),controls:el()}; rows.set(message.id,row); return row; },
      remove:id=>rows.delete(id),clear:()=>rows.clear(),preferenceChanged(){}};
  }
  const win = Object.assign(el(),{scrollY:0,innerHeight:600});
  const ctx = vm.createContext({AbortController,TextEncoder,createResultList,requestConfirmation,
    document:{querySelector:key=>key==='dialog[open]' ? null : get(key),createElement:el,documentElement:get('root'),body:get('body')},
    window:win,ACTION_ICON_PATHS:{favorite:[]},createIcon:el,setActionLabel:(b,v)=>b.label=v,
    editVersion:m=>m?.edit_sequence || 0,paintTextMessage(article,m){article.text=m.text;}});
  vm.runInContext(scripts,ctx);
  let putReply, search;
  const edits = ctx.createTimelineEdits(ctx.editVersion, id=>chat.get(id)?.message || search.row(id)?.message, recalled);
  const favorites = ctx.createFavorites({rows:chat, recalled,messagesElement:el(),session:()=>session.signal,
    latest:id=>chat.get(id)?.message || edits.pending(id),searchRow:id=>search.row(id),checkOriginals:edits.commit,
    async fetchPage(before,signal) {
      const page=await edits.read(()=>{const r=deferred(); reads.push({...r,before,signal}); return r.promise;},signal);
      afterRead(); return page;
    },
    put(id,on){writes.push([id,on]); return putReply;},reveal(id,seq,signal){jumps.push({id,seq,signal});}});
  search = ctx.createMessageSearch({isActive:()=>true,hydrate:favorites.seedSearch,addStar:favorites.addStar,isStale:m=>recalled.has(m.id),
    fetchPage(params,signal){const r=deferred();searches.push({...r,params,signal});return r.promise;},goToMessage(){}});
  const page = get('#favorites-page'), more = get('#favorites-more'), status = get('#favorites-status');
  page.hidden = true; get('#search-kind').value='all'; get('#search-kind').selectedOptions=[{textContent:'All'}];
  return {favorites,search,chat,recalled,edits,reads,searches,writes,jumps,status,more,get,win,
    rows:lists.get(get('#favorites-results')),hits:lists.get(get('#search-results')),
    show(v){page.hidden=!v;favorites.viewChanged();}, ack(c){putReply=c;},
    reset(){session.abort();session=new AbortController();favorites.reset();search.reset();chat.clear();recalled.clear();edits.clear();},
    submit(q){get('#search-query').value=q;get('#search-form').fire('submit');}};
}

test('favorite pages retain older rows and exact continuation across live stars, late unstars, edits and recalls',async()=>{
  const f = fixture(), {favorites:v,reads,rows,more} = f;
  v.seedHistory({...history([1000],150),favorite_changes:[]},true);
  assert.equal(reads.length,0); assert.equal(v.query(),'&after_favorite=150');
  f.show(true); reads[0].resolve(history(range(150,50),150,101)); await turn();
  more.fire('click'); more.fire('click'); assert.equal(reads.length,2);
  v.readPage(feed([star(99,151,false)],151),200,false);
  f.edits.observe({...msg(88),text:'corrected',edit_sequence:3},0);
  f.recalled.add('m72'); v.forget('m72');
  reads[1].resolve(history(range(100,50),150,51)); await turn();
  assert.equal(rows.size,98); assert.equal(rows.get('m88').message.text,'corrected'); assert.ok(!rows.has('m99') && !rows.has('m72'));
  const retained = rows.get('m88');
  v.readPage(feed([star(151,152)],152),200,false); assert.equal(reads.length,3);
  reads[2].resolve({...history(range(151,50),152,102),favorite_changes:[star(151,152),...range(150,49).map(n=>star(n,n))]}); await turn();
  assert.equal(rows.get('m88'),retained); assert.ok(rows.has('m151'));
  for(let i=0;i<3;i++) v.readPage(feed([],152),200,false);
  f.show(false); assert.equal(rows.size,0); f.show(true); assert.equal(reads.length,3);
  more.fire('click'); assert.deepEqual(reads.map(r=>r.before),[0,101,0,51]);
  v.seedHistory(history([400],1000)); assert.equal(v.query(),'&after_favorite=152');
  reads[3].resolve(history([42],153)); await turn(); assert.ok(more.hidden); assert.equal(f.chat.size,0);
  await rows.get('m42').go(); assert.deepEqual([f.jumps[0].id,f.jumps[0].seq],['m42',42]);
  const edit={...msg(42),text:'after snapshot',edit_sequence:4};
  f.edits.observe(edit,10000); assert.equal(f.edits.pending(edit.id),undefined);
  v.updateRow(edit.id,edit); assert.equal(rows.get('m42').article.text,'after snapshot');
  f.ack(star(42,154,false)); rows.get('m42').star.fire('click'); await turn();
  assert.deepEqual(f.writes,[['m42',false]]); assert.ok(!rows.has('m42')); assert.equal(v.query(),'&after_favorite=152');
});

test('a pending unstar cannot remove a newer star on the same search row',async()=>{
  const decisions = [];
  const f = fixture(undefined, () => { const d = deferred(); decisions.push(d); return d.promise; });
  const v = f.favorites;
  v.seedHistory(history([],3),true); f.submit('message'); f.searches[0].resolve(history([3],3)); await turn();
  const button = f.hits.get('m3').star;
  button.fire('click'); assert.equal(decisions.length,1); assert.deepEqual(f.writes,[]);
  decisions[0].resolve(false); await turn(); assert.deepEqual(f.writes,[]);
  assert.equal(button.label,'Remove from favorites');
  button.fire('click'); assert.equal(decisions.length,2);
  // The visible state ends up identical, but the peer's re-star is a different version.
  v.readPage(feed([star(3,4,false),star(3,5,true)],5),200,false);
  decisions[1].resolve(true); await turn(); assert.deepEqual(f.writes,[]);
  assert.equal(v.version('m3').sequence,5); assert.equal(button.label,'Remove from favorites');
  f.ack(star(3,6,false)); button.fire('click'); assert.equal(decisions.length,3);
  decisions[2].resolve(true); await turn(); assert.deepEqual(f.writes,[['m3',false]]);
});

test('a compacted edit racing Favorites admission rejects the whole page and retries its original boundary',async()=>{
  let onReturn;
  const f=fixture(()=>onReturn?.()), v=f.favorites, edit={...msg(17),text:'updated original',edit_sequence:9};
  v.seedHistory(history([],100),true); f.show(true);
  f.reads[0].resolve(history([64],100,64)); await turn(); f.more.fire('click');
  f.reads[1].resolve(history([19,17],120));
  // The read passed its version check, but the poll wins the microtask before
  // Favorites admits the page. No full body is retained for this hidden row.
  onReturn=()=>{onReturn=null; f.edits.observe(edit,10000); v.updateRow(edit.id,edit);};
  await turn(); assert.match(f.status.textContent,/message changed.*Retry/);
  assert.deepEqual([...f.rows.keys()],['m64']); assert.equal(v.version('m19'),undefined);
  f.more.fire('click'); f.reads[2].resolve(history([19,17],120)); await turn(); // stale at read time: one refetch
  f.reads[3].resolve({...history([19,17],120),messages:[msg(19),edit]}); await turn();
  assert.deepEqual(f.reads.map(r=>r.before),[0,64,64,64]); assert.equal(v.query(),'&after_favorite=100');
  assert.equal(f.rows.get('m17').message.text,edit.text); assert.equal(f.chat.size,0);
});

test('an unlocated star inside page two keeps the reader and tail; only explicit continuation revisits the hole',async()=>{
  const f=fixture(),v=f.favorites, first=range(150,50).map(n=>2*n), second=range(100,50).map(n=>2*n);
  v.seedHistory(history([],300),true); f.show(true);
  f.reads[0].resolve(history(first,300,202)); await turn(); f.more.fire('click');
  f.reads[1].resolve(history(second,300,102)); await turn(); const anchor=f.rows.get('m130');
  v.readPage(feed([star(151,301)],301),200,false); f.reads[2].resolve(history(first,301,202)); await turn();
  assert.equal(f.rows.get('m130'),anchor); assert.match(f.status.textContent,/changed in older results/);
  v.readPage(feed([],301),200,false); assert.equal(f.reads.length,3,'no automatic scan of an already-open range');
  const changed=[...second,151].sort((a,b)=>b-a).slice(0,50);
  f.more.fire('click'); f.reads[3].resolve({...history(changed,301,changed.at(-1)),favorite_changes:changed.map(n=>star(n,n===151?301:n))}); await turn();
  assert.ok(f.rows.has('m151')); assert.equal(f.rows.get('m130'),anchor); f.more.fire('click');
  assert.deepEqual(f.reads.map(r=>r.before),[0,202,0,202,102]); f.show(false);
});

test('star changes during first read are retained; stale/malformed snapshots stop with retry, never loop',async()=>{
  const f=fixture(),v=f.favorites; v.seedHistory(history([],10),true); f.show(true);
  v.readPage(feed([star(3,11)],11),200,false);
  f.reads[0].resolve(history([],10)); await turn(); assert.equal(f.reads.length,2);
  f.reads[1].resolve(history([],10)); await turn(); assert.match(f.status.textContent,/Invalid favorites snapshot/);
  for(let i=0;i<3;i++) v.readPage(feed([],11),200,false); assert.equal(f.reads.length,2);
  f.more.fire('click'); f.reads[2].resolve({...history([3],11),favorite_changes:[]}); await turn();
  assert.match(f.status.textContent,/Missing favorite state/); assert.equal(f.rows.size,0);
  f.more.fire('click'); f.reads[3].resolve({...history([3],11),favorite_changes:[star(3,11)]}); await turn();
  assert.deepEqual([...f.rows.keys()],['m3']); assert.equal(f.reads.length,4);
});

for (const view of ['favorites','search']) test(`${view}: only downward travel near the still-offscreen end starts quiet prefetch`,async()=>{
  const f=fixture(),v=f.favorites, page=f.get(`#${view}-page`),list=f.get(`#${view}-results`),status=f.get(`#${view}-status`);
  const requests=view==='favorites' ? f.reads : f.searches;
  v.seedHistory(history([],150),true);
  if (view==='favorites') f.show(true); else f.submit('message');
  requests[0].resolve(history(range(150,50),150,101)); await turn();
  const oldText=status.textContent, w=f.win;
  w.innerHeight=840; list.getBoundingClientRect=()=>({bottom:5897-w.scrollY});
  function scroll(y) {w.scrollY=y;w.fire('scroll');}
  scroll(3100); scroll(3400); // Layout or programmatic travel alone is not intent.
  page.fire('wheel',{deltaY:-100}); scroll(3300); assert.equal(requests.length,1);
  page.fire('wheel',{deltaY:77}); scroll(3377); assert.equal(requests.length,1); // 1680px gap, still too far.
  w.fire('scrollend');
  // Desktop Chromium can composite the full movement before dispatching the
  // passive wheel callback. The ensuing scroll event reports the *same* y.
  w.scrollY=4553; page.fire('wheel',{deltaY:1176}); scroll(4553);
  assert.equal(requests.length,2); assert.equal(list.getBoundingClientRect().bottom-w.innerHeight,504);
  assert.equal(status.textContent,oldText);assert.ok(!f.get('#search-actions').disabled);
  page.fire('wheel',{deltaY:20}); scroll(4573);assert.equal(requests.length,2);
  requests[1].resolve(history(range(100,50),150,51)); await turn(); assert.equal(w.scrollY,4573);
  scroll(4580);assert.equal(requests.length,2,'No chaining on layout alone');
  page.fire('touchstart',{touches:[{clientY:400}]}); page.fire('touchmove',{touches:[{clientY:340}]}); scroll(4640);
  assert.equal(requests.length,3);
  if (view==='favorites') f.show(false);else f.search.leave();
  assert.ok(requests[2].signal.aborted);requests[2].resolve(history([40],150));await turn();
  assert.equal((view==='favorites'?f.rows:f.hits).size,0);
});

test('keyboard travel and a root scrollbar drag use the same offscreen threshold',async()=>{
  const f=fixture(), v=f.favorites, w=f.win, root=f.get('root'); root.clientWidth=780;
  v.seedHistory(history([],200),true); f.show(true);
  f.reads[0].resolve(history(range(200,50),200,151)); await turn();
  f.get('#favorites-results').getBoundingClientRect=()=>({bottom:2000-w.scrollY});
  w.fire('keydown',{target:f.get('body'),key:'PageDown'}); w.scrollY=1000; w.fire('scroll');
  assert.equal(f.reads[1].before,151); f.reads[1].resolve(history(range(150,50),200,101)); await turn();
  // Chromium delivers the initial press on HTML but may send no further
  // pointer events until release while the native scrollbar owns the drag.
  w.fire('pointerdown',{target:root,buttons:1,clientX:790}); w.scrollY=1100; w.fire('scroll');
  assert.equal(f.reads[2].before,101); f.show(false);
});

test('search uses 50 and explicit hit versions; a replacement, leave or lock defeats late pages and writes',async()=>{
  const f=fixture(),v=f.favorites; v.seedHistory(history([],5),true);
  f.submit('held'); f.submit('current'); assert.ok(f.searches[0].signal.aborted);
  f.searches[0].resolve(history([77],88)); f.searches[1].resolve({...history([3],17,3),favorite_changes:[star(3,17)]}); await turn();
  assert.equal(v.query(),'&after_favorite=5'); assert.deepEqual([...f.hits.keys()],['m3']); assert.equal(v.version('m77'),undefined);
  assert.equal(f.hits.get('m3').star.label,'Remove from favorites');
  f.ack(star(3,18,false)); f.hits.get('m3').star.fire('click'); await turn(); assert.deepEqual(f.writes,[['m3',false]]);
  f.get('#search-more').fire('click'); const next=f.searches[2]; assert.deepEqual([next.params.limit,next.params.before],[50,3]);
  next.reject(Error('offline')); await turn(); assert.match(f.get('#search-status').textContent,/offline/);
  f.get('#search-more').fire('click'); assert.equal(f.searches[3].params.before,3);
  const put=deferred(); f.ack(put.promise); f.hits.get('m3').star.fire('click');
  f.show(true); f.show(false); assert.ok(f.reads[0].signal.aborted); f.show(true); f.reset();
  assert.ok(f.reads[1].signal.aborted && f.searches[3].signal.aborted);
  put.resolve(star(3,19)); f.reads[0].resolve(history([3],19)); f.reads[1].resolve(history([3],19)); f.searches[3].resolve(history([2],20)); await turn();
  assert.equal(f.rows.size,0); assert.equal(f.hits.size,0); assert.equal(v.version('m3'),undefined); assert.equal(v.query(),'&after_favorite=0');
});
