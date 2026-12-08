const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = ['access-settings.js', 'image-limit.js', 'image-limit-settings.js'].map(file => fs.readFileSync(path.join(__dirname, 'assets', file), 'utf8')).join('\n');
const MiB = 1024 ** 2, turn = () => new Promise(resolve => setImmediate(resolve));

function fixture(supported = true) {
  const names = ['slider', 'value', 'save', 'current', 'status', 'retry'];
  const controls = Object.fromEntries(names.map(name => {
    const element = new EventTarget();
    Object.assign(element, {value:'16', textContent:'', disabled:true, hidden:false,
      setAttribute() {}, removeAttribute() {}, focus() {}});
    return [name, element];
  }));
  const form = new EventTarget();
  form.querySelector = selector => controls[selector.replace('#image-limit-', '')];
  form.contains = () => false;
  let active = true, session = 1, identity = new AbortController();
  const requests = [], applied = [], context = vm.createContext({AbortController, setTimeout, clearTimeout, document:{activeElement:null}});
  vm.runInContext(source + '\nthis.create = createImageLimitSettings;', context);
  const settings = context.create({form, request:(url, options) => new Promise((resolve, reject) => {
    requests.push({url, options, reject, reply:(bytes, code = 200) => resolve({status:code, ok:code === 200, json:async () => ({max_image_bytes:bytes})})});
  }), active:() => active, session:() => session, capable:() => supported, writeSignal:() => identity.signal,
  lostSession() { throw new Error('Unexpected lost session'); }, applied:bytes => applied.push(bytes)});
  return {...controls, requests, applied, settings, policy:context.FerryImageLimit, queue:context.createImagePreviewQueue, pixels:context.imagePreviewPixels,
    change(value) { controls.slider.value = String(value); controls.slider.dispatchEvent(new Event('input')); },
    submit() { form.dispatchEvent(new Event('submit', {cancelable:true})); },
    leave() { active = false; settings.clear(); },
    enter() { active = true; return settings.load(); },
    reconnect() { identity.abort(); identity = new AbortController(); session++; },
  };
}
async function opened(f, bytes = 16 * MiB) {
  const p = f.enter(); f.requests.at(-1).reply(bytes); await p;
}

test('image slider is explicit, keeps the exact CAS base and reads a conflict without replaying it', async () => {
  const f = fixture(), exact = MiB + 31;
  await opened(f, exact);
  f.change(32);
  assert.equal(f.requests.length, 1, 'moving the slider never sends a write');
  f.submit();
  assert.deepEqual(JSON.parse(f.requests[1].options.body), {max_image_bytes:32 * MiB, expected_max_image_bytes:exact});
  f.requests[1].reply(undefined, 409); await turn();
  assert.equal(f.requests.length, 3);
  assert.equal(f.requests[2].options.method, undefined);
  f.requests[2].reply(24 * MiB); await turn();
  assert.equal(f.value.textContent, '24 MiB');
  assert.equal(f.save.disabled, true);
  assert.match(f.status.textContent, /changed on another device/);
  f.change(48); f.submit();
  assert.equal(JSON.parse(f.requests[3].options.body).expected_max_image_bytes, 24 * MiB);
  f.requests[3].reply(48 * MiB); await turn();
  assert.equal(f.value.textContent, '48 MiB');
});

test('unknown image-limit writes disable further changes until an explicit read', async () => {
  const f = fixture(); await opened(f);
  f.change(64); f.submit(); f.requests[1].reject(new TypeError('connection lost')); await turn();
  assert.equal(f.slider.disabled, true);
  assert.equal(f.save.disabled, true);
  assert.equal(f.retry.hidden, false);
  assert.match(f.status.textContent, /Read the current value/);
  f.change(32); f.submit(); assert.equal(f.requests.length, 2);
  const reading = f.enter(); assert.equal(f.requests[2].options.method, undefined);
  f.requests[2].reply(64 * MiB); await reading;
  assert.equal(f.slider.disabled, false);
  assert.equal(f.value.textContent, '64 MiB');
});

