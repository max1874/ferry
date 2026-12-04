// Exercise the shipped live-progress renderer and long-poll loop on a tiny DOM.
// No browser or real timer: the clock, timers and transport are synthetic.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path'), vm = require('node:vm');
const source = readFileSync(path.join(__dirname, 'assets', 'agent-progress.js'), 'utf8');
const turn = () => new Promise(resolve => setImmediate(resolve));
const settle = async () => { for (let i = 0; i < 6; i++) await turn(); };
const A = 'a'.repeat(32), E = 'e'.repeat(32), S = 'c'.repeat(32), T = 'f'.repeat(32), M = 'd'.repeat(32);

class Node {
  constructor(tag) { Object.assign(this, {tag, children:[], parentElement:null, dataset:{}, attrs:{}, listeners:{}, hidden:false, className:'', title:'', _text:'', _open:false, writes:0, scrollTop:0, scrollHeight:0, clientHeight:0}); }
  get textContent() { return this.children.map(c => c.textContent).join('') + this._text; }
  set textContent(v) { for (const c of [...this.children]) c.remove(); this._text = String(v); this.writes++; }
  set innerHTML(_) { throw Error('server text must never be parsed as HTML'); }
  get open() { return this._open; }
  set open(v) { if (this._open === !!v) return; this._open = !!v; queueMicrotask(() => this.dispatch('toggle')); }
  userToggle() { this._open = !this._open; this.dispatch('toggle'); }
  append(...nodes) { for (const n of nodes) { if (typeof n === 'string') { this._text += n; continue; } n.remove(); n.parentElement = this; this.children.push(n); } }
  remove() { if (this.parentElement) { const a = this.parentElement.children; a.splice(a.indexOf(this), 1); this.parentElement = null; } }
  replaceWith(n) { const p = this.parentElement, i = p.children.indexOf(this); n.remove(); p.children[i] = n; n.parentElement = p; this.parentElement = null; }
  after(n) { const p = this.parentElement; n.remove(); p.children.splice(p.children.indexOf(this) + 1, 0, n); n.parentElement = p; }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  addEventListener(k, fn) { (this.listeners[k] ||= []).push(fn); }
  dispatch(k) { for (const fn of this.listeners[k] || []) fn({target:this}); }
  find(className) { return this.children.flatMap(c => [c, ...c.all()]).find(c => c.className.split(' ').includes(className)); }
  all() { return this.children.flatMap(c => [c, ...c.all()]); }
}

function load() {
  const timers = [], clock = {now: 1000};
  const ctx = vm.createContext({document:{createElement:tag => new Node(tag)}, AbortController, queueMicrotask,
    Date:{now:() => clock.now}, setTimeout:(fn, ms) => { const t = {fn, ms}; timers.push(t); return t; },
    clearTimeout:t => { const i = timers.indexOf(t); if (i >= 0) timers.splice(i, 1); }});
  vm.runInContext(source, ctx);
  return {ctx, timers, clock};
}
const paints = [];
const paintText = (host, text) => { host.children[0].textContent = text; paints.push(text); };
const tool = (status, fields = {}) => ({type:'tool', name:'bash', input:'ls -la\n  /tmp', status, ...fields});

