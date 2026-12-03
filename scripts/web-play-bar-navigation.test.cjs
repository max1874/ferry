// FERRY_BIN=/path/to/source-build node --test scripts/web-audio.test.cjs
// Same driver/Chromium and optional FERRY_SCREENSHOTS settings as web-chat.test.cjs.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {spawnSync} = require('node:child_process');
const {mkdtemp, readFile, rm, writeFile} = require('node:fs/promises');
const {tmpdir} = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {startFixture} = require('./web-test-fixture.cjs');
const {clickMessageAction, openView} = require('../internal/webui/test-actions.cjs');
const {decideConfirmation} = require('../internal/webui/confirmation-test.cjs');

const seconds = 20, rate = 16000;
const controls = '.audio-player audio[controls]';
const fileRow = (page, file, list = '#messages') => page.locator(`${list} article.message`).filter({
  has: page.getByText(path.basename(file), {exact:true}).and(page.locator('.file-title')),
});

async function fixtures(t, compressed) {
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-audio-'));
  t.after(() => rm(dir, {recursive:true, force:true}));
  const plain = path.join(dir, 'Trip notes.txt'), wav = path.join(dir, 'Harbor tone.wav');
  await writeFile(plain, 'Ordinary attachment, not audio.\n');
  // 400 Hz mono PCM, 16-bit little endian. No microphone, media download or clock input.
  const pcm = Buffer.alloc(44 + seconds * rate * 2);
  pcm.write('RIFF'); pcm.writeUInt32LE(pcm.length - 8, 4); pcm.write('WAVEfmt ', 8);
  pcm.writeUInt32LE(16, 16); pcm.writeUInt16LE(1, 20); pcm.writeUInt16LE(1, 22);
  pcm.writeUInt32LE(rate, 24); pcm.writeUInt32LE(rate * 2, 28); pcm.writeUInt16LE(2, 32);
  pcm.writeUInt16LE(16, 34); pcm.write('data', 36); pcm.writeUInt32LE(pcm.length - 44, 40);
  for (let i = 0; i < seconds * rate; i++) pcm.writeInt16LE(Math.round(3200 * Math.sin(2 * Math.PI * (i % 40) / 40)), 44 + i * 2);
  await writeFile(wav, pcm);
  const tracks = [wav];
  if (compressed) {
    const cli = run(process.env.FERRY_FFMPEG || 'ffmpeg', ['-hide_banner', '-encoders']);
    const av = run('python3', ['-c', 'import importlib.util; print(bool(importlib.util.find_spec("av")))']) === 'True';
    for (const [ext, codec, format] of [['m4a','aac','mp4'], ['mp3','libmp3lame','mp3'], ['flac','flac','flac'],
      ['ogg','libopus','ogg'], ['weba','libopus','webm'], ['aac','aac','adts']]) {
      const file = path.join(dir, `Harbor recording.${ext}`);
      if (cli?.includes(` ${codec} `)) run(process.env.FERRY_FFMPEG || 'ffmpeg',
        ['-nostdin', '-v', 'error', '-i', wav, '-c:a', codec, '-b:a', '64k', '-f', format, file]);
      else if (av) run('python3', ['-c', `import av,sys
with av.open(sys.argv[1]) as src, av.open(sys.argv[2], 'w', format=sys.argv[4]) as dst:
    stream = dst.add_stream(sys.argv[3], rate=16000)
    stream.layout = 'mono'; stream.bit_rate = 64000
    for frame in src.decode(audio=0):
        for packet in stream.encode(frame): dst.mux(packet)
    for packet in stream.encode(): dst.mux(packet)`, wav, file, codec, format]);
      else { await t.test(ext, {skip:'No installed audio encoder (FFmpeg CLI or PyAV)'}, () => {}); continue; }
      tracks.push(file);
    }
  }
  return {tracks, plain};
}

function run(command, args) {
  const result = spawnSync(command, args, {encoding:'utf8', timeout:30000});
  if (result.error?.code === 'ENOENT') return null;
  if (result.error) throw result.error;
  assert.equal(result.status, 0, `${command}: ${result.stderr}`);
  return result.stdout.trim();
}

async function send(page, file) {
  await page.locator('#file').setInputFiles(file);
  await page.locator('#send').click();
  await fileRow(page, file).waitFor();
}

