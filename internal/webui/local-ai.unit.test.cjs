// Run the shipped app, router, token dialog and interaction controllers. Only
// transport, DOM primitives and unrelated surfaces are synthetic; no browser,
// real device credential, build, or second polling clock is needed here.
const {test, afterEach} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync,readdirSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const {webcrypto} = require('node:crypto');
const source = name => readFileSync(join(__dirname,'assets',name),'utf8');
// Shipped modules in index.html order; the rest are synthetic stand-ins below.
const loaded = new Set(['file-limit','voice-recorder','link-preview','message-results','timeline-filter','timelines','integrations','local-ai','turn-activity',
  'reply-quote','timeline-interactions','sender-runs','agent-progress','expiry','auto-cleanup','tags','app']);
const order = [...source('index.html').matchAll(/<script src="\/([\w.-]+)\.js"/g)].map(m=>m[1]);
for (const name of loaded) assert.ok(order.includes(name), name+' is no longer shipped');
const modules = order.filter(name=>loaded.has(name) && name!=='app').map(name=>source(name+'.js')).join('\n'), app = source('app.js');
// Every fixture's timers belong to the harness and are cleared after each test,
// so polling, minute tickers and progress backoff cannot outlive their test.
const disposers = new Set();
afterEach(() => { for (const dispose of disposers) dispose(); disposers.clear(); });
function ownedTimers() {
  const handles = new Set();
  const own = (start, stop) => [(fn, ms, ...args) => { const h = start(() => { if (start === setTimeout) handles.delete(h); fn(...args); }, ms); handles.add(h); return h; },
    h => { handles.delete(h); stop(h); }];
  const [timeout, clearT] = own(setTimeout, clearTimeout), [interval, clearI] = own(setInterval, clearInterval);
  disposers.add(() => { for (const h of handles) { clearTimeout(h); clearInterval(h); } handles.clear(); });
  return {setTimeout: timeout, clearTimeout: clearT, setInterval: interval, clearInterval: clearI};
}
const A = 'a'.repeat(32), B = 'b'.repeat(32), base = '/api/v1', root = `${base}/timelines/${A}`, settings = base+'/settings/local-ai';
const descriptor = (fields = {}) => ({timeline_id:A,timeline_name:'Agent (2)',revision:'binding-01',enabled:true,online:true,can_operate:true,
  commands:[{command:'help',description:'Help'},{command:'status',description:'Status'}],...fields});
