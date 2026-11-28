const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const source = readFileSync(join(__dirname, 'assets/server-storage.js'), 'utf8');
const load = timers => vm.runInNewContext(source + '\n;({storageColor,storageSample,storageSize,createStoragePoll})', {AbortController, ...timers});
const {storageColor, storageSample, storageSize} = load();

test('used fraction, SI readout and the six approved piecewise-linear RGB stops', () => {
  for (const [used, rgb] of [[0,[33,119,222]],[40,[33,119,222]],[50,[33,119,222]],[55,[100,112,209]],
    [60,[166,104,196]],[64,[193,136,125]],[68,[220,168,54]],[70,[221,170,48]],[71,[222,171,45]],[74,[224,174,36]],
    [77,[224,172,27]],[80,[223,170,17]],[87.5,[222,117,49]],[95,[220,64,81]],[100,[220,64,81]]]) {
    const s = storageSample({available_bytes:1000 - used * 10, total_bytes:1000});
    assert.equal(s.used, used); assert.equal(storageColor(s.used), `rgb(${rgb})`);
  }
  assert.deepEqual([0,999,1000,1.5e6,320e9,1e12].map(storageSize), ['0 B','999 B','1 KB','1.5 MB','320 GB','1 TB']);
});

test('the storage warning never passes through green or a gray midpoint', () => {
  for (let step = 0; step <= 1000; step++) {
    const [r,g,b] = storageColor(step / 10).match(/\d+/g).map(Number);
    assert.ok(Math.max(r,b) > g && Math.max(r,g,b) - Math.min(r,g,b) >= 50, `${step / 10}%`);
  }
});

test('malformed, impossible or imprecise counts are unknown, never zero or full', () => {
  for (const data of [null, [], {}, ...[[0,0],[-1,4],[5,4],[2.5,4],[2,3.5],['0',4],[0,'4'],[0,Infinity],[NaN,1],
    [1,2**53],[null,1]].map(([available_bytes,total_bytes]) => ({available_bytes,total_bytes}))]) assert.equal(storageSample(data),null);
});

const response = (available_bytes, total_bytes = 100) => ({status:200, json:async () => ({available_bytes,total_bytes})});
function fixture() {
  const f = {owner:null, visible:true, time:0, read:() => response(32), requests:[], samples:[]};
  let deadline;
  const {createStoragePoll} = load({setTimeout(fn,ms) {assert.equal(ms,10_000); return deadline = fn;}, clearTimeout(fn) {if (deadline === fn) deadline = null;}});
  f.sync = createStoragePoll({session:() => f.owner, visible:() => f.visible, now:() => f.time,
    request(path, opts) {assert.equal(path,'/api/v1/server/storage'); assert.equal(opts.cache,'no-store'); f.requests.push(opts.signal); return f.read();},
    paint:s => f.samples.push(s?.used ?? null)});
  f.timeout = () => deadline(); return f;
}

test('one read per minute, no overlapping reads or background requests; invalidation does not reset the visibility budget', async () => {
  const f = fixture(); await f.sync(); f.visible = false; f.owner = {}; await f.sync(); assert.equal(f.requests.length,0);
  f.visible = true; await Promise.all([f.sync(), f.sync()]); assert.deepEqual(f.samples,[68]); assert.equal(f.requests.length,1);
  f.visible = false; await f.sync(); f.time = 59_999; f.visible = true; await f.sync();
  assert.deepEqual(f.samples,[68,null]); assert.equal(f.requests.length,1);
  f.time++; await f.sync(); assert.equal(f.requests.length,2); assert.deepEqual(f.samples,[68,null,68]);
  for (const bad of [() => ({status:404}), () => ({status:503}), () => response(101), () => {throw Error('offline');},
    () => ({status:200, json() {throw Error('invalid JSON');}})]) {
    f.read = bad; f.time += 60_000; await f.sync(); assert.equal(f.samples.at(-1),null);
    f.read = () => response(0); f.time += 60_000; await f.sync(); assert.equal(f.samples.at(-1),100);
  }
});

test('late decoded data cannot replace a newer reading after disable, hide, timeout or a different session', async () => {
  for (const boundary of ['disable','hide','timeout','new device']) {
    const f = fixture(); f.owner = {}; await f.sync(); f.time += 60_000;
    let resolve; f.read = () => ({status:200, json:() => new Promise(r => resolve = r)});
    const old = f.sync(); await Promise.resolve(); assert.ok(resolve);
    if (boundary === 'timeout') f.timeout();
    else if (boundary === 'hide') f.visible = false;
    else f.owner = null;
    await f.sync(); assert.ok(f.requests[1].aborted); assert.equal(f.samples.at(-1),null);
    if (boundary !== 'timeout') { f.time += 180_000; await f.sync(); assert.equal(f.requests.length,2); }
    f.owner = {}; f.visible = true; f.time += 60_000; f.read = () => response(100); await f.sync();
    resolve({available_bytes:0,total_bytes:100}); await old;
    assert.deepEqual(f.samples,[68,null,0],boundary);
  }
});
