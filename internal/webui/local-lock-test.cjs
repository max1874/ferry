// The HTTP fallback must derive the same verifier as WebCrypto. Compare the
// worker's implementation with Node's independent PBKDF2, including a key
// longer than SHA-256's block and the production iteration count.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {pbkdf2Sync} = require('node:crypto');
const {runInNewContext} = require('node:vm');
const path = require('node:path');

test('the LAN HTTP worker agrees with PBKDF2-HMAC-SHA-256', () => {
  const scope = {self: {}, Uint8Array, Uint32Array, DataView};
  runInNewContext(readFileSync(path.join(__dirname, 'assets/lock-worker.js'), 'utf8'), scope);
  const salt = Uint8Array.from({length: 16}, (_, i) => i);
  for (const [password, rounds] of [['password', 1], ['x'.repeat(65), 2], ['ferry-\u00e9'.repeat(30), 210000]]) {
    const bytes = new TextEncoder().encode(password);
    assert.deepEqual(Buffer.from(scope.localLockDerive(bytes, salt, rounds)), pbkdf2Sync(bytes, salt, rounds, 32, 'sha256'));
  }
});

test('a saved lock keeps the iteration count it was made with', async () => {
  const store = new Map();
  const localStorage = {getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, v), removeItem: k => store.delete(k)};
  const scope = {localStorage, crypto: globalThis.crypto, TextEncoder, Uint8Array, DOMException};
  runInNewContext(`${readFileSync(path.join(__dirname, 'assets/local-lock.js'), 'utf8')}\nthis.lock = FerryLocalLock;`, scope);
  const salt = Buffer.alloc(16, 7);
  const check = pbkdf2Sync('made with fewer rounds', salt, 1000, 32, 'sha256');
  store.set(scope.lock.key, JSON.stringify({v: 1, rounds: 1000, salt: salt.toString('hex'), check: check.toString('hex')}));
  assert.equal(await scope.lock.verify('made with fewer rounds'), true);
  assert.equal(await scope.lock.verify('wrong'), false);
  store.set(scope.lock.key, JSON.stringify({v: 1, rounds: 2000001, salt: salt.toString('hex'), check: check.toString('hex')}));
  await assert.rejects(scope.lock.verify('made with fewer rounds'), /unreadable/);
});
