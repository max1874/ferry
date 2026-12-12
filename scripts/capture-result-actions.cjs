// Real packaged-server evidence, never an HTML reconstruction.
// Build each source checkout separately, then supply the paths below:
// NODE_PATH=/path/to/playwright/node_modules FERRY_CHROMIUM=/usr/bin/chromium \
// FERRY_CAPTURE_BEFORE_BIN=/tmp/ferry-before FERRY_CAPTURE_BEFORE_SOURCE=/path/to/upstream \
// FERRY_CAPTURE_AFTER_BIN=/tmp/ferry-after FERRY_CAPTURE_AFTER_SOURCE=/path/to/feature \
// FERRY_CAPTURE_AFTER_REVISION=<commit> FERRY_CAPTURE_OUT=/tmp/ferry-evidence \
// node scripts/capture-result-actions.cjs
// FERRY_CAPTURE_VARIANTS=after recaptures only the candidate, preserving baseline records.
// Both binaries must contain their own embedded assets; never run against an existing server.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {createHash} = require('node:crypto');
const {startFixture} = require('./web-test-fixture.cjs');

const BASELINE = 'b0d88ffbc9d8fc315b9b63d6adab9ee16f2750cd';
const output = path.resolve(process.env.FERRY_CAPTURE_OUT || '/tmp/ferry-results-evidence/web');
const manifestPath = path.join(output, 'manifest.json');
const variants = (process.env.FERRY_CAPTURE_VARIANTS || 'before,after').split(',');
assert.ok(variants.every(value => ['before', 'after'].includes(value)));
const config = {
  before: {revision:BASELINE, binary:process.env.FERRY_CAPTURE_BEFORE_BIN, source:process.env.FERRY_CAPTURE_BEFORE_SOURCE},
  after: {revision:process.env.FERRY_CAPTURE_AFTER_REVISION, binary:process.env.FERRY_CAPTURE_AFTER_BIN, source:process.env.FERRY_CAPTURE_AFTER_SOURCE},
};
const profiles = [
  {name:'desktop', viewport:{width:1280, height:900}, hasTouch:false, isMobile:false},
  {name:'mobile', viewport:{width:320, height:780}, hasTouch:true, isMobile:true},
];
const contexts = ['favorites', 'search', 'tags', 'types'];
const roots = {favorites:'#favorites-results', search:'#search-results', tags:'#timeline-filter-results', types:'#timeline-filter-results'};
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
let manifest;

