// Forward owns its own snapshot and destination. It never switches timelines,
// edits the source, touches the composer draft, or retries an ambiguous send.
function createMessageForwarding({session, room, rooms, aiSupported, request, lostSession, canOpen, source, report, permission}) {
  const $ = id => document.getElementById('forward-' + id);
  const dialog = $('dialog'), select = $('timeline'), form = $('form'), text = $('text');
  const status = $('status'), detail = $('detail'), send = $('send'), cancel = $('cancel'), check = $('check');
  let visit = null;
  const targets = () => rooms().filter(r => r.id !== room());
  const available = () => targets().length > 0;
  function current(v) { return visit === v && !v.owner.signal.aborted && session() === v.identity && !v.identity.aborted; }
  function sameSource(v) {
    const now = source(v.id);
    return now?.kind === 'text' && now.text === v.text && editVersion(now) === v.version;
  }
  function controls() {
    const v = visit;
    if (!v) return;
    select.disabled = !!v.busy || !!v.unknown;
    cancel.disabled = !!v.busy;
    send.disabled = !!v.busy || !!v.unknown || !v.grant || !targets().some(r => r.id === v.target) || !sameSource(v);
    send.textContent = v.grant?.agent ? 'Forward to Agent' : 'Forward';
    cancel.textContent = v.unknown ? 'Close' : 'Cancel';
    check.hidden = !v.retryDestination && !(v.unknown && v.interaction);
    check.disabled = !!v.busy;
    check.textContent = v.retryDestination ? 'Retry destination check' : 'Check receipt';
    if (!sameSource(v) && !v.busy && !v.unknown) status.textContent = 'The source message changed or was deleted. Close and reopen Forward to review it.';
  }
  function reset(focus = false) {
    const v = visit; visit = null;
    v?.owner.abort(); v?.read?.abort();
    v?.identity.removeEventListener('abort', v.abort);
    if (dialog.open) dialog.close();
    text.textContent = status.textContent = detail.textContent = '';
    select.replaceChildren();
    if (focus && v?.returnFocus?.isConnected) v.returnFocus.focus({preventScroll:true});
  }
  function close() {
    if (!visit || visit.busy) return;
    if (visit.unknown) report('The forward outcome is unknown. Check the destination before forwarding this text again.');
    reset(true);
  }
  async function readJSON(v, path, options = {}) {
    return FerryExport.bounded(options.signal || v.owner.signal, async signal => {
      const response = await request(path, {...options, signal, cache:'no-store'});
      signal.throwIfAborted();
      if (!current(v)) throw new DOMException('Forward cancelled.', 'AbortError');
      if (response.status === 401) { lostSession(); throw new DOMException('Disconnected.', 'AbortError'); }
      if (!response.ok) {
        const error = await responseError(response); signal.throwIfAborted();
        error.status = response.status;
        error.definite = !!error.code && response.status >= 400 && response.status < 500 && response.status !== 408;
        throw error;
      }
      const data = await response.json(); signal.throwIfAborted(); return data;
    });
  }
  async function destination() {
    const v = visit;
    if (!v || v.busy || v.unknown) return;
    v.read?.abort();
    const target = select.value, read = v.read = new AbortController();
    v.target = target; v.grant = null; v.retryDestination = false; status.textContent = '';
    const entry = targets().find(r => r.id === target);
    detail.textContent = 'Checking destination…'; controls();
    if (!entry) { detail.textContent = 'Choose an available timeline.'; return; }
    try {
      let descriptor;
      if (aiSupported() && target !== 'default') descriptor = await readJSON(v, '/api/v1/settings/local-ai', {signal:read.signal});
      if (!current(v) || read.signal.aborted || v.target !== target) return;
      if (descriptor && (typeof descriptor.enabled !== 'boolean' || typeof descriptor.timeline_id !== 'string' ||
          typeof descriptor.can_operate !== 'boolean' || typeof descriptor.online !== 'boolean' ||
          typeof descriptor.revision !== 'string' || !descriptor.revision)) throw new Error('Invalid AI destination status.');
      const agent = descriptor?.timeline_id === target || entry.protected === true;
      if (agent) {
        detail.textContent = 'Forward sends this text to the AI connector, which may send it to a connected service.';
        if (!descriptor?.enabled || descriptor.timeline_id !== target) throw new Error('This Agent timeline is no longer connected.');
        if (!descriptor.can_operate) throw new Error('This device cannot submit Agent turns.');
        if (!descriptor.online) throw new Error('The AI connector is offline.');
        v.grant = {agent:true, revision:descriptor.revision, capability:descriptor};
      } else {
        v.grant = {agent:false};
        detail.textContent = 'Send a new copy to this timeline. Your current draft stays here.';
      }
    } catch (error) {
      if (!current(v) || read.signal.aborted) return;
      v.retryDestination = true; status.textContent = 'Could not prepare forwarding: ' + error.message;
    } finally { if (current(v) && v.read === read) { v.read = null; controls(); } }
  }
  function catalogChanged() {
    for (const button of document.querySelectorAll('.forward-action')) button.hidden = !available();
    if (!visit || visit.busy || visit.unknown) return;
    const selected = visit.target;
    select.replaceChildren(...targets().map(r => new Option(r.name + (r.protected ? ' · AI' : ''), r.id)));
    select.value = selected;
    if (!targets().some(r => r.id === selected)) {
      visit.grant = null;
      detail.textContent = 'The selected timeline is no longer available. Choose another destination.';
    }
    controls();
  }
  function open(message, returnFocus) {
    if (!available() || !canOpen() || !session() || document.querySelector('dialog[open]') || message.kind !== 'text') return;
    reset();
    const identity = session(), owner = new AbortController();
    const v = visit = {id:message.id, text:message.text, version:editVersion(message), identity, owner, returnFocus};
    v.abort = () => { if (visit === v) reset(); };
    identity.addEventListener('abort', v.abort, {once:true});
    text.textContent = v.text;
    select.replaceChildren(...targets().map(r => new Option(r.name + (r.protected ? ' · AI' : ''), r.id)));
    dialog.showModal(); select.focus(); void destination();
  }
  async function forward(checkOnly = false) {
    const v = visit;
    if (!v || !current(v) || v.busy || document.hidden || !dialog.open) return;
    if (checkOnly) {
      if (!v.unknown || !v.interaction) return;
    } else if (v.unknown || !v.grant || !sameSource(v) || !targets().some(r => r.id === v.target)) { controls(); return; }
    const agent = !!v.grant.agent;
    v.busy = true; v.retryDestination = false; status.textContent = checkOnly ? 'Checking receipt…' : 'Forwarding…'; controls();
    try {
      let ack;
      if (agent) {
        if (!checkOnly) {
          v.interaction = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');
          permission(v.grant.capability);
        }
        const base = '/api/v1/timelines/' + v.target + '/interactions';
        ack = await readJSON(v, base + (checkOnly ? '/' + v.interaction : ''), checkOnly ? {} : {
          method:'POST', headers:{'Content-Type':'application/json'},
          body:JSON.stringify({id:v.interaction, revision:v.grant.revision, kind:'prompt', text:v.text}),
        });
        if (ack?.id !== v.interaction || typeof ack.state !== 'string' || !ack.state.trim()) throw new Error('Invalid interaction receipt.');
      } else {
        ack = await readJSON(v, '/api/v1/timelines/' + v.target + '/messages/text', {
          method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({text:v.text}),
        });
        if (typeof ack?.id !== 'string' || ack.kind !== 'text' || ack.text !== v.text) throw new Error('Invalid forwarded message receipt.');
      }
      if (!current(v)) return;
      const name = rooms().find(r => r.id === v.target)?.name || 'the destination';
      report(agent ? 'Forwarded to ' + name + ' · ' + ack.state + '.' : 'Forwarded to ' + name + '.');
      reset(true);
    } catch (error) {
      if (!current(v)) return;
      if (!checkOnly && error.definite) {
        v.unknown = false; v.interaction = null;
        status.textContent = 'Not forwarded: ' + error.message;
        // A fresh descriptor is required after any Agent admission rejection.
        if (agent) { v.grant = null; v.retryDestination = true; }
      } else {
        v.unknown = true;
        status.textContent = 'Outcome unknown: ' + error.message + (agent
          ? ' Check the receipt before starting another forward. Nothing will be resent.'
          : ' Check the destination before forwarding again. Nothing will be resent.');
      }
    } finally { if (current(v)) { v.busy = false; controls(); } }
  }
  select.addEventListener('change', () => void destination());
  form.addEventListener('submit', event => { event.preventDefault(); void forward(); });
  check.addEventListener('click', () => { if (visit?.retryDestination) void destination(); else void forward(true); });
  cancel.addEventListener('click', close);
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(); });
  return {open, available, catalogChanged, reset, get busy() { return !!visit?.busy; }, get unresolved() { return !!visit?.unknown; }};
}
