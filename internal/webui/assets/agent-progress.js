// Live connector progress in the managed Agent timeline. A display of the
// connector's latest snapshot, never a message, receipt or source of authority.
// Server strings are assigned with textContent or the shared Agent text renderer.
const AGENT_PROGRESS_PENDING_MS = 60000, AGENT_PROGRESS_KEEP = 32;
const agentBlockParts = new WeakMap();

// Keyed by position: connectors append blocks and update earlier ones in place,
// so DOM nodes (and their open/closed state) survive each snapshot.
function renderAgentBlocks(host, blocks, working, paintText) {
  const make = (tag, className, text) => {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  };
  const parts = agentBlockParts;
  function create(type) {
    let node, part;
    if (type === 'text') {
      node = make('div', 'agent-block agent-text');
      node.append(make('ferry-agent-text', 'message-text'));
      part = {};
    } else {
      node = make('details', `agent-block agent-${type}`);
      const summary = make('summary');
      node.append(summary);
      part = {summary};
      if (type === 'thinking') {
        summary.textContent = 'Thinking';
        part.text = make('div', 'agent-thinking-text');
        node.append(part.text);
      } else {
        part.status = make('span', 'agent-tool-status');
        part.name = make('span', 'agent-tool-name');
        part.line = make('code', 'agent-tool-line');
        summary.append(part.status, part.name, part.line);
        const details = make('div', 'agent-tool-details');
        part.input = make('pre', 'agent-tool-input');
        part.outputLabel = make('div', 'agent-tool-label', 'Output');
        part.output = make('pre', 'agent-tool-output');
        details.append(make('div', 'agent-tool-label', 'Input'), part.input, part.outputLabel, part.output);
        node.append(details);
      }
      // A toggle the page did not request is the user's choice; keep it.
      node.addEventListener('toggle', () => { if (node.open !== part.set) part.set = part.manual = node.open; });
    }
    node.dataset.kind = type;
    parts.set(node, part);
    return node;
  }
  function setText(target, value) { if (target.textContent !== value) target.textContent = value; }
  function update(node, block, live) {
    const part = parts.get(node);
    if (block.type === 'text') {
      if (part.text !== block.text) { part.text = block.text; paintText(node, block.text); }
      return;
    }
    if (block.type === 'thinking') {
      setText(part.text, block.text);
      // Open while it is the live end of a working turn, unless the user chose.
      const open = part.manual ?? live;
      part.set = open;
      if (node.open !== open) node.open = open;
      return;
    }
    const label = {running:'Running', done:'Done', error:'Failed'}[block.status];
    if (node.dataset.status !== block.status) {
      node.dataset.status = block.status;
      part.status.textContent = block.status === 'done' ? '✓' : block.status === 'error' ? '✗' : '';
      part.status.setAttribute('role', 'img');
      part.status.setAttribute('aria-label', label);
      part.status.title = label;
    }
    setText(part.name, block.name);
    setText(part.line, block.input.replace(/\s+/g, ' ').trim().slice(0, 240));
    part.line.hidden = !block.input.trim();
    setText(part.input, block.input);
    const output = block.output ?? '';
    part.outputLabel.hidden = part.output.hidden = block.output === undefined;
    // Keep following a scrolled-to-end output; never move one the user scrolled up.
    const atEnd = part.output.scrollHeight - part.output.clientHeight - part.output.scrollTop <= 4;
    if (part.output.textContent !== output) {
      part.output.textContent = output;
      if (atEnd) part.output.scrollTop = part.output.scrollHeight;
    }
    part.set ??= false;
  }
  blocks.forEach((block, i) => {
    let node = host.children[i];
    if (node?.dataset.kind !== block.type) {
      const fresh = create(block.type);
      if (node) node.replaceWith(fresh); else host.append(fresh);
      node = fresh;
    }
    update(node, block, working && i === blocks.length - 1);
  });
  while (host.children.length > blocks.length) host.children[host.children.length - 1].remove();
}