function watchTransfers(page) {
  const transfers = [];
  page.context().on('request', req => {
    if (/\/(?:files|downloads)\//.test(new URL(req.url()).pathname)) transfers.push(req);
  });
  return transfers;
}

function ticketResponse(rowID) {
  return r => r.request().method() === 'POST' && new URL(r.url()).pathname.endsWith(`/files/${rowID}/link`);
}

// Activation and the in-place play/pause button are app-owned. Observe the network and media
// clock; never set currentTime, call play()/pause() or dispatch simulated media events.
// The control's place inside its player bar; page scrolling must not count as moving.
const place = gate => gate.evaluate(g => {
  const bar = g.parentElement.getBoundingClientRect(), r = g.getBoundingClientRect();
  return [r.x - bar.x, r.y - bar.y, r.width, r.height];
});

async function play(page, row, transfers) {
  const id = await row.getAttribute('data-message-id');
  const start = transfers.length, gate = row.locator('button.audio-toggle');
  await gate.scrollIntoViewIfNeeded();
  const idle = await place(gate);
  const [res] = await Promise.all([page.waitForResponse(ticketResponse(id)), gate.click()]);
  assert.equal(res.status(), 201);
  assert.ok(/^Bearer \S+$/.test((await res.request().allHeaders()).authorization), 'Ticket requires the joined device bearer');
  const {url} = await res.json();
  assert.match(url, /^\/api\/v1\/downloads\/[\w-]{43}$/);
  const src = new URL(url + '?play=1', page.url()).href;
  const audio = row.locator(controls), element = await audio.elementHandle();
  await page.waitForFunction(({a, src}) => a.currentSrc === src && !a.paused && !a.error &&
    a.currentTime > 0 && Number.isFinite(a.duration), {a:element, src}, {timeout:10000});
  // The same button stays in place as Pause; the native bar beside it keeps seek and volume.
  assert.ok(await gate.isVisible(), 'Play becomes Pause in place');
  assert.deepEqual(await place(gate), idle, 'The play/pause control does not move');
  assert.match(await gate.getAttribute('aria-label'), /^Pause /);
  assert.ok(Math.abs(await audio.evaluate(a => a.duration) - seconds) < 0.25, 'Decoded duration matches the generated clip');
  const first = await audio.evaluate(a => a.currentTime);
  await page.waitForFunction(({a, first}) => !a.paused && a.currentTime >= first + 1.25,
    {a:element, first}, {timeout:5000});
  const advanced = await audio.evaluate(a => a.currentTime);
  assert.equal(await page.locator('audio').evaluateAll(as => as.filter(a => !a.paused).length), 1);
  const reads = transfers.slice(start).filter(r => r.method() === 'GET' && r.url() === src);
  assert.ok(reads.length > 0, 'Native media read the issued ticket with ?play=1');
  const req = reads[0], headers = await req.allHeaders(), bytes = await req.response();
  assert.equal(req.resourceType(), 'media'); assert.equal(headers.authorization, undefined);
  assert.equal(bytes.status(), headers.range ? 206 : 200);
  assert.match(await bytes.headerValue('content-type'), /^audio\//);
  if (headers.range) assert.match(await bytes.headerValue('content-range'), /^bytes \d+-\d+\/\d+$/);
  return {audio, element, first, advanced, status:bytes.status()};
}

async function download(page, row, file) {
  const [d] = await Promise.all([page.waitForEvent('download'), row.locator('button.file-card').click()]);
  assert.equal(d.suggestedFilename(), path.basename(file));
  const url = new URL(d.url());
  assert.equal(url.origin, new URL(page.url()).origin);
  assert.match(url.pathname, /^\/api\/v1\/downloads\/[\w-]{43}$/);
  assert.equal(url.search, '', 'Ordinary Save is not a playback URL');
  assert.equal(await d.failure(), null);
  const original = await readFile(file);
  assert.ok((await readFile(await d.path())).equals(original), 'Downloaded bytes match the original file');
  return original.length;
}

async function checkWidth(page) {
  await page.setViewportSize({width:320, height:812});
  const overflow = await page.locator('#messages .message-body:has(.audio-player)').evaluateAll(bodies => {
    const bad = [], viewport = document.documentElement;
    if (viewport.scrollWidth > viewport.clientWidth) bad.push('document');
    for (const body of bodies) {
      const b = body.getBoundingClientRect();
      if (b.left < 0 || b.right > viewport.clientWidth + 1 || body.scrollWidth > body.clientWidth + 1) bad.push('bubble');
      for (const el of body.querySelectorAll('.file-card, .audio-player, audio, .audio-toggle:not([hidden])')) {
        const r = el.getBoundingClientRect();
        if (r.width && (r.left < b.left - 1 || r.right > b.right + 1)) bad.push(el.className || el.tagName);
      }
    }
    return bad;
  });
  assert.deepEqual(overflow, [], '320px: neither the bubble nor its player/controls overflow');
}

// Before playback the app's Play circle covers the native button. Its left inset
// inside the 40px bar matches the top and bottom insets at every width.
async function idleGate(page, row, width) {
  await page.setViewportSize({width, height:812});
  const gate = row.locator('button.audio-toggle'); await gate.scrollIntoViewIfNeeded();
  const [left, top, bottom] = await gate.evaluate(g => {
    const bar = g.parentElement.querySelector('audio').getBoundingClientRect(), r = g.getBoundingClientRect();
    const dot = getComputedStyle(g, '::before'), size = parseFloat(dot.height);
    const x = r.left + parseFloat(dot.marginLeft), y = r.top + (r.height - size) / 2; // Button content is centered vertically.
    return [x - bar.left, y - bar.top, bar.bottom - (y + size)];
  });
  assert.ok(left > 0 && Math.abs(left - top) < 0.5 && Math.abs(top - bottom) < 0.5, `${width}px: Play insets ${left}/${top}/${bottom}`);
  if (process.env.FERRY_SCREENSHOTS) await row.locator('.audio-player').screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, `audio-idle-${width}.png`)});
}



