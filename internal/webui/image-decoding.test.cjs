const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {setImmediate: nextTurn} = require('node:timers/promises');

function helpers() {
  return vm.runInNewContext(readFileSync(path.join(__dirname,'assets/image-limit.js'),'utf8') +
    '\n({decodeImagePreview, createImagePreviewQueue})',
    {setTimeout,clearTimeout,AbortController,DOMException});
}
function deferred() {
  let resolve,reject;
  const promise = new Promise((yes,no) => { resolve=yes; reject=no; });
  return {promise,resolve,reject};
}

test('image decode preserves successful results and synchronous decoder failures',async()=>{
  const {decodeImagePreview}=helpers(), signal=new AbortController().signal;
  assert.equal(await decodeImagePreview({decode:()=>Promise.resolve('decoded')},signal),'decoded');
  const error=new Error('invalid raster');
  await assert.rejects(decodeImagePreview({decode:()=>{throw error;}},signal),e=>e===error);
});

test('an already retired image owner never starts a decode',async()=>{
  const {decodeImagePreview}=helpers(), owner=new AbortController();
  let started=false;
  owner.abort();
  await assert.rejects(decodeImagePreview({decode:()=>{started=true;return Promise.resolve();}},owner.signal),
    {name:'AbortError'});
  assert.equal(started,false);
});

test('retiring an unsettled decode releases the serial lane and observes its late failure',async()=>{
  const {decodeImagePreview,createImagePreviewQueue}=helpers(), schedule=createImagePreviewQueue();
  const owner=new AbortController(), started=deferred(), stale=deferred();
  let published=false;
  const active=schedule(owner.signal,async()=>{
    await decodeImagePreview({decode:()=>{started.resolve();return stale.promise;}},owner.signal);
    published=true;
  });
  const rejected=assert.rejects(active,{name:'AbortError'});
  await started.promise;
  const next=new AbortController();
  const following=schedule(next.signal,()=>decodeImagePreview({decode:()=>Promise.resolve('next')},next.signal));
  owner.abort();
  await rejected;
  assert.equal(await following,'next','a removed image cannot retain the shared serial slot');
  stale.reject(new Error('late decoder failure'));
  await nextTurn();
  assert.equal(published,false,'a late decoder cannot publish into a retired owner');
});

test('a stalled decode times out, releases the lane and ignores a late successful result',async()=>{
  const {decodeImagePreview,createImagePreviewQueue}=helpers(), schedule=createImagePreviewQueue();
  const owner=new AbortController(), stale=deferred();
  let published=false;
  const active=schedule(owner.signal,async()=>{
    await decodeImagePreview({decode:()=>stale.promise},owner.signal,10);
    published=true;
  });
  await assert.rejects(active,{name:'TimeoutError'});
  const next=new AbortController();
  assert.equal(await schedule(next.signal,()=>decodeImagePreview({decode:()=>Promise.resolve('next')},next.signal)),'next');
  stale.resolve('retired');
  await nextTurn();
  assert.equal(published,false);
});