const turn = () => new Promise(resolve=>setImmediate(resolve));
const deferred = () => { let resolve; const promise = new Promise(r=>resolve=r); return {promise,resolve}; };
const noop = () => {};
function fixture({room=A, capability=true, timers={}} = {}) {
  let focused;
  class Element {
    constructor(tag = 'div', id = '') {
      Object.assign(this,{tag,id,attrs:{},listeners:{},hidden:false,children:[],style:{},dataset:{},value:'',textContent:'',options:[]});
      const names = new Set(); this.classList = {add:k=>names.add(k),remove:k=>names.delete(k),contains:k=>names.has(k),toggle:(k,v)=>v?names.add(k):names.delete(k)};
    }
    addEventListener(k,fn) { (this.listeners[k] ||= []).push(fn); }
    removeEventListener(k,fn) { const a=this.listeners[k]||[]; if (a.includes(fn)) a.splice(a.indexOf(fn),1); }
    fire(k,event={}) { const e = {preventDefault:noop,target:this,...event}; return Promise.all([this['on'+k]?.(e),...(this.listeners[k]||[]).map(fn=>fn(e))]); }
    setAttribute(k,v) { this.attrs[k]=v; } getAttribute(k) { return this.attrs[k]; } removeAttribute(k) { delete this.attrs[k]; }
    focus() { focused=this; } select() {} showModal() { this.open=true; } close() { this.open=false; }
    append(...nodes) { for (const el of nodes) { if (!(el instanceof Element)) continue; el.remove(); el.parentElement=this; this.children.push(el); } }
    prepend(...nodes) { for (const el of nodes.reverse()) { if (!(el instanceof Element)) continue; el.remove(); el.parentElement=this; this.children.unshift(el); } }
    replaceChildren(...nodes) { for (const child of [...this.children]) child.remove(); this.append(...nodes); }
    get childElementCount() { return this.children.length; } get firstElementChild() { return this.children[0]; } get lastElementChild() { return this.children.at(-1); }
    get isConnected() { return !!this.root || !!this.parentElement?.isConnected; }
    contains(node) { return !!node && (node===this || this.contains(node.parentElement)); }
    remove() { if (this.parentElement) {const a=this.parentElement.children; a.splice(a.indexOf(this),1); this.parentElement=null;} }
    before(el) { this.parentElement?.append(el); } after(el) { this.parentElement?.append(el); }
    descendants() { return this.children.flatMap(el=>[el,...el.descendants()]); }
    querySelectorAll(s) { return this.descendants().filter(el=>el.tag===s || (s==='[data-ai-binding]' && el.dataset.aiBinding) || el.className===s.slice(1) && s.startsWith('.')); }
    querySelector(s) { return s.startsWith('#') ? get(s.slice(1)) : this.querySelectorAll(s)[0] || (s==='output' ? new Element(s) : null); }
  }
  const ids=new Map();
  const get=id=>{ if(!ids.has(id)) { const el=new Element('div',id); el.root=true; ids.set(id,el); } return ids.get(id); };
  const actions = new Element(); actions.className = 'timeline-buttons'; get('timeline-problem').append(actions);
  // Static markup from index.html that the shipped modules look up by class or tag.
  for (const id of ['timeline-filter','timeline-tag-filter']) { const label=new Element('span'); label.className='filter-menu-label'; get(id).append(label); }
  for (const id of ['tags-shared','tags-local']) get(id).append(new Element('ul'));
  get('auto-cleanup').append(new Element('span')); get('recall-toolbar').append(get('chat-auto-cleanup'));
  get('timeline-select').options = get('timeline-select').children;
  get('timeline-confirm-phrase').textContent = 'Delete all';
  class Option extends Element { constructor(name,value) { super('option'); this.textContent=name; this.value=value; } }
  for (const id of ['server-notice','ai-open','integration-reveal-hint']) get(id).textContent = source('index.html').match(new RegExp(`id="${id}"[^>]*>([^<]*)<`))[1];
  get('text').placeholder="Send to other devices"; get('interaction-menu').hidden=true; get('timeline-filter-menu').hidden=true; get('timeline-tag-filter-menu').hidden=true; get('timeline-recovery').hidden=true;
  const document=Object.assign(new Element(),{hidden:false,body:get('body'),documentElement:get('html'),createElement:tag=>new Element(tag),
    createElementNS:(_,tag)=>new Element(tag),getElementById:get,querySelector:s=>s.startsWith('#')?get(s.slice(1)):null,querySelectorAll:()=>[]});
  Object.defineProperty(document,'activeElement',{get:()=>focused});
  const location={origin:'http://ferry.test',protocol:'http:',search:room==='default'?'':'?timeline='+room,assign:url=>f.navigation.push(url),reload:()=>f.navigation.push('reload')};
  const window=Object.assign(new Element(),{innerHeight:640,innerWidth:320,scrollY:0,scrollTo:noop});
  const idle={reset:noop,clear:noop,close:noop,add:noop,sync:noop,refresh:noop,scrolled:noop,syncSelection:noop,clearActions:noop,viewChanged:noop,
    updateRow:noop,preferenceChanged:noop,invalidate:noop,forget:noop,poll:noop,leave:noop,stop:noop,cleared:noop,query:()=>'',row:()=>null};
  const f={requests:[],watches:[],navigation:[],previewCards:[],state:descriptor(),confirm:false,prompts:[],get,document,
    rooms:[{id:'default',name:'Default'},{id:B,name:'Agent'},{id:A,name:'Agent (2)'}]};
  const storage=new Map([['ferry_device_token','test-device']]);
  const ctx=vm.createContext({document,window,location,URL,URLSearchParams,crypto:webcrypto,AbortController,Headers,Response,DOMException,Blob,FormData,navigator:{},
    requestConfirmation:async options=>{f.prompts.push(options); return f.confirm;},cancelConfirmation:noop,
    devicePixelRatio:1,...ownedTimers(),...timers,queueMicrotask,Option,IntersectionObserver:class{},MutationObserver:class{observe(){}},ResizeObserver:class{observe(){}},localStorage:{getItem:k=>storage.get(k)??null},
    FerryMedia:{check:noop,kind:()=>null},FerryLocalLock:{key:'fixture-lock',verify:p=>f.verify(p)},FerryExport:{bounded:(s,fn)=>fn(s),manager:()=>idle},FerryLinkPreview:{reset:noop,forget:noop,setActiveView:noop,
      forLink:(a,link)=>{f.previewCards.push(link.href);return new Element('ferry-link-preview');}},browserSettings:{bind:noop,suspend:noop,values:{links:'card','auto-youtube-thumbnails':true}},
    createLocalGate:()=>({open:true,check:noop,settings:noop,clearPasswords:noop}),createTimelineEdits:()=>idle,createTimelinePager:()=>idle,
    createHistoryPrefetch:()=>idle,createSidebar:()=>idle,createMenuButton:button=>({button,sync:noop,close:noop}),createMessageSearch:()=>idle,createFavorites:()=>idle,
    createNotifications:()=>({...idle,tick:noop,openFeed:noop,agentTurn:noop,catalogChanged:noop,followsOpen:false}),
    fileBatchLayout:el=>({...idle,context:idle,add:row=>el.append(row.article)}),
    fetch:async(url,o)=>{
      const p=new URL(url).pathname, body=o.body instanceof FormData ? o.body : o.body ? JSON.parse(o.body) : undefined;
      // The live progress long-poll runs beside every managed flow; log it separately.
      if(p.endsWith('/ai/progress')) {
        assert.equal(o.headers.get('Authorization'),'Bearer test-device'); assert.equal(o.method,undefined);
        const w={url:new URL(url),signal:o.signal}; f.watches.push(w);
        return f.watch ? f.watch(w) : new Promise((_,reject)=>o.signal.addEventListener('abort',()=>reject(o.signal.reason),{once:true}));
      }
      const r={p,method:o.method||'GET',body}; f.requests.push(r);
      assert.equal(new URL(url).origin,location.origin); assert.equal(o.headers.get('Authorization'),'Bearer test-device');
      assert.equal(o.mode,'same-origin'); assert.equal(o.redirect,'error');
      if(f.handle) {const res=await f.handle(r,o); if(res) return res;}
      if(p===settings) return Response.json(f.state);
      if(p===base+'/settings/integrations' && r.method==='GET') return Response.json({tokens:f.tokens || []});
      if(p===base+'/timelines') return Response.json({timelines:f.rooms});
      if(p.endsWith('/interactions')) return Response.json({id:body.id,state:'queued'},{status:201});
      if(p.endsWith('/messages/text')) return Response.json({},{status:201});
      throw Error('Unexpected fixture path: '+p);
    }});
  vm.runInContext(modules,ctx);
  // timeline-filter.js ships the filter menus app.js uses; its result feed (search.js) stays synthetic.
  ctx.createTimelineFilter=()=>({...idle,kinds:[],tags:[],feedChanged:noop});
  vm.runInContext(app,ctx);
  const run=code=>vm.runInContext(code,ctx);
  return Object.assign(f,{run,storage,open:()=>run(`deviceToken='test-device'; showApp({id:'operator-42',name:'Phone'}, new Headers(${JSON.stringify({'X-Ferry-Timelines':'1','X-Ferry-Replies':'1',...(capability?{'X-Ferry-Local-AI':'1'}:{})})}))`),
    status:()=>run('localAI.refresh()'),send:()=>get('composer').fire('submit'),type:async text=>{get('text').value=text;await get('text').fire('input');},
    row(message) { ctx.testMessage=message; run('renderMessage(testMessage)'); return get('messages').children.at(-1); },
  });
}
const post = f=>f.requests.filter(r=>r.method==='POST');
const choose = (f,id) => {const s=f.get('timeline-select'); s.value=id; return s.fire('change');};
const confirmLater = f => {const answer=deferred(); f.confirm=answer.promise; return answer;};
function message(fields={}) {return {id:'m',sequence:1,kind:'text',sender_name:'AI connector',text:'https://youtu.be/dQw4w9WgXcQ',agent:true,
  reply_markup:{inline_keyboard:[[{text:'Details',callback_data:'opaque-1'},{text:'Shorter',callback_data:'opaque-2'}]]},...fields};}

require('./local-ai-command-cases.cjs')({fixture, post, root, message, deferred, turn});
require('./reply-quote-cases.cjs')({fixture, post, root, message, turn});
require('./turn-activity-cases.cjs')({fixture, post, root, message, deferred, turn});

test('ID, not name: ordinary named and Default sends stay literal, including older servers',async()=>{
  for(const opts of [{room:B},{room:'default'},{capability:false}]) {
    const f=fixture(opts);await f.open(); await f.type('/status'); await f.send();
    assert.deepEqual(post(f),[{method:'POST',p:opts.room==='default'?base+'/messages/text':`${base}/timelines/${opts.room||A}/messages/text`,body:{text:'/status'}}]);
    const row=f.row(message()); assert.equal(row.querySelectorAll('fieldset').length,0); assert.equal(f.previewCards.length,1);
    assert.equal(f.get('server-notice').textContent,'Your data stays on this Ferry server.');
    if(opts.capability===false) assert.ok(!f.requests.some(r=>r.p===settings));
  }
});

test('failed, disabled, unauthorized or offline descriptor never downgrades an AI draft or its links to ordinary text',async()=>{
  const f=fixture();f.handle=r=>{if(r.p===settings) throw Error('network down');};await f.open(); await f.type('private draft');
  const row=f.row(message()); assert.equal(row.querySelectorAll('fieldset').length,0);
  f.run(`createResultList(document.getElementById('search-results')).add(testMessage, ()=>{});
         createResultList(document.getElementById('favorites-results')).add(testMessage, ()=>{});`);
  for(const state of [null,descriptor({online:false}),descriptor({can_operate:false}),descriptor({enabled:false}),descriptor({online:'yes'})]) {
    if(state) {f.handle=null;f.state=state;await f.status();}
    await f.send();assert.ok(f.get('send').disabled);assert.equal(f.get('text').value,'private draft');
    if(state?.online===false) assert.match(f.get('interaction-state').textContent,/Connector offline/);
  }
  assert.deepEqual(post(f),[]);assert.deepEqual(f.previewCards,[]);
  assert.ok(f.get('ai-enabled').disabled);assert.equal(f.run('localAI.bridgeBinding'),'');
  for(const list of ['search-results','favorites-results']) assert.equal(f.get(list).querySelectorAll('fieldset').length,0);
});