test('blocks render in order with safe text, status indicators and Pi-like thinking disclosure', async () => {
  const {ctx} = load(), host = new Node('div');
  paints.length = 0;
  ctx.renderAgentBlocks(host, [{type:'thinking', text:'<b>plan</b>'}, tool('running'), {type:'text', text:'**Answer**'}, {type:'thinking', text:'more'}], true, paintText);
  const [thinking, running, text, last] = host.children;
  assert.deepEqual(host.children.map(n => n.dataset.kind), ['thinking', 'tool', 'text', 'thinking']);
  assert.equal(thinking.tag, 'details'); assert.equal(thinking.children[0].textContent, 'Thinking');
  assert.equal(thinking.find('agent-thinking-text').textContent, '<b>plan</b>');
  assert.equal(thinking.open, false, 'only the live end is open'); assert.equal(last.open, true);
  assert.equal(running.dataset.status, 'running'); assert.equal(running.find('agent-tool-status').attrs['aria-label'], 'Running');
  assert.equal(running.find('agent-tool-name').textContent, 'bash');
  assert.equal(running.find('agent-tool-line').textContent, 'ls -la /tmp', 'one line in the header');
  assert.equal(running.find('agent-tool-input').textContent, 'ls -la\n  /tmp', 'full input in the details');
  assert.equal(running.find('agent-tool-output').hidden, true); assert.equal(running.open, false);
  assert.equal(text.tag, 'div'); assert.equal(text.children[0].tag, 'ferry-agent-text'); assert.deepEqual(paints, ['**Answer**']);
  await settle();

  // Same nodes on the next snapshot; unchanged text is not repainted.
  ctx.renderAgentBlocks(host, [{type:'thinking', text:'<b>plan</b>'}, tool('done', {output:'a\nb'}), {type:'text', text:'**Answer**'}, {type:'thinking', text:'more'}, tool('error', {output:''})], true, paintText);
  assert.equal(host.children[0], thinking); assert.equal(host.children[1], running); assert.equal(host.children[2], text);
  assert.deepEqual(paints, ['**Answer**']);
  assert.equal(running.dataset.status, 'done'); assert.equal(running.find('agent-tool-status').textContent, '✓');
  assert.equal(running.find('agent-tool-output').textContent, 'a\nb'); assert.equal(running.find('agent-tool-output').hidden, false);
  const failed = host.children[4];
  assert.equal(failed.find('agent-tool-status').textContent, '✗'); assert.equal(failed.find('agent-tool-status').attrs['aria-label'], 'Failed');
  assert.equal(failed.find('agent-tool-output').hidden, false, 'an empty output is still an output');
  assert.equal(last.open, false, 'a thinking block closes once it is no longer last');
  await settle();

  // A changed kind replaces only that position; a shorter snapshot drops the tail.
  ctx.renderAgentBlocks(host, [{type:'text', text:'now text'}, tool('done', {output:'a\nb'})], false, paintText);
  assert.equal(host.children.length, 2); assert.equal(host.children[0].dataset.kind, 'text'); assert.equal(host.children[1], running);
  assert.equal(thinking.parentElement, null);
});

test('a manual open or close survives later snapshots; programmatic toggles do not count', async () => {
  const {ctx} = load(), host = new Node('div');
  const snap = (...blocks) => ctx.renderAgentBlocks(host, blocks, true, paintText);
  snap({type:'thinking', text:'a'});
  const first = host.children[0];
  await settle(); assert.equal(first.open, true);
  first.userToggle(); assert.equal(first.open, false); // The user collapses the live block.
  snap({type:'thinking', text:'ab'}); await settle();
  assert.equal(first.open, false);
  snap({type:'thinking', text:'ab'}, tool('running')); await settle();
  first.userToggle(); // ...and later reopens it while it is no longer last.
  snap({type:'thinking', text:'ab'}, tool('done'), {type:'thinking', text:'c'}); await settle();
  assert.equal(first.open, true); assert.equal(host.children[2].open, true);
  snap({type:'thinking', text:'ab'}, tool('done'), {type:'thinking', text:'c'}, {type:'text', text:'x'}); await settle();
  assert.equal(host.children[2].open, false, 'an untouched block follows the live end');
  const t = host.children[1]; t.userToggle(); snap({type:'thinking', text:'ab'}, tool('done', {output:'o'}), {type:'thinking', text:'c'}); await settle();
  assert.equal(t.open, true, 'an opened tool stays open');
});

test('activity summary keeps the work, not the final answer', () => {
  const {ctx} = load();
  const one = ctx.agentActivity([{type:'thinking', text:'t'}, tool('done'), {type:'text', text:'mid'}, tool('error'), {type:'text', text:'final'}]);
  assert.equal(one.label, 'Activity · 2 tools'); assert.deepEqual(one.blocks.map(b => b.type), ['thinking', 'tool', 'text', 'tool']);
  assert.equal(ctx.agentActivity([tool('done'), {type:'text', text:'final'}]).label, 'Activity · 1 tool');
  assert.equal(ctx.agentActivity([{type:'thinking', text:'t'}, {type:'text', text:'final'}]).label, 'Activity · Thinking');
  assert.equal(ctx.agentActivity([{type:'text', text:'final'}]), null);
  assert.equal(ctx.agentActivity([]), null);
  assert.equal(ctx.agentActivity([tool('running')]).blocks.length, 1, 'a trailing tool is kept');
});

test('responses are validated before use', () => {
  const {ctx} = load();
  const ok = {epoch:E, revision:0, turns:[{source:S, state:'working', sequence:1, blocks:[tool('done', {output:''})]},
    {source:T, state:'completed', message_id:M, sequence:2, blocks:[{type:'text', text:''}]}]};
  assert.equal(ctx.validAgentProgress(ok), ok);
  for (const bad of [null, {...ok, epoch:'x'}, {...ok, revision:-1}, {...ok, revision:1.5}, {...ok, turns:null},
    {...ok, turns:[{...ok.turns[0], message_id:M}]}, {...ok, turns:[{...ok.turns[1], message_id:undefined}]},
    {...ok, turns:[{...ok.turns[0], state:'queued'}]}, {...ok, turns:[{...ok.turns[0], blocks:[{type:'image'}]}]},
    {...ok, turns:[{...ok.turns[0], blocks:[tool('pending')]}]}, {...ok, turns:[{...ok.turns[0], blocks:[{type:'text', text:1}]}]},
    {...ok, turns:[{...ok.turns[0], source:'nope'}]}]) {
    assert.throws(() => ctx.validAgentProgress(bad));
  }
});

