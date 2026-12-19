const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const one = '1'.repeat(32), two = '2'.repeat(32);
const jpeg = new Blob([Uint8Array.from([255,216,255,192,0,17,8,0,2,0,3,3,1,17,0,2,17,0,3,17,0,255,217])],{type:'image/jpeg'});
function deferred() { let resolve; const promise = new Promise(r => { resolve=r; }); return {promise,resolve}; }
function fakeTimers() {
  let next = 0, now = 0;
  const tasks = new Map();
  return {
    setTimeout(work, delay) { const id = ++next; tasks.set(id, {work, at:now + delay}); return id; },
    clearTimeout(id) { tasks.delete(id); },
    advance(milliseconds) {
      now += milliseconds;
      for (const [id, task] of [...tasks].sort((a,b) => a[1].at - b[1].at)) {
        if (task.at <= now && tasks.delete(id)) task.work();
      }
    },
    get size() { return tasks.size; },
  };
}
const settled = () => new Promise(resolve => setImmediate(resolve));
function setup({saved = [], validate = ids => ids, validationResponse, fetchPreview, previewResponse,
  status = 200, put, failList = false, resident = () => [], timers} = {}) {
  let now = 1000000000, owner = new AbortController();
  const data = new Map(saved.map(id => [`device:${id}`, {key:`device:${id}`,device:'device',id,saved:now-1000,expires:now+100000,blob:jpeg}]));
  const calls = [], invalid = [], warnings = [], expired = [];
  const storage = {
    list:async()=>{if(failList)throw Error('storage disabled');return [...data.values()];},
    get:async key=>data.get(key),
    put:async record=>{if(put)await put(record);data.set(record.key,record);},
    remove:async keys=>{for(const key of keys)data.delete(key);},
  };
  const context = vm.createContext({Blob,Response,Headers,Uint8Array,AbortController,AbortSignal,DOMException,Date,
    setTimeout:timers?.setTimeout || setTimeout, clearTimeout:timers?.clearTimeout || clearTimeout, console});
  for (const name of ['raster-header.js','preview-bytes.js','image-limit.js','image-cache.js']) vm.runInContext(fs.readFileSync(__dirname+'/assets/'+name,'utf8'),context);
  const request=async(path,options)=>{
    calls.push(path);
    if(path.endsWith('/validate')){
      const ids=JSON.parse(options.body).ids;
      if (validationResponse) return validationResponse(ids, options.signal);
      return new Response(JSON.stringify({valid_ids:await validate(ids, options.signal)}),{headers:{'Content-Type':'application/json'}});
    }
    if(fetchPreview)await fetchPreview(options.signal);
    if(previewResponse)return previewResponse(options.signal);
    return new Response(jpeg,{status,headers:{'Content-Type':'image/jpeg','X-Ferry-Preview-Max-Age':'600','X-Ferry-Preview-Expires-At':'2026-12-20T00:00:00Z'}});
  };
  const cache=context.createImagePreviewCache({request,storage,session:()=>owner.signal,clock:()=>now,
    resident, expired:ids=>expired.push(...ids), invalidated:ids=>invalid.push(...ids),report:text=>warnings.push(text)});
  cache.connect('device',true);
  const message=id=>({id,file:{download_url:'/api/v1/files/'+id}});
  return {cache,data,calls,invalid,warnings,expired,message,queue:context.createImagePreviewQueue(),signal:()=>owner.signal,advance:ms=>now+=ms,renew:()=>owner=new AbortController()};
}

test('thumbnail headers allow old and profiled JPEGs within both the area and long-edge limits', async () => {
  const frame = Buffer.from(await jpeg.arrayBuffer());
  // A maximum-length APP2 segment before the size marker, as with a large ICC profile.
  const app2 = Buffer.alloc(65537);
  app2.writeUInt16BE(0xffe2);
  app2.writeUInt16BE(65535, 2);
  app2.write('ICC_PROFILE\0\x01\x01', 4);
  for (const [width, height, accepted] of [
    [512, 288, true], [601, 1307, true], [1024, 768, true], [2048, 384, true],
    [2049, 1, false], [768, 1025, false], [100, 0, false],
  ]) {
    frame.writeUInt16BE(height, 7);
    frame.writeUInt16BE(width, 9);
    const body = width === 512 ? frame : Buffer.concat([frame.subarray(0, 2), app2, frame.subarray(2)]);
    const s = setup({previewResponse: () => new Response(body, {headers:{
      'Content-Type':'image/jpeg', 'X-Ferry-Preview-Max-Age':'600', 'X-Ferry-Preview-Expires-At':'2026-12-20T00:00:00Z',
    }})});
    const read = s.cache.read(s.message(one), s.signal());
    if (accepted) assert.deepEqual(Buffer.from(await (await read).arrayBuffer()), body);
    else await assert.rejects(read, /Invalid thumbnail dimensions/);
    assert.equal(s.data.size, accepted ? 1 : 0);
  }
});

