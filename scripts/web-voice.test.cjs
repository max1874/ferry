// From the repo root, with a Playwright-compatible driver and full Chromium (some
// headless-shell builds reject even synthetic getUserMedia with NotSupportedError,
// so without FERRY_CHROMIUM this uses Playwright's full "chromium" channel):
//   go build -o /tmp/ferry-voice ./cmd/ferry
//   FERRY_BIN=/tmp/ferry-voice FERRY_CHROMIUM=/path/to/full/chrome node --test scripts/web-voice.test.cjs
// FERRY_BROWSER_DRIVER and FERRY_CHROMIUM can point at existing installations.
// Optional: FERRY_SCREENSHOTS=/tmp/ferry-voice-shots (or an ignored *.noindex directory).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {startFixture, sendText} = require('./web-test-fixture.cjs');

const desktop = {width:1280, height:840}, narrow = {width:320, height:812};
const queue = '#attachment-queue .file-name';
const filePost = '/api/v1/messages/file';
const tracksEvent = 'ferry-test-read-tracks', releaseEvent = 'ferry-test-release-stream';

async function fixture(t, {granted = true, holdFirst = false} = {}) {
  const f = await startFixture(t, null, null, {launchArgs:['--use-fake-device-for-media-stream'], channel:'chromium'});
  const {page} = f, origin = new URL(page.url()).origin;
  // Not --use-fake-ui-for-media-stream: only this origin in the sender's disposable
  // context has permission. grantPermissions([]) explicitly denies all permissions.
  await page.context().grantPermissions(granted ? ['microphone'] : [], {origin});
  await page.bringToFront();
  const writes = [];
  page.on('request', r => { if (!['GET','HEAD','OPTIONS'].includes(r.method())) writes.push(`${r.method()} ${new URL(r.url()).pathname}`); });
  // Install before app scripts, in the page's main world (also with isolated-world
  // drivers). Observe actual Chromium tracks, never fabricate chunks or stop tracks
  // for the app. In the race case only, delay delivery of one real permission result.
  await page.addInitScript(([holdFirst, read, release]) => {
    const tracks = [], devices = navigator.mediaDevices, capture = devices.getUserMedia.bind(devices);
    if (window.MediaRecorder) {
      const start = MediaRecorder.prototype.start;
      MediaRecorder.prototype.start = function (...args) {
        let bytes = 0;
        this.addEventListener('dataavailable', e => {
          document.documentElement.dataset.testRecordingType = e.data.type || this.mimeType;
          bytes += e.data.size;
          document.documentElement.dataset.testRecordingBytes = String(bytes);
        });
        return start.apply(this, args);
      };
    }
    devices.getUserMedia = async constraints => {
      const stream = await capture(constraints);
      tracks.push(...stream.getTracks());
      if (holdFirst) {
        holdFirst = false;
        await new Promise(res => window.addEventListener(release, res, {once:true}));
      }
      return stream;
    };
    window.addEventListener(read, () => { document.documentElement.dataset.testTracks = tracks.map(t => `${t.kind}:${t.readyState}`).join(','); });
  }, [holdFirst, tracksEvent, releaseEvent]);
  await page.reload(); await page.locator('#composer').waitFor();
  assert.equal(await page.evaluate(async () => (await navigator.permissions.query({name:'microphone'})).state), granted ? 'granted' : 'denied');
  await checkTracks(page, '');
  return {...f, writes};
}

async function checkTracks(page, expected) {
  await page.waitForFunction(([event, expected]) => {
    window.dispatchEvent(new Event(event));
    return document.documentElement.dataset.testTracks === expected;
  }, [tracksEvent, expected], {timeout:5000});
}

function nextFeed(page) {
  return page.waitForResponse(r => {
    const u = new URL(r.url());
    return r.ok() && u.pathname.endsWith('/messages') && u.searchParams.has('after');
  }, {timeout:10000});
}

async function geometry(page, size, selectors) {
  await page.setViewportSize(size);
  await page.locator(`#sidebar-toggle[aria-expanded="${size.width > 640}"]`).waitFor();
  const issues = await page.evaluate(selectors => {
    const view = document.documentElement, bad = [];
    if (view.scrollWidth > view.clientWidth + 1) bad.push('horizontal document overflow');
    for (const s of selectors) {
      const e = document.querySelector(s), r = e.getBoundingClientRect();
      const hit = document.elementFromPoint(r.x + r.width/2, r.y + r.height/2);
      if (!r.width || !r.height || r.left < -1 || r.right > innerWidth + 1 || r.top < -1 || r.bottom > innerHeight + 1 || !e.contains(hit)) {
        bad.push(`${s}: ${JSON.stringify(r.toJSON())}, hit: ${hit?.id || hit?.tagName}`);
      }
    }
    return bad;
  }, selectors);
  assert.deepEqual(issues, [], `${size.width}px composer: ${issues.join('; ')}`);
}