test('manager protects by marker or legacy binding, never by name; protected history can still be cleared',async()=>{
  for (const [room,marker,offline,mutable] of [
    ['default',false,false,false], [A,true,true,false], [A,false,false,false], [A,false,true,false],
    [B,true,true,true], [B,false,false,true],
  ]) {
    const f=fixture({room}), entry=f.rooms.find(r=>r.id===A), path=base+'/timelines/'+room;
    entry.name='Historical name'; if(marker) entry.protected=true;
    f.handle=r=>{
      if(offline && r.p===settings) throw Error('unavailable');
      if(r.p===path) return Response.json({id:room,name:'Latest name',message_count:2,revision:B});
      if(r.p===path+'/clear') return Response.json({id:room,cleared:2});
    };
    await f.open(); await f.get('timeline-manage').fire('click');
    for(const action of ['rename','remove']) {
      const button=f.get('timeline-'+action); assert.equal(button.disabled,!mutable);
      if(!mutable) {button.disabled=false; await button.fire('click');}
    }
    if(!mutable) {
      assert.equal(f.get('timeline-create').hidden,true); assert.ok(!f.get('timeline-confirm-dialog').open);
      assert.ok(!f.requests.some(r=>r.p===path));
    }
    await f.get('timeline-menu-close').fire('click'); await f.get('clear-history').fire('click');
    assert.match(f.get('timeline-confirm-summary').textContent,/Latest name.+2 messages/);
    f.get('timeline-confirmation').value='Delete all'; await f.get('timeline-confirmation').fire('input');
    assert.equal(f.get('timeline-confirm').disabled,false); await f.get('timeline-confirm').fire('click');
    assert.deepEqual(post(f),[{p:path+'/clear',method:'POST',body:{confirmation:'Delete all',revision:B}}]);
  }
});

test('recheck authorization on a stale rename submit or a previously armed removal',async()=>{
  for (const rename of [true,false]) {
    const f=fixture({room:B}); await f.open(); await f.get('timeline-manage').fire('click'); await turn();
    f.handle=r=>r.p===base+'/timelines/'+B ? Response.json({id:B,name:'Agent',message_count:1,revision:A}) : null;
    if(rename) {
      await f.get('timeline-rename').fire('click'); f.get('timeline-name').value='Rename draft';
      await f.get('timeline-name').fire('input'); assert.equal(f.get('timeline-add').disabled,false);
      // Same IDs and labels; a refreshed marker alone must change the policy.
      f.rooms.find(r=>r.id===B).protected=true; await f.run('timelines.refresh(true)');
      assert.equal(f.get('timeline-add').disabled,true); f.get('timeline-add').disabled=false;
      await f.get('timeline-create').fire('submit');
    } else {
      await f.get('timeline-remove').fire('click'); f.get('timeline-confirmation').value='Delete timeline';
      await f.get('timeline-confirmation').fire('input'); assert.equal(f.get('timeline-confirm').disabled,false);
      f.state=descriptor({timeline_id:B}); await f.status();
      assert.equal(f.get('timeline-confirm').disabled,true); f.get('timeline-confirm').disabled=false;
      await f.get('timeline-confirm').fire('click');
    }
    assert.ok(!f.requests.some(r=>r.method!=='GET'));
  }
});

test('confirmed disable freezes the current Agent with its text and files; re-enable lists the same ID without moving the draft',async()=>{
  const f=fixture(); const agent=f.rooms.find(r=>r.id===A); agent.protected=true;
  await f.open(); await f.type('keep on Agent');
  f.run(`const chip=document.createElement('li'); attachmentQueue.append(chip);
    queuedFiles.set(chip,Object.assign(new Blob(['local']),{name:'draft.txt'}));
    activeView='settings';settingsPage.hidden=false`);
  f.handle=r=>{
    if(r.method==='PUT' && r.p===settings) {
      f.state=descriptor({enabled:r.body.enabled}); f.rooms=f.rooms.filter(r=>r.id!==A);
      if(r.body.enabled) f.rooms.push(agent);
    }
  };
  const listed=()=>f.get('timeline-select').options.map(o=>o.value);
  const toggle=f.get('ai-enabled'); toggle.checked=false; await toggle.fire('change'); await turn();
  assert.deepEqual(listed(),['','default',B]); assert.equal(f.run('timelines.ready'),false);
  assert.equal(f.get('timeline-drafts').querySelector('textarea').value,'keep on Agent');
  assert.equal(f.get('timeline-drafts').querySelector('a').download,'draft.txt');
  await f.send(); await f.get('timeline-default').fire('click'); assert.deepEqual(f.navigation,[]);
  f.run(`activeView='settings';settingsPage.hidden=false`); await f.status();
  assert.equal(f.get('ai-open').hidden,true); await f.get('ai-open').fire('click');
  f.get('timeline-select').value=A; await f.get('timeline-select').fire('change'); assert.deepEqual(f.navigation,[]);
  toggle.checked=true; await toggle.fire('change'); await turn();
  assert.deepEqual(listed(),['','default',B,A]); assert.equal(f.get('ai-open').hidden,false);
  assert.equal(f.run('timelines.ready'),false); await f.get('ai-open').fire('click'); assert.deepEqual(f.navigation,[]);
  f.confirm=true; await f.get('ai-open').fire('click'); await turn(); assert.deepEqual(f.navigation,['/?timeline='+A]);
  assert.deepEqual(f.requests.filter(r=>r.method!=='GET').map(r=>[r.p,r.method]),[[settings,'PUT'],[settings,'PUT']]);
});

test('catalog and descriptor changes in either order fence stale Open and selector events on another room',async()=>{
  const f=fixture({room:'default'}); const agent=f.rooms.pop(); agent.protected=true; f.rooms.push(agent);
  await f.open(); f.run(`activeView='settings';settingsPage.hidden=false`); await f.status(); f.confirm=true;
  const open=f.get('ai-open'), select=f.get('timeline-select');
  // A peer disabled AI. The catalog can arrive before Settings learns about it.
  f.rooms.pop(); await f.run('timelines.refresh(true)'); assert.equal(open.hidden,true); await open.fire('click');
  select.value=A; await select.fire('change'); assert.deepEqual(f.navigation,[]);
  f.rooms.push(agent); await f.run('timelines.refresh(true)'); assert.equal(open.hidden,false);
  // This time the descriptor wins; an old in-flight catalog cannot undo it.
  const held=deferred(); f.handle=r=>r.p===base+'/timelines'?held.promise:null; const stale=f.run('timelines.refresh(true)');
  f.state=descriptor({enabled:false}); await f.status(); held.resolve(Response.json({timelines:f.rooms})); await stale;
  assert.deepEqual(select.options.map(o=>o.value),['default',B]); assert.equal(open.hidden,true);
  delete agent.protected; f.handle=null; await f.run('timelines.refresh(true)'); // legacy list includes disabled ID
  assert.deepEqual(select.options.map(o=>o.value),['default',B]); await open.fire('click'); assert.deepEqual(f.navigation,[]);
  // Even if we leave Settings, a later authoritative marked row is visible on the existing catalog refresh.
  agent.protected=true; f.run(`activeView='timeline'`); await f.run('timelines.refresh(true)');
  assert.deepEqual(select.options.map(o=>o.value),['default',B,A]); assert.equal(open.hidden,true);
});

