const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const one = '1'.repeat(32), two = '2'.repeat(32);
const jpeg = new Blob([Uint8Array.from([255,216,255,192,0,17,8,0,2,0,3,3,1,17,0,2,17,0,3,17,0,255,217])],{type:'image/jpeg'});
function deferred() { let resolve; const promise = new Promise(r => { resolve=r; }); return {promise,resolve}; }
function setup({saved = [], validate = ids => ids, fetchPreview, status = 200, put, failList = false, resident = () => []} = {}) {
  let now = 1000000000, owner = new AbortController();
  const data = new Map(saved.map(id => [`device:${id}`, {key:`device:${id}`,device:'device',id,saved:now-1000,expires:now+100000,blob:jpeg}]));
  const calls = [], invalid = [], warnings = [], expired = [];
  const storage = {
    list:async()=>{if(failList)throw Error('storage disabled');return [...data.values()];},
    get:async key=>data.get(key),
    put:async record=>{if(put)await put(record);data.set(record.key,record);},
    remove:async keys=>{for(const key of keys)data.delete(key);},
  };
  const context = vm.createContext({Blob,Response,Headers,Uint8Array,AbortController,DOMException,Date,setTimeout,clearTimeout,console});
  for (const name of ['raster-header.js','preview-bytes.js','image-cache.js']) vm.runInContext(fs.readFileSync(__dirname+'/assets/'+name,'utf8'),context);
  const request=async(path,options)=>{
    calls.push(path);
    if(path.endsWith('/validate')){
      const ids=JSON.parse(options.body).ids;
      return new Response(JSON.stringify({valid_ids:await validate(ids)}),{headers:{'Content-Type':'application/json'}});
    }
    if(fetchPreview)await fetchPreview();
    return new Response(jpeg,{status,headers:{'Content-Type':'image/jpeg','X-Ferry-Preview-Max-Age':'600','X-Ferry-Preview-Expires-At':'2026-12-20T00:00:00Z'}});
  };
  const cache=context.createImagePreviewCache({request,storage,session:()=>owner.signal,clock:()=>now,
    resident, expired:ids=>expired.push(...ids), invalidated:ids=>invalid.push(...ids),report:text=>warnings.push(text)});
  cache.connect('device',true);
  const message=id=>({id,file:{download_url:'/api/v1/files/'+id}});
  return {cache,data,calls,invalid,warnings,expired,message,signal:()=>owner.signal,advance:ms=>now+=ms,renew:()=>owner=new AbortController()};
}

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
  await assert.rejects(loading,/Image changed/);assert.equal(s.data.size,0);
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
