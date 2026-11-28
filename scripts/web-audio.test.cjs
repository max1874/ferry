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

test('audio cards stay local and idle until Play; Chromium plays, pauses, seeks and saves originals', async t => {
  const {tracks, plain} = await fixtures(t, true);
  const {page, peer, errors} = await startFixture(t);
  const transfers = watchTransfers(page), senderTransfers = watchTransfers(peer), downloads = [];
  page.on('download', d => downloads.push(d));
  for (const file of [plain, ...tracks]) await send(peer, file);
  await page.bringToFront();
  // Cover both live delivery and opening existing history. Observe from before upload
  // through a subsequent idle poll, not just the moment the DOM is first attached.
  await fileRow(page, tracks.at(-1)).waitFor(); await page.reload();
  for (const file of tracks) {
    const body = fileRow(page, file).locator('.message-body:has(.file-card)');
    await body.locator('.file-card .file-icon svg').waitFor();
    const audio = body.locator(controls); await audio.waitFor();
    assert.equal(await body.locator('audio').count(), 1);
    assert.ok(await audio.evaluate(a => a.paused && !a.currentSrc && !a.getAttribute('src')));
    await body.locator('.audio-player button.audio-toggle').waitFor();
    assert.equal(await body.locator('.audio-seek').count(), 0, 'Reuse native transport controls');
  }
  const other = fileRow(page, plain);
  assert.equal(await other.locator('.file-icon').innerText(), 'FILE');
  assert.equal(await other.locator('.file-icon svg, .audio-player, audio').count(), 0);
  for (const width of [1280, 320]) await idleGate(page, fileRow(page, tracks[0]), width);
  await checkWidth(page);
  await page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/messages') && new URL(r.url()).searchParams.has('after'));
  assert.equal(transfers.length + senderTransfers.length, 0, 'Rendering must not mint tickets or read originals');
  assert.equal(downloads.length, 0);
  let previous;
  for (const [index, file] of tracks.entries()) {
    const row = fileRow(page, file), {audio, element, first, advanced, status} = await play(page, row, transfers);
    if (previous) assert.ok(await previous.evaluate(a => a.paused), 'Switching tracks stops the old element, even if detached');
    previous = element;
    // Trusted key events to Chromium's visible native controls (not the start button).
    await audio.press('Space');
    const snap = () => audio.evaluate(a => [a.paused, a.currentTime]);
    const [paused, stopped] = await snap(); assert.ok(paused, 'Native Space pauses');
    await delay(350); assert.deepEqual(await snap(), [true, stopped], 'Paused media clock remains stationary');
    await audio.press('ArrowRight'); const [stillPaused, forward] = await snap();
    assert.ok(stillPaused && forward > stopped + 0.1, 'Native Right seeks forward while paused');
    await audio.press('ArrowLeft'); const [backPaused, back] = await snap();
    assert.ok(backPaused && back < forward - 0.1, 'Native Left seeks backward while paused');
    await audio.press('Space');
    assert.equal((await snap())[0], false, 'Native Space resumes');
    // The in-place button pauses and resumes the same element without another ticket.
    const gate = row.locator('button.audio-toggle'), box = await place(gate);
    await gate.click(); await page.waitForFunction(a => a.paused, element);
    assert.match(await gate.getAttribute('aria-label'), /^Play /); assert.deepEqual(await place(gate), box);
    await gate.click(); await page.waitForFunction(a => !a.paused, element);
    assert.match(await gate.getAttribute('aria-label'), /^Pause /); assert.deepEqual(await place(gate), box);
    if (!index) {
      await checkWidth(page);
      if (process.env.FERRY_SCREENSHOTS) {
        await audio.scrollIntoViewIfNeeded();
        await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'audio-mobile.png')});
      }
      await page.setViewportSize({width:1280, height:840});
      if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'audio-desktop.png')});
    }
    assert.equal(downloads.length, index, 'Playing and seeking do not trigger a download');
    const length = await download(page, row, file);
    assert.equal(downloads.length, index + 1);
    t.diagnostic(`${path.basename(file)} HTTP ${status}; clock (s): ${first.toFixed(3)} → ${advanced.toFixed(3)}; ` +
      `paused ${stopped.toFixed(3)}, right ${forward.toFixed(3)}, left ${back.toFixed(3)}; original ${length} bytes saved`);
  }
  assert.equal(transfers.filter(r => r.method() === 'POST').length, 2 * tracks.length, 'One ticket per Play and one per explicit Save');
  assert.equal(transfers.filter(r => r.method() !== 'POST' && /\/files\//.test(new URL(r.url()).pathname)).length, 0);
  assert.equal(senderTransfers.length, 0);
  assert.deepEqual(errors, []);
});

