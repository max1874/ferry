// Read-side only. Admission/reconciliation owns the draft and is the only
// source of IDs; never discover jobs from timeline messages or another tab.
function createTurnActivity({context, request, lostSession, pending}) {
  const $ = id => document.getElementById('turn-' + id);
  const bar = $('activity'), picker = $('picker'), status = $('status'), check = $('check');
  const labels = new Map(Object.entries({queued:'Queued', claimed:'Working', completed:'Completed', failed:'Failed',
    cancelled:'Cancelled', unknown:'Outcome unknown · do not resend'}));
  const recent = []; // Newest admission first. No drafts, files, callback data or bearer.
  let selected = null, watch = null, listed = null, ordinal = 0;
  const sameScope = (entry, c) => entry.room === c.room && entry.signal === c.signal && !entry.signal.aborted;
  const visible = c => selected && sameScope(selected, c) && c.active && !c.ordinary && !document.hidden && !pending() &&
    c.cap?.can_operate === true && c.cap.timeline_id === c.room && !document.querySelector('dialog[open]');
  function current(w, c) {
    return w && watch === w && w.entry === selected && visible(c) && c.visit === w.visit && c.cap.revision === w.revision;
  }
  function stop() {
    if (watch) { clearTimeout(watch.timer); watch.controller.abort(); watch = null; }
  }
  function reset() {
    stop(); selected?.signal.removeEventListener('abort', reset);
    selected = listed = null; recent.length = ordinal = 0;
    bar.hidden = true; picker.replaceChildren(); status.textContent = ''; status.title = '';
  }
  function remember({room, signal, id}, state) {
    const c = context();
    if (!/^[a-f0-9]{32}$/.test(room) || !/^[a-f0-9]{32}$/.test(id) || !sameScope({room, signal}, c)) return;
    if (selected && !sameScope(selected, c)) reset();
    if (!selected) signal.addEventListener('abort', reset, {once:true});
    const entry = {id, room, signal, number:++ordinal, state:labels.has(state) ? state : null, remaining:12, unavailable:!labels.has(state)};
    recent.unshift(entry); if (recent.length > 4) recent.pop();
    selected = entry; // Store only; sync renders after the exchange releases custody.
  }
  function sync(c = context()) {
    if (selected && (!sameScope(selected, c) || c.ordinary || c.cap?.can_operate === false)) return reset();
    if (!visible(c)) { stop(); bar.hidden = true; return; }
    if (!current(watch, c)) {
      stop(); watch = {entry:selected, visit:c.visit, revision:c.cap.revision, controller:new AbortController(), timer:null, busy:false};
    }
    const w = watch, e = selected, running = e.state === 'queued' || e.state === 'claimed';
    const text = (recent.length === 1 ? 'Last admitted: ' : '') + (e.unavailable ? 'Status unknown · receipt unavailable' :
      labels.get(e.state) + (running && !e.remaining && !w.busy ? ' · auto-check paused' : ''));
    if (status.textContent !== text) status.textContent = text;
    if (listed !== recent[0]) {
      listed = recent[0];
      picker.replaceChildren(...recent.map(r => new Option(`Turn ${r.number}${r === listed ? ' (latest)' : ''}`, String(r.number))));
    }
    if (picker.value !== String(e.number)) picker.value = String(e.number);
    picker.hidden = recent.length === 1;
    status.title = `Receipt: ${e.id}`; bar.hidden = false;
    // Keep keyboard focus on Check while a read is in flight. read() guards double activation.
    check.setAttribute('aria-disabled', String(w.busy));
    check.title = $('check-label').textContent = w.manual ? 'Checking…' : e === recent[0] ? 'Check last receipt' : 'Check this receipt';
    if (running && !e.unavailable && e.remaining && !w.busy && w.timer === null) {
      w.timer = setTimeout(() => { w.timer = null; void read(w, false); }, 3000);
    }
  }
  async function read(w, manual) {
    if (!current(w, context())) { if (w && w === watch) sync(); return; }
    if (w.busy) return;
    clearTimeout(w.timer); w.timer = null; w.busy = true; w.manual = manual;
    const e = w.entry;
    if (!manual) --e.remaining;
    sync();
    try {
      await FerryExport.bounded(w.controller.signal, async signal => {
        const r = await request(`/api/v1/timelines/${e.room}/interactions/${e.id}`, {method:'GET', cache:'no-store', signal});
        signal.throwIfAborted(); if (!current(w, context())) return;
        if (r.status === 401) { lostSession(); return; }
        if (r.status !== 200) throw new Error();
        const ack = await r.json(); signal.throwIfAborted(); if (!current(w, context())) return;
        if (ack?.id !== e.id || !labels.has(ack.state)) throw new Error();
        e.state = ack.state; e.unavailable = false;
      });
    } catch {
      // A transport/validation failure says nothing about the outcome. Keep
      // the ID for an explicit check; don't poll again on this error.
      if (current(w, context())) e.unavailable = true;
    } finally {
      if (watch === w) { w.busy = w.manual = false; sync(); }
    }
  }
  check.onclick = () => read(watch, true);
  picker.onchange = () => {
    if (!current(watch, context())) return;
    const entry = recent.find(e => String(e.number) === picker.value);
    if (entry) selected = entry;
    sync();
  };
  // Opening a modal moves focus off the composer; check again on return.
  document.addEventListener('focusin', () => { if (selected) sync(); });
  document.addEventListener('toggle', e => { if (selected && e.target.tagName === 'DIALOG') sync(); }, true);
  return {remember, sync, reset};
}