// The reply already shows the final text; keep the work that led to it.
function agentActivity(blocks) {
  const kept = blocks.at(-1)?.type === 'text' ? blocks.slice(0, -1) : blocks.slice();
  const tools = kept.filter(b => b.type === 'tool').length;
  const detail = tools ? `${tools} ${tools === 1 ? 'tool' : 'tools'}` : kept.some(b => b.type === 'thinking') ? 'Thinking' : 'Notes';
  return kept.length ? {blocks:kept, label:`Activity · ${detail}`} : null;
}

function validAgentProgress(view) {
  const hex = v => typeof v === 'string' && /^[a-f0-9]{32}$/.test(v);
  const text = v => typeof v === 'string';
  const block = b => b && (b.type === 'thinking' || b.type === 'text' ? text(b.text) :
    b.type === 'tool' && text(b.name) && b.name && text(b.input) && (b.output === undefined || text(b.output)) && ['running', 'done', 'error'].includes(b.status));
  if (!view || !hex(view.epoch) || !Number.isSafeInteger(view.revision) || view.revision < 0 || !Array.isArray(view.turns) || view.turns.length > 64 ||
      !view.turns.every(t => t && hex(t.source) && Number.isSafeInteger(t.sequence) && Array.isArray(t.blocks) && t.blocks.length <= 64 && t.blocks.every(block) &&
        (t.state === 'working' ? t.message_id === undefined : t.state === 'completed' && hex(t.message_id)))) {
    throw new Error('Invalid progress response.');
  }
  return view;
}