test('reopening Settings waits for its submitted image change and cannot paint another session', async () => {
  const f = fixture(); await opened(f);
  f.change(32); f.submit(); const write = f.requests[1];
  f.leave(); const opening = f.enter(); await turn();
  assert.equal(f.requests.length, 2, 'no read races the pending write');
  write.reply(32 * MiB); await turn();
  assert.equal(f.requests.length, 3);
  f.requests[2].reply(32 * MiB); await opening;
  f.change(48); f.submit(); const stale = f.requests[3];
  f.leave(); f.reconnect(); const newSession = f.enter();
  f.requests[4].reply(16 * MiB); await newSession;
  stale.reply(48 * MiB); await turn();
  assert.equal(f.value.textContent, '16 MiB');
  assert.equal(f.applied.at(-1), 16 * MiB);
  assert.equal(f.slider.disabled, false);
});

test('unsupported servers and invalid values do not authorize image-setting writes', async () => {
  const old = fixture(false); await old.enter();
  assert.equal(old.requests.length, 0);
  assert.equal(old.slider.disabled, true);
  assert.match(old.status.textContent, /Update the Ferry server/);
  const f = fixture(); await opened(f, 65 * MiB);
  assert.equal(f.slider.disabled, true); assert.equal(f.save.disabled, true);
  assert.deepEqual(f.applied, []);
});

test('stored presentation is authoritative and only confirmed image downgrades produce a notice', () => {
  const p = fixture().policy;
  assert.equal(p.previewBytes(undefined), 8 * MiB);
  assert.equal(p.previewBytes('image'), 64 * MiB);
  for (const value of ['file', 'unknown', '', null]) assert.equal(p.previewBytes(value), 0);
  for (const bytes of [MiB, MiB + 31, 64 * MiB]) assert.ok(p.valid(bytes));
  for (const bytes of [0, MiB - 1, 64 * MiB + 1, NaN, 1.5]) assert.equal(p.valid(bytes), false);
  const ack = {id:'a'.repeat(32), kind:'file', file:{name:'photo.png', size:2 * MiB, media_type:'image/png', presentation:'file', download_url:'/api/v1/files/' + 'a'.repeat(32)}};
  assert.equal(p.sentAsFile({name:'photo.png', size:2 * MiB}, ack), true);
  assert.equal(p.sentAsFile({name:'photo.png', size:MiB}, ack), false);
  assert.equal(p.sentAsFile({name:'photo.png', size:2 * MiB}, {...ack, id:''}), false);
  assert.equal(p.sentAsFile({name:'photo.png', size:2 * MiB}, {...ack, file:{...ack.file, media_type:'application/pdf'}}), false);
  // The server may normalize the stored name; the acknowledgement for this upload still counts.
  assert.equal(p.sentAsFile({name:'dir\\photo.png', size:2 * MiB}, ack), true);
  assert.equal(p.sentAsFile({name:'photo.png', size:2 * MiB}, {...ack, file:{...ack.file, download_url:'/wrong-file'}}), false);
  assert.equal(p.notice(0), '');
  assert.match(p.notice(2), /^2 photos sent as files\./);
});

test('preview work is serial, cancellation skips queued reads, and failures release the slot', async () => {
  const {queue, pixels} = fixture(), schedule = queue(), ran = [];
  const first = new AbortController(), cancelled = new AbortController(), last = new AbortController();
  let release;
  const initial = schedule(first.signal, async () => { ran.push('first'); await new Promise(resolve => { release = resolve; }); throw new Error('decode failed'); });
  const ignored = schedule(cancelled.signal, async () => { ran.push('cancelled'); });
  const final = schedule(last.signal, async () => { ran.push('last'); return 1; });
  const failed = assert.rejects(initial, /decode failed/), aborted = assert.rejects(ignored, {name:'AbortError'});
  await turn(); assert.deepEqual(ran, ['first']);
  cancelled.abort(); release();
  await failed; await aborted; assert.equal(await final, 1); assert.deepEqual(ran, ['first', 'last']);
  assert.equal(pixels({width:8000,height:8000}), 64_000_000);
  assert.throws(() => pixels({width:8001,height:8000}), /dimensions/);
});
