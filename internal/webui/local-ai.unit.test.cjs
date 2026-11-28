// Run the shipped app, router, token dialog and interaction controllers. Only
// transport, DOM primitives and unrelated surfaces are synthetic; no browser,
// real device credential, build, or second polling clock is needed here.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const {webcrypto} = require('node:crypto');
const source = name => readFileSync(join(__dirname,'assets',name),'utf8');
const shipped = ['link-preview','message-results','timelines','integrations','local-ai','timeline-interactions','app'].map(f=>source(f+'.js')).join('\n');
const A = 'a'.repeat(32), B = 'b'.repeat(32), base = '/api/v1', root = `${base}/timelines/${A}`, settings = base+'/settings/local-ai';
const descriptor = (fields = {}) => ({timeline_id:A,timeline_name:'Agent (2)',revision:'binding-01',enabled:true,online:true,can_operate:true,
  commands:[{command:'help',description:'Help'},{command:'status',description:'Status'}],...fields});
const turn = () => new Promise(resolve=>setImmediate(resolve));
const deferred = () => { let resolve; const promise = new Promise(r=>resolve=r); return {promise,resolve}; };
const noop = () => {};
function fixture({room=A, capability=true} = {}) {
  let focused;
  class Element {
    constructor(tag = 'div', id = '') {
      Object.assign(this,{tag,id,attrs:{},listeners:{},hidden:false,children:[],style:{},dataset:{},value:'',textContent:'',options:[]});
      const names = new Set(); this.classList = {add:k=>names.add(k),remove:k=>names.delete(k),toggle:(k,v)=>v?names.add(k):names.delete(k)};
    }
    addEventListener(k,fn) { (this.listeners[k] ||= []).push(fn); }
    fire(k,event={}) { const e = {preventDefault:noop,target:this,...event}; return Promise.all([this['on'+k]?.(e),...(this.listeners[k]||[]).map(fn=>fn(e))]); }
    setAttribute(k,v) { this.attrs[k]=v; } getAttribute(k) { return this.attrs[k]; } removeAttribute(k) { delete this.attrs[k]; }
    focus() { focused=this; } select() {} showModal() { this.open=true; } close() { this.open=false; }
    append(...nodes) { for (const el of nodes) { if (!(el instanceof Element)) continue; el.remove(); el.parentElement=this; this.children.push(el); } }
    replaceChildren(...nodes) { for (const child of [...this.children]) child.remove(); this.append(...nodes); }
    get childElementCount() { return this.children.length; } get firstElementChild() { return this.children[0]; }
    get isConnected() { return !!this.root || !!this.parentElement?.isConnected; }
    contains(node) { return !!node && (node===this || this.contains(node.parentElement)); }
    remove() { if (this.parentElement) {const a=this.parentElement.children; a.splice(a.indexOf(this),1); this.parentElement=null;} }
    before(el) { this.parentElement?.append(el); } after(el) { this.parentElement?.append(el); }
    descendants() { return this.children.flatMap(el=>[el,...el.descendants()]); }
    querySelectorAll(s) { return this.descendants().filter(el=>el.tag===s || el.className===s.slice(1) && s.startsWith('.')); }
    querySelector(s) { return s.startsWith('#') ? get(s.slice(1)) : this.querySelectorAll(s)[0] || (s==='output' ? new Element(s) : null); }
  }
  const ids=new Map();
  const get=id=>{ if(!ids.has(id)) { const el=new Element('div',id); el.root=true; ids.set(id,el); } return ids.get(id); };
  const actions = new Element(); actions.className = 'timeline-buttons'; get('timeline-problem').append(actions);
  get('timeline-select').options = get('timeline-select').children;
  get('timeline-confirm-phrase').textContent = 'Delete all';
  class Option extends Element { constructor(name,value) { super('option'); this.textContent=name; this.value=value; } }
  get('server-notice').textContent = source('index.html').match(/id="server-notice"[^>]*>([^<]*)</)[1];
  get('text').placeholder="What's on your mind?"; get('interaction-menu').hidden=true; get('timeline-recovery').hidden=true;
  const document=Object.assign(new Element(),{hidden:false,body:get('body'),documentElement:get('html'),createElement:tag=>new Element(tag),
    createElementNS:(_,tag)=>new Element(tag),getElementById:get,querySelector:s=>s.startsWith('#')?get(s.slice(1)):null,querySelectorAll:()=>[]});
  Object.defineProperty(document,'activeElement',{get:()=>focused});
  const location={origin:'http://ferry.test',protocol:'http:',search:room==='default'?'':'?timeline='+room,assign:url=>f.navigation.push(url)};
  const window=Object.assign(new Element(),{innerHeight:640,innerWidth:320,scrollY:0,scrollTo:noop,confirm:()=>f.confirm});
  const idle={reset:noop,clear:noop,close:noop,add:noop,sync:noop,refresh:noop,scrolled:noop,syncSelection:noop,clearActions:noop,viewChanged:noop,
    updateRow:noop,preferenceChanged:noop,invalidate:noop,forget:noop,poll:noop,leave:noop,stop:noop,cleared:noop,query:()=>'',row:()=>null};
  const f={requests:[],navigation:[],previewCards:[],state:descriptor(),confirm:false,get,document,
    rooms:[{id:'default',name:'Default'},{id:B,name:'Agent'},{id:A,name:'Agent (2)'}]};
  const storage=new Map([['ferry_device_token','test-device']]);
  const ctx=vm.createContext({document,window,location,URL,URLSearchParams,crypto:webcrypto,AbortController,Headers,Response,DOMException,Blob,navigator:{},
    devicePixelRatio:1,setTimeout,clearTimeout,queueMicrotask,Option,IntersectionObserver:class{},localStorage:{getItem:k=>storage.get(k)??null},
    FerryLocalLock:{key:'fixture-lock'},FerryExport:{bounded:(s,fn)=>fn(s),manager:()=>idle},FerryLinkPreview:{reset:noop,forget:noop,setActiveView:noop,
      forLink:(a,link)=>{f.previewCards.push(link.href);return new Element('ferry-link-preview');}},browserSettings:{bind:noop,suspend:noop,values:{links:'card','auto-youtube-thumbnails':true}},
    createLocalGate:()=>({open:true,check:noop,settings:noop,clearPasswords:noop}),createTimelineEdits:()=>idle,createTimelinePager:()=>idle,
    createHistoryPrefetch:()=>idle,createSidebar:()=>idle,createMessageSearch:()=>idle,createFavorites:()=>idle,
    fileBatchLayout:el=>({...idle,context:idle,add:row=>el.append(row.article)}),
    fetch:async(url,o)=>{
      const p=new URL(url).pathname, body=o.body?JSON.parse(o.body):undefined;
      const r={p,method:o.method||'GET',body}; f.requests.push(r);
      assert.equal(new URL(url).origin,location.origin); assert.equal(o.headers.get('Authorization'),'Bearer test-device');
      assert.equal(o.mode,'same-origin'); assert.equal(o.redirect,'error');
      if(f.handle) {const res=await f.handle(r); if(res) return res;}
      if(p===settings) return Response.json(f.state);
      if(p===base+'/timelines') return Response.json({timelines:f.rooms});
      if(p.endsWith('/interactions')) return Response.json({id:body.id,state:'queued'},{status:201});
      if(p.endsWith('/messages/text')) return Response.json({},{status:201});
      throw Error('Unexpected fixture path: '+p);
    }});
  vm.runInContext(shipped,ctx);
  const run=code=>vm.runInContext(code,ctx);
  return Object.assign(f,{run,storage,open:()=>run(`deviceToken='test-device'; showApp({id:'operator-42',name:'Phone'}, new Headers(${JSON.stringify({'X-Ferry-Timelines':'1',...(capability?{'X-Ferry-Local-AI':'1'}:{})})}))`),
    status:()=>run('localAI.refresh()'),send:()=>get('composer').fire('submit'),type:async text=>{get('text').value=text;await get('text').fire('input');},
    row(message) { ctx.testMessage=message; run('renderMessage(testMessage)'); return get('messages').children.at(-1); },
  });
}
const post = f=>f.requests.filter(r=>r.method==='POST');
function message(fields={}) {return {id:'m',sequence:1,kind:'text',sender_name:'Pi',text:'https://youtu.be/dQw4w9WgXcQ',agent:true,
  reply_markup:{inline_keyboard:[[{text:'Details',callback_data:'opaque-1'},{text:'Shorter',callback_data:'opaque-2'}]]},...fields};}