async function shot(page, name) {
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, `voice-${name}.png`)});
}

// No play(), seek, or synthetic media events. Compare two observed media clock readings.
async function clock(page, audio) {
  const a = await audio.elementHandle();
  await page.waitForFunction(a => !a.error && !a.paused && a.currentTime > 0, a, {timeout:8000});
  const first = await audio.evaluate(a => a.currentTime);
  await page.waitForFunction(({a, first}) => !a.error && !a.paused && a.currentTime >= first + 0.4, {a, first}, {timeout:5000});
  return `${first.toFixed(3)} → ${(await audio.evaluate(a => a.currentTime)).toFixed(3)} s`;
}

// Sample a completed native seek, not the possibly stale time on keyup. A short
// recording's slider step can be smaller than one media timeupdate interval.
async function seek(page, audio, key) {
  await audio.evaluate(a => {
    delete a.dataset.testSeek;
    a.addEventListener('seeked', () => { a.dataset.testSeek = String(a.currentTime); }, {once:true});
  });
  await audio.press(key);
  await page.waitForFunction(a => a.dataset.testSeek !== undefined && a.paused && !a.seeking && !a.error,
    await audio.elementHandle(), {timeout:5000});
  return Number(await audio.getAttribute('data-test-seek'));
}

test('Stop stages a local recording; only Send publishes one playable audio attachment', async t => {
  const {page, peer, errors, writes} = await fixture(t);
  await geometry(page, narrow, ['#attach', '#text', '#voice-record']); // Send replaces the microphone only when there is something to send.
  await geometry(page, desktop, ['#attach', '#text', '#voice-record', '#send']);
  await page.locator('#voice-record').click();
  await page.locator('#voice-state').filter({hasText:'Recording'}).waitFor();
  await checkTracks(page, 'audio:live');
  for (const size of [desktop, narrow]) await geometry(page, size, ['#voice-stop', '#voice-cancel']);
  assert.ok(await page.locator('#send').isDisabled());
  // Capture enough data for playback plus a real native forward/backward seek.
  await page.locator('#voice-time').filter({hasText:/0:0[7-9]|0:[1-5]\d/}).waitFor();
  await shot(page, '320-recording');
  assert.deepEqual(writes, [], 'Recording does not upload');
  await page.locator('#voice-stop').click();
  await page.locator(queue).waitFor();
  const [name] = await page.locator(queue).allTextContents();
  assert.match(name, /^Voice-.+\.[\w]+$/); await checkTracks(page, 'audio:ended');
  const play = page.locator('#attachment-queue .file-play'), preview = page.locator('#attachment-queue audio'); await play.waitFor();
  assert.match(await play.innerText(), /^0:(0[7-9]|[1-5]\d)$/, 'The tile says how long the recording is');
  await page.waitForFunction(() => {
    const a = document.querySelector('#attachment-queue audio'); return a.paused && a.readyState >= 2 && a.currentSrc.startsWith(`blob:${location.origin}/`);
  }, null, {timeout:8000});
  for (const size of [narrow, desktop]) await geometry(page, size, ['#attachment-queue .file-play', '#attachment-queue .remove-file', '#send']);
  await shot(page, 'desktop-staged');
  const bytes = Number(await page.locator('html').getAttribute('data-test-recording-bytes'));
  const localDuration = await preview.evaluate(a => a.duration);
  const encoding = await page.locator('html').getAttribute('data-test-recording-type');
  await play.press('Space'); const localClock = await clock(page, preview);
  assert.match(await play.getAttribute('aria-label'), /^Pause Voice-/);
  await preview.evaluate(a => { window.sentPreview = a; });
  await nextFeed(peer);
  assert.deepEqual(writes, [], 'A stopped, previewed recording is still private');
  assert.equal(await peer.locator('#messages article.message').count(), 0);
  const [ack] = await Promise.all([page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === filePost), page.locator('#send').click()]);
  assert.equal(ack.status(), 201);
  await page.locator(queue).waitFor({state:'detached'});
  assert.ok(await page.evaluate(() => window.sentPreview.paused && !window.sentPreview.hasAttribute('src')), 'Send released the local preview');
  await peer.bringToFront();
  const row = peer.locator('#messages article.message').filter({has:peer.getByText(name, {exact:true}).and(peer.locator('.file-title'))});
  await row.waitFor();
  const [message] = await peer.evaluate(async () => {
    const res = await fetch('/api/v1/messages?history=timeline&limit=50', {headers:{Authorization:`Bearer ${localStorage.getItem('ferry_device_token')}`}});
    if (!res.ok) throw Error(`Read received recording: HTTP ${res.status}`);
    return (await res.json()).messages;
  });
  const {file} = message;
  assert.equal(message.id, await row.getAttribute('data-message-id')); assert.equal(message.kind, 'file');
  assert.equal(file.name, name); assert.match(file.media_type, /^audio\//i); assert.ok(bytes > 0); assert.equal(file.size, bytes);
  const remote = row.locator('.audio-player audio[controls]');
  await row.locator('.audio-toggle').click(); const remoteClock = await clock(peer, remote);
  await remote.press('Space'); const [paused, at, duration] = await remote.evaluate(a => [a.paused, a.currentTime, a.duration]);
  assert.ok(paused);
  t.diagnostic(`${name}: recorder ${encoding}, served ${file.media_type}, ${bytes} bytes; local clock ${localClock}, duration ${localDuration}; ` +
    `peer clock ${remoteClock}, duration ${duration}, paused at ${at.toFixed(3)} s`);
  await nextFeed(peer); assert.equal(await peer.locator('#messages article.message').count(), 1);
  assert.deepEqual(writes, [`POST ${filePost}`]); assert.deepEqual(errors, []);
  assert.ok([localDuration, duration].every(n => Number.isFinite(n) && n > 0), 'Staged and received recordings must expose finite durations');
  // Establish a slider-selected baseline: its thumb may trail the clock at the
  // instant of pause. Compare ArrowRight and ArrowLeft to actual seek destinations.
  const baseline = await seek(peer, remote, 'ArrowLeft'), ahead = await seek(peer, remote, 'ArrowRight');
  const back = await seek(peer, remote, 'ArrowLeft');
  t.diagnostic(`Completed native seeks: ${baseline.toFixed(3)} → ${ahead.toFixed(3)} → ${back.toFixed(3)} s`);
  assert.ok(ahead > baseline + 0.001 && back < ahead - 0.001, 'Native controls seek forward and back in the received recording');
});