function harness() {
  const {ctx, timers, clock} = load();
  const h = {requests:[], lost:0, arrived:0, pinned:0, changed:0, bottom:true, rows:new Map(), timers, clock,
    state:{active:true, room:A, signal:new AbortController().signal}, list:new Node('div')};
  h.progress = ctx.createAgentProgress({context:() => h.state, lostSession:() => h.lost++, list:h.list, paintText,
    atBottom:() => h.bottom, toBottom:() => h.pinned++, changed:() => h.changed++, replyArrived:() => h.arrived++, row:id => h.rows.get(id),
    request:(url, options) => new Promise((resolve, reject) => {
      const r = {url, options, resolve:(status, body) => resolve({status, json:async () => body})};
      options.signal.addEventListener('abort', () => reject(options.signal.reason), {once:true});
      h.requests.push(r);
    })});
  h.open = () => h.requests.filter(r => !r.options.signal.aborted && !r.done);
  h.answer = async (status, body) => { const r = h.open()[0]; r.done = true; r.resolve(status, body); await settle(); };
  h.fire = async () => { const t = timers.shift(); t.fn(); await settle(); return t.ms; };
  return h;
}
const working = (sequence, blocks) => ({source:S, state:'working', sequence, blocks});

test('merge keeps one bubble per working turn, pins only at the bottom, and moves activity to the reply', async () => {
  const h = harness();
  h.progress.sync(); h.progress.sync();
  assert.equal(h.requests.length, 1, 'never two loops'); assert.equal(h.requests[0].url, `/api/v1/timelines/${A}/ai/progress`);
  assert.equal(h.requests[0].options.cache, 'no-store');
  await h.answer(200, {epoch:E, revision:3, turns:[working(1, [{type:'thinking', text:'t'}])]});
  assert.equal(h.list.hidden, false); assert.equal(h.list.children.length, 1); assert.equal(h.pinned, 1);
  const bubble = h.list.children[0], body = bubble.find('agent-live-body');
  assert.equal(bubble.attrs['aria-busy'], 'true'); assert.match(bubble.textContent, /Working…/);
  assert.equal(await h.fire(), 250, 'paced to about four reads per second');
  assert.equal(h.open()[0].url, `/api/v1/timelines/${A}/ai/progress?epoch=${E}&after=3`);
  const thinking = body.children[0];
  h.bottom = false;
  await h.answer(200, {epoch:E, revision:4, turns:[working(2, [{type:'thinking', text:'t2'}, tool('running')])]});
  assert.equal(h.list.children[0], bubble, 'the same bubble'); assert.equal(body.children[0], thinking);
  assert.equal(body.children.length, 2); assert.equal(h.pinned, 1, 'a reader above the end is not moved');
  await h.fire();
  // Completion: drop the bubble, fetch the reply at once, attach activity when its row appears.
  h.bottom = true;
  const completed = {source:S, state:'completed', message_id:M, sequence:3, blocks:[{type:'thinking', text:'t2'}, tool('done', {output:'x'}), {type:'text', text:'Final'}]};
  await h.answer(200, {epoch:E, revision:5, turns:[completed]});
  assert.equal(h.list.children.length, 0); assert.equal(h.list.hidden, true); assert.equal(h.arrived, 1);
  const article = new Node('article'), rowBody = new Node('div'), head = new Node('div');
  article.append(head, rowBody);
  h.rows.set(M, {message:{id:M, agent:true}, article, body:rowBody});
  h.progress.decorate(h.rows.get(M));
  const disclosure = article.children[2];
  assert.equal(disclosure.className, 'agent-activity'); assert.equal(disclosure.open, false);
  assert.equal(disclosure.children[0].textContent, 'Activity · 1 tool');
  // The completed entry keeps coming back during its retention: no second fetch or disclosure.
  await h.fire(); await h.answer(200, {epoch:E, revision:5, turns:[completed]});
  assert.equal(h.arrived, 1); assert.equal(article.children.length, 3);
  assert.equal(h.pinned, 1, 'an unchanged answer does not scroll');
  // A re-created row gets the same disclosure, with the user's open state.
  disclosure.userToggle();
  const again = new Node('article'), againBody = new Node('div'); again.append(new Node('div'), againBody);
  h.rows.set(M, {message:{id:M, agent:true}, article:again, body:againBody});
  h.progress.decorate(h.rows.get(M));
  assert.equal(again.children[2], disclosure); assert.equal(disclosure.open, true);
  h.progress.decorate({message:{id:M, agent:false}, article:new Node('article'), body:new Node('div')});
  assert.equal(disclosure.parentElement, again, 'never attached to a non-Agent row');
  // A turn that vanishes without completion just loses its bubble.
  await h.fire(); await h.answer(200, {epoch:E, revision:6, turns:[{...working(1, []), source:T}]});
  assert.equal(h.list.children.length, 1); assert.equal(h.list.children[0].find('agent-live-body').hidden, true);
  await h.fire(); await h.answer(200, {epoch:E, revision:7, turns:[]});
  assert.equal(h.list.children.length, 0); assert.equal(h.arrived, 1);
});