test('a pending room switch keeps the original selection; later consent cannot discard replacement work or outlive its target or session',async()=>{
  for(const boundary of ['removed','selection','new choice','busy','text','file','view','background','reconnect','valid']) {
    const f=fixture({room:'default'}); await f.open(); await f.type('local draft');
    const answer=confirmLater(f), switching=choose(f,B);
    assert.equal(f.get('timeline-select').value,'default'); assert.deepEqual(f.navigation,[]);
    assert.match(f.prompts.at(-1).message,/discard unsent/i);
    if(boundary==='removed') {f.rooms=f.rooms.filter(r=>r.id!==B); await f.run('timelines.refresh(true)');}
    if(boundary==='selection') f.get('timeline-select').value=A;
    if(boundary==='new choice') {f.confirm=null; await choose(f,A);} // Shared dialog won't queue a second prompt.
    if(boundary==='busy') f.run(`activeWrites.add('new write')`);
    if(boundary==='text') await f.type('replacement draft');
    if(boundary==='file') f.get('attachment-queue').append(f.document.createElement('li'));
    if(boundary==='background') {
      f.document.hidden=true; await f.document.fire('visibilitychange'); f.document.hidden=false; await f.document.fire('visibilitychange');
    }
    if(boundary==='reconnect') {f.run('showAccess()'); await f.open(); await f.type('local draft');}
    answer.resolve(true);
    if(boundary==='view') f.run(`selectView('devices'); selectView('timeline')`); // A settled answer can no longer be cancelled.
    await switching;
    assert.deepEqual(f.navigation,boundary==='valid'?['/?timeline='+B]:[],boundary); assert.deepEqual(post(f),[]);
  }
});

test('Add and open needs consent for the same form visit and name before creating anything',async()=>{
  for(const boundary of ['cancel','dismissed','name','reopen','valid']) {
    const f=fixture({room:'default'}); await f.open(); await f.type('keep this');
    await f.get('timeline-manage').fire('click'); await f.get('timeline-new').fire('click');
    const input=f.get('timeline-name'), fill=async value=>{input.value=value; await input.fire('input');};
    const created='c'.repeat(32);
    f.handle=r=>r.method==='POST' ? Response.json({id:created,name:r.body.name},{status:201}) : null;
    await fill('Test room'); const answer=confirmLater(f), submit=f.get('timeline-create').fire('submit');
    assert.match(f.prompts.at(-1).message,/discard unsent/i); assert.deepEqual(post(f),[]);
    if(boundary==='name') await fill('Changed name');
    if(boundary==='reopen') {await f.get('timeline-picker-close').fire('click'); await f.get('timeline-new').fire('click'); await fill('Test room');}
    answer.resolve(boundary==='dismissed'?null:boundary!=='cancel'); await submit;
    assert.deepEqual(f.navigation,boundary==='valid'?['/?timeline='+created]:[],boundary);
    assert.deepEqual(post(f),boundary==='valid'?[{method:'POST',p:base+'/timelines',body:{name:'Test room'}}]:[]);
  }
});

test('retry and return to Default from a missing timeline each require a fresh discard decision',async()=>{
  for(const [id,expected] of [['timeline-retry','reload'],['timeline-default','/']]) {
    const f=fixture(); await f.open(); await f.type('for local recovery'); f.run('timelines.contentMissing()');
    const action=f.get(id); await action.fire('click'); assert.deepEqual(f.navigation,[]);
    assert.equal(f.get('timeline-drafts').querySelector('textarea').value,'for local recovery');
    f.confirm=true; await action.fire('click'); assert.deepEqual(f.navigation,[expected]); assert.equal(f.prompts.length,2);
    assert.deepEqual(post(f),[]);
  }
});

test('Settings Open for the already-current room returns to chat without reviewing or discarding its draft',async()=>{
  const f=fixture(); await f.open(); await f.type('keep here');
  f.run(`activeView='settings';settingsPage.hidden=false`); await f.status(); await f.get('ai-open').fire('click');
  assert.equal(f.run('activeView'),'timeline'); assert.deepEqual(f.navigation,[]); assert.deepEqual(f.prompts,[]);
  assert.equal(f.get('text').value,'keep here'); assert.deepEqual(post(f),[]);
});

test('Settings Open stays in Settings while reviewing and cannot navigate under a new binding, revision or view',async()=>{
  for(const boundary of ['binding','revision','view']) {
    const f=fixture({room:'default'}); await f.open(); await f.type('do not move');
    f.run(`activeView='settings';settingsPage.hidden=false`); await f.status();
    const answer=confirmLater(f); await f.get('ai-open').fire('click');
    assert.match(f.prompts.at(-1).message,/discard unsent/i); assert.equal(f.run('activeView'),'settings');
    if(boundary==='binding') {f.state=descriptor({timeline_id:B}); await f.status();}
    if(boundary==='revision') {f.state=descriptor({revision:'changed'}); await f.status();}
    if(boundary==='view') f.run(`selectView('timeline')`);
    answer.resolve(true); await turn(); assert.deepEqual(f.navigation,[],boundary); assert.deepEqual(post(f),[]);
  }
});

test('slash completion only prefills; IME, incompatible drafts, queued files and stale menu selections never submit',async()=>{
  const f=fixture();await f.open();await f.type('/');const menu=f.get('interaction-menu'), options=menu.querySelectorAll('button');
  assert.deepEqual(options.map(b=>b.textContent),['/help','/status']);assert.equal(menu.hidden,false);
  await f.get('text').fire('keydown',{key:'ArrowDown'});assert.equal(f.document.activeElement,options[0]);
  await menu.fire('keydown',{key:'ArrowDown',target:options[0]});assert.equal(f.document.activeElement,options[1]);
  await options[1].fire('click');await options[1].fire('click');assert.equal(f.get('text').value,'/status');assert.equal(menu.hidden,true);assert.deepEqual(post(f),[]);
  await f.get('text').fire('compositionstart');await f.send();await f.get('text').fire('compositionend');assert.deepEqual(post(f),[]);
  await f.send();assert.match(post(f)[0].body.id,/^[0-9a-f]{32}$/);assert.deepEqual(post(f)[0],{method:'POST',p:root+'/interactions',body:{id:post(f)[0].body.id,revision:'binding-01',kind:'command',text:'/status'}});
  await f.type('/etc/hosts');assert.equal(f.get('send').getAttribute('aria-label'),'Send as text');await f.send();
  assert.equal(post(f)[1].body.kind,'prompt');assert.equal(post(f)[1].body.text,'/etc/hosts');
  await f.type('Unsent thought');await f.get('interaction-commands').fire('click');await options[1].fire('click');assert.equal(f.get('text').value,'Unsent thought');
  await f.type('/');const old=menu.querySelectorAll('button')[1];f.get('attachment-queue').append(f.document.createElement('li'));f.run('updateComposer()');
  await old.fire('click');assert.equal(f.get('text').value,'/');assert.equal(post(f).length,2);assert.equal(menu.hidden,true);
});

test('optional model is a command only when the binding advertises it',async()=>{
  const f=fixture();await f.open();await f.type('/model');assert.equal(f.get('send').title,'Send as text');
  f.state.commands.push({command:'/model',description:'Show local models'});await f.status();await f.type('/mo');
  const [model]=f.get('interaction-menu').querySelectorAll('button');assert.equal(model.textContent,'/model');
  await model.fire('click');assert.deepEqual(post(f),[]);await f.send();assert.equal(post(f)[0].body.kind,'command');
});

test('a newer edit without markup wins over a held page, leaving no old choice to repaint',()=>{
  const index=vm.runInNewContext(source('timeline-pager.js')+';createTimelineEdits(m=>m?.edit_sequence||0,()=>null,new Set())');
  const old=message(), page={messages:[old]};
  index.observe({...old,edit_sequence:3,reply_markup:undefined},0);index.commit(page);
  assert.equal(page.messages[0].reply_markup,undefined);assert.equal(page.messages[0].agent,true);
});

