// Shared packaged-server fixture. Never attach to an existing server, data directory or browser profile.
const assert = require('node:assert/strict');
const {execFileSync, spawn} = require('node:child_process');
const {once} = require('node:events');
const {mkdtemp, rm} = require('node:fs/promises');
const {createServer} = require('node:net');
const {tmpdir} = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {chromium} = require(process.env.FERRY_BROWSER_DRIVER || 'playwright');

async function startFixture(t, onExternal, onPreview, {independentPeer = false, contextOptions = {}, launchArgs = [], channel, seedStore} = {}) {
  const dir = await mkdtemp(path.join(tmpdir(), 'ferry-web-test-'));
  let browser, secondBrowser, server, stopped;
  t.after(async () => {
    try { await Promise.all([browser?.close(), secondBrowser?.close()]); } finally {
      try { if (server?.pid) { server.kill(); await stopped; } }
      finally { await rm(dir, {recursive: true, force: true}); }
    }
  });
  const probe = createServer();
  await new Promise(resolve => probe.listen(0, '127.0.0.1', resolve));
  const address = `127.0.0.1:${probe.address().port}`;
  await new Promise(resolve => probe.close(resolve));
  const url = `http://${address}`;
  async function boot() {
    server = spawn(path.resolve(process.env.FERRY_BIN || './ferry-test'), ['-listen', address, '-data-dir', dir], {
      stdio: ['ignore', 'inherit', 'pipe']});
    let serverLog = '';
    server.stderr.on('data', chunk => { serverLog = (serverLog + chunk).slice(-4096); });
    await once(server, 'spawn');
    stopped = once(server, 'exit');
    // Verify *our* child bound the probed port; never auto-join a foreign listener.
    for (let attempt = 0; !serverLog.includes(`listening on ${address}\n`); attempt++) {
      if (server.exitCode !== null || server.signalCode || attempt > 100) throw Error(`Test server did not start: ${serverLog}`);
      await delay(50);
    }
  }
  await boot();
  if (seedStore) await seedStore(dir); // The fixture owns this isolated store; no browser has joined yet.
  const launch = () => chromium.launch({headless: true, executablePath: process.env.FERRY_CHROMIUM, channel: process.env.FERRY_CHROMIUM ? undefined : channel,
    args: ['--disable-background-networking', '--disable-component-update', '--dns-prefetch-disable', '--disable-quic',
      '--proxy-server=http://127.0.0.1:1', '--proxy-bypass-list=127.0.0.1', '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1', ...launchArgs]});
  browser = await launch();
  if (independentPeer) secondBrowser = await launch();
  const errors = [], previewRequests = [];
  async function fixtureContext(instance = browser) {
    const context = await instance.newContext({viewport: {width: 1280, height: 840}, serviceWorkers: 'block', ...contextOptions});
    context.on('page', page => page.on('pageerror', error => errors.push(error.message)));
    // Fail closed on both clients, including popups. Only the local server is live.
    await context.route(u => /^https?:$/.test(u.protocol) && u.origin !== url, route => {
      if (onExternal) return onExternal(route);
      errors.push(`Unexpected external request: ${route.request().url()}`);
      return route.abort();
    });
    // Never let the real backend contact a publisher, even for malformed metadata requests.
    await context.route(u => u.origin === url && u.pathname.endsWith('/link-preview'), route => {
      previewRequests.push(route.request());
      if (onPreview) return onPreview(route);
      return route.fulfill({status:404, json:{error:{message:'No preview fixture'}}});
    });
    return context;
  }
  async function join(instance) {
    const page = await (await fixtureContext(instance)).newPage();
    await page.goto(url);
    await page.locator('#composer').waitFor();
    return page;
  }
  const page = await join(browser);
  return {page, peer: await join(secondBrowser || browser), errors, previewRequests, fixtureContext};
}

async function sendText(page, value) {
  await page.locator('#text').fill(value);
  const acknowledgement = page.waitForResponse(response => response.request().method() === 'POST' &&
    new URL(response.url()).pathname.endsWith('/messages/text') && response.request().postDataJSON()?.text === value);
  await page.locator('#send').click();
  const response = await acknowledgement;
  assert.equal(response.status(), 201);
  const message = await response.json();
  assert.equal(message.text, value); // The stored source is independent of Markdown presentation.
  await page.locator('#messages article[data-message-id="' + message.id + '"]').waitFor();
}

// Independent ZIP reader; verify the actual downloaded entries rather than the UI handoff.
async function readZIPMembers(download) {
  assert.equal(await download.failure(), null);
  return JSON.parse(execFileSync('python3', ['-c', `import base64,json,sys,zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    print(json.dumps([[i.filename, i.compress_type, base64.b64encode(z.read(i)).decode('ascii')] for i in z.infolist()]))`, await download.path()], {encoding:'utf8'}));
}

// Preview journeys opt in through the same controls as a person. All other
// fixtures retain the packaged server's privacy-preserving default.
async function enableLinkPreviews(page, {youtube = true} = {}) {
  await page.locator('#settings-button').click();
  const toggle = page.locator('#link-previews');
  await page.locator('#link-previews:enabled').waitFor();
  if (!await toggle.isChecked()) await toggle.click();
  await page.locator('#link-previews:checked:enabled').waitFor();
  if (youtube) await page.locator('#auto-youtube-thumbnails').check();
  await page.locator('#timeline-button').click();
}

module.exports = {startFixture, sendText, readZIPMembers, enableLinkPreviews};