test('ticket and media failures visibly offer retry without breaking the file download', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, peer, errors} = await startFixture(t);
  const transfers = watchTransfers(page), damaged = path.join(path.dirname(file), 'Damaged take.wav');
  await writeFile(damaged, 'This is not a RIFF stream.\n');
  await send(peer, file); await send(peer, damaged); await page.bringToFront();
  const row = fileRow(page, file); await row.waitFor();
  const start = row.locator('button.audio-toggle');
  const id = await row.getAttribute('data-message-id');
  const issue = u => u.pathname.endsWith(`/files/${id}/link`);
  await page.route(issue, route => route.fulfill({status:503, json:{error:{message:'Audio ticket unavailable'}}}), {times:1});
  await start.click();
  const failure = row => row.locator('.audio-player').getByRole('status').filter({hasText:/cannot play/i});
  await failure(row).waitFor();
  assert.equal(transfers.filter(r => r.method() === 'GET').length, 0, 'Rejected ticket cannot cause a byte read');
  await download(page, row, file);
  await play(page, row, transfers);
  assert.ok(!await failure(row).isVisible(), 'A successful retry clears the failure');
  assert.equal(transfers.filter(r => issue(new URL(r.url())) && r.method() === 'POST').length, 3);

  // A real upload, real ticket and successful byte response can still fail decode.
  const bad = fileRow(page, damaged), retry = bad.locator('button.audio-toggle');
  const [bytes] = await Promise.all([page.waitForResponse(r => new URL(r.url()).search === '?play=1'), retry.click()]);
  assert.ok(bytes.ok()); await failure(bad).waitFor();
  await retry.waitFor(); assert.ok(await retry.isEnabled());
  await download(page, bad, damaged);
  assert.equal(transfers.filter(r => r.method() === 'POST').length, 5, 'No automatic ticket loop');
  assert.deepEqual(errors, []);
});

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

test('the play bar keeps playing across scrolling and views, controls it in both themes and goes when playback stops', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, peer, errors} = await startFixture(t);
  const transfers = watchTransfers(page);
  await send(peer, file);
  for (let i = 1; i <= 12; i++) await sendText(peer, `Filler message ${i}`);
  await page.bringToFront(); await page.setViewportSize({width:1280, height:600});
  const row = fileRow(page, file); await row.waitFor();
  const bar = page.locator('#app-shell > .play-bar'), toggle = bar.locator('.play-bar-toggle');
  assert.equal(await page.locator('.play-bar:visible').count(), 0, 'No bar before Play');
  const {element} = await play(page, row, transfers);
  await bar.waitFor();
  assert.equal(await bar.locator('.play-bar-title').innerText(), path.basename(file));
  const advances = async () => {
    const at = await element.evaluate(a => a.currentTime);
    await page.waitForFunction(({a, at}) => !a.paused && a.currentTime >= at + 1, {a:element, at}, {timeout:5000});
  };
  // Scroll the row away: playback continues; the bar is at the top of the screen, the chat bar right below it.
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  await page.waitForFunction(r => r.getBoundingClientRect().bottom < 0, await row.elementHandle());
  await advances();
  const shown = await bar.boundingBox(), chatBar = await page.locator('#recall-toolbar').boundingBox();
  assert.equal(shown.y, 0, 'The bar is at the top of the screen');
  assert.ok(Math.abs(chatBar.y - (shown.y + shown.height)) <= 1, `The chat bar sits below it (${chatBar.y} vs ${shown.y + shown.height})`);
  assert.match(await bar.locator('.play-bar-time').innerText(), /^0:\d{2} \/ 0:20$/);
  for (const scheme of ['light', 'dark']) {
    await page.emulateMedia({colorScheme:scheme});
    await page.waitForFunction(s => document.documentElement.dataset.theme === s, scheme);
    assert.equal(await bar.evaluate(b => getComputedStyle(b).backgroundColor), 'rgb(0, 102, 204)', `${scheme}: blue bar`);
    assert.equal(await bar.evaluate(b => getComputedStyle(b).color), 'rgb(255, 255, 255)', `${scheme}: white text`);
    if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, `play-bar-${scheme}.png`)});
  }
  // Other views keep it, still at the top: Settings, Devices and Export.
  for (const view of ['settings', 'devices', 'export']) {
    await openView(page, view); await page.locator(`#${view}-page`).waitFor();
    await advances();
    assert.ok(await bar.isVisible() && (await bar.boundingBox()).y === 0, `${view}: the bar stays at the top`);
    await page.evaluate(() => window.scrollTo(0, 0));
    const heading = await page.locator(`#${view}-page h1`).first().boundingBox();
    assert.ok(heading.y >= shown.height, `${view}: the page heading starts below the bar (${heading.y})`);
  }
  if (process.env.FERRY_SCREENSHOTS) await page.screenshot({path:path.join(process.env.FERRY_SCREENSHOTS, 'play-bar-settings.png')});
  // Pause, seek and resume from the bar outside the chat; the row's own control agrees.
  await toggle.click(); await page.waitForFunction(a => a.paused, element);
  assert.ok(await bar.isVisible(), 'Pausing keeps the bar');
  assert.match(await toggle.getAttribute('aria-label'), /^Play /);
  assert.match(await row.locator('button.audio-toggle').getAttribute('aria-label'), /^Play /);
  await seekBar(page, bar, 0.75);
  await page.waitForFunction(a => a.paused && Math.abs(a.currentTime - 15) < 1.5, element);
  await toggle.click(); await page.waitForFunction(a => !a.paused && a.currentTime > 15, element);
  assert.match(await toggle.getAttribute('aria-label'), /^Pause /);
  // Close ends playback and removes the bar.
  await bar.locator('.play-bar-close').click(); await bar.waitFor({state:'hidden'});
  assert.ok(await element.evaluate(a => a.paused && !a.hasAttribute('src')), 'Close releases the player');
  assert.equal(await page.evaluate(() => document.documentElement.classList.contains('has-play-bar')), false);
  // Playing to the end also removes it. Play again resumes where Close left off, with a new ticket.
  await page.locator('#timeline-button').click();
  const gate = row.locator('button.audio-toggle'); await gate.scrollIntoViewIfNeeded();
  await Promise.all([page.waitForResponse(ticketResponse(await row.getAttribute('data-message-id'))), gate.click()]);
  await bar.waitFor(); await page.waitForFunction(a => !a.paused && a.currentTime > 15, element);
  await seekBar(page, bar, 0.97); await bar.waitFor({state:'hidden', timeout:5000});
  assert.ok(await element.evaluate(a => a.ended), 'The bar goes when playback ends');
  assert.equal(transfers.filter(r => r.method() === 'POST').length, 2, 'The bar issues no tickets of its own');
  assert.deepEqual(errors, []);
});