test('a double click on one choice, a sibling after ACK and a detached/stale button cannot dispatch a second turn',async()=>{
  const f=fixture();await f.open();const m=message(),row=f.row(m), [a,b]=row.querySelectorAll('button').filter(b=>['Details','Shorter'].includes(b.textContent));
  assert.match(f.get('server-notice').textContent,/AI connector receives submitted turns and may forward them to a connected service/);
  assert.equal(f.get('text').placeholder,'Message the AI connector');
  assert.match(f.run('localAI.chatStatus(true)'),/not sent to the connector/);
  const held=deferred();f.handle=r=>r.method==='POST'?held.promise:null;
  await a.fire('click');await a.fire('click');await b.fire('click');assert.equal(post(f).length,1);
  const first=post(f)[0];assert.deepEqual(first,{method:'POST',p:root+'/interactions',body:{id:first.body.id,revision:'binding-01',kind:'action',callback_data:'opaque-1'}});
  held.resolve(Response.json({id:first.body.id,state:'queued'}));await turn();assert.equal(f.get('interaction-feedback').textContent,'');assert.equal(f.get('turn-status').textContent,'Queued');await b.fire('click');assert.equal(post(f).length,1);
  f.run(`displayTextVersion(rendered.get('m'), {...testMessage,edit_sequence:1,reply_markup:{inline_keyboard:[[{text:'New',callback_data:'next'}]]}})`);
  const replacement=row.querySelectorAll('button').find(b=>b.textContent==='New');await a.fire('click');assert.equal(a.isConnected,false);
  f.run(`activeView='search';updateComposer()`);await replacement.fire('click');assert.equal(replacement.isConnected,false);
  f.run(`activeView='timeline';updateComposer()`);f.state=descriptor({revision:'another'});await f.status();await replacement.fire('click');
  assert.equal(post(f).length,1);assert.equal(replacement.isConnected,false);
  f.run(`displayTextVersion(rendered.get('m'), {...testMessage,edit_sequence:2,reply_markup:undefined})`);assert.equal(row.querySelectorAll('fieldset').length,0);
});

test('lost/malformed ACK locks repeat sends; reconciliation reads the original device receipt, never repeats POST',async()=>{
  const f=fixture();await f.open();f.handle=r=>r.method==='POST'?Response.json({id:'wrong',state:'queued'}):null;
  await f.type('organize');await f.send();assert.match(f.get('interaction-feedback').textContent,/Outcome unknown/);assert.equal(f.get('text').value,'organize');
  await f.send();assert.equal(post(f).length,1);const id=post(f)[0].body.id;
  const held=deferred();f.handle=r=>r.p===root+'/interactions/'+id?held.promise:null;
  await f.get('interaction-check').fire('click');await f.get('interaction-check').fire('click');
  assert.equal(f.requests.filter(r=>r.p.endsWith(id)).length,1);await f.type('a later draft');held.resolve(Response.json({id,state:'completed'}));await turn();
  assert.equal(f.get('turn-status').textContent,'Completed');assert.equal(f.get('text').value,'a later draft');assert.ok(f.get('interaction-check').hidden);
  assert.equal(post(f).length,1);await f.send();assert.equal(post(f).length,2);assert.notEqual(post(f)[1].body.id,id);
  assert.equal(f.get('turn-status').textContent,'Queued'); assert.equal(f.get('interaction-feedback').textContent,'');
});

test('late status after suspension or lock does not restore permissions or run a hidden draft',async()=>{
  const f=fixture();await f.open();await f.type('keep this draft');const held=deferred();f.handle=r=>r.p===settings?held.promise:null;
  const stale=f.status();f.document.hidden=true;await f.document.fire('visibilitychange');f.state=descriptor({online:false});f.handle=null;
  f.document.hidden=false;await f.document.fire('visibilitychange');await turn();held.resolve(Response.json(descriptor()));await stale;
  assert.match(f.get('interaction-state').textContent,/offline/);await f.send();assert.deepEqual(post(f),[]);
  const unlockRace=deferred();f.handle=r=>r.p===settings?unlockRace.promise:null;const read=f.status();
  f.run('localGate.open=false; showAccess()');unlockRace.resolve(Response.json(descriptor()));await read;
  assert.equal(f.get('text').value,'');assert.equal(f.run('localAI.capability'),null);assert.equal(f.get('interaction-bar').hidden,true);
});

// Small local blobs stand in for boundary sizes. Browser journeys exercise the
// real chooser, drops, wire IDs and file bytes in scripts/web-local-ai.test.cjs.
function queueSizes(f,sizes) {
  f.run(`for (const size of ${JSON.stringify(sizes)}) {
    const chip=document.createElement('li'), file=new Blob(['x']);
    Object.defineProperties(file,{name:{value:'small.bin'},size:{value:size}});
    queuedFiles.set(chip,file); attachmentQueue.append(chip);
  } updateComposer()`);
}
test('media preflight rejects an entire over-limit set or caption before uploading anything',async()=>{
  const MiB=1024**2;
  for(const [sizes,text] of [[Array(17).fill(1),''],[[50*MiB+1,1],''],[[40*MiB,24*MiB+1],''],[[1],'é'.repeat(32769)]]) {
    const f=fixture(); f.state.media_version=1; await f.open(); queueSizes(f,sizes); await f.type(text); await f.send();
    assert.deepEqual(post(f),[]); assert.match(f.get('interaction-feedback').textContent,/Choose 1–16|Caption exceeds/);
    assert.equal(f.get('attachment-queue').childElementCount,sizes.length); assert.equal(f.get('text').value,text);
  }
});
test('only distinct, owned file receipts from the same qualified batch can complete a media turn',async()=>{
  for(const fault of ['duplicate','other batch','other device','agent','text','size','file path','proxy error']) {
    const f=fixture(); f.state.media_version=1; await f.open(); queueSizes(f,[1,1]);
    let count=0; f.handle=r=>{
      if(r.p!==root+'/messages/file') return;
      const second=++count===2, id=second && fault!=='duplicate'?B:A;
      if(second && fault==='proxy error') return Response.json({error:{code:'gateway_timeout',message:'No upstream receipt'}},{status:400});
      return Response.json({id,kind:second && fault==='text'?'text':'file',agent:second && fault==='agent',
        is_current_device:!(second && fault==='other device'),batch_id:second && fault==='other batch'?B:A,
        file:{size:second && fault==='size'?2:1,download_url:'/api/v1/files/'+(second && fault==='file path'?A:id)}},{status:201});
    };
    await f.send(); await f.send(); assert.equal(post(f).length,2,fault); assert.equal(count,2);
    assert.match(f.get('interaction-feedback').textContent,/1 of 2 uploads confirmed.+Upload outcome unknown/);
    assert.ok(f.get('send').disabled); assert.equal(f.get('attachment-queue').childElementCount,2);
  }
});
test('held upload ACK never submits after scope, grant, revision, draft or identity changed',async()=>{
  for(const boundary of ['view','permission','revision','offline','media','caption','lock']) {
    const f=fixture(), ack=deferred(); f.state.media_version=1; await f.open(); queueSizes(f,[1,1]); await f.type('exact caption');
    f.handle=r=>r.p===root+'/messages/file'?ack.promise:null;
    const sending=f.send(); await turn(); const [upload]=post(f); assert.equal(upload.p,root+'/messages/file');
    if(boundary==='view') f.run(`selectView('devices'); selectView('timeline')`);
    if(boundary==='permission' || boundary==='offline' || boundary==='media') {
      const key={permission:'can_operate',offline:'online',media:'media_version'}[boundary], initial=f.state[key];
      f.state[key]=false; await f.status(); f.state[key]=initial; await f.status();
    }
    if(boundary==='revision') {f.state.revision='changed'; await f.status();}
    if(boundary==='caption') await f.type('replacement');
    if(boundary==='lock') {f.run('showAccess()'); await f.open(); await f.type('new session');}
    ack.resolve(Response.json({id:B,kind:'file',is_current_device:true,batch_id:A,file:{size:1,download_url:'/api/v1/files/'+B}},{status:201}));
    await sending; assert.equal(post(f).length,1,boundary); assert.equal(f.get('attachment-queue').childElementCount,boundary==='lock'?0:2);
    assert.equal(f.get('text').value,{caption:'replacement',lock:'new session'}[boundary]||'exact caption');
    if(boundary==='revision') {await f.send(); assert.ok(f.get('send').disabled); assert.equal(post(f).length,1);}
  }
});