async function sendText(page, text) {
  await page.locator('#text').fill(text);
  await page.locator('#send').click();
  await page.locator('#messages article.message').filter({hasText:text}).first().waitFor();
}

// A trusted pointer click on the bar's seek track at a fraction of its width.
async function seekBar(page, bar, fraction) {
  const box = await bar.locator('.play-bar-seek').boundingBox();
  await page.mouse.click(box.x + box.width * fraction, box.y + box.height / 2);
}






test('Go to message in the play bar returns to the playing message from scrolling, Settings and Favorites', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, peer, errors} = await startFixture(t), transfers = watchTransfers(page);
  await send(peer, file);
  for (let i = 1; i <= 12; i++) await sendText(peer, `Filler message ${i}`);
  await page.bringToFront(); await page.setViewportSize({width:1280, height:600});
  const row = fileRow(page, file); await row.waitFor();
  const bar = page.locator('#app-shell > .play-bar'), go = bar.getByRole('button', {name:/^Go to message: /});
  const {element} = await play(page, row, transfers); await bar.waitFor();
  const onScreen = () => row.evaluate(r => { const b = r.getBoundingClientRect(); return b.bottom > 0 && b.top < innerHeight; });
  const stillPlaying = async () => assert.ok(await element.evaluate(a => a.isConnected && !a.paused), 'Playback continued');
  // Scrolled away in the chat.
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  await page.waitForFunction(r => r.getBoundingClientRect().bottom < 0, await row.elementHandle());
  await go.click(); await page.waitForFunction(r => { const b = r.getBoundingClientRect(); return b.bottom > 0 && b.top < innerHeight; }, await row.elementHandle());
  await stillPlaying();
  // From Settings.
  await openView(page, 'settings'); await page.locator('#settings-page').waitFor();
  await go.click(); await page.locator('#conversation').waitFor();
  assert.ok(await onScreen(), 'Back in the chat at the message'); await stillPlaying();
  // From Favorites, where it played: the chat row takes over the same element.
  await clickMessageAction(row, 'Add to favorites');
  await row.locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  await bar.locator('.play-bar-close').click(); await bar.waitFor({state:'hidden'});
  await openView(page, 'favorites');
  const starred = fileRow(page, file, '#favorites-results'); await starred.locator(controls).waitFor();
  const gate = starred.locator('button.audio-toggle');
  await Promise.all([page.waitForResponse(ticketResponse(await starred.getAttribute('data-message-id'))), gate.click()]);
  const fromFavorites = await starred.locator(controls).elementHandle();
  await page.waitForFunction(a => !a.paused && a.currentTime > 0, fromFavorites, {timeout:10000}); await bar.waitFor();
  await go.click(); await page.locator('#conversation').waitFor();
  await page.waitForFunction(r => { const b = r.getBoundingClientRect(); return b.bottom > 0 && b.top < innerHeight; }, await row.elementHandle());
  assert.ok(await row.locator('audio').evaluate((a, e) => a === e, fromFavorites), 'The chat row shows the playing element');
  assert.ok(!await fromFavorites.evaluate(a => a.paused)); assert.match(await row.locator('button.audio-toggle').getAttribute('aria-label'), /^Pause /);
  assert.equal(transfers.filter(r => r.method() === 'POST').length, 2, 'Go to message issues no ticket');
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'play-bar-go.png')});
  await bar.locator('.play-bar-close').click();
  assert.deepEqual(errors, []);
});