require('./local-ai-command-cases.cjs')({fixture, post, root, message, deferred, turn});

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
  f.confirm=true; await f.get('ai-open').fire('click'); assert.deepEqual(f.navigation,['/?timeline='+A]);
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
  assert.match(f.get('server-notice').textContent,/Shared on Ferry\. Submitted turns also reach local Pi and its model\./);
  const held=deferred();f.handle=r=>r.method==='POST'?held.promise:null;
  await a.fire('click');await a.fire('click');await b.fire('click');assert.equal(post(f).length,1);
  const first=post(f)[0];assert.deepEqual(first,{method:'POST',p:root+'/interactions',body:{id:first.body.id,revision:'binding-01',kind:'action',callback_data:'opaque-1'}});
  held.resolve(Response.json({id:first.body.id,state:'queued'}));await turn();assert.equal(f.get('interaction-feedback').textContent,'Choice submitted.');await b.fire('click');assert.equal(post(f).length,1);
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
  assert.equal(f.get('interaction-feedback').textContent,'Receipt: completed.');assert.equal(f.get('text').value,'a later draft');assert.ok(f.get('interaction-check').hidden);
  assert.equal(post(f).length,1);await f.send();assert.equal(post(f).length,2);assert.notEqual(post(f)[1].body.id,id);
  assert.equal(f.get('interaction-feedback').textContent,'Turn submitted.');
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

