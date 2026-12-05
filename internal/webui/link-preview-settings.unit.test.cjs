const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = ['access-settings.js', 'link-preview-settings.js'].map(file => fs.readFileSync(path.join(__dirname, 'assets', file), 'utf8')).join('\n');
const turn = () => new Promise(resolve => setImmediate(resolve));

function fixture() {
  const toggle = new EventTarget();
  toggle.checked = false; toggle.disabled = true;
  const status = {textContent: ''}, requests = [], applied = [];
  let active = true, session = 1, identity = new AbortController();
  const context = vm.createContext({AbortController, setTimeout, clearTimeout});
  vm.runInContext(source + '\nthis.create = createLinkPreviewSettings;', context);
  const settings = context.create({toggle, status, active: () => active, session: () => session,
    writeSignal: () => identity.signal, lostSession() { throw new Error('unexpected lost session'); },
    applied: value => applied.push(value), request: (url, options) => new Promise((resolve, reject) => {
      requests.push({url, options, reply: (enabled, code = 200) => resolve({status: code, ok: code === 200, json: async () => ({enabled})}), reject});
    }),
  });
  return {toggle, status, requests, applied, settings,
    change(value) { toggle.checked = value; toggle.dispatchEvent(new Event('change')); },
    leave() { active = false; settings.clear(); },
    enter() { active = true; return settings.load(); },
    reconnect() { identity.abort(); identity = new AbortController(); session++; },
  };
}

async function opened(f) {
  const loading = f.enter();
  f.requests.at(-1).reply(false);
  await loading;
}

test('reopening Settings waits for a submitted preview change before reading or accepting another write', async () => {
  const f = fixture(); await opened(f);
  f.change(true);
  const write = f.requests.at(-1);
  assert.equal(write.options.method, 'PUT');
  f.leave();
  const reopening = f.enter(); await turn();
  assert.equal(f.requests.length, 2, 'no read races the pending change');
  assert.equal(f.toggle.disabled, true);
  f.change(false);
  assert.equal(f.requests.length, 2, 'pending change prevents a second write');
  write.reply(true); await turn();
  assert.equal(f.requests.length, 3);
  assert.equal(f.requests[2].options.method, undefined);
  assert.equal(f.toggle.disabled, true, 'wait for the new visit to confirm the value');
  f.requests[2].reply(true); await reopening;
  assert.equal(f.toggle.checked, true);
  assert.equal(f.toggle.disabled, false);
  assert.equal(f.applied.at(-1), true);
});

test('an unknown write requires a fresh read and is never retried by toggling', async () => {
  const f = fixture(); await opened(f);
  f.change(true);
  f.requests.at(-1).reject(new TypeError('connection lost'));
  await turn();
  assert.equal(f.toggle.disabled, true);
  assert.match(f.status.textContent, /could not confirm|not confirmed/i);
  f.change(false);
  assert.equal(f.requests.length, 2);
  const reopening = f.enter();
  f.requests.at(-1).reply(true); await reopening;
  assert.equal(f.toggle.checked, true, 'read recovers a change whose response was lost');
  assert.equal(f.toggle.disabled, false);
});

test('a late write from another session cannot overwrite the current preview setting', async () => {
  const f = fixture(); await opened(f);
  f.change(true); const oldWrite = f.requests.at(-1);
  f.leave(); f.reconnect();
  const opening = f.enter();
  f.requests.at(-1).reply(false); await opening;
  oldWrite.reply(true); await turn();
  assert.equal(f.toggle.checked, false);
  assert.equal(f.toggle.disabled, false);
  assert.equal(f.applied.at(-1), false);
});
