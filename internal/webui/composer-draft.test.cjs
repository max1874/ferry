const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {webcrypto:crypto} = require('node:crypto');
const create = vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'assets/composer-draft.js'), 'utf8') + '\ncreateComposerDraft', {crypto, TextEncoder, Uint8Array});
const A = 'a'.repeat(32), B = 'b'.repeat(32), ROOM = 'c'.repeat(32);
class Storage {
  data = new Map(); fail = '';
  get length() { return this.data.size; }
  key(i) { return [...this.data.keys()][i] ?? null; }
  getItem(key) { if (this.fail === 'read') throw Error('unavailable'); return this.data.get(key) ?? null; }
  setItem(key, value) { if (this.fail === 'write') throw Error('quota'); this.data.set(key, value); }
  removeItem(key) { if (this.fail === 'remove') throw Error('unavailable'); this.data.delete(key); }
}
function client(storage = new Storage()) {
  const input = {value:''}, notices = [];
  const draft = create({input, storage:() => storage, report:text => notices.push(text)});
  return {draft, input, storage, notices, edit(text) { input.value = text; return draft.edited(); }};
}
const key = (device, room = 'default') => `ferry_composer_draft_v1:${device}:${room}`;

test('composer drafts preserve exact text across reopen and isolate timeline, connection and origin', () => {
  const one = client(), text = '  First line\n\nCafé 🚢\n';
  one.draft.open(A, 'default'); assert.equal(one.edit(text), true);
  const reopened = client(one.storage); reopened.draft.open(A, 'default'); assert.equal(reopened.input.value, text);
  reopened.draft.open(A, ROOM); assert.equal(reopened.input.value, ''); reopened.edit('Agent or named timeline');
  reopened.draft.open(A, 'default'); assert.equal(reopened.input.value, text);
  reopened.draft.open(B, 'default'); assert.equal(reopened.input.value, '');
  const anotherOrigin = client(); anotherOrigin.draft.open(A, 'default'); assert.equal(anotherOrigin.input.value, '');
  reopened.draft.open(A, ROOM); assert.equal(reopened.input.value, 'Agent or named timeline');
  reopened.edit(''); assert.equal(reopened.storage.getItem(key(A, ROOM)), null);
  assert.equal(JSON.parse(reopened.storage.getItem(key(A))).text, text);
});

test('successful send clears only its captured revision; new typing and an ABA edit survive', () => {
  const c = client(); c.draft.open(A, 'default'); c.edit('Sending');
  const sent = c.draft.capture();
  c.edit('New typing'); assert.equal(c.draft.confirmed(sent), false); assert.equal(c.input.value, 'New typing');
  c.edit('Sending'); assert.equal(c.draft.confirmed(sent), false, 'equal text after further edits is a different draft');
  const current = c.draft.capture(); assert.equal(c.draft.confirmed(current), true);
  assert.equal(c.input.value, ''); assert.equal(c.storage.getItem(key(A)), null);
});

test('failed or uncertain send does not clear text, and an old ACK cannot clear another connection', () => {
  const c = client(); c.draft.open(A, 'default'); c.edit('Keep until confirmed'); const sent = c.draft.capture();
  c.draft.pause(); c.draft.open(A, 'default'); assert.equal(c.input.value, 'Keep until confirmed');
  const reopened = client(c.storage); reopened.draft.open(A, 'default'); assert.equal(reopened.input.value, 'Keep until confirmed');
  c.draft.open(B, ROOM); c.edit('Other connection'); assert.equal(c.draft.confirmed(sent), false);
  assert.equal(c.input.value, 'Other connection');
});

test('an acknowledged send and unchanged unload never erase or overwrite another tab’s newer draft', () => {
  const a = client(); a.draft.open(A, 'default'); a.edit('Sent from tab A'); const sent = a.draft.capture();
  const b = client(a.storage); b.draft.open(A, 'default'); b.edit('Newer draft in tab B');
  assert.equal(a.draft.confirmed(sent), true); assert.equal(a.input.value, '');
  assert.equal(a.draft.flush(), true);
  const reopened = client(a.storage); reopened.draft.open(A, 'default'); assert.equal(reopened.input.value, 'Newer draft in tab B');
});

