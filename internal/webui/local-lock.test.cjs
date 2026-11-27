const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');
const {webcrypto,pbkdf2Sync} = require('node:crypto');
const source = name => readFileSync(join(__dirname, 'assets', name), 'utf8');
const fast = vm.runInNewContext(source('lock-worker.js')+';localLockDerive', {Uint8Array, self:{}});
test('LAN password worker agrees with independent PBKDF2-HMAC-SHA256, including multi-block Unicode keys', () => {
  const salt = Uint8Array.from({length:16},(_,i)=>i+97);
  for(const [value,rounds] of [['x',1],['abc',2],['z'.repeat(64),10],['á'.repeat(33),32],['🔒'.repeat(64),120],['actual round count',210000]]) {
    const input = new TextEncoder().encode(value);
    const native=pbkdf2Sync(input,salt,rounds,32,'sha256');
    assert.deepEqual(Buffer.from(fast(input,salt,rounds)), native);
  }
});
function gate(store){ const localStorage={getItem:k=>store.get(k)??null,setItem:(k,v)=>store.set(k,v),removeItem:k=>store.delete(k)};
  return vm.runInNewContext(source('local-lock.js')+';FerryLocalLock', {Uint8Array, TextEncoder, DOMException, crypto:webcrypto,localStorage});
}
test('local lock set and remove honor signals without throwIfAborted', async () => {
  const store = new Map(), lock = gate(store);
  function legacyController() {
    const controller = new AbortController();
    Object.defineProperty(controller.signal, 'throwIfAborted', {value: undefined});
    return controller;
  }
  const active = legacyController().signal;
  await lock.set('', 'fixture-opening', active);
  const verifier = store.get(lock.key);
  for (const operation of [signal => lock.set('fixture-opening', 'fixture-change', signal), signal => lock.disable('fixture-opening', signal)]) {
    const controller = legacyController();
    const pending = operation(controller.signal);
    controller.abort();
    await assert.rejects(pending, {name:'AbortError'});
    assert.equal(store.get(lock.key), verifier);
  }
  await lock.disable('fixture-opening', active);
  assert.equal(lock.enabled(), false);
});
test('lock changes require current password; persists only salted verifier and fails closed on corruption', async () => {
  const storage=new Map(), a=gate(storage), b=gate(storage), other=gate(new Map());
  assert.equal(a.enabled(),false); await a.set('', 'first local password');
  const old=storage.get(a.key);assert.ok(!old.includes('password'));assert.equal(b.enabled(),true);assert.equal(other.enabled(),false);
  assert.equal(await b.verify('wrong'),false);assert.equal(await b.verify('first local password'),true);
  await assert.rejects(b.disable('wrong'));await assert.rejects(b.set('wrong','x'));assert.equal(storage.get(a.key),old);
  await a.set('first local password','second local password');assert.notEqual(JSON.parse(storage.get(a.key)).salt,JSON.parse(old).salt);
  assert.equal(await b.verify('first local password'),false);await b.disable('second local password');assert.equal(a.enabled(),false);
  storage.set(a.key,'{');assert.equal(a.enabled(),true);await assert.rejects(a.verify('test'));await assert.rejects(a.disable('test'));assert.equal(storage.get(a.key),'{');
});