test('Search and Favorites render without byte reads and play only within the named timeline', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, errors} = await startFixture(t), transfers = watchTransfers(page);
  await page.bringToFront();
  await page.locator('#timeline-manage').click(); await page.locator('#timeline-new').click();
  await page.locator('#timeline-name').fill('Audio test'); await page.locator('#timeline-add').click();
  await page.locator('#timeline-select option:checked').filter({hasText:'Audio test'}).waitFor({state:'attached'});
  const room = await page.locator('#timeline-select').inputValue(); assert.match(room, /^[0-9a-f]{32}$/);
  await send(page, file);
  const original = fileRow(page, file), id = await original.getAttribute('data-message-id');
  await clickMessageAction(original, 'Add to favorites');
  await original.locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  const scopedLink = `/api/v1/timelines/${room}/files/${id}/link`;
  for (const view of ['search', 'favorites']) {
    const before = transfers.length;
    await openView(page, view);
    if (view === 'search') {
      await page.locator('#search-query').fill(path.basename(file)); await page.locator('#search-submit').click();
    }
    const result = fileRow(page, file, `#${view}-results`);
    await result.locator(controls).waitFor();
    assert.equal(await result.getAttribute('data-message-id'), id);
    assert.equal(transfers.length, before, `Listing ${view} did not read a file or issue a ticket`);
    const {element} = await play(page, result, transfers);
    assert.deepEqual(transfers.slice(before).filter(r => r.method() === 'POST').map(r => new URL(r.url()).pathname), [scopedLink]);
    const bar = page.locator('#app-shell > .play-bar'); await bar.waitFor();
    // Scrolled, the page's own top bar sticks right below the play bar, not under it.
    await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
    const own = await page.locator(`#${view}-page .page-bar`).boundingBox(), top = await bar.boundingBox();
    assert.ok(own.y >= top.y + top.height - 1, `${view}: its top bar stays below the play bar (${own.y})`);
    // Leaving the view removes its rows; the same element keeps playing from the bar.
    await page.locator('#timeline-button').click(); await original.waitFor();
    assert.equal(await page.locator(`#${view}-results article.message`).count(), 0, `Leaving ${view} cleared its rows`);
    const at = await element.evaluate(a => a.currentTime);
    await page.waitForFunction(({a, at}) => a.isConnected && !a.paused && a.currentTime >= at + 0.5, {a:element, at}, {timeout:5000});
    assert.ok(await bar.isVisible(), `The bar outlives ${view}`);
    assert.equal(await page.locator('audio').evaluateAll(as => as.filter(a => !a.paused).length), 1);
    // The chat row of the same message takes it over without a new ticket; Play there doesn't pause it.
    const gate = original.locator('button.audio-toggle'); await gate.scrollIntoViewIfNeeded(); await gate.click();
    assert.ok(await original.locator('audio').evaluate((a, e) => a === e, element), 'The chat row now shows the playing element');
    assert.ok(!await element.evaluate(a => a.paused)); assert.match(await gate.getAttribute('aria-label'), /^Pause /);
    await bar.locator('.play-bar-close').click(); await bar.waitFor({state:'hidden'});
  }
  // Another timeline is another page load on the Web, which ends playback.
  await play(page, original, transfers);
  await Promise.all([page.waitForNavigation(), page.locator('#timeline-select').selectOption('default')]);
  await page.locator('#messages').waitFor({state:'attached'});
  assert.equal(await page.locator('.play-bar:visible').count(), 0, 'Switching timelines removes the bar');
  assert.equal(await page.locator('audio').evaluateAll(as => as.filter(a => !a.paused).length), 0);
  assert.deepEqual(errors, []);
});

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