async function saveManifest() {
  await fs.writeFile(manifestPath + '.tmp', JSON.stringify(manifest, null, 2) + '\n');
  await fs.rename(manifestPath + '.tmp', manifestPath);
}
async function sourceIdentity(source, binary) {
  const base = path.join(source, 'internal/webui/assets');
  const files = [];
  async function visit(directory) {
    const entries = await fs.readdir(directory, {withFileTypes:true});
    entries.sort((a, b) => a.name.localeCompare(b.name, 'en'));
    for (const entry of entries) {
      const name = path.join(directory, entry.name);
      if (entry.isDirectory()) await visit(name);
      else if (entry.isFile()) {
        const bytes = await fs.readFile(name);
        files.push({path:path.relative(source, name).split(path.sep).join('/'), bytes:bytes.length, sha256:digest(bytes)});
      }
    }
  }
  await visit(base);
  files.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
  return {
    webAssetsSha256:digest(files.map(file => file.path + '\0' + file.sha256 + '\n').join('')),
    binarySha256:digest(await fs.readFile(binary)),
    assets:files,
  };
}
async function api(page, pathname, method = 'GET', body) {
  return page.evaluate(async ({pathname, method, body}) => {
    const response = await fetch(pathname, {
      method,
      headers:{Authorization:'Bearer ' + localStorage.getItem('ferry_device_token'), 'Content-Type':'application/json'},
      ...(body === undefined ? {} : {body:JSON.stringify(body)}),
    });
    return {status:response.status, body:await response.json()};
  }, {pathname, method, body});
}
async function seed(page, peer) {
  const files = [], texts = [];
  const batch = '1234567890abcdef1234567890abcdef';
  for (const [name, text] of [
    ['Crossing-route.txt', 'Saturday crossing\nMeet at the north pier at 09:30.\n'],
    ['Crossing-checklist.md', '# Crossing checklist\n- Tickets\n- Camera\n- Return sailing\n'],
  ]) {
    const response = await page.request.post(new URL('/api/v1/messages/file', page.url()).href, {
      headers:{
        Authorization:'Bearer ' + await page.evaluate(() => localStorage.getItem('ferry_device_token')),
        'X-Ferry-Batch-ID':batch,
      },
      multipart:{file:{name, mimeType:'text/plain', buffer:Buffer.from(text)}},
    });
    assert.equal(response.status(), 201);
    files.push(await response.json());
  }
  for (const [sender, text] of [
    [peer, 'Crossing plan: **North pier, Saturday at 09:30.**\nBring the route notes and check the return sailing.'],
    [page, 'Crossing links: https://crossing.example.invalid/schedule\nI saved the checklist for our next trip.'],
  ]) {
    const response = await api(sender, '/api/v1/messages/text', 'POST', {text});
    assert.equal(response.status, 201); texts.push(response.body);
  }
  const all = [...files, ...texts];
  const tag = await api(page, '/api/v1/tags', 'POST', {name:'Crossing', color:'teal', scope:'all'});
  assert.equal(tag.status, 201);
  assert.equal((await api(page, '/api/v1/messages/tags', 'POST', {
    message_ids:all.map(message => message.id), add:[tag.body.id], remove:[],
  })).status, 200);
  for (const message of all) assert.equal((await api(page, '/api/v1/messages/' + message.id + '/favorite', 'PUT', {favorite:true})).status, 200);
  assert.equal((await api(page, '/api/v1/timelines', 'POST', {name:'Reading later'})).status, 201);
  // The four originals are intentionally outside the first chat history page.
  for (let index=0; index<55; index++) {
    assert.equal((await api(page, '/api/v1/messages/text', 'POST', {text:'Recent travel note ' + (index+1)})).status, 201);
  }
  return {files, texts, tag:tag.body.id, originalIDs:all.map(message => message.id)};
}
async function enter(page, kind, fixture) {
  await page.goto(new URL('/', page.url()).href);
  await page.locator('#composer').waitFor();
  await page.locator('#messages article').first().waitFor();
  for (const id of fixture.originalIDs) assert.equal(await page.locator('#messages article[data-message-id="' + id + '"]').count(), 0);
  await page.locator('#text').fill('Draft kept while reviewing the crossing.');
  if (kind === 'favorites') await page.locator('#chat-favorites').click();
  else if (kind === 'search') {
    await page.locator('#chat-search').click();
    await page.locator('#search-query').fill('Crossing');
    await page.locator('#search-submit').click();
  } else {
    const control = kind === 'tags' ? '#timeline-tag-filter' : '#timeline-filter';
    await page.locator(control).click();
    await page.locator(control + '-menu [data-value="' + (kind === 'tags' ? fixture.tag : 'document') + '"]').click();
    await page.keyboard.press('Escape');
  }
  const targets = kind === 'types' ? fixture.files : fixture.texts;
  const root = roots[kind];
  for (const message of targets) await page.locator(root + ' article[data-message-id="' + message.id + '"]').waitFor();
  const expected = kind === 'types' ? fixture.files.length : fixture.originalIDs.length;
  assert.equal(await page.locator(root + ' article.message').count(), expected);
  assert.equal(await page.locator('#composer').isHidden(), true);
  await page.evaluate(() => document.fonts.ready);
  return {root, targets};
}
async function positionList(page, kind, profile) {
  if (profile.name === 'desktop') {
    await page.evaluate(() => window.scrollTo({top:0, behavior:'instant'}));
    return;
  }
  const heading = kind === 'search' ? '#search-heading' : kind === 'favorites' ? '#favorites-title' : '#timeline-filter-heading';
  await page.locator(heading).evaluate(element => {
    const top = element.getBoundingClientRect().top + window.scrollY;
    window.scrollTo({top:Math.max(0, top-72), behavior:'instant'});
  });
}
async function capture(page, variant, profile, theme, kind, state, method) {
  // Let Chromium finish its normal touch highlight before recording the resting UI.
  if (profile.hasTouch && state !== 'list') await page.waitForTimeout(400);
  const filename = [profile.name, theme, kind, state].join('-') + '.png';
  const relative = variant + '/' + filename;
  const pathname = path.join(output, relative);
  await page.screenshot({path:pathname, animations:'disabled', caret:'hide'});
  const bytes = await fs.readFile(pathname);
  const headerGeometry = variant === 'after' ? await groupHeaderGeometry(page, roots[kind], state.startsWith('selection')) : undefined;
  const record = {
    file:relative, variant, profile:profile.name, theme, context:kind, state,
    ...(headerGeometry ? {groupHeaderGeometry:headerGeometry} : {}),
    interaction:method, viewport:profile.viewport, png:{width:bytes.readUInt32BE(16), height:bytes.readUInt32BE(20)},
    bytes:bytes.length, sha256:digest(bytes),
  };
  manifest.screenshots = manifest.screenshots.filter(old => old.file !== relative);
  manifest.screenshots.push(record);
  await saveManifest();
  console.log('Captured ' + relative);
}
async function withinViewport(page, identifiers, viewport) {
  for (const id of identifiers) {
    const box = await page.locator('#' + id).boundingBox();
    assert.ok(box && box.x >= -0.5 && box.y >= -0.5 && box.x+box.width <= viewport.width+0.5 &&
      box.y+box.height <= viewport.height+0.5, id + ': ' + JSON.stringify(box));
  }
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
}
// A group header may wrap, but its visible tags, metadata and selection control
// must never overlap each other or escape the header (including 320px selection).
async function groupHeaderGeometry(page, root, selection) {
  const headers = await page.locator(root + ' details.file-batch > summary').evaluateAll(elements => {
    const rect = element => {
      const {x, y, width, height} = element.getBoundingClientRect();
      return {x, y, width, height};
    };
    return elements.filter(element => element.checkVisibility()).map(header => ({
      bounds:rect(header),
      fields:[...header.querySelectorAll(':scope > .message-tags > .tag-pill, :scope > .batch-meta > *, :scope > .batch-choice, :scope > strong')]
        .filter(element => element.checkVisibility()).map(element => ({
          label:element.className.baseVal ?? element.className ?? element.tagName,
          text:element.textContent, bounds:rect(element),
        })),
    }));
  });
  if (root === roots.favorites || root === roots.search)
    assert.ok(headers.length, 'Favorites and Search must exercise a visible grouped-file header');
  for (const header of headers) {
    assert.ok(header.fields.some(field => field.label.includes('tag-pill') && field.text === 'Crossing'));
    assert.ok(header.fields.some(field => field.label.includes('time') && field.text.trim()));
    assert.ok(header.fields.some(field => field.text === '2 files'));
    assert.equal(header.fields.some(field => field.label.includes('batch-choice')), selection);
    for (const field of header.fields) {
      const box = field.bounds, bounds = header.bounds;
      assert.ok(box.width > 0 && box.height > 0 && box.x >= bounds.x-0.5 && box.y >= bounds.y-0.5 &&
        box.x+box.width <= bounds.x+bounds.width+0.5 && box.y+box.height <= bounds.y+bounds.height+0.5,
      'Group header field must fit: ' + JSON.stringify(field));
    }
    for (let a=0; a<header.fields.length; a++) for (let b=a+1; b<header.fields.length; b++) {
      const first = header.fields[a].bounds, second = header.fields[b].bounds;
      const overlapX = Math.min(first.x+first.width, second.x+second.width)-Math.max(first.x, second.x);
      const overlapY = Math.min(first.y+first.height, second.y+second.height)-Math.max(first.y, second.y);
      assert.ok(overlapX <= 0.5 || overlapY <= 0.5,
        'Group header fields must not overlap: ' + JSON.stringify([header.fields[a], header.fields[b]]));
    }
  }
  return headers;
}
async function openContext(page, row, profile) {
  if (profile.name === 'desktop') {
    await row.locator('.message-body').click({button:'right'});
    return 'secondary mouse click';
  }
  // Native keyboard invocation complements the touch selection controls below.
  // No DOM or event-handler substitution is used for the screenshot.
  await row.press('Shift+F10');
  return 'Shift+F10 with touch viewport';
}
async function captureProfile(variant, profile) {
  const cleanups = [];
  const fixtureOwner = {after:work => cleanups.push(work)};
  let fixture, resource;
  try {
    process.env.FERRY_BIN = config[variant].binary;
    fixture = await startFixture(fixtureOwner, null, null, {
      contextOptions:{
        viewport:profile.viewport, hasTouch:profile.hasTouch, isMobile:profile.isMobile,
        locale:'en-US', timezoneId:'America/Sao_Paulo', reducedMotion:'reduce',
      },
    });
    const {page, peer, errors, previewRequests} = fixture;
    page.setDefaultTimeout(15000);
    resource = {variant, profile:profile.name, startedAt:new Date().toISOString(), fixtureClosed:false};
    manifest.resources.push(resource);
    const data = await seed(page, peer);
    resource.fixtureOriginals = [...data.files, ...data.texts].map(message => ({
      id:message.id, sequence:message.sequence, kind:message.kind,
      ...(message.kind === 'text' ? {text:message.text} : {filename:message.file.name, bytes:message.file.size}),
    }));
    for (const theme of ['light', 'dark']) {
      await page.evaluate(theme => localStorage.setItem('ferry.web.v1.theme', JSON.stringify(theme)), theme);
      for (const kind of contexts) {
        const {root, targets} = await enter(page, kind, data);
        await positionList(page, kind, profile);
        assert.deepEqual(errors, []);
        await capture(page, variant, profile, theme, kind, 'list', 'normal result browsing');
        if (variant === 'before') continue;
        const row = page.locator(root + ' article[data-message-id="' + targets[targets.length-1].id + '"]');
        const method = await openContext(page, row, profile);
        const menu = row.getByRole('group', {name:'Message actions'});
        await menu.waitFor();
        await menu.getByRole('button', {name:'Select messages', exact:true}).waitFor();
        await capture(page, variant, profile, theme, kind, 'context-menu', method);
        await menu.getByRole('button', {name:'Select messages', exact:true})[profile.hasTouch ? 'tap' : 'click']();
        await page.locator(root + ' article[data-message-id="' + targets[0].id + '"] .recall-choice').check();
        assert.equal(await page.locator('#selection-count').textContent(), '2 selected');
        await positionList(page, kind, profile);
        await withinViewport(page, ['selection-count','cancel-selection','selection-actions','recall-selected'], profile.viewport);
        await capture(page, variant, profile, theme, kind, 'selection', 'Select messages and a second visible original');
        await page.locator('#selection-actions')[profile.hasTouch ? 'tap' : 'click']();
        await page.locator('#selection-actions-menu').waitFor();
        await withinViewport(page, ['selection-actions-menu'], profile.viewport);
        await capture(page, variant, profile, theme, kind, 'selection-actions', 'Selected message actions');
        await page.keyboard.press('Escape');
        await page.locator('#cancel-selection')[profile.hasTouch ? 'tap' : 'click']();
        assert.equal(await page.locator('#text').inputValue(), 'Draft kept while reviewing the crossing.');
        for (const id of data.originalIDs) assert.equal(await page.locator('#messages article[data-message-id="' + id + '"]').count(), 0);
        assert.deepEqual(errors, []);
      }
    }
    resource.browserErrors = errors;
    resource.externalPreviewRequests = previewRequests.length;
    resource.finishedAt = new Date().toISOString();
  } finally {
    for (const work of cleanups.reverse()) await work();
    if (resource) resource.fixtureClosed = true;
    await saveManifest();
  }
}
async function main() {
  await fs.mkdir(output, {recursive:true});
  try { manifest = JSON.parse(await fs.readFile(manifestPath, 'utf8')); }
  catch (error) { if (error.code !== 'ENOENT') throw error; }
  manifest ||= {schema:1, baseline:BASELINE, screenshots:[], sources:{}, resources:[]};
  manifest.complete = false;
  delete manifest.failure;
  for (const source of Object.values(manifest.sources)) source.captureScriptSha256 ||= manifest.captureScriptSha256;
  manifest.captureScriptSha256 = digest(await fs.readFile(__filename));
  manifest.driver = {name:'playwright', version:require((process.env.FERRY_BROWSER_DRIVER || 'playwright') + '/package.json').version,
    chromium:process.env.FERRY_CHROMIUM || 'Playwright Chromium'};
  manifest.notes = [
    'Screenshots are direct browser captures of independent packaged Ferry servers with synthetic fixture data created through the actual API.',
    'Before is upstream at the recorded baseline; after is a separate source checkout and binary.',
    'No screenshot pixels, page markup or CSS are composed or retouched.',
    'Selection is tested against originals older than the loaded chat page; the composer draft stays intact.',
    'These are Chromium desktop/mobile viewport captures, not Android or iOS native screenshots.',
  ];
  for (const variant of variants) {
    assert.ok(config[variant].binary && config[variant].source && config[variant].revision, 'Missing ' + variant + ' source identity');
    await fs.mkdir(path.join(output, variant), {recursive:true});
    manifest.sources[variant] = {revision:config[variant].revision, captureScriptSha256:manifest.captureScriptSha256,
      ...await sourceIdentity(config[variant].source, config[variant].binary)};
    manifest.resources = manifest.resources.filter(resource => resource.variant !== variant);
    manifest.screenshots = manifest.screenshots.filter(record => record.variant !== variant);
    await saveManifest();
    for (const profile of profiles) await captureProfile(variant, profile);
  }
  manifest.screenshots.sort((a,b) => a.file.localeCompare(b.file, 'en'));
  manifest.complete = ['before','after'].every(variant =>
    manifest.screenshots.filter(record => record.variant === variant).length === (variant === 'before' ? 16 : 64));
  manifest.finishedAt = new Date().toISOString();
  await saveManifest();
  console.log(JSON.stringify({complete:manifest.complete, screenshots:manifest.screenshots.length,
    assets:Object.fromEntries(Object.entries(manifest.sources).map(([name, source]) => [name, source.webAssetsSha256]))}));
}
main().catch(async error => {
  if (manifest) {
    manifest.failure = {message:error.message, stack:error.stack};
    await saveManifest();
  }
  console.error(error);
  process.exitCode = 1;
});