test('a definite capacity rejection can be followed by a fresh user click, never a scheduled retry',async()=>{
  const f=fixture();await f.open();const row=f.row(message()), b=row.querySelectorAll('button').find(b=>b.textContent==='Details');
  f.handle=r=>r.method==='POST'?Response.json({error:{code:'ai_capacity',message:'Queue is full'}},{status:429}):null;
  await b.fire('click');await turn();assert.match(f.get('interaction-feedback').textContent,/Not submitted: Queue is full/);assert.equal(post(f).length,1);
  f.handle=null;await b.fire('click');await turn();assert.equal(post(f).length,2);assert.notEqual(post(f)[0].body.id,post(f)[1].body.id);
  assert.equal(f.get('turn-status').textContent,'Queued'); assert.equal(f.get('interaction-feedback').textContent,'');
});

test('a missing receipt is still ambiguous; only deliberate abandonment allows a new, empty draft',async()=>{
  const f=fixture();await f.open();f.handle=r=>{if(r.method==='POST')throw Error('dropped'); return Response.json({error:{code:'not_found',message:'No receipt'}},{status:404});};
  await f.type('keep until confirmed');await f.send();await f.get('interaction-check').fire('click');await turn();assert.match(f.get('interaction-feedback').textContent,/Outcome unknown/);
  await f.get('interaction-new').fire('click');assert.equal(f.get('text').value,'keep until confirmed');f.confirm=true;
  await f.get('interaction-new').fire('click');assert.equal(f.get('text').value,'');assert.ok(f.get('send').disabled);assert.equal(post(f).length,1);
});

test('abandoning an unknown receipt cannot clear a new draft, a reconciled receipt, or a later chat visit',async()=>{
  for(const boundary of ['draft','receipt','receipt still missing','view']) {
    const f=fixture(); await f.open(); f.handle=r=>{if(r.method==='POST') throw Error('dropped');};
    await f.type('submitted draft'); await f.send(); const id=post(f)[0].body.id;
    const answer=confirmLater(f), abandon=f.get('interaction-new').fire('click');
    assert.match(f.prompts.at(-1).message,/may already have run/);
    if(boundary==='draft') await f.type('different draft');
    if(boundary==='receipt') {
      f.handle=r=>r.p===root+'/interactions/'+id?Response.json({id,state:'completed'}):null;
      await f.get('interaction-check').fire('click'); await turn(); await f.type('next draft');
    }
    if(boundary==='receipt still missing') {
      f.handle=()=>Response.json({error:{message:'No receipt'}},{status:404}); await f.get('interaction-check').fire('click'); await turn();
    }
    if(boundary==='view') f.run(`selectView('devices'); selectView('timeline')`);
    answer.resolve(true); await abandon;
    assert.equal(f.get('text').value,{draft:'different draft',receipt:'next draft'}[boundary] || 'submitted draft');
    assert.equal(f.get('interaction-check').hidden,boundary==='receipt');
    if (boundary==='receipt') assert.equal(f.get('turn-status').textContent,'Completed');
    else assert.match(f.get('interaction-feedback').textContent,/Outcome unknown/);
    assert.equal(post(f).length,1);
  }
});

test('switch PUT is explicit, losing its ACK never replays, and Open uses the existing dirty/busy guard',async()=>{
  const f=fixture({room:'default'});f.state=descriptor({enabled:false,online:false,timeline_id:'',timeline_name:''});await f.open();
  f.run(`activeView='settings';settingsPage.hidden=false`);await f.status();assert.equal(f.get('ai-status').textContent,'Off');
  assert.equal(f.get('ai-status').dataset.connector,undefined,'No dot while off');
  assert.equal(f.get('ai-token').hidden,true); assert.equal(f.get('ai-refresh').hidden,false);
  f.handle=r=>{if(r.method==='PUT'){f.state=descriptor({online:false});throw Error('lost switch ACK');}};
  f.get('ai-enabled').checked=true;await f.get('ai-enabled').fire('change');await turn();assert.equal(f.get('ai-open').hidden,true);
  await f.status();assert.equal(f.get('ai-enabled').checked,true);assert.equal(f.get('ai-open').textContent,'Open Agent');
  assert.match(f.get('ai-status').textContent,/Connector offline/);assert.equal(f.get('ai-status').dataset.connector,'offline');
  f.state=descriptor({online:true});await f.status();
  assert.match(f.get('ai-status').textContent,/Connector online/);assert.equal(f.get('ai-status').dataset.connector,'online');
  await f.type('unsent');await f.get('ai-open').fire('click');assert.deepEqual(f.navigation,[]);assert.equal(f.get('text').value,'unsent');
  f.confirm=true;await f.get('ai-open').fire('click');await turn();assert.deepEqual(f.navigation,['/?timeline='+A]);
  assert.deepEqual(f.requests.filter(r=>r.method==='PUT'),[{p:settings,method:'PUT',body:{enabled:true,revision:'binding-01'}}]);
});

const tokenPath=base+'/settings/integrations';
const apiToken={id:A,name:'Reader',scope:'read',last4:'read'};
const aiToken={id:B,name:'AI connector',scope:'ai_bridge',timeline_id:A,last4:'1234'};
async function tokenFixture(tokens=[], fields={}) {
  const f=fixture({room:'default'}); f.tokens=[...tokens]; f.state=descriptor(fields);
  await f.open(); f.run(`activeView='settings'; settingsPage.hidden=false`); await f.status(); await turn();
  const el=id=>f.get('integration-'+id), click=async id=>{await f.get(id).fire('click'); await turn();};
  return Object.assign(f,{el,click,submit:()=>el('form').fire('submit'), rows:()=>el('list').querySelectorAll('strong').map(b=>b.textContent),
    action:kind=>el('list').querySelectorAll('button').find(b=>b.textContent===kind)});
}

test('Settings embeds a native AI compatibility checkbox alongside, not inside, API token controls',()=>{
  const html=source('index.html'); const section=html.match(/<section[^>]+aria-labelledby="integrations-title"[\s\S]*?<\/section>/)[0];
  assert.match(section,/<h([1-6])\b[^>]*>API tokens<\/h\1>/); assert.match(section,/>Manage API tokens<\/button>/);
  assert.match(section,/<label><input type="checkbox" id="ai-enabled"[^>]*>AI compatibility<\/label>/);
  assert.match(section,/>Generate AI token<\/button>/); assert.match(section,/>Refresh status<\/button>/);
  assert.doesNotMatch(html,/This device ID|FERRY_AI_OPERATOR_DEVICE_IDS|AI integrations|<option value="ai_bridge"/i);
});