test('reconnect validates all stored IDs and removes deleted off-timeline entries before read',async()=>{
  const s=setup({saved:[one,two],validate:ids=>ids.filter(id=>id===one)});
  const value=await s.cache.read(s.message(one),s.signal());
  assert.equal(value,jpeg);assert.deepEqual(s.invalid,[two]);assert.equal(s.data.has('device:'+two),false);
  assert.deepEqual(s.calls,['/api/v1/image-previews/validate']);
  await s.cache.read(s.message(one),s.signal());assert.equal(s.calls.length,1);
  s.cache.pause();s.renew();
  await s.cache.read(s.message(one),s.signal());assert.equal(s.calls.length,2);
});

test('failed validation cannot display a stale disk thumbnail',async()=>{
  const s=setup({saved:[one],validate:()=>{throw Error('offline');}});
  await assert.rejects(s.cache.read(s.message(one),s.signal()),/offline/);
  assert.equal(s.calls.length,1);assert.equal(s.data.size,1);
});

test('a delayed fetch cannot repopulate a recalled thumbnail',async()=>{
  const gate=deferred(),started=deferred();
  const s=setup({fetchPreview:()=>{started.resolve();return gate.promise;}});
  const loading=s.cache.read(s.message(one),s.signal());
  await started.promise;s.cache.forget(one);gate.resolve();
  await assert.rejects(loading,/Image changed/);
  assert.equal(s.data.size,0);
});

test('a recall winning during a disk write is removed after the commit',async()=>{
  const gate=deferred(),started=deferred();
  const s=setup({put:()=>{started.resolve();return gate.promise;}});
  const loading=s.cache.read(s.message(one),s.signal());
  await started.promise;s.cache.forget(one);gate.resolve();
  await assert.rejects(loading,/Image changed/);assert.equal(s.data.size,0);
});

test('a session replacement fences both disk reads and stale write completion',async()=>{
  const gate=deferred(),started=deferred();
  const s=setup({put:()=>{started.resolve();return gate.promise;}});
  const loading=s.cache.read(s.message(one),s.signal());
  await started.promise;s.cache.connect('another-device',true);s.renew();gate.resolve();
  await assert.rejects(loading,/Image session changed/);assert.equal(s.data.size,0);
});

test('reads do not slide expiry and expired entries require a new bounded thumbnail',async()=>{
  const s=setup();
  await s.cache.read(s.message(one),s.signal());
  const saved=s.data.get('device:'+one);
  s.advance(1000);await s.cache.read(s.message(one),s.signal());
  assert.equal(s.data.get('device:'+one).expires,saved.expires);
  s.advance(600001);await s.cache.read(s.message(one),s.signal());
  assert.equal(s.calls.filter(p=>p.endsWith('/thumbnail')).length,2);
});

test('missing capability never downloads an original as a thumbnail fallback',async()=>{
  const s=setup();s.cache.connect('device',false);
  await assert.rejects(s.cache.read(s.message(one),s.signal()),/Update the server/);
  assert.equal(s.calls.length,0);
});

test('an unavailable thumbnail never broadcasts deletion of a live original',async()=>{
  const s=setup({status:404});
  await assert.rejects(s.cache.read(s.message(one),s.signal()),/Thumbnail unavailable/);
  assert.deepEqual(s.invalid,[]);
  await assert.rejects(s.cache.read(s.message(one),s.signal()),/Thumbnail unavailable/);
  assert.equal(s.calls.filter(p=>p.endsWith('/thumbnail')).length,2,'404 is not a durable original tombstone');
});

test('an entry committed by another tab after inventory snapshot needs its own validation',async()=>{
  const s=setup({validate:()=>[]});
  await s.cache.reconcile();
  s.data.set('device:'+two,{key:'device:'+two,device:'device',id:two,saved:1000000000,expires:1000100000,blob:jpeg});
  await assert.rejects(s.cache.read(s.message(two),s.signal()),/no longer available/);
  assert.deepEqual(s.invalid,[two]);assert.equal(s.data.size,0);
  assert.deepEqual(s.calls,['/api/v1/image-previews/validate']);
});