test('lock/reconnect preserves in-memory text without importing another tab’s edit or saving an unlock grant', () => {
  const a = client(); a.draft.open(A, 'default'); a.edit('Private local text'); a.draft.pause();
  const b = client(a.storage); b.draft.open(A, 'default'); b.edit('Other tab');
  a.draft.open(A, 'default'); assert.equal(a.input.value, 'Private local text');
  assert.deepEqual([...a.storage.data.keys()], [key(A)]);
  assert.equal(JSON.parse(a.storage.getItem(key(A))).text, 'Other tab');
});

test('quota failures retain the full current text and retry explicitly before navigation', () => {
  const c = client(); c.draft.open(A, 'default'); c.edit('Older saved text'); c.storage.fail = 'write';
  assert.equal(c.edit('New full text\n'), false); assert.equal(c.draft.unsaved, true);
  assert.equal(c.input.value, 'New full text\n'); assert.equal(JSON.parse(c.storage.getItem(key(A))).text, 'Older saved text');
  assert.match(c.notices.at(-1), /could not be saved/);
  assert.equal(c.draft.flush(), false); c.storage.fail = ''; assert.equal(c.draft.flush(), true);
  assert.equal(c.draft.unsaved, false); assert.equal(c.notices.at(-1), '');
  const reopened = client(c.storage); reopened.draft.open(A, 'default'); assert.equal(reopened.input.value, 'New full text\n');
});

test('the 1 MiB limit counts UTF-8 bytes and never truncates or evicts another draft', () => {
  const c = client(); c.draft.open(A, ROOM); c.edit('Keep another timeline'); c.draft.open(A, 'default');
  const limit = '🚢'.repeat(262144); assert.equal(c.edit(limit), true);
  const prior = c.storage.getItem(key(A)); assert.equal(c.edit(limit + 'x'), false);
  assert.equal(c.input.value, limit + 'x'); assert.equal(c.storage.getItem(key(A)), prior);
  assert.match(c.notices.at(-1), /1 MiB/); assert.equal(JSON.parse(c.storage.getItem(key(A, ROOM))).text, 'Keep another timeline');
});

test('a failed confirmed-send removal warns about reappearance and retries without touching a newer tab record', () => {
  const a = client(); a.draft.open(A, 'default'); a.edit('Confirmed send'); const sent = a.draft.capture();
  a.storage.fail = 'remove'; assert.equal(a.draft.confirmed(sent), true); assert.equal(a.input.value, '');
  assert.equal(a.draft.unsaved, true); assert.match(a.notices.at(-1), /may reappear/);
  a.storage.fail = ''; const b = client(a.storage); b.draft.open(A, 'default'); b.edit('Newer draft');
  assert.equal(a.draft.flush(), true); assert.equal(JSON.parse(a.storage.getItem(key(A))).text, 'Newer draft');
});

test('retiring a confirmed connection removes only its own draft namespace', () => {
  const c = client(); c.draft.open(A, 'default'); c.edit('Default'); c.draft.open(A, ROOM); c.edit('Named');
  const other = client(c.storage); other.draft.open(B, 'default'); other.edit('Other connection');
  c.storage.setItem('ferry_device_token', 'fixture-token');
  const cold = client(c.storage); assert.equal(cold.draft.retire(), true);
  assert.equal(JSON.parse(c.storage.getItem(key(A))).text, 'Default', 'an unknown cold identity cannot purge another profile');
  assert.equal(c.draft.retire(), true);
  assert.equal(c.storage.getItem(key(A)), null); assert.equal(c.storage.getItem(key(A, ROOM)), null);
  assert.equal(JSON.parse(c.storage.getItem(key(B))).text, 'Other connection');
  assert.equal(c.storage.getItem('ferry_device_token'), 'fixture-token'); assert.equal(c.input.value, '');
});

test('unreadable or malformed stored data is reported without deleting it', () => {
  const c = client(); c.storage.setItem(key(A), '{bad'); c.draft.open(A, 'default');
  assert.equal(c.input.value, ''); assert.equal(c.storage.getItem(key(A)), '{bad'); assert.match(c.notices.at(-1), /could not be read/);
  c.edit('New explicit text'); assert.equal(JSON.parse(c.storage.getItem(key(A))).text, 'New explicit text');
  c.draft.detach(); c.storage.fail = 'read'; c.draft.open(A, 'default'); assert.match(c.notices.at(-1), /could not be read/);
});