test('Leaving while permission is pending fences the stale stream; Discard ends the current tracks', async t => {
  const {page, peer, errors, writes} = await fixture(t, {holdFirst:true});
  await page.locator('#voice-record').click(); await checkTracks(page, 'audio:live');
  await page.locator('#settings-button').click(); await page.locator('#settings-page').waitFor();
  await page.locator('#timeline-button').click(); await page.locator('#voice-record').click();
  await page.locator('#voice-state').filter({hasText:'Recording'}).waitFor();
  await checkTracks(page, 'audio:live,audio:live');
  await page.evaluate(event => window.dispatchEvent(new Event(event)), releaseEvent);
  await checkTracks(page, 'audio:ended,audio:live');
  await page.locator('#voice-time').filter({hasText:/0:0[1-9]/}).waitFor();
  await page.locator('#voice-cancel').click(); await checkTracks(page, 'audio:ended,audio:ended');
  await nextFeed(peer); assert.equal(await page.locator(queue).count(), 0);
  assert.equal(await page.locator('#attachment-queue audio').count(), 0); assert.ok(await page.locator('#send').isDisabled());
  assert.equal(await peer.locator('#messages article.message').count(), 0);
  assert.deepEqual(writes, []); assert.deepEqual(errors, []);
});

test('Denied permission and missing MediaRecorder leave ordinary composing available', async t => {
  const {page, peer, errors, writes} = await fixture(t, {granted:false});
  const record = page.locator('#voice-record'), status = page.locator('#status');
  await record.click(); await status.filter({hasText:/microphone.*denied/i}).waitFor();
  assert.ok(await page.locator('#voice-controls').isHidden()); await checkTracks(page, '');
  // Exercise the same file-picker fallback as an insecure LAN origin without ever
  // connecting this test to a LAN server. Do not fake a secure-context browser prompt.
  await page.addInitScript(() => Object.defineProperty(window, 'MediaRecorder', {value:undefined}));
  await page.reload(); await page.locator('#composer').waitFor();
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'), record.click()]);
  assert.equal(await chooser.element().getAttribute('id'), 'voice-picker');
  assert.equal(await chooser.element().getAttribute('accept'), 'audio/*');
  await chooser.setFiles([]); await status.filter({hasText:/choose an audio file/i}).waitFor();
  await checkTracks(page, ''); assert.equal(await page.locator(queue).count(), 0);
  assert.deepEqual(writes, []); assert.equal(await peer.locator('#messages article.message').count(), 0);
  await sendText(page, 'No voice attached'); await peer.getByText('No voice attached', {exact:true}).waitFor();
  assert.deepEqual(writes, ['POST /api/v1/messages/text']); assert.deepEqual(errors, []);
});
