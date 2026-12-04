// FERRY_BIN=../ferry node --test scripts/local-ai/protocol-client.test.mjs
// Exercise the copyable Python client, not a second implementation of the example.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {once} from 'node:events';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import net from 'node:net';
import {tmpdir} from 'node:os';
import {join, resolve} from 'node:path';
import test from 'node:test';
import {setTimeout as delay} from 'node:timers/promises';

const id = () => randomBytes(16).toString('hex');
const aiID = /^[0-9a-f]{32}$/;
async function until(check, name) {
  const deadline = Date.now() + 10000;
  while (Date.now() < deadline) {
    const value = await check();
    if (value) return value;
    await delay(50); // Wait for a state change; never repeat a write.
  }
  throw Error(`Timed out waiting for ${name}`);
}

async function example(language = '') {
  const doc = new URL(`../../docs/ai-connector-protocol${language}.md`, import.meta.url);
  const block = (await readFile(doc, 'utf8')).match(/^```python\n([\s\S]*?)^```$/m);
  assert.ok(block, `Missing runnable Python example in ${doc.pathname}`);
  return block[1];
}

// Ferry does not accept port 0. Wait for *its own* successful bind before any
// credential-bearing requests: a different listener winning the race must fail the test.
async function freePort() {
  const probe = net.createServer().listen(0, '127.0.0.1');
  await once(probe, 'listening');
  const {port} = probe.address();
  await new Promise((done, reject) => probe.close(err => err ? reject(err) : done()));
  return port;
}