test('losing the server cache capability retires unvalidated stored bytes',async()=>{
  const s=setup({saved:[one]});s.cache.connect('device',false);
  await new Promise(resolve=>setTimeout(resolve,0));
  assert.equal(s.data.size,0);
});

test('rendered IDs remain covered after disk budget eviction',async()=>{
  let existing=true;
  const s=setup({resident:()=>[one],validate:ids=>existing ? ids : []});
  await s.cache.read(s.message(one),s.signal());
  s.data.clear();existing=false;
  await s.cache.reconcile(true);
  assert.deepEqual(s.invalid,[one]);
});

test('rendered thumbnails expire without invalidating their original message',async()=>{
  const s=setup({resident:()=>[one]});
  await s.cache.read(s.message(one),s.signal());
  s.advance(600001);await s.cache.reconcile(true);
  assert.deepEqual(s.expired,[one]);assert.deepEqual(s.invalid,[]);
  assert.equal(s.data.size,0);
});

test('validation preserves healthy caches owned by other device connections',async()=>{
  const s=setup();
  s.data.set('another:'+two,{key:'another:'+two,device:'another',id:two,saved:1000000000,expires:1000100000,blob:jpeg});
  await s.cache.reconcile(true);
  assert.equal(s.data.size,1);assert.deepEqual(s.calls,[]);
});

test('a shared validation header deadline releases readers and fences a late deletion reply', async () => {
  const timers = fakeTimers(), held = deferred(), started = deferred();
  let first = true, validationSignal;
  const s = setup({saved:[one], timers, validate:(ids, signal) => {
    if (!first) return ids;
    first = false; validationSignal = signal; started.resolve(); return held.promise;
  }});
  const loading = s.cache.read(s.message(one), s.signal());
  const failed = assert.rejects(loading, {name:'TimeoutError'});
  await started.promise;
  timers.advance(15000);
  await failed;
  assert.equal(validationSignal.aborted, true);
  assert.equal(await s.cache.read(s.message(one), s.signal()), jpeg, 'a fresh validation can recover');
  held.resolve([]);
  await settled();
  assert.deepEqual(s.invalid, [], 'a timed-out response cannot retract a live image');
  assert.equal(s.data.size, 1);
  assert.deepEqual(s.calls, ['/api/v1/image-previews/validate', '/api/v1/image-previews/validate']);
  assert.equal(timers.size, 0);
});

test('the shared validation deadline includes a stalled JSON body', async () => {
  const timers = fakeTimers(), body = deferred(), started = deferred();
  let first = true, validationSignal;
  const s = setup({saved:[one], timers, validationResponse:(ids, signal) => {
    if (!first) return new Response(JSON.stringify({valid_ids:ids}));
    first = false; validationSignal = signal;
    return {ok:true, json:() => { started.resolve(); return body.promise; }};
  }});
  const loading = s.cache.read(s.message(one), s.signal());
  const failed = assert.rejects(loading, {name:'TimeoutError'});
  await started.promise;
  timers.advance(15000);
  await failed;
  assert.equal(validationSignal.aborted, true);
  assert.equal(await s.cache.read(s.message(one), s.signal()), jpeg);
  body.resolve({valid_ids:[]});
  await settled();
  assert.deepEqual(s.invalid, []);
  assert.equal(s.data.size, 1);
  assert.equal(timers.size, 0);
});

test('one cancelled reader frees the image queue while another keeps the shared validation', async () => {
  const timers = fakeTimers(), held = deferred(), started = deferred();
  let validationSignal;
  const s = setup({saved:[one,two], timers, validate:(ids, signal) => {
    validationSignal = signal; started.resolve(); return held.promise;
  }});
  const first = new AbortController(), second = new AbortController();
  const abandoned = s.queue(first.signal, () => s.cache.read(s.message(one), first.signal));
  const cancelled = assert.rejects(abandoned, {name:'AbortError'});
  await started.promise;
  const retained = s.cache.read(s.message(two), second.signal);
  const nextOriginal = s.queue(second.signal, async () => 'explicit image can open');
  first.abort();
  await cancelled;
  assert.equal(await nextOriginal, 'explicit image can open', 'no shared validation head-of-line block');
  assert.equal(validationSignal.aborted, false, 'another consumer still owns the foreground validation');
  held.resolve([one,two]);
  assert.equal(await retained, jpeg);
  assert.deepEqual(s.calls, ['/api/v1/image-previews/validate']);
  assert.deepEqual(s.invalid, []);
  assert.equal(timers.size, 0);
});

