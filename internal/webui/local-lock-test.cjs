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