function createAgentProgress({context, request, lostSession, list, paintText, atBottom, toBottom, changed, replyArrived, row}) {
  const bubbles = new Map(); // source message ID -> live bubble
  const activity = new Map(); // reply message ID -> disclosure, tab-local
  let loop = null, halted = false;
  const sleep = (ms, signal) => new Promise(resolve => {
    if (signal.aborted) return resolve();
    const timer = setTimeout(done, ms);
    function done() { clearTimeout(timer); signal.removeEventListener('abort', done); resolve(); }
    signal.addEventListener('abort', done, {once:true});
  });
  function bubble(source) {
    const node = document.createElement('div'), head = document.createElement('div'), body = document.createElement('div');
    const agent = document.createElement('span'), state = document.createElement('span'), spinner = document.createElement('span');
    node.className = 'message agent-live'; node.dataset.source = source;
    node.setAttribute('role', 'group'); node.setAttribute('aria-label', 'Agent working');
    // The conversation is a polite live region; don't announce every snapshot.
    node.setAttribute('aria-live', 'off'); node.setAttribute('aria-busy', 'true');
    head.className = 'message-head'; agent.textContent = 'Agent';
    state.className = 'agent-live-state'; spinner.className = 'agent-spinner'; spinner.setAttribute('aria-hidden', 'true');
    state.append(spinner, 'Working…'); head.append(agent, state);
    body.className = 'message-body agent-live-body';
    node.append(head, body);
    return {node, body, sequence: -1};
  }
  function clearBubbles() {
    for (const b of bubbles.values()) b.node.remove();
    bubbles.clear(); list.hidden = true;
  }
  function attach(entry, target) {
    if (!target?.article || !target.body || target.message?.agent !== true) return false;
    if (entry.node.parentElement !== target.article) target.body.after(entry.node);
    entry.attached = true;
    return true;
  }
  function settle(now = Date.now()) {
    for (const [id, entry] of activity) {
      if (!entry.attached && !attach(entry, row(id)) && now > entry.expires) activity.delete(id);
    }
    while (activity.size > AGENT_PROGRESS_KEEP) {
      const [oldest, entry] = activity.entries().next().value;
      entry.node.remove(); activity.delete(oldest);
    }
  }
  function remember(turn) {
    const summary = agentActivity(turn.blocks);
    if (!summary || activity.has(turn.message_id)) return;
    const node = document.createElement('details'), label = document.createElement('summary'), blocks = document.createElement('div');
    node.className = 'agent-activity'; label.textContent = summary.label; blocks.className = 'agent-activity-blocks';
    node.append(label, blocks);
    renderAgentBlocks(blocks, summary.blocks, false, paintText);
    activity.set(turn.message_id, {node, attached:false, expires:Date.now() + AGENT_PROGRESS_PENDING_MS});
  }
  function apply(view) {
    const follow = atBottom();
    const working = view.turns.filter(t => t.state === 'working');
    let grew = false;
    for (const [source, b] of bubbles) if (!working.some(t => t.source === source)) { b.node.remove(); bubbles.delete(source); }
    for (const turn of working) {
      let b = bubbles.get(turn.source);
      if (!b) { b = bubble(turn.source); bubbles.set(turn.source, b); }
      if (list.children[list.children.length - 1] !== b.node) list.append(b.node); // Server order.
      if (b.sequence !== turn.sequence) {
        b.sequence = turn.sequence; grew = true;
        renderAgentBlocks(b.body, turn.blocks, true, paintText);
        b.body.hidden = !turn.blocks.length;
      }
    }
    list.hidden = !bubbles.size;
    let arrived = false;
    for (const turn of view.turns) {
      if (turn.state !== 'completed' || activity.has(turn.message_id)) continue;
      remember(turn); arrived = arrived || !row(turn.message_id);
    }
    settle();
    // Keep a reader at the end pinned there as the bubble grows; never move anyone else.
    if (follow && grew) toBottom();
    changed();
    if (arrived) replyArrived(); // Fetch the reply now rather than on the next poll tick.
  }
  function stop() {
    if (!loop) return;
    loop.controller.abort(); loop = null; clearBubbles();
  }
  async function run(l) {
    const current = () => loop === l && !l.controller.signal.aborted;
    let cursor = '', delay = 0;
    while (current()) {
      const started = Date.now();
      try {
        const response = await request(`/api/v1/timelines/${l.room}/ai/progress${cursor}`, {cache:'no-store', signal:l.controller.signal});
        if (!current()) return;
        if (response.status === 401) { stop(); lostSession(); return; }
        if (response.status === 403 || response.status === 404) { halted = true; stop(); return; }
        if (response.status !== 200) throw new Error(`HTTP ${response.status}`);
        const view = validAgentProgress(await response.json());
        if (!current()) return;
        cursor = `?epoch=${view.epoch}&after=${view.revision}`;
        apply(view); delay = 0;
        // At most about four reads per second, even when every answer is immediate.
        await sleep(Math.max(0, 250 - (Date.now() - started)), l.controller.signal);
      } catch {
        if (!current()) return;
        // Never leave a stale "Working…" on screen while the state is unknown.
        clearBubbles(); cursor = '';
        delay = Math.min(delay ? delay * 2 : 2000, 30000);
        await sleep(delay, l.controller.signal);
      }
    }
  }
  function sync() {
    const c = context();
    const wanted = !!c.active && /^[a-f0-9]{32}$/.test(c.room || '') && !!c.signal && !c.signal.aborted;
    if (loop && (!wanted || loop.room !== c.room || loop.identity !== c.signal)) stop();
    if (!wanted) { halted = false; return; } // Leaving the view ends a 403/404 halt.
    if (loop || halted) return;
    const l = loop = {room:c.room, identity:c.signal, controller:new AbortController()};
    c.signal.addEventListener('abort', () => l.controller.abort(), {once:true});
    void run(l);
  }
  return {
    sync, apply,
    decorate(target) {
      const entry = activity.get(target?.message?.id);
      if (entry) attach(entry, target);
    },
    reset() {
      stop(); halted = false;
      for (const entry of activity.values()) entry.node.remove();
      activity.clear(); clearBubbles();
    },
    get running() { return !!loop; },
  };
}