test('AI settings link to one example connector; other UI copy stays connector-neutral',()=>{
  const example = '<a href="https://github.com/Xalalau/pi-ferry" target="_blank" rel="noopener noreferrer">Example: pi-ferry</a>';
  const panel = source('index.html').match(/id="ai-settings">[\s\S]*?id="ai-enabled"/)[0];
  assert.ok(panel.includes(example));
  for (const file of readdirSync(join(__dirname,'assets')).filter(f=>/\.(?:html|js|css)$/.test(f))) {
    const copy = file === 'index.html' ? source(file).replace(example,'') : source(file);
    assert.ok(!/\b(?:pi(?:-ferry)?|telegram|openai|anthropic|chatgpt|claude|gemini)\b/i.test(copy.replace(/\bMath\.PI\b/g,'')), `Provider-specific text in ${file}`);
  }
  const description=source('index.html').match(/<p id="ai-description">([^<]+)<\/p>/)[1];
  assert.match(description,/\bconnector\b/i); assert.match(description,/\bAgent timeline\b/);
});

test('AI setup confirms fixed connector scope and binding; masked show-once, explicit copy, then filtered management',async()=>{
  const f=await tokenFixture([apiToken]), token='ferry_int_'+'x'.repeat(39)+aiToken.last4;
  let copies=0; f.document.execCommand=cmd=>{assert.equal(cmd,'copy');copies++;return true;};
  f.handle=r=>{if(r.p===tokenPath && r.method==='POST') {f.tokens.push(aiToken);return Response.json({...aiToken,token},{status:201});}};
  assert.equal(f.get('ai-token').textContent,'Generate AI token'); assert.ok(!f.el('dialog').open);
  await f.click('ai-token'); assert.equal(f.el('apply').textContent,'Generate AI token');
  assert.equal(f.el('fields').hidden,true); assert.equal(f.el('scopes').hidden,true); assert.deepEqual(post(f),[]);
  f.el('name').value='wrong'; f.el('scope').value='read_write'; await f.submit();
  assert.deepEqual(post(f),[{method:'POST',p:tokenPath,body:{name:'AI connector',scope:'ai_bridge',timeline_id:A}}]);
  assert.ok(f.el('secret').value===token); assert.equal(f.el('secret').type,'password'); assert.equal(copies,0);
  assert.match(f.el('reveal-hint').textContent,/Copy this token into your connector, not into chat/);
  await f.click('integration-copy'); assert.equal(copies,1); assert.equal(f.el('secret').type,'password');
  await f.click('integration-show'); assert.equal(f.el('secret').type,'text');
  await f.click('integration-done'); assert.equal(f.el('secret').value,''); assert.equal(f.el('secret').type,'password');
  assert.deepEqual(f.rows(),['AI connector']); assert.equal(f.el('new').hidden,true);
  await f.click('integration-close'); assert.equal(f.get('ai-token').textContent,'Manage AI token');
  await f.click('manage-integrations'); assert.deepEqual(f.rows(),['Reader']); assert.equal(f.el('new').textContent,'Generate API token');
  assert.deepEqual([...f.storage],[['ferry_device_token','test-device']]); assert.ok(!JSON.stringify([...f.requests,...f.navigation]).includes(token));
});

test('Refresh is read-only; a race with an existing token opens management, never duplicate issuance or silent rotation',async()=>{
  const f=await tokenFixture([apiToken]), legacy={...aiToken,name:'Office helper'}; f.tokens.push(legacy); // Keep the stored name.
  await f.click('ai-token'); assert.deepEqual(f.rows(),['Office helper']); assert.equal(f.el('form').hidden,true);
  const old=f.action('Regenerate'); await f.click('integration-refresh'); await old.fire('click'); assert.equal(f.el('form').hidden,true);
  await f.action('Regenerate').fire('click'); assert.match(f.el('review').textContent,/current token will stop working.+your connector/);
  await f.click('integration-cancel'); assert.deepEqual(post(f),[]);
  f.handle=r=>{if(r.method==='POST')return Response.json({...legacy,token:'ferry_int_'+'x'.repeat(39)+legacy.last4});
    if(r.method==='DELETE') {f.tokens=[apiToken]; return new Response(null,{status:204});}};
  await f.action('Regenerate').fire('click'); await f.submit(); await f.click('integration-done');
  await f.action('Revoke').fire('click'); assert.match(f.el('review').textContent,/cannot be undone/); await f.submit();
  assert.deepEqual(f.requests.filter(r=>r.method!=='GET').map(r=>[r.method,r.p]),[['POST',tokenPath+'/'+B+'/regenerate'],['DELETE',tokenPath+'/'+B]]);
  await f.click('integration-close'); f.tokens.push(aiToken); const before=f.requests.length;
  await f.click('ai-refresh'); assert.deepEqual(f.requests.slice(before).map(r=>[r.method,r.p]),[['GET',settings],['GET',tokenPath]]);
  assert.equal(f.get('ai-token').textContent,'Manage AI token'); assert.ok(!f.el('dialog').open);
});

test('closing a submitted AI issuance discards its secret; reentry lists after the ACK, never resubmits',async()=>{
  const f=await tokenFixture(), ack=deferred(), token='ferry_int_'+'x'.repeat(39)+aiToken.last4;
  await f.click('ai-token'); f.handle=r=>r.method==='POST' ? ack.promise : null;
  const sent=f.submit(); await turn(); await f.click('integration-close');
  assert.equal(f.el('secret').value,''); assert.ok(!f.el('dialog').open);
  const reads=f.requests.filter(r=>r.p===tokenPath && r.method==='GET').length;
  await f.click('ai-token'); assert.ok(!f.el('dialog').open);
  assert.equal(f.requests.filter(r=>r.p===tokenPath && r.method==='GET').length,reads);
  f.tokens.push(aiToken); ack.resolve(Response.json({...aiToken,token},{status:201})); await sent; await turn();
  assert.equal(f.get('ai-token').textContent,'Manage AI token'); await f.click('ai-token');
  assert.deepEqual(f.rows(),['AI connector']); assert.equal(f.el('secret').value,''); assert.equal(post(f).length,1);
});

test('failed metadata read opens a retryable list, not a generate confirmation',async()=>{
  const f=await tokenFixture(); f.handle=r=>r.p===tokenPath?Response.json({tokens:[{...aiToken,token:'must-not-appear'}]}):null;
  await f.click('ai-refresh'); await f.click('ai-token'); assert.equal(f.el('form').hidden,true);
  assert.match(f.el('status').textContent,/Could not load tokens/); assert.equal(f.el('new').disabled,true);
  assert.equal(f.el('secret').value,''); f.handle=null; await f.click('integration-refresh');
  assert.equal(f.el('new').textContent,'Generate AI token'); assert.equal(f.el('new').disabled,false); assert.deepEqual(post(f),[]);
});