test('activity for a reply that never renders expires after about a minute', async () => {
  const h = harness();
  h.progress.sync();
  const done = {epoch:E, revision:1, turns:[{source:S, state:'completed', message_id:M, sequence:1, blocks:[tool('done')]}]};
  await h.answer(200, done); await h.fire(); await h.answer(200, done);
  assert.equal(h.arrived, 1, 'one immediate fetch per completed reply');
  h.clock.now += 61000;
  await h.fire(); await h.answer(200, {epoch:E, revision:2, turns:[]});
  const article = new Node('article'), body = new Node('div'); article.append(body);
  h.progress.decorate({message:{id:M, agent:true}, article, body});
  assert.equal(article.children.length, 1);
});

test('the loop stops on leave, session loss and denial, and backs off on errors', async () => {
  const h = harness();
  h.progress.sync();
  await h.answer(200, {epoch:E, revision:1, turns:[working(1, [])]});
  await h.fire();
  // Errors clear the stale bubble and retry with a doubling delay up to 30 s.
  const delays = [];
  for (let i = 0; i < 6; i++) {
    await h.answer(i % 2 ? 409 : 500, {});
    assert.equal(h.list.children.length, 0);
    delays.push(await h.fire());
  }
  assert.deepEqual(delays, [2000, 4000, 8000, 16000, 30000, 30000]);
  assert.equal(h.open()[0].url, `/api/v1/timelines/${A}/ai/progress`, 'a failure forgets the cursor');
  await h.answer(200, {epoch:E, revision:2, turns:[]});
  assert.equal(await h.fire(), 250, 'success resets the backoff');
  // Leaving the view (or hiding the tab) aborts the request in flight.
  const inflight = h.open()[0];
  h.state = {...h.state, active:false}; h.progress.sync();
  assert.equal(inflight.options.signal.aborted, true); assert.equal(h.progress.running, false);
  h.state = {...h.state, active:true}; h.progress.sync(); assert.equal(h.open().length, 1);
  // 403/404 stops until the next entry into the view.
  await h.answer(403, {});
  h.progress.sync(); assert.equal(h.open().length, 0); assert.equal(h.timers.length, 0);
  h.state = {...h.state, active:false}; h.progress.sync();
  h.state = {...h.state, active:true}; h.progress.sync(); assert.equal(h.open().length, 1);
  await h.answer(404, {}); h.progress.sync(); assert.equal(h.open().length, 0);
  h.state = {...h.state, active:false}; h.progress.sync(); h.state = {...h.state, active:true}; h.progress.sync();
  // A new session identity restarts the loop; an aborted identity ends it.
  const controller = new AbortController(), before = h.open()[0];
  h.state = {...h.state, signal:controller.signal}; h.progress.sync();
  assert.equal(before.options.signal.aborted, true); assert.equal(h.open().length, 1);
  controller.abort(); await settle(); assert.equal(h.open().length, 0);
  h.state = {...h.state, signal:new AbortController().signal}; h.progress.sync();
  // 401 uses the lost-session path once and stops.
  await h.answer(401, {});
  assert.equal(h.lost, 1); assert.equal(h.progress.running, false); assert.equal(h.timers.length, 0);
  // A malformed body is an error, not a state.
  h.state = {...h.state, signal:new AbortController().signal}; h.progress.sync();
  await h.answer(200, {epoch:'bad', revision:0, turns:[]});
  assert.equal(h.timers.at(-1).ms, 2000);
  // Only a 32-hex managed timeline is watched.
  h.progress.reset();
  h.state = {...h.state, room:'default'}; h.progress.sync(); assert.equal(h.progress.running, false);
});