test('a definite capacity rejection can be followed by a fresh user click, never a scheduled retry',async()=>{
  const f=fixture();await f.open();const row=f.row(message()), b=row.querySelectorAll('button').find(b=>b.textContent==='Details');
  f.handle=r=>r.method==='POST'?Response.json({error:{code:'ai_capacity',message:'Queue is full'}},{status:429}):null;
  await b.fire('click');await turn();assert.match(f.get('interaction-feedback').textContent,/Not submitted: Queue is full/);assert.equal(post(f).length,1);
  f.handle=null;await b.fire('click');await turn();assert.equal(post(f).length,2);assert.notEqual(post(f)[0].body.id,post(f)[1].body.id);
  assert.equal(f.get('interaction-feedback').textContent,'Choice submitted.');
});

test('a missing receipt is still ambiguous; only deliberate abandonment allows a new, empty draft',async()=>{
  const f=fixture();await f.open();f.handle=r=>{if(r.method==='POST')throw Error('dropped'); return Response.json({error:{code:'not_found',message:'No receipt'}},{status:404});};
  await f.type('keep until confirmed');await f.send();await f.get('interaction-check').fire('click');await turn();assert.match(f.get('interaction-feedback').textContent,/Outcome unknown/);
  await f.get('interaction-new').fire('click');assert.equal(f.get('text').value,'keep until confirmed');f.confirm=true;
  await f.get('interaction-new').fire('click');assert.equal(f.get('text').value,'');assert.ok(f.get('send').disabled);assert.equal(post(f).length,1);
});

test('switch PUT is explicit, losing its ACK never replays, and Open uses the existing dirty/busy guard',async()=>{
  const f=fixture({room:'default'});f.state=descriptor({enabled:false,online:false,timeline_id:'',timeline_name:''});await f.open();
  f.run(`activeView='settings';settingsPage.hidden=false`);await f.status();assert.match(f.get('ai-setup').textContent,/operator-42/);
  f.handle=r=>{if(r.method==='PUT'){f.state=descriptor({online:false});throw Error('lost switch ACK');}};
  f.get('ai-enabled').checked=true;await f.get('ai-enabled').fire('change');await turn();assert.equal(f.get('ai-open').hidden,true);
  await f.status();assert.equal(f.get('ai-enabled').checked,true);assert.equal(f.get('ai-open').textContent,'Open Agent (2) timeline');
  await f.type('unsent');await f.get('ai-open').fire('click');assert.deepEqual(f.navigation,[]);assert.equal(f.get('text').value,'unsent');
  f.confirm=true;await f.get('ai-open').fire('click');assert.deepEqual(f.navigation,['/?timeline='+A]);
  assert.deepEqual(f.requests.filter(r=>r.method==='PUT'),[{p:settings,method:'PUT',body:{enabled:true,revision:'binding-01'}}]);
});

test('the existing token dialog issues ai_bridge only for the reviewed enabled ID, never storing the secret',async()=>{
  const f=fixture({room:'default'});await f.open();f.run(`activeView='settings'; settingsPage.hidden=false`);await f.status();
  const token='ferry_int_'+'x'.repeat(43), issued=[];
  f.handle=r=>{if(r.p===base+'/settings/integrations') {if(r.method==='GET') return Response.json({tokens:[]});issued.push(r.body);return Response.json({...r.body,id:B,last4:'xxxx',token},{status:201});}};
  await f.get('manage-integrations').fire('click');await turn();await f.get('integration-new').fire('click');
  f.get('integration-name').value='Pi';f.get('integration-scope').value='ai_bridge';f.state=descriptor({timeline_id:B});await f.status();
  await f.get('integration-form').fire('submit');assert.deepEqual(issued,[]);assert.ok(f.get('integration-ai-option').disabled);
  f.state=descriptor({can_operate:false});await f.status();assert.ok(f.get('integration-ai-option').hidden);
  f.state=descriptor();await f.status();await f.get('integration-form').fire('submit');assert.deepEqual(issued,[{name:'Pi',scope:'ai_bridge',timeline_id:A}]);
  assert.equal(f.get('integration-secret').value,token);await f.get('integration-done').fire('click');assert.equal(f.get('integration-secret').value,'');
  assert.deepEqual([...f.storage],[['ferry_device_token','test-device']]);assert.ok(f.requests.every(r=>!JSON.stringify(r).includes(token)));
});
