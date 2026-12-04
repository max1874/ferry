const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const vm = require('node:vm');
const source = readFileSync(`${__dirname}/assets/voice-recorder.js`, 'utf8');

// Simulate only capture boundaries that are hard to schedule with a real browser.
function harness() {
  const document = new EventTarget(), window = new EventTarget(), nodes = new Map();
  class Button extends EventTarget {
    click() { this.dispatchEvent(new Event('click')); }
    focus() { document.activeElement = this; }
  }
  const node = id => { if (!nodes.has(id)) nodes.set(id, new Button()); return nodes.get(id); };
  document.getElementById = id => node(id.slice(6));
  const takes = [], requests = [], reports = [], files = [], timers = new Map(); let serial = 0;
  class Recorder {
    static isTypeSupported(type) { return type.startsWith('audio/mp4'); }
    constructor(_, {mimeType}) { this.mimeType = mimeType; this.state = 'inactive'; takes.push(this); }
    start() { this.state = 'recording'; }
    stop() { this.state = 'inactive'; }
    finalized(data = 'aac') { this.ondataavailable?.({data:new Blob([data])}); this.onstop?.(); }
  }
  const mediaDevices = {getUserMedia: () => new Promise((resolve, reject) => requests.push({resolve,reject}))};
  window.MediaRecorder = Recorder; window.isSecureContext = true;
  const schedule = (fn, ms) => { timers.set(++serial, {fn, ms}); return serial; };
  const context = {document, window, navigator:{mediaDevices}, MediaRecorder:Recorder, File, Blob, performance,
    FerryMedia:{kind:f => f.media_type === 'audio/mp4' ? 'audio' : null},
    setTimeout:schedule, setInterval:schedule, clearTimeout:id => timers.delete(id), clearInterval:id => timers.delete(id)};
  const create = vm.runInNewContext(`${source}\ncreateVoiceRecorder`, context);
  const owner = new AbortController();
  const api = create({session: () => !owner.signal.aborted && !document.hidden && owner.signal,
    beforeStart() {}, stage:file => files.push(file), report:text => reports.push(text), changed() {}});
  async function grant(i = 0) {
    const track = new EventTarget(); track.stop = () => { track.stopped = true; };
    requests[i].resolve({getTracks:() => [track], getAudioTracks:() => [track]});
    await new Promise(setImmediate); return track;
  }
  return {api, node, files, requests, grant, owner, timers, takes, window, document, reports};
}

test('permission arriving after cancellation cannot start or interfere with a later take', async () => {
  const h = harness(); h.node('record').click(); h.node('cancel').click(); h.node('record').click();
  const stale = await h.grant(); assert.equal(stale.stopped, true); assert.equal(h.takes.length, 0);
  const live = await h.grant(1); assert.equal(h.takes.length, 1); assert.ok(!live.stopped);
  h.owner.abort(); assert.equal(live.stopped, true); assert.equal(h.timers.size, 0);
  assert.ok(!h.api.busy); assert.equal(h.files.length, 0);
});
test('permission denial leaves the composer usable without creating a file', async () => {
  const h = harness(); h.node('record').click(); h.requests[0].reject(Object.assign(new Error(), {name:'NotAllowedError'}));
  await new Promise(setImmediate); assert.match(h.reports.at(-1), /denied/); assert.ok(!h.api.busy); assert.equal(h.files.length, 0);
});
test('ten-minute limit finalizes and stages exactly once; file has a playable declared type', async () => {
  const h = harness(); h.node('record').click(); const track = await h.grant();
  [...h.timers.values()].find(t => t.ms === 600000).fn();
  assert.equal(h.files.length, 0); h.takes[0].finalized(); h.takes[0].finalized();
  assert.equal(h.files.length, 1); assert.equal(h.files[0].type, 'audio/mp4'); assert.match(h.files[0].name, /\.m4a$/);
  assert.equal(h.files[0].size, 3); assert.equal(track.stopped, true); assert.equal(h.timers.size, 0);
});
test('background during finalization, lost input and empty data never stage a file', async () => {
  for (const mode of ['hidden','ended','empty','timeout']) {
    const h = harness(); h.node('record').click(); const track = await h.grant();
    if (mode === 'ended') track.dispatchEvent(new Event('ended')); else h.node('stop').click();
    if (mode === 'hidden') { h.document.hidden = true; h.document.dispatchEvent(new Event('visibilitychange')); }
    if (mode === 'timeout') [...h.timers.values()].find(t => t.ms === 5000).fn();
    h.takes[0].finalized(mode === 'empty' ? '' : 'discarded');
    assert.equal(h.files.length, 0, mode); assert.equal(track.stopped, true, mode); assert.equal(h.timers.size, 0, mode);
  }
});
test('HTTP fallback opens system picker only on tap, checks owner and file type', () => {
  for (const mode of ['same','expired','video']) {
    const h = harness(); h.window.isSecureContext = false; const picker = h.node('picker'); let clicks = 0;
    picker.addEventListener('click', () => clicks++); h.node('record').click();
    assert.equal(clicks, 1); assert.equal(h.requests.length, 0); assert.match(h.reports.at(-1), /HTTPS/);
    if (mode === 'expired') h.owner.abort();
    picker.files = [new File(['payload'], 'take.m4a', {type:mode === 'video' ? 'video/mp4' : 'audio/mp4'})];
    picker.dispatchEvent(new Event('change')); assert.equal(h.files.length, mode === 'same' ? 1 : 0);
  }
});
