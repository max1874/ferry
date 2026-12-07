// Forward owns its ordered snapshots and one destination. Confirmed messages
// are never replayed, and an ambiguous write permits only a receipt check.
function createMessageForwarding({session, room, rooms, aiSupported, copySupported = () => false, request, lostSession, canOpen, source, report, permission, changed = () => {}}) {
  const $ = id => document.getElementById('forward-' + id);
  const dialog = $('dialog'), select = $('timeline'), form = $('form');
  const status = $('status'), detail = $('detail'), send = $('send'), cancel = $('cancel'), check = $('check');
  let visit = null;
  const hasFiles = items => items.some(item => item.kind === 'file');
  const validFile = file => file && typeof file.name === 'string' && typeof file.media_type === 'string' &&
    Number.isSafeInteger(file.size) && file.size >= 0 && typeof file.download_url === 'string' && !!file.download_url;
  const validMessage = item => item && (item.kind === 'text' && typeof item.text === 'string' || item.kind === 'file' && validFile(item.file));
  const sameFile = (left, right) => validFile(left) && validFile(right) &&
    left.name === right.name && left.media_type === right.media_type && left.size === right.size;
  const targets = (items = visit?.items || []) => rooms().filter(r => r.id !== room() && (!hasFiles(items) || !r.protected));
  const available = messages => {
    const items = messages === undefined ? [] : Array.isArray(messages) ? messages : [messages];
    return (messages === undefined || items.length > 0 && items.every(validMessage) && (!hasFiles(items) || copySupported())) && targets(items).length > 0;
  };
  function current(v) {
    return visit === v && !v.owner.signal.aborted && session() === v.identity && !v.identity.aborted && (!v.isCurrent || v.isCurrent());
  }
  function sameSource(item) {
    const now = source(item.id);
    if (now?.kind !== item.kind) return false;
    return item.kind === 'text' ? now.text === item.text && editVersion(now) === item.version
      : sameFile(now.file, item.file) && now.file.download_url === item.file.download_url;
  }
  const sameRemaining = v => v.items.slice(v.next).every(sameSource);
  const progress = v => v.items.length > 1 ? 'Forwarded ' + v.next + ' of ' + v.items.length + ' messages. ' : '';
  function controls() {
    const v = visit;
    if (!v) return;
    select.disabled = !!v.busy || !!v.unknown || v.next > 0;
    cancel.disabled = !!v.busy && !!v.stopping;
    send.disabled = !!v.busy || !!v.unknown || !v.grant || v.next >= v.items.length ||
      !targets().some(r => r.id === v.target) || !sameRemaining(v);
    send.textContent = (v.next ? 'Forward remaining' : 'Forward') + (v.grant?.agent ? ' to Agent' : '');
    cancel.textContent = v.busy ? v.stopping ? 'Stopping…' : 'Stop' : v.unknown || v.next ? 'Close' : 'Cancel';
    check.hidden = !v.retryDestination && !(v.unknown && v.interaction);
    check.disabled = !!v.busy;
    check.textContent = v.retryDestination ? 'Retry destination check' : 'Check receipt';
    if (!sameRemaining(v) && !v.busy && !v.unknown) status.textContent = progress(v) + 'A source message changed or was deleted. Close and reopen Forward to review the remaining messages.';
    changed();
  }
  function reset(focus = false) {
    const v = visit; visit = null;
    v?.owner.abort(); v?.read?.abort();
    v?.identity.removeEventListener('abort', v.abort);
    if (dialog.open) dialog.close();
    status.textContent = detail.textContent = '';
    select.replaceChildren();
    if (focus && v?.returnFocus?.isConnected) v.returnFocus.focus({preventScroll:true});
    changed();
  }
  function close() {
    const v = visit;
    if (!v) return;
    if (v.busy) {
      v.stopping = true;
      status.textContent = progress(v) + 'Stopping after the current request.';
      controls(); return;
    }
    if (v.unknown) report(progress(v) + 'The forward outcome for message ' + (v.next + 1) + ' is unknown. Check the destination before forwarding it again. Remaining messages were not sent.');
    else if (v.next) report(progress(v) + (v.items.length - v.next) + ' not sent.');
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
    // Once anything has been confirmed, the remainder belongs to that destination.
    if (v.next && target !== v.target) return;
    v.target = target; v.grant = null; v.retryDestination = false; status.textContent = progress(v);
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
        if (hasFiles(v.items)) throw new Error('Agent forwarding accepts text only. Choose another timeline for files.');
        detail.textContent = 'Forward sends ' + (v.items.length > 1 ? 'each message as a separate turn' : 'this text') + ' to the AI connector, which may send it to a connected service.';
        if (!descriptor?.enabled || descriptor.timeline_id !== target) throw new Error('This Agent timeline is no longer connected.');
        if (!descriptor.can_operate) throw new Error('This device cannot submit Agent turns.');
        if (!descriptor.online) throw new Error('The AI connector is offline.');
        v.grant = {agent:true, revision:descriptor.revision, capability:descriptor};
      } else {
        v.grant = {agent:false};
        detail.textContent = '';
      }
    } catch (error) {
      if (!current(v) || read.signal.aborted) return;
      v.retryDestination = true; status.textContent = progress(v) + 'Could not prepare forwarding: ' + error.message;
    } finally { if (current(v) && v.read === read) { v.read = null; controls(); } }
  }
  function catalogChanged() {
    for (const button of document.querySelectorAll('.forward-action')) {
      const message = source(button.dataset.forwardId);
      button.hidden = !message || !available(message);
    }
    changed();
    if (!visit || visit.busy || visit.unknown) return;
    const selected = visit.target;
    select.replaceChildren(...targets().map(r => new Option(r.name + (r.protected ? ' · AI' : ''), r.id)));
    select.value = selected;
    if (!targets().some(r => r.id === selected)) {
      visit.grant = null;
      detail.textContent = visit.next
        ? 'The destination is no longer available. Close Forward and review the unsent selection.'
        : 'The selected timeline is no longer available. Choose another destination.';
    }
    controls();
  }
  function open(messages, returnFocus, options = {}) {
    const items = (Array.isArray(messages) ? messages : [messages]);
    if (!available(items) || !canOpen(!!options.selected) || !session() || document.querySelector('dialog[open]') ||
        !items.length || items.some(item => !validMessage(item)) ||
        new Set(items.map(item => item.id)).size !== items.length) return;
    reset();
    const identity = session(), owner = new AbortController();
    const v = visit = {items:items.map(message => ({id:message.id, kind:message.kind, text:message.text,
        file:message.file && {...message.file}, version:message.kind === 'text' ? editVersion(message) : 0})),
      sourceTimeline:room(), serverForward:copySupported(),
      next:0, identity, owner, returnFocus, isCurrent:options.isCurrent, confirmed:options.confirmed};
    v.abort = () => { if (visit === v) reset(); };
    identity.addEventListener('abort', v.abort, {once:true});
    $('title').textContent = items.length > 1 ? 'Forward ' + items.length + ' messages' : 'Forward message';
    select.replaceChildren(...targets().map(r => new Option(r.name + (r.protected ? ' · AI' : ''), r.id)));
    dialog.showModal(); select.focus(); void destination();
  }
  async function exchange(v, checkOnly) {
    const item = v.items[v.next];
    let ack;
    if (v.grant.agent) {
      if (!checkOnly) {
        v.interaction = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');
        permission(v.grant.capability);
      }
      const base = '/api/v1/timelines/' + v.target + '/interactions';
      ack = await readJSON(v, base + (checkOnly ? '/' + v.interaction : ''), checkOnly ? {} : {
        method:'POST', headers:{'Content-Type':'application/json'},
        body:JSON.stringify({id:v.interaction, revision:v.grant.revision, kind:'prompt', text:item.text}),
      });
      if (ack?.id !== v.interaction || typeof ack.state !== 'string' || !ack.state.trim()) throw new Error('Invalid interaction receipt.');
    } else {
      ack = await readJSON(v, '/api/v1/timelines/' + v.target + '/messages/' + (v.serverForward ? 'forward' : 'text'), {
        method:'POST', headers:{'Content-Type':'application/json'},
        body:JSON.stringify(v.serverForward
          ? {source_timeline_id:v.sourceTimeline, source_message_id:item.id, source_edit_sequence:item.version}
          : {text:item.text}),
      });
      if (typeof ack?.id !== 'string' || !ack.id || ack.id === item.id || ack.kind !== item.kind ||
          (item.kind === 'text' ? ack.text !== item.text
            : !sameFile(ack.file, item.file) || ack.file.download_url === item.file.download_url)) throw new Error('Invalid forwarded message receipt.');
    }
    if (!current(v)) return;
    v.next++; v.unknown = false; v.interaction = null; v.lastState = ack.state;
    v.confirmed?.(item.id);
  }
  async function forward(checkOnly = false) {
    const v = visit;
    if (!v || !current(v) || v.busy || document.hidden || !dialog.open) return;
    if (checkOnly) {
      if (!v.unknown || !v.interaction) return;
    } else if (v.unknown || !v.grant || !sameRemaining(v) || !targets().some(r => r.id === v.target)) { controls(); return; }
    v.busy = true; v.stopping = false; v.retryDestination = false;
    status.textContent = checkOnly ? 'Checking receipt…' : progress(v) + 'Forwarding…'; controls();
    try {
      while (v.next < v.items.length) {
        if (!checkOnly && (v.stopping || document.hidden)) {
          status.textContent = progress(v) + 'Stopped. ' + (v.items.length - v.next) + ' not sent. Choose Forward remaining to continue.';
          break;
        }
        if (!checkOnly && (!sameRemaining(v) || !targets().some(r => r.id === v.target))) {
          status.textContent = progress(v) + 'The source or destination changed. No further messages were sent.';
          break;
        }
        status.textContent = checkOnly ? 'Checking receipt…' : progress(v) + 'Forwarding message ' + (v.next + 1) + '…';
        await exchange(v, checkOnly);
        if (!current(v)) return;
        if (v.next === v.items.length) {
          const name = rooms().find(r => r.id === v.target)?.name || 'the destination';
          report(v.items.length > 1 ? 'Forwarded ' + v.next + ' messages to ' + name + '.' :
            'Forwarded to ' + name + (v.grant.agent ? ' · ' + v.lastState : '') + '.');
          reset(true); return;
        }
        // Checking a receipt authorizes only a GET, never the next send.
        if (checkOnly) { status.textContent = progress(v) + 'Receipt confirmed. Choose Forward remaining to send the rest.'; break; }
      }
    } catch (error) {
      if (!current(v)) return;
      if (!checkOnly && error.definite) {
        v.unknown = false; v.interaction = null;
        status.textContent = progress(v) + 'Not forwarded: ' + error.message + ' Remaining messages were not sent.';
        if (v.grant.agent) { v.grant = null; v.retryDestination = true; }
      } else {
        v.unknown = true;
        status.textContent = progress(v) + 'Outcome unknown for message ' + (v.next + 1) + ': ' + error.message + (v.grant.agent
          ? ' Check the receipt before starting another forward. Nothing will be resent.'
          : ' Check the destination before forwarding again. Nothing will be resent.') + ' Remaining messages were not sent.';
      }
    } finally { if (current(v)) { v.busy = false; controls(); } }
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden && visit?.busy) { visit.stopping = true; controls(); }
  });
  select.addEventListener('change', () => void destination());
  form.addEventListener('submit', event => { event.preventDefault(); void forward(); });
  check.addEventListener('click', () => { if (visit?.retryDestination) void destination(); else void forward(true); });
  cancel.addEventListener('click', close);
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(); });
  return {open, available, catalogChanged, reset, get busy() { return !!visit?.busy; },
    get opened() { return !!visit; }, get unresolved() { return !!visit?.unknown; }};
}