test('turning the play bar off in Settings hides it and leaves playback with its row', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, peer, errors} = await startFixture(t), transfers = watchTransfers(page);
  await send(peer, file); await page.bringToFront();
  const row = fileRow(page, file); await row.waitFor();
  const bar = page.locator('#app-shell > .play-bar'), setting = page.locator('#play-bar');
  const first = await play(page, row, transfers); await bar.waitFor();
  // Turning it off while something plays in the bar ends that playback.
  await openView(page, 'settings'); await setting.waitFor();
  assert.ok(await setting.isChecked(), 'On by default');
  assert.ok(!await first.element.evaluate(a => a.paused), 'Still playing on Settings with the bar on');
  await setting.uncheck(); await bar.waitFor({state:'hidden'});
  assert.ok(await first.element.evaluate(a => a.paused && !a.hasAttribute('src')), 'Turning it off ended the playback it carried');
  assert.equal(await page.evaluate(() => localStorage.getItem('ferry.web.v1.play-bar')), 'false');
  // Off: no bar, and leaving the view stops playback as before. Play resumes where it stopped.
  const replay = async () => {
    const gate = row.locator('button.audio-toggle'); await gate.scrollIntoViewIfNeeded();
    await Promise.all([page.waitForResponse(ticketResponse(await row.getAttribute('data-message-id'))), gate.click()]);
    const element = await row.locator(controls).elementHandle();
    await page.waitForFunction(a => !a.paused && a.currentTime > 0, element, {timeout:10000});
    return {element};
  };
  await page.locator('#timeline-button').click(); await row.waitFor();
  const {element} = await replay();
  assert.equal(await page.locator('.play-bar:visible').count(), 0, 'No bar while off');
  assert.equal(await page.evaluate(() => document.documentElement.classList.contains('has-play-bar')), false);
  await openView(page, 'settings'); await setting.waitFor();
  assert.ok(await element.evaluate(a => a.paused && !a.hasAttribute('src')), 'Leaving the view stops playback while off');
  // Back on: the bar returns for the next playback, and survives Settings again.
  await setting.check();
  await page.locator('#timeline-button').click(); await row.waitFor();
  const again = await replay(); await bar.waitFor();
  await openView(page, 'settings'); await setting.waitFor();
  assert.ok(await bar.isVisible() && !await again.element.evaluate(a => a.paused));
  await bar.locator('.play-bar-close').click(); await bar.waitFor({state:'hidden'});
  assert.deepEqual(errors, []);
});

test('recalling the playing message ends playback wherever it is shown', async t => {
  const {tracks:[file]} = await fixtures(t, false);
  const {page, peer, errors} = await startFixture(t), transfers = watchTransfers(page);
  await send(peer, file); await page.bringToFront();
  const row = fileRow(page, file); await row.waitFor();
  const {element} = await play(page, row, transfers);
  const bar = page.locator('#app-shell > .play-bar'); await bar.waitFor();
  await openView(page, 'settings'); await page.locator('#settings-page').waitFor();
  const sent = fileRow(peer, file);
  await peer.bringToFront();
  await Promise.all([decideConfirmation(peer), clickMessageAction(sent, 'Delete')]);
  await bar.waitFor({state:'hidden', timeout:10000});
  assert.ok(await element.evaluate(a => a.paused && !a.hasAttribute('src')), 'The recalled file stopped playing');
  assert.deepEqual(errors, []);
});
