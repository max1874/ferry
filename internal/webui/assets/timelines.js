// A document owns exactly one timeline. Switching opens a fresh document; no
// mutable "last selected room" for another tab, a queued file or a late callback.
function createTimelines({session, request, lostSession, onReadyChange, onLost, onClear, busy, dirty}) {
  const $ = id => document.getElementById(id);
  const ids = new URLSearchParams(location.search).getAll('timeline');
  const id = !ids.length ? 'default' : ids.length === 1 ? ids[0] : '';
  const hex = /^[a-f0-9]{32}$/;
  const validID = value => value === 'default' || typeof value === 'string' && hex.test(value);
  const validRoom = room => validID(room?.id) && typeof room.name === 'string' && !!room.name.trim();
  const base = '/api/v1/timelines', detailPath = `${base}/${id}`;
  const chooser = $('timeline-chooser'), picker = $('timeline-picker'), select = $('timeline-select');
  const confirm = $('timeline-confirm-dialog'), field = $('timeline-confirmation'), apply = $('timeline-confirm');
  const summary = $('timeline-confirm-summary'), feedback = $('timeline-confirm-status');
  const pickerStatus = $('timeline-picker-status'), problem = $('timeline-problem-status');
  let supported = false, ready = false, name = '', leaving = false, visit = null, writing = false, removing = false, proof = null;

  function label(value) {
    name = value;
    $('timeline-chooser-name').textContent = value || 'Choose timeline';
    chooser.title = value ? `Choose timeline — ${value}` : 'Choose timeline';
    chooser.setAttribute('aria-label', chooser.title);
    $('composer-timeline').textContent = value ? `Timeline: ${value}` : '';
    $('composer-timeline').hidden = !supported || !value;
    for (const header of document.querySelectorAll(':is(#favorites-page, #search-page, #export-page) .devices-head > p')) {
      header.textContent = supported && value ? `Timeline: ${value}` : 'Ferry timeline';
    }
  }
  function close() {
    visit?.abort(); visit = null; proof = null; writing = removing = false;
    field.value = $('timeline-name').value = '';
    field.disabled = apply.disabled = true;
    $('timeline-cancel').disabled = $('timeline-picker-close').disabled = false;
    if (confirm.open) confirm.close();
    if (picker.open) picker.close();
    summary.textContent = feedback.textContent = pickerStatus.textContent = '';
    select.replaceChildren();
  }
  function disconnect() {
    close(); supported = ready = leaving = false; chooser.hidden = true; label('');
    problem.textContent = ''; $('timeline-problem').hidden = true;
  }
  function unavailable(reason) {
    const wasReady = ready;
    ready = false;
    close(); problem.textContent = reason;
    $('timeline-problem-title').textContent = 'Timeline unavailable';
    chooser.disabled = false; $('timeline-default').hidden = id === 'default';
    if (wasReady) onLost();
    onReadyChange();
  }
  function missing() {
    unavailable(`This timeline${name ? ` (${name})` : ''} is no longer available. No other timeline has been opened.`);
  }

  // The only content paths accepted by the named router. Never prefix catalog,
  // session, device, settings or issued ticket URLs (including ticket status).
  const content = /^\/api\/v1\/(?:messages(?:\/(?:text|file|[a-f0-9]{32}(?:\/(?:text|favorite|link-preview))?))?|files\/[a-f0-9]{32}(?:\/link)?|search|export(?:\/(?:zip-link|group-zip-link))?)$/;
  function route(url) {
    if (!/^\/api\/v1\/(?:messages|files|search|export)(?:\/|$)/.test(url.pathname) ||
        /^\/api\/v1\/export\/downloads\/[\w-]{43}$/.test(url.pathname)) return false;
    if (!ready || leaving) throw new Error('This timeline is not available.');
    if (id === 'default') return false; // The legacy content API is permanently pinned to Default.
    if (!supported || !validID(id) || !content.test(url.pathname)) throw new Error('Invalid timeline content path.');
    url.pathname = `${detailPath}/${url.pathname.slice('/api/v1/'.length)}`;
    return true;
  }
  async function json(path, {signal, method = 'GET', body} = {}) {
    const identity = session();
    if (!supported || !identity || !signal || signal.aborted || leaving) throw new DOMException('Timeline request cancelled.', 'AbortError');
    // A dropped reply is not confirmation. Bound both headers and body, then
    // return control to the user; never retry a POST/DELETE in the background.
    return FerryExport.bounded(signal, async pending => {
      const current = () => { identity.throwIfAborted(); pending.throwIfAborted(); };
      const response = await request(path, {method, signal: pending, cache: 'no-store', ...(body ? {
        headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
      } : {})});
      current();
      if (response.status === 401) { lostSession(); current(); }
      if (response.status !== (method === 'POST' && path === base ? 201 : 200)) {
        const error = await responseError(response); current();
        if (error.code === 'timeline_not_found' && path !== base) { missing(); current(); }
        throw error;
      }
      const data = await response.json(); current(); return data;
    });
  }
  async function catalog(signal) {
    const {timelines} = await json(base, {signal});
    if (!Array.isArray(timelines) || timelines[0]?.id !== 'default' || !timelines.every(validRoom) ||
        new Set(timelines.map(room => room.id)).size !== timelines.length) throw new Error('Invalid timeline list.');
    return timelines;
  }
  async function connect(capability) {
    disconnect(); supported = capability;
    chooser.hidden = !supported;
    if (!validID(id)) { unavailable('Invalid timeline address. No timeline was opened.'); return; }
    if (!supported && id !== 'default') { unavailable('This server does not support named timelines.'); return; }
    if (supported) {
      $('timeline-problem-title').textContent = 'Opening timeline';
      problem.textContent = 'Checking the selected timeline…'; chooser.disabled = true; $('timeline-default').hidden = id === 'default';
      onReadyChange();
      const signal = session();
      try {
        const rooms = await catalog(signal); signal.throwIfAborted();
        const selected = rooms.find(room => room.id === id);
        if (!selected) { missing(); return; }
        label(selected.name);
      } catch (error) {
        if (!signal.aborted) unavailable(`Could not open the selected timeline: ${error.message}`);
        return;
      }
    }
    ready = true; chooser.disabled = false; onReadyChange();
  }
  function mayLeave(status) {
    if (busy()) { status.textContent = 'Wait for the current transfer or change to finish, or cancel it first.'; return false; }
    return !dirty() || window.confirm('Leave this timeline and discard unsent text, edits and queued attachments? Nothing will be sent to another timeline.');
  }
  function navigate(target) {
    if (!validID(target) || leaving || !session()) return;
    leaving = true;
    location.assign(target === 'default' ? '/' : `/?timeline=${target}`);
  }
  window.addEventListener('beforeunload', event => {
    if (supported && !leaving && (dirty() || busy())) { event.preventDefault(); event.returnValue = ''; }
  });
  $('timeline-retry').onclick = () => {
    if (!session() || !mayLeave(problem)) return;
    leaving = true; location.reload();
  };
  $('timeline-default').onclick = () => { if (mayLeave(problem)) navigate('default'); };

  function pickerControls() {
    const canChoose = !!select.value && !writing;
    select.disabled = !select.options.length || writing;
    $('timeline-open').disabled = !canChoose;
    $('timeline-remove').hidden = !ready || id === 'default' || select.value !== id;
    $('timeline-remove').disabled = !canChoose;
    $('timeline-name').disabled = !select.options.length || writing;
    $('timeline-add').disabled = $('timeline-name').disabled || !$('timeline-name').value.trim();
    $('timeline-picker-close').disabled = writing;
  }
  chooser.onclick = async () => {
    if (!session() || !supported || leaving || visit) return;
    const signal = (visit = new AbortController()).signal;
    pickerControls(); pickerStatus.textContent = 'Reading shared timelines…'; picker.showModal();
    try {
      const rooms = await catalog(signal); signal.throwIfAborted();
      if (ready && !rooms.some(room => room.id === id)) { missing(); return; }
      select.replaceChildren(...rooms.map(room => new Option(room.name, room.id)));
      select.value = ready ? id : ''; // Never pre-select Default as a replacement for a missing room.
      pickerStatus.textContent = ''; pickerControls(); select.focus();
    } catch (error) { if (!signal.aborted) pickerStatus.textContent = `Could not list timelines: ${error.message}`; }
  };
  select.onchange = pickerControls;
  $('timeline-name').oninput = pickerControls;
  $('timeline-open').onclick = () => {
    if (!visit || writing || !validID(select.value)) return;
    if (select.value === id && ready) { close(); return; }
    if (mayLeave(pickerStatus)) navigate(select.value);
  };
  $('timeline-create').onsubmit = async event => {
    event.preventDefault();
    const newName = $('timeline-name').value.trim();
    if (!visit || writing || !picker.open || !select.options.length || !newName || !mayLeave(pickerStatus)) return;
    const signal = visit.signal;
    writing = true; pickerControls(); pickerStatus.textContent = 'Adding timeline…';
    try {
      const room = await json(base, {method: 'POST', body: {name: newName}, signal}); signal.throwIfAborted();
      if (!validRoom(room) || room.id === 'default' || [...select.options].some(o => o.value === room.id)) throw new Error('Invalid new timeline response.');
      navigate(room.id);
    } catch (error) { if (!signal.aborted) pickerStatus.textContent = `Could not confirm the new timeline: ${error.message}`; }
    finally { if (!signal.aborted) { writing = false; pickerControls(); } }
  };
  $('timeline-picker-close').onclick = () => { if (!writing) close(); };

  function updateConfirm() { apply.disabled = !proof || writing || field.value !== 'Deletar tudo'; }
  field.oninput = updateConfirm;
  async function review(remove) {
    if (!ready || !supported || !session() || leaving || writing || confirm.open || (remove && (id === 'default' || select.value !== id))) return;
    close();
    const signal = (visit = new AbortController()).signal;
    const title = remove ? 'Permanently remove timeline' : 'Clear history';
    $('timeline-confirm-title').textContent = title; apply.textContent = title;
    summary.textContent = `Checking “${name}”…`;
    confirm.showModal(); $('timeline-cancel').focus();
    try {
      const detail = await json(detailPath, {signal}); signal.throwIfAborted();
      if (!validRoom(detail) || detail.id !== id || typeof detail.revision !== 'string' || !hex.test(detail.revision) || !Number.isSafeInteger(detail.message_count) || detail.message_count < 0) {
        throw new Error('Invalid timeline detail.');
      }
      const count = detail.message_count;
      summary.textContent = `“${detail.name}” — ${count} ${count === 1 ? 'message' : 'messages'}. ` + (remove ?
        'This permanently removes the timeline itself and recalls its entire history from joined devices.' :
        'This recalls its entire history, including attachments and favorites, from joined devices. The timeline itself stays.');
      if (busy() || remove && dirty()) {
        feedback.textContent = busy() ? 'Wait for the current change or transfer to finish, then reopen this dialog.' :
          'Send or discard your draft, edits and queued files before permanently removing this timeline.';
        return;
      }
      proof = {revision: detail.revision, remove}; field.disabled = false; updateConfirm();
    } catch (error) { if (!signal.aborted) feedback.textContent = `Could not review this timeline: ${error.message}`; }
  }
  $('clear-history').onclick = () => review(false);
  $('timeline-remove').onclick = () => review(true);
  confirm.addEventListener('keydown', event => { if (event.key === 'Enter' && event.target !== $('timeline-cancel')) event.preventDefault(); });
  apply.onclick = async () => {
    if (!ready || !supported || !session() || !confirm.open || !proof || !visit || field.value !== 'Deletar tudo' || writing || busy() || document.hidden) return;
    const {remove, revision} = proof, confirmation = field.value, signal = visit.signal;
    if (remove && (id === 'default' || dirty())) return;
    proof = null; writing = true; removing = remove;
    field.value = ''; field.disabled = apply.disabled = $('timeline-cancel').disabled = true;
    feedback.textContent = remove ? 'Removing timeline…' : 'Clearing history…';
    try {
      const ack = await json(detailPath + (remove ? '' : '/clear'), {signal, method: remove ? 'DELETE' : 'POST', body: {confirmation, revision}});
      signal.throwIfAborted();
      if (ack?.id !== id || !Number.isSafeInteger(ack.cleared) || ack.cleared < 0) throw new Error('Invalid confirmation from server.');
      close();
      if (remove) navigate('default'); else onClear(ack.cleared);
    } catch (error) {
      if (!signal.aborted) feedback.textContent = `Not confirmed: ${error.message} Close and review the latest timeline before trying again.`;
    } finally { if (!signal.aborted) { writing = removing = false; $('timeline-cancel').disabled = false; } }
  };
  $('timeline-cancel').onclick = () => { if (!writing) close(); };
  for (const dialog of [picker, confirm]) dialog.addEventListener('cancel', event => { event.preventDefault(); if (!writing) close(); });
  document.addEventListener('visibilitychange', () => { if (document.hidden && !writing && visit) close(); });
  return {connect, disconnect, route,
    // A poll may observe our own DELETE before its cleanup ACK arrives. The
    // modal is inert to other writes; let that explicit operation report its result.
    contentMissing() { if (!removing) missing(); },
    get ready() { return ready && !leaving; }, get managed() { return supported && ready; }};
}
