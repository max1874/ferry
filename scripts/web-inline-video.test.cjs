// FERRY_BIN=/path/to/combined-build node --test scripts/web-inline-video.test.cjs
// Same Chromium/driver settings as web-inline-audio.test.cjs. Uses tiny checked-in synthetic video clips; no media encoder is required.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {copyFile, mkdir, mkdtemp, readFile, rm, writeFile} = require('node:fs/promises');
const {tmpdir} = require('node:os');
const path = require('node:path');
const {startFixture} = require('./web-test-fixture.cjs');
const {clickMessageAction, openView} = require('../internal/webui/test-actions.cjs');

const mp4 = 'Signal.mp4', webm = 'Signal.webm', mkv = 'Signal.mkv', bad = 'Truncated.mp4', wav = 'Tone.wav';
const controls = '.video-player video[controls][playsinline]';
const row = (page, name, list = '#messages') => page.locator(`${list} article.message`).filter({
  has: page.locator('.file-title').and(page.getByText(name, {exact:true})),
});

async function captures(t, page, video) {
  const dir = path.resolve(process.env.FERRY_SCREENSHOTS || path.join(__dirname, '../artifacts/web-video.noindex'));
  await mkdir(dir, {recursive:true});
  for (const [width, height, name] of [[1280, 840, 'video-playback.png'], [320, 812, 'video-mobile.png']]) {
    await page.setViewportSize({width, height});
    await video.hover(); // Scroll to the actual playing element and show native controls.
    assert.ok(await video.evaluate(v => {
      const body = v.closest('.message-body'), bounds = body.getBoundingClientRect(), doc = document.documentElement;
      return !v.paused && !v.error && doc.scrollWidth <= doc.clientWidth + 1 &&
        bounds.left >= -1 && bounds.right <= doc.clientWidth + 1 && body.scrollWidth <= body.clientWidth + 1 &&
        [v, v.closest('.video-player'), body.querySelector('.file-card')].every(el => {
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.left >= bounds.left - 1 && r.right <= bounds.right + 1;
        });
    }), `${width}px: playing video, player and download card fit the message`);
    const file = path.join(dir, name);
    await page.screenshot({path:file}); t.diagnostic(file);
  }
  await page.setViewportSize({width:1280, height:840});
}

