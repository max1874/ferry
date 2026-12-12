const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(__dirname + '/assets/access-settings.js', 'utf8') + '\n' +
  fs.readFileSync(__dirname + '/assets/time-zone.js', 'utf8') + '\nthis.api = {FerryTimeDisplay, createTimeZoneState};';
function api() {
  const scope = {Intl, Date, AbortController, setTimeout, clearTimeout};
  vm.runInNewContext(source, scope); return scope.api;
}
const response = (zone, status = 200) => new Response(JSON.stringify({time_zone:zone}), {status});
const deferred = () => { let resolve, reject; const promise = new Promise((a,b) => {resolve=a; reject=b;}); return {promise, resolve, reject}; };

test('display formatting respects IANA daylight-saving transitions, midnight and non-hour offsets', () => {
  const {FerryTimeDisplay:f} = api();
  const fmt = (instant, zone, style = 'time') => f.format(instant, style, zone, 'en-GB');
  assert.equal(fmt('2026-03-08T06:59:00Z', 'America/New_York'), '01:59');
  assert.equal(fmt('2026-03-08T07:00:00Z', 'America/New_York'), '03:00');
  assert.equal(fmt('2026-11-01T05:30:00Z', 'America/New_York'), '01:30');
  assert.equal(fmt('2026-11-01T06:30:00Z', 'America/New_York'), '01:30');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'America/Sao_Paulo', 'date'), '31/12/2025');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'Asia/Kathmandu'), '06:15');
  assert.equal(fmt('2026-01-01T00:30:00Z', 'UTC', 'date'), '01/01/2026');
  assert.ok(f.catalog().includes('UTC'));
  for (const invalid of ['Local', 'UTC+03:00', '', '../UTC']) assert.equal(f.supported(invalid), false);
  f.setZone('Unknown/Region'); assert.equal(f.zone, 'UTC');
});

test('an older poll cannot overwrite a confirmed Save; polling is coalesced', async () => {
  const {createTimeZoneState} = api(), identity = new AbortController(), old = deferred();
  const calls = [];
  const store = createTimeZoneState({session:() => identity.signal, request:(_, options) => {
    calls.push(options);
    return options.method === 'PUT' ? Promise.resolve(response('Asia/Tokyo')) : old.promise;
  }});
  store.connect('UTC');
  const first = store.refresh(true), second = store.refresh(true);
  assert.equal(first, second); assert.equal(calls.length, 1);
  const result = await store.save('Asia/Tokyo', 'UTC');
  assert.equal(result.ok, true);
  assert.equal(calls[0].signal.aborted, true);
  old.resolve(response('UTC')); await first;
  assert.equal(store.state.zone, 'Asia/Tokyo');
  assert.equal(store.state.writing, false);
  assert.deepEqual(JSON.parse(calls[1].body), {time_zone:'Asia/Tokyo', expected_time_zone:'UTC'});
});

test('a disconnected session cannot apply its default or disconnect the next session', async () => {
  const {createTimeZoneState} = api();
  let identity = new AbortController(), revoked = 0;
  const old = deferred();
  const store = createTimeZoneState({session:() => identity.signal, request:() => old.promise, lostSession:() => revoked++});
  store.connect('America/Sao_Paulo'); const read = store.refresh(true);
  identity.abort(); identity = new AbortController(); store.connect('Asia/Tokyo');
  old.resolve(response('', 401)); await read;
  assert.equal(store.state.zone, 'Asia/Tokyo'); assert.equal(revoked, 0);
});

test('conflicts and lost write receipts require a fresh read and never replay PUT', async () => {
  for (const kind of ['conflict', 'lost']) {
    const {createTimeZoneState} = api(), identity = new AbortController();
    let writes = 0;
    const store = createTimeZoneState({session:() => identity.signal, request:async (_, options) => {
      if (options.method !== 'PUT') return response('Asia/Tokyo');
      writes++;
      if (kind === 'lost') throw new Error('Lost response after commit');
      return response('', 409);
    }});
    store.connect('UTC');
    const result = await store.save('America/Sao_Paulo', 'UTC');
    assert.equal(result.ok, false); assert.match(result.message, /[Rr]ead the current value/);
    assert.equal(store.state.zone, 'UTC'); assert.equal(writes, 1);
    await store.refresh(true);
    assert.equal(store.state.zone, 'Asia/Tokyo'); assert.equal(writes, 1);
  }
});

test('old servers, unsupported zones and temporary failures stay observable', async () => {
  const {createTimeZoneState} = api(), identity = new AbortController();
  let mode = 'old';
  const store = createTimeZoneState({session:() => identity.signal, request:async () => {
    if (mode === 'old') return response('', 404);
    if (mode === 'bad') return response('Local');
    if (mode === 'fail') throw new Error('offline');
    return response(mode);
  }});
  store.connect(undefined);
  assert.equal(store.state.status, 'unavailable');
  await store.refresh(true);
  assert.equal(store.state.zone, 'UTC'); assert.match(store.state.issue, /Update the Ferry server/);
  mode = 'America/Sao_Paulo'; await store.refresh(true);
  mode = 'fail'; await store.refresh(true);
  assert.equal(store.state.zone, 'America/Sao_Paulo');
  assert.match(store.state.issue, /last confirmed value/);
  mode = 'Unknown/Region'; await store.refresh(true);
  assert.equal(store.state.zone, 'Unknown/Region', 'retain the server identifier so the UI can explain unsupported display');
  mode = 'bad'; await store.refresh(true);
  assert.equal(store.state.zone, 'Unknown/Region');
  assert.match(store.state.issue, /Could not refresh/);
});

test('foreground refresh is bounded to fifteen seconds without suppressing explicit reads', async () => {
  const {createTimeZoneState} = api(), identity = new AbortController();
  let clock = 0, calls = 0;
  const store = createTimeZoneState({session:() => identity.signal, now:() => clock, request:async () => { calls++; return response('UTC'); }});
  store.connect('UTC');
  clock = 14999; await store.refresh(); assert.equal(calls, 0);
  clock = 15000; await store.refresh(); assert.equal(calls, 1);
  await store.refresh(); assert.equal(calls, 1);
  await store.refresh(true); assert.equal(calls, 2);
});