test('another issuer conflict: actionable local error text and list refresh, no retry or fabricated token',async()=>{
  const f=await tokenFixture(); f.handle=r=>r.method==='POST' ? Response.json({error:{code:'ai_bridge_exists',message:'private error text'}},{status:409}):null;
  await f.click('ai-token'); await f.submit(); assert.match(f.el('status').textContent,/device that generated it/);
  assert.doesNotMatch(f.el('status').textContent,/private error/); assert.equal(f.el('new').disabled,true);
  assert.equal(f.el('refresh').disabled||false,false); assert.equal(f.el('catalog').hidden,false);
  await f.click('integration-refresh'); assert.match(f.el('status').textContent,/Revoke the AI token on the device that generated it/);
  assert.equal(f.el('new').hidden,true); assert.deepEqual(f.rows(),[]); assert.equal(f.el('secret').value,'');
  await f.click('integration-close'); assert.equal(f.get('ai-token').textContent,'Manage AI token');
  await f.click('ai-refresh'); assert.equal(f.get('ai-token').textContent,'Generate AI token'); assert.equal(post(f).length,1);
});

test('API scopes remain independent with AI off or restricted; revoke owned AI token but cannot rotate it',async()=>{
  for(const state of [{enabled:false},{can_operate:false}]) {
    const f=await tokenFixture([apiToken,aiToken],state);
    await f.click('ai-token'); assert.deepEqual(f.rows(),['AI connector']); assert.ok(f.action('Regenerate').disabled);
    await f.action('Regenerate').fire('click'); assert.equal(f.el('form').hidden,true);
    await f.action('Revoke').fire('click'); assert.equal(f.el('apply').textContent,'Revoke AI token');
    await f.click('integration-close'); await f.click('manage-integrations'); assert.deepEqual(f.rows(),['Reader']);
    await f.click('integration-new'); assert.equal(f.el('fields').hidden,false); assert.equal(f.el('scope').value,'read');
    f.el('name').value='Writer';f.el('scope').value='ai_bridge'; await f.submit(); assert.deepEqual(post(f),[]);
    f.el('scope').value='read_write'; f.handle=r=>r.method==='POST'?Response.json({...apiToken,...r.body,id:B,token:'ferry_int_'+'a'.repeat(39)+'read'},{status:201}):null;
    await f.submit(); assert.deepEqual(post(f),[{method:'POST',p:tokenPath,body:{name:'Writer',scope:'read_write'}}]);
    assert.ok(!f.el('reveal').hidden);
  }
});

test('AI issuance checks local proof and fences stale settings, navigation and lock changes before send',async()=>{
  for(const boundary of ['permission','revision','binding','verifier','navigation','valid']) {
    const f=await tokenFixture(), proof=deferred();f.storage.set('fixture-lock','verifier');
    f.verify=p=>p==='correct' && proof.promise;
    f.handle=r=>r.p===tokenPath && r.method==='POST' ? Response.json({...aiToken,token:'ferry_int_'+'x'.repeat(39)+aiToken.last4},{status:201}):null;
    await f.click('ai-token'); assert.equal(f.el('proof').hidden,false); assert.equal(f.el('apply').disabled,true);
    f.el('password').value='wrong'; await f.submit(); assert.match(f.el('status').textContent,/Nothing was sent/);
    assert.equal(f.el('password').value,'');assert.deepEqual(post(f),[]);
    f.el('password').value='correct'; const submitted=f.submit(); assert.equal(f.el('password').value,'');
    if(boundary==='binding') {f.state.timeline_id=B;await f.status();}
    if(boundary==='permission') {f.state.can_operate=false;await f.status(); f.state.can_operate=true;await f.status();}
    if(boundary==='revision') {f.state.revision='another';await f.status();}
    if(boundary==='verifier') f.storage.set('fixture-lock','changed');
    if(boundary==='navigation') f.run(`selectView('timeline')`);
    proof.resolve(true);await submitted;
    assert.equal(post(f).length,boundary==='valid'?1:0); assert.ok(!JSON.stringify(f.requests).includes('correct'));
    assert.equal(!!f.el('secret').value,boundary==='valid'); assert.equal(f.el('secret').type,'password');
  }
});

const live = f => f.watches.filter(w => !w.signal.aborted && !w.done);
const settle = async (n = 4) => { for (let i = 0; i < n; i++) await turn(); };

test('live progress: one long-poll, only for an operator viewing the managed timeline', async () => {
  const f = fixture(); await f.open(); await settle();
  assert.equal(live(f).length, 1); assert.equal(live(f)[0].url.pathname, root + '/ai/progress'); assert.equal(live(f)[0].url.search, '');
  f.run('pollServer(); updateComposer(); syncTimelineSurface(); agentProgress.sync()'); await settle();
  assert.equal(live(f).length, 1, 'never two loops');
  f.document.hidden = true; await f.document.fire('visibilitychange'); await settle();
  assert.equal(live(f).length, 0, 'a hidden tab stops watching');
  f.document.hidden = false; await f.document.fire('visibilitychange'); await settle();
  assert.equal(live(f).length, 1);
  f.run(`activeView='settings'; syncTimelineSurface()`); await settle();
  assert.equal(live(f).length, 0, 'leaving the timeline stops watching');
  for (const opts of [{room: B}, {room: 'default'}, {capability: false}]) {
    const g = fixture(opts); await g.open(); await settle(); assert.equal(g.watches.length, 0, JSON.stringify(opts));
  }
  const viewer = fixture(); viewer.state = descriptor({can_operate: false}); await viewer.open(); await settle();
  assert.equal(viewer.watches.length, 0, 'only operators watch');
});

test('live progress: passes the cursor back, shows the live bubble and decorates the published reply', async () => {
  const f = fixture(), E = 'e'.repeat(32), S = 'c'.repeat(32), M = 'd'.repeat(32), answers = [];
  const tool = {type: 'tool', name: 'bash', input: 'ls -la', output: 'a', status: 'done'};
  f.watch = w => new Promise((resolve, reject) => {
    w.signal.addEventListener('abort', () => reject(w.signal.reason), {once: true});
    answers.push(r => { w.done = true; resolve(r); });
  });
  await f.open(); await settle();
  answers.shift()(Response.json({epoch: E, revision: 4, turns: [{source: S, state: 'working', sequence: 1,
    blocks: [{type: 'thinking', text: 'hmm'}, tool]}]}));
  await settle();
  const list = f.get('agent-progress'), bubble = list.children[0];
  assert.equal(list.hidden, false); assert.equal(bubble.dataset.source, S); assert.equal(bubble.attrs['aria-live'], 'off');
  const blocks = bubble.children[1].children;
  assert.deepEqual(blocks.map(b => b.dataset.kind), ['thinking', 'tool']);
  await new Promise(r => setTimeout(r, 300)); await settle();
  assert.equal(live(f).length, 1); assert.equal(live(f)[0].url.search, `?epoch=${E}&after=4`);
  answers.shift()(Response.json({epoch: E, revision: 5, turns: [{source: S, state: 'completed', message_id: M, sequence: 2,
    blocks: [{type: 'thinking', text: 'hmm'}, tool, {type: 'text', text: 'Final'}]}]}));
  await settle();
  assert.equal(list.children.length, 0); assert.equal(list.hidden, true);
  const row = f.row(message({id: M, text: 'Final', reply_markup: undefined}));
  const activity = row.children.find(el => el.className === 'agent-activity');
  assert.ok(activity, 'the reply row carries its activity');
  assert.equal(activity.children[0].textContent, 'Activity · 1 tool');
  assert.deepEqual(activity.children[1].children.map(b => b.dataset.kind), ['thinking', 'tool'], 'the final text is the reply itself');
  const ordinary = f.row(message({id: 'f'.repeat(32), agent: false, text: 'peer', reply_markup: undefined}));
  assert.ok(!ordinary.children.some(el => el.className === 'agent-activity'));
});
