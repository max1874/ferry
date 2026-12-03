// A local UI gate, not encryption or a replacement for server authentication.
// On a LAN HTTP origin SubtleCrypto is unavailable: do the same PBKDF2 in a
// same-origin worker. Never send the password to a server, including Ferry.
const FerryLocalLock = (() => {
  'use strict';
  // New records use `rounds`; a record keeps the count it was made with, so raising it later
  // cannot lock anyone out. The ceiling bounds the work a stored record can demand.
  const key = 'ferry.local-lock.v1', rounds = 210000, maxRounds = 2000000;
  const encode = bytes => Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
  const decode = hex => Uint8Array.from(hex.match(/../g), part => parseInt(part, 16));
  function read() {
    try { return localStorage.getItem(key); }
    catch { throw new Error('Local lock storage is unavailable in this browser profile.'); }
  }
  function parse(raw) {
    let r; try { r = JSON.parse(raw); } catch { /* handled below */ }
    if (!r || r.v !== 1 || !Number.isInteger(r.rounds) || r.rounds < 1 || r.rounds > maxRounds || typeof r.salt !== 'string' || !/^[0-9a-f]{32}$/.test(r.salt) ||
        typeof r.check !== 'string' || !/^[0-9a-f]{64}$/.test(r.check)) throw new Error('The saved local lock is unreadable.');
    return r;
  }
  function secret(text) {
    if (typeof text !== 'string' || !text || text.length > 256) throw new Error('Enter a password of 1–256 UTF-8 bytes.');
    const bytes = new TextEncoder().encode(text);
    if (bytes.length > 256) throw new Error('The password exceeds 256 UTF-8 bytes.');
    return bytes;
  }
  async function derive(bytes, salt, signal, iterations = rounds) {
    try {
      checkSignal(signal);
      if (globalThis.crypto?.subtle) {
        const k = await crypto.subtle.importKey('raw', bytes, 'PBKDF2', false, ['deriveBits']);
        const result = new Uint8Array(await crypto.subtle.deriveBits({name:'PBKDF2', hash:'SHA-256', salt, iterations}, k, 256));
        if (signal?.aborted) { result.fill(0); checkSignal(signal); }
        return result;
      }
      return await new Promise((resolve, reject) => {
        const w = new Worker('/lock-worker.js');
        let settled = false, timer;
        const cancel = () => done(reject, new DOMException('Local password check cancelled.', 'AbortError'));
        const done = (fn, value) => {
          if (settled) return;
          settled = true; clearTimeout(timer); signal?.removeEventListener('abort', cancel); w.terminate(); fn(value);
        };
        timer = setTimeout(() => done(reject, new Error('Local password check timed out.')), 60000);
        signal?.addEventListener('abort', cancel, {once: true});
        if (signal?.aborted) { cancel(); return; }
        w.onmessage = ({data}) => data instanceof Uint8Array && data.length === 32 ? done(resolve, data) : done(reject, new Error('Local password check failed.'));
        w.onerror = () => done(reject, new Error('Local password worker unavailable.'));
        try { w.postMessage({bytes, salt, rounds: iterations}); } catch (e) { done(reject, e); }
      });
    } finally { bytes.fill(0); }
  }
  async function matches(raw, password, signal) {
    const record = parse(raw), actual = await derive(secret(password), decode(record.salt), signal, record.rounds), expected = decode(record.check);
    let diff = 0; for (let i = 0; i < expected.length; i++) diff |= expected[i] ^ actual[i];
    actual.fill(0); return diff === 0;
  }
  function checkSignal(signal) {
    if (signal?.aborted) throw new DOMException('Local lock change cancelled.', 'AbortError');
  }
  function unchanged(raw) { if (read() !== raw) throw new Error('The local lock changed. Please try again.'); }
  async function authorize(raw, password, signal) { if (raw !== null && !await matches(raw,password,signal)) throw new Error('Incorrect current opening password.'); unchanged(raw); }
  return Object.freeze({key,
    enabled() { return read() !== null; },
    async verify(password, signal) { const raw = read(); if (raw === null) return false; const ok = await matches(raw, password, signal); checkSignal(signal); unchanged(raw); return ok; },
    async set(currentPassword, newPassword, signal) {
      const raw = read();
      if (raw === null && currentPassword) throw new Error('The local lock changed. Please try again.');
      await authorize(raw,currentPassword,signal);
      checkSignal(signal);
      const salt = crypto.getRandomValues(new Uint8Array(16)), check = await derive(secret(newPassword),salt,signal);
      const value=JSON.stringify({v:1,rounds,salt:encode(salt),check:encode(check)}); check.fill(0);
      checkSignal(signal); unchanged(raw); localStorage.setItem(key,value); unchanged(value);
    },
    async disable(currentPassword, signal) {
      const raw = read(); if (raw === null) return;
      await authorize(raw,currentPassword,signal);
      checkSignal(signal); unchanged(raw); localStorage.removeItem(key); unchanged(null);
    },
  });
})();