test('pause, retirement and connection replacement abort validation without late admission', async () => {
  for (const action of ['pause','retire','connect']) {
    const timers = fakeTimers(), body = deferred(), started = deferred();
    let first = true, validationSignal;
    const s = setup({saved:[one], timers, validationResponse:(ids, signal) => {
      if (!first) return new Response(JSON.stringify({valid_ids:ids}));
      first = false; validationSignal = signal;
      return {ok:true, json:() => { started.resolve(); return body.promise; }};
    }});
    const loading = s.cache.read(s.message(one), s.signal());
    const cancelled = assert.rejects(loading, {name:'AbortError'});
    await started.promise;
    if (action === 'connect') s.cache.connect('another-device', true);
    else await s.cache[action]();
    await cancelled;
    assert.equal(validationSignal.aborted, true, action);
    assert.equal(s.signal().aborted, false, 'cache pause is independent of the authenticated session');
    if (action === 'retire') s.cache.connect('device', true);
    const recovered = await s.cache.read(s.message(one), s.signal());
    assert.deepEqual(new Uint8Array(await recovered.arrayBuffer()), new Uint8Array(await jpeg.arrayBuffer()), action + ' recovers');
    body.resolve({valid_ids:[]});
    await settled();
    assert.deepEqual(s.invalid, [], action + ' cannot publish an old deletion result');
    assert.equal(timers.size, 0);
  }
});

test('an unseen disk entry uses a bounded validation body after the inventory is ready', async () => {
  const timers = fakeTimers(), held = deferred(), started = deferred();
  let signal;
  const s = setup({timers, validationResponse:(_ids, pending) => {
    signal = pending;
    return {ok:true, json:() => { started.resolve(); return held.promise; }};
  }});
  await s.cache.reconcile();
  s.data.set('device:'+one, {key:'device:'+one,device:'device',id:one,saved:1000000000,expires:1000100000,blob:jpeg});
  const loading = s.cache.read(s.message(one), s.signal());
  const failed = assert.rejects(loading, {name:'TimeoutError'});
  await started.promise;
  timers.advance(15000);
  await failed;
  assert.equal(signal.aborted, true);
  held.resolve({valid_ids:[]});
  await settled();
  assert.deepEqual(s.invalid, []);
  assert.equal(s.data.size, 1);
  assert.equal(timers.size, 0);
});

test('a gallery-style thumbnail header stall releases the serial image queue at its deadline', async () => {
  const timers = fakeTimers(), held = deferred(), started = deferred();
  let thumbnailSignal;
  const s = setup({timers, fetchPreview:signal => {
    thumbnailSignal = signal; started.resolve(); return held.promise;
  }});
  const loading = s.queue(s.signal(), () => s.cache.read(s.message(one), s.signal()));
  const failed = assert.rejects(loading, {name:'TimeoutError'});
  await started.promise;
  const following = s.queue(s.signal(), async () => 'next selected image');
  timers.advance(60000);
  await failed;
  assert.equal(thumbnailSignal.aborted, true);
  assert.equal(await following, 'next selected image');
  held.resolve();
  await settled();
  assert.equal(s.data.size, 0, 'a timed-out late thumbnail must not enter disk storage');
  assert.deepEqual(s.calls, ['/api/v1/files/'+one+'/thumbnail']);
  assert.equal(timers.size, 0);
});

test('a thumbnail body deadline fences late bytes and session pause also aborts active thumbnail reads', async () => {
  for (const action of ['timeout','pause']) {
    const timers = fakeTimers(), started = deferred();
    let stream, thumbnailSignal;
    const s = setup({timers, previewResponse:signal => {
      thumbnailSignal = signal;
      return new Response(new ReadableStream({start(controller) { stream = controller; started.resolve(); }}), {
        headers:{'Content-Type':'image/jpeg','X-Ferry-Preview-Max-Age':'600','X-Ferry-Preview-Expires-At':'2026-12-20T00:00:00Z'},
      });
    }});
    const loading = s.cache.read(s.message(one), s.signal());
    const failed = assert.rejects(loading, {name:action === 'timeout' ? 'TimeoutError' : 'AbortError'});
    await started.promise;
    if (action === 'timeout') timers.advance(60000); else s.cache.pause();
    await failed;
    assert.equal(thumbnailSignal.aborted, true);
    stream.enqueue(new Uint8Array(await jpeg.arrayBuffer())); stream.close();
    await settled();
    assert.equal(s.data.size, 0, action + ' prevents late cache publication');
    assert.deepEqual(s.invalid, []);
    assert.equal(timers.size, 0);
  }
});