test('inline uploaded video: idle listings, native decode and controls, shared audio lifetime and original saves', async t => {
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-video-'));
  t.after(() => rm(dir, {recursive:true, force:true}));
  for (const name of [mp4, webm, mkv]) {
    await copyFile(path.join(__dirname, 'fixtures/video', name), path.join(dir, name));
  }
  await writeFile(path.join(dir, bad), (await readFile(path.join(dir, mp4))).subarray(0, 64));
  // 400 Hz square-wave PCM, mono 8-bit at 8 kHz for 20 seconds.
  const pcm = Buffer.alloc(44 + 160000);
  pcm.write('RIFF'); pcm.writeUInt32LE(pcm.length - 8, 4); pcm.write('WAVEfmt ', 8);
  pcm.writeUInt32LE(16, 16); pcm.writeUInt16LE(1, 20); pcm.writeUInt16LE(1, 22);
  pcm.writeUInt32LE(8000, 24); pcm.writeUInt32LE(8000, 28); pcm.writeUInt16LE(1, 32);
  pcm.writeUInt16LE(8, 34); pcm.write('data', 36); pcm.writeUInt32LE(pcm.length - 44, 40);
  for (let i = 44; i < pcm.length; i++) pcm[i] = (i - 44) % 20 < 10 ? 0x90 : 0x70;
  await writeFile(path.join(dir, wav), pcm);
  const {page, peer, errors} = await startFixture(t);
  page.setDefaultTimeout(15000); peer.setDefaultTimeout(15000);
  const transfers = [], downloads = [];
  for (const client of [page, peer]) client.context().on('request', r => {
    if (/\/(?:files|downloads)\//.test(new URL(r.url()).pathname)) transfers.push(r);
  });
  page.on('download', d => downloads.push(d.suggestedFilename()));
  for (const name of [bad, wav, webm, mkv, mp4]) {
    const file = path.join(dir, name);
    await peer.locator('#file').setInputFiles(name === mkv ? {name, mimeType:'video/matroska', buffer:await readFile(file)} : file);
    await peer.locator('#send').click(); await row(peer, name).waitFor();
  }
  await page.bringToFront(); await row(page, mp4).waitFor(); await page.reload();
  async function idle(card) {
    await card.locator('.file-card .file-icon svg').waitFor();
    await card.locator('.video-toggle').waitFor();
    assert.ok(await card.locator(controls).evaluate(v => v.paused && !v.currentSrc && !v.hasAttribute('src')));
  }
  async function downloadOnly(card) {
    await card.locator('.file-card').waitFor();
    assert.equal(await card.locator('ferry-media, video, audio').count(), 0, 'MKV must not offer inline playback');
  }
  for (const name of [mp4, webm, bad]) await idle(row(page, name));
  await downloadOnly(row(page, mkv));
  for (const name of [mp4, mkv]) {
    await clickMessageAction(row(page, name), 'Add to favorites');
    await row(page, name).locator('.favorite-action[aria-pressed=true]').waitFor({state:'attached'});
  }
  for (const view of ['search', 'favorites']) {
    await openView(page, view);
    if (view === 'search') {
      await page.locator('#search-query').fill('Signal'); await page.locator('#search-submit').click();
    }
    await idle(row(page, mp4, `#${view}-results`));
    await downloadOnly(row(page, mkv, `#${view}-results`));
    await page.locator('#timeline-button').click();
  }
  await page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/messages') && new URL(r.url()).searchParams.has('after'));
  assert.equal(transfers.length, 0, 'Live arrival, history, Search and Favorites neither mint tickets nor read files');

  async function save(name) {
    const [d] = await Promise.all([page.waitForEvent('download'), row(page, name).locator('.file-card').click()]);
    assert.equal(d.suggestedFilename(), name); assert.equal(new URL(d.url()).search, '');
    assert.equal(await d.failure(), null);
    assert.deepEqual(await readFile(await d.path()), await readFile(path.join(dir, name)));
  }
  for (const name of [mp4, webm, mkv, bad]) await save(name);

  async function activate(name, type) {
    const card = row(page, name), id = await card.getAttribute('data-message-id');
    const [res] = await Promise.all([page.waitForResponse(r => r.request().method() === 'POST' &&
      new URL(r.url()).pathname.endsWith(`/files/${id}/link`)), card.locator(`.${type}-toggle`).click()]);
    assert.equal(res.status(), 201);
    const src = new URL((await res.json()).url + '?play=1', page.url()).href;
    const media = card.locator(type === 'video' ? controls : '.audio-player audio[controls]');
    if (name === bad) {
      await card.locator('.video-player').getByRole('status').filter({hasText:/cannot play|could not play|unable to play|unsupported/i}).waitFor();
      await card.locator('.video-toggle:enabled').waitFor();
    } else {
      const el = await media.elementHandle(), first = await el.evaluate(m => m.currentTime);
      await page.waitForFunction(([m, src, first]) => m.currentSrc === src && !m.paused && !m.error && m.currentTime > first + 0.5 &&
        (!(m instanceof HTMLVideoElement) || (m.videoWidth === 160 && m.videoHeight === 90 &&
          m.getVideoPlaybackQuality().totalVideoFrames - m.getVideoPlaybackQuality().droppedVideoFrames >= 2)), [el, src, first], {timeout:10000});
      // Video hands over to its native controls; audio keeps the same button in place as Pause.
      const gate = card.locator(`.${type}-toggle`);
      if (type === 'video') assert.ok(await gate.isHidden());
      else { assert.ok(await gate.isVisible()); assert.match(await gate.getAttribute('aria-label'), /^Pause /); }
    }
    const req = transfers.find(r => r.method() === 'GET' && r.url() === src);
    assert.equal(req?.resourceType(), 'media', `${name}: native player read its own ticket`);
    const resBytes = await req.response(); assert.ok(resBytes.ok());
    assert.match(await resBytes.headerValue('content-type'), new RegExp(`^${type}/`));
    return media;
  }

  const video = await activate(mp4, 'video'), el = await video.elementHandle();
  // Trusted inputs to Chromium's controls, not calls to play(), pause() or a currentTime setter.
  await video.press('Space'); await page.waitForFunction(v => v.paused, el);
  await page.waitForFunction(v => v.seekable.length && v.seekable.end(0) > v.currentTime + 1, el);
  for (const [key, direction] of [['ArrowRight', 1], ['ArrowLeft', -1]]) {
    const start = await video.evaluate(v => v.currentTime);
    await video.press(key);
    // Chromium seeks to a slider step; the delta depends on where playback paused.
    await page.waitForFunction(([v, from, dir]) => v.paused && !v.seeking && (v.currentTime - from) * dir > 0.001, [el, start, direction]);
    t.diagnostic(`${key}: ${start.toFixed(3)} → ${(await video.evaluate(v => v.currentTime)).toFixed(3)} s`);
  }
  await video.press('Space'); await page.waitForFunction(v => !v.paused, el);
  await video.dblclick(); await page.waitForFunction(v => document.fullscreenElement === v, el);
  await video.dblclick(); await page.waitForFunction(() => !document.fullscreenElement);
  await captures(t, page, video);

  const released = m => m.paused && !m.hasAttribute('src');
  const audio = await activate(wav, 'audio'), oldAudio = await audio.elementHandle();
  assert.ok(await el.evaluate(released), 'Starting audio releases the video');
  await activate(webm, 'video');
  assert.ok(await oldAudio.evaluate(released), 'Starting video releases the audio');
  await activate(bad, 'video'); await save(bad);
  assert.deepEqual(downloads, [mp4, webm, mkv, bad, bad], 'Playback never initiates a download');
  assert.equal(transfers.filter(r => r.method() === 'POST').length, 9, 'One ticket per explicit play or save');
  assert.deepEqual(errors, []);
});