test('foreign Python connector: fresh grant → Agent reply → one-shot follow-up → rotate/revoke', {timeout: 45000}, async t => {
  assert.ok(process.env.FERRY_BIN, 'Set FERRY_BIN to the local Ferry executable');
  const bin = resolve(process.env.FERRY_BIN);
  const code = await example();
  assert.equal(await example('.zh-Hans'), code, 'Both quickstarts must run the tested client');
  const dir = await mkdtemp(join(tmpdir(), 'ferry-protocol-'));
  const env = {PATH: process.env.PATH, HOME: dir, TMPDIR: dir, LANG: 'C.UTF-8'};
  const children = [];
  function start(exec, args, stdio) {
    const child = spawn(exec, args, {cwd: dir, env, stdio});
    // The close event follows error/exit, including an exec failure.
    let failed = false;
    child.on('error', () => { failed = true; });
    const closed = new Promise(done => child.once('close', done));
    children.push({child, closed});
    return {child, alive() {
      assert.ok(!failed && child.exitCode === null && child.signalCode === null, 'Child not running');
    }};
  }
  t.after(async () => {
    try {
      for (const {child, closed} of children.reverse()) {
        if (child.exitCode === null && !child.signalCode) child.kill();
        await closed;
      }
    } finally { await rm(dir, {recursive: true, force: true}); }
  });

  const port = await freePort(), address = `127.0.0.1:${port}`;
  const server = start(bin, ['-listen', address, '-data-dir', join(dir, 'data')], ['ignore', 'ignore', 'pipe']);
  let log = '', listening = false;
  server.child.stderr.on('data', b => {
    if (listening) return;
    log = (log + b).slice(-2048);
    listening = log.includes(`listening on ${address}\n`);
  });
  await until(() => { server.alive(); return listening; }, 'owned Ferry listener');
  // No redirects, no ambient device credentials and no response-body dumps (issuance returns a secret).
  async function api(method, route, token, status, body) {
    const r = await fetch(`http://${address}/api/v1${route}`, {
      method, redirect: 'error', signal: AbortSignal.timeout(4000),
      headers: {...(token && {Authorization: `Bearer ${token}`}),
        ...(body !== undefined && {'Content-Type': 'application/json'})}, body: JSON.stringify(body),
    });
    assert.ok([status].flat().includes(r.status), `${method} ${route}: expected ${status}, got ${r.status}`);
    return status === 204 ? null : r.json();
  }
  const joinDevice = async name => (await api('POST', '/access/join', null, 201, {device_name: name, password: ''})).token;
  const operator = await joinDevice('Protocol operator'), reader = await joinDevice('Protocol observer');
  const settings = () => api('GET', '/settings/local-ai', operator, 200);
  const initial = await settings();
  assert.equal(initial.enabled, false);
  assert.equal(initial.can_operate, true, 'A joined device needs no operator enrollment');
  const {timeline_id, timeline_name} = await api('PUT', '/settings/local-ai', operator, 200, {enabled: true, revision: initial.revision});
  assert.match(timeline_id, aiID);
  assert.equal(timeline_name, 'Agent');
  const grants = '/settings/integrations', room = `/timelines/${timeline_id}`;
  const grant = await api('POST', grants, operator, 201, {name: 'Local text checker', scope: 'ai_bridge', timeline_id});
  assert.equal(grant.scope, 'ai_bridge');
  assert.equal(grant.timeline_id, timeline_id);
  assert.ok(typeof grant.token === 'string' && grant.token.length > 0, 'Missing dedicated AI bearer');
  const content = await api('POST', grants, operator, 201, {name: 'Ordinary tool', scope: 'read_write'});
  const claim = (token, status) => api('POST', '/ai/claim', token, status, {client_id: id(), busy: false});
  await claim(content.token, 403);
  await claim(operator, 403);
  await api('GET', `${room}/messages`, grant.token, 403);

  const script = join(dir, 'local-connector.py');
  await writeFile(script, code, {mode: 0o600});
  const worker = start('python3', ['-I', '-S', script, String(port)], ['pipe', 'ignore', 'ignore']);
  // Only this secret crosses into the foreign process, not the device bearers or token management paths.
  const delivered = once(worker.child.stdin, 'finish');
  worker.child.stdin.end(grant.token + '\n');
  await delivered;
  const live = await until(async () => { worker.alive(); const s = await settings(); return s.online && s; }, 'V1 heartbeat');
  assert.ok(!Object.hasOwn(live, 'media_version'), 'V1 must not advertise file access');
  assert.deepEqual(live.commands.map(c => c.command).sort(), ['abort', 'help', 'queue', 'status', 'stop']);
  const interact = (fields, status = 201) => api('POST', `${room}/interactions`, operator, status, {id: id(), revision: live.revision, ...fields});
  async function complete(receipt) {
    await until(async () => {
      worker.alive();
      const r = await api('GET', `${room}/interactions/${receipt.id}`, operator, 200);
      assert.ok(['queued', 'claimed', 'completed'].includes(r.state), `Unexpected receipt state: ${r.state}`);
      return r.state === 'completed';
    }, 'completed interaction');
  }
  const history = async () => (await api('GET', `${room}/messages`, reader, 200)).messages;
  // The connector implements V1, not a lossy media fallback. On an older
  // strict-JSON server the same submission is rejected as an unknown field.
  const form = new FormData();
  form.append('file', new Blob(['test original']), 'sample.txt');
  const up = await fetch(`http://${address}/api/v1${room}/messages/file`, {method: 'POST', redirect: 'error',
    headers: {Authorization: `Bearer ${operator}`}, body: form, signal: AbortSignal.timeout(4000)});
  assert.equal(up.status, 201);
  const original = (await up.json()).id;
  assert.match(original, aiID);
  const refused = id();
  const failure = await interact({id: refused, kind: 'prompt', text: 'Do not run the caption alone.', file_ids: [original]}, [400, 409]);
  assert.ok(['invalid_request', 'ai_media_unavailable'].includes(failure.error.code));
  await api('GET', `${room}/interactions/${refused}`, operator, 404);
  assert.deepEqual((await history()).map(m => m.id), [original], 'Only the ordinary upload should be visible');

  const text = `Can this connector read 渡船?\n${id()}`;
  const replyTo = s => `Local text check (${Buffer.byteLength(s)} UTF-8 bytes):\n${s}`;
  await complete(await interact({kind: 'prompt', text}));
  const first = (await history()).find(m => m.agent === true && m.text === replyTo(text));
  assert.ok(first, 'Another joined device must see the attributed answer to the unique prompt');
  const [[choice]] = first.reply_markup.inline_keyboard;
  assert.deepEqual(first.reply_markup.inline_keyboard, [[{text: 'Check sample', callback_data: choice.callback_data}]]);
  assert.match(choice.callback_data, aiID);
  const click = {kind: 'action', callback_data: choice.callback_data};
  await complete(await interact(click));
  assert.equal((await interact(click, 409)).error.code, 'ai_stale'); // A *new* click, not a retry after an unknown ACK.
  const rows = await history();
  assert.deepEqual(rows.filter(m => m.agent).map(m => m.text), [replyTo(text), replyTo('Check this sample line.')]);
  assert.ok(rows.some(m => !m.agent && m.text === 'Check sample'), 'Click records the label, not the private prompt');
  assert.ok(!rows.find(m => m.id === first.id).reply_markup, 'Consumed menu must disappear');
  assert.ok(!rows.find(m => m.agent && m.id !== first.id).reply_markup, 'The sample treats a claimed action as a follow-up, not another prompt');

  const resource = `${grants}/${grant.id}`;
  const rotated = await api('POST', `${resource}/regenerate`, operator, 200);
  assert.ok(rotated.token !== grant.token, 'Regeneration must change the secret');
  await claim(grant.token, 401);
  assert.equal((await claim(rotated.token, 200)).job, null);
  await api('DELETE', resource, operator, 204);
  await claim(rotated.token, 401);
  assert.equal((await settings()).online, false);
});
