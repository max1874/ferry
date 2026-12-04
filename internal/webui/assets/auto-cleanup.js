// Timeline auto-cleanup: the More options item, the chat bar indicator and one
// dialog. Every PUT is bound to the value read when the dialog opened; a
// failure is reported and never retried.
const CLEANUP_CHANGED = 'Auto-cleanup was changed on another device. Review the current setting.';

function cleanupWarning(name, {seconds, affected}) {
  const older = affected === 0 ? 'No messages are older yet.' : affected === 1 ?
    '1 message is already older and will be deleted within a few seconds.' :
    `${affected} messages are already older and will be deleted within a few seconds.`;
  return `Messages in “${name}” older than ${FerryDurations.label(seconds)} will be deleted from all devices, ` +
    `including favorites and tagged messages. ${older}`;
}

// timeline() is the open timeline ({id, name, retention}) or null; noted() reports a value the server just returned.
function createAutoCleanup({session, request, lostSession, timeline, noted, fallbackFocus}) {
  const $ = id => document.getElementById(id);
  const dialog = $('auto-cleanup-dialog'), info = $('auto-cleanup-info'), status = $('auto-cleanup-status');
  const save = $('auto-cleanup-save'), apply = $('auto-cleanup-confirm'), cancel = $('auto-cleanup-cancel');
  const item = $('auto-cleanup'), indicator = $('chat-auto-cleanup');
  const choices = createDurationChoices($('auto-cleanup-choices'), {offLabel: 'Off', name: 'auto-cleanup', labelledBy: 'auto-cleanup-title', changed: render});
  const stored = (value, off = true) => Number.isSafeInteger(value) && (FerryDurations.valid(value) || off && value === 0);
  // The dialog's one visit: expected is null until read; review is the destructive step.
  let visit = null;

  function render() {
    const v = visit;
    if (!v) return;
    info.textContent = v.review ? cleanupWarning(v.name, v.review) :
      `Automatically delete messages in “${v.name}” after they reach this age. Applies to all devices.`;
    choices.element.hidden = !!v.review || v.expected === null;
    choices.disabled = v.busy;
    save.hidden = !!v.review;
    save.disabled = v.busy || v.expected === null || choices.value === null;
    apply.hidden = !v.review; apply.disabled = v.busy;
    apply.textContent = v.expected === 0 ? 'Turn on auto-cleanup' : 'Change auto-cleanup';
    cancel.disabled = v.saving;
    status.textContent = v.error || (!v.busy ? '' : v.saving ? 'Saving…' : v.expected === null ? 'Checking auto-cleanup…' : 'Checking messages…');
  }
  function focusIn(v, target) {
    if (v === visit && (dialog.contains(document.activeElement) || document.activeElement === document.body)) target.focus();
  }

  async function call(v, query = '', method = 'GET', body) {
    const identity = session();
    if (!identity) throw new DOMException('Auto-cleanup request cancelled.', 'AbortError');
    return FerryExport.bounded(v.controller.signal, async signal => {
      const current = () => {
        identity.throwIfAborted(); signal.throwIfAborted();
        if (v !== visit || identity !== session()) throw new DOMException('Auto-cleanup request cancelled.', 'AbortError');
      };
      const response = await request(`/api/v1/timelines/${v.id}/retention${query}`, {method, cache: 'no-store', signal,
        ...(body ? {headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)} : {})});
      current();
      if (response.status === 401) { lostSession(); current(); }
      if (response.status !== 200) {
        const error = await responseError(response); current(); error.status = response.status;
        throw error;
      }
      const data = await response.json(); current();
      return data;
    });
  }
  const live = v => v === visit && !v.controller.signal.aborted;

  async function read(v, notice = '') {
    Object.assign(v, {expected: null, review: null, busy: true, saving: false, error: notice});
    render();
    try {
      const data = await call(v);
      if (!stored(data?.retention_seconds)) throw new Error('Invalid auto-cleanup response.');
      v.expected = data.retention_seconds; v.busy = false;
      choices.set(v.expected); noted(v.id, v.expected);
      render(); focusIn(v, choices);
    } catch (error) {
      if (!live(v)) return;
      const problem = error.status === 404 && error.code !== 'timeline_not_found' ?
        'Auto-cleanup is not available on this server. Check for a Ferry server update.' : `Could not read auto-cleanup: ${error.message}`;
      v.busy = false; v.error = [notice, problem].filter(Boolean).join(' ');
      render();
    }
  }

  async function preview(v, seconds) {
    v.busy = true; v.error = ''; render();
    try {
      const data = await call(v, `?seconds=${seconds}`);
      if (!stored(data?.retention_seconds) || !Number.isSafeInteger(data.affected) || data.affected < 0) throw new Error('Invalid auto-cleanup preview.');
      v.busy = false; noted(v.id, data.retention_seconds);
      if (data.retention_seconds !== v.expected) {
        v.expected = data.retention_seconds; v.error = CLEANUP_CHANGED; choices.set(v.expected);
        render(); focusIn(v, choices);
      } else {
        v.review = {seconds, affected: data.affected};
        render(); focusIn(v, apply);
      }
    } catch (error) {
      if (!live(v)) return;
      v.busy = false; v.error = `Could not check this timeline: ${error.message}`;
      render();
    }
  }

  async function write(v, seconds) {
    v.busy = v.saving = true; v.error = ''; render();
    try {
      const data = await call(v, '', 'PUT', {seconds, expected_seconds: v.expected});
      if (data?.retention_seconds !== seconds) throw new Error('The server did not confirm this auto-cleanup setting.');
      noted(v.id, seconds);
      close();
    } catch (error) {
      if (!live(v)) return;
      if (error.status === 409 && error.code === 'timeline_changed') { await read(v, CLEANUP_CHANGED); return; }
      Object.assign(v, {busy: false, saving: false, review: null,
        error: `Not confirmed: ${error.message} Review the current setting before trying again.`});
      render(); focusIn(v, choices);
    }
  }

  function open(opener) {
    const room = timeline();
    if (visit || !room || !session() || document.hidden || document.querySelector('dialog[open]')) return;
    visit = {controller: new AbortController(), id: room.id, name: room.name, opener,
      expected: null, review: null, busy: false, saving: false, error: ''};
    choices.set(0);
    dialog.showModal(); cancel.focus();
    void read(visit);
  }
  function close(restore = true) {
    const v = visit;
    if (!v) return;
    visit = null; v.controller.abort();
    if (dialog.open) dialog.close();
    if (!restore) return;
    const target = v.opener?.isConnected && !v.opener.closest('[hidden]') ? v.opener : fallbackFocus();
    target?.focus({preventScroll: true});
  }
  // Cancel on the destructive step returns to the choices; nothing was sent.
  function back() {
    const v = visit;
    if (!v || v.saving) return;
    if (!v.review) { close(); return; }
    v.review = null; v.error = ''; render(); choices.focus();
  }

  item.addEventListener('click', () => open(item));
  indicator.addEventListener('click', () => open(indicator));
  cancel.addEventListener('click', back);
  dialog.addEventListener('cancel', event => { event.preventDefault(); back(); });
  dialog.addEventListener('close', () => { if (visit && !dialog.open) close(false); });
  $('auto-cleanup-form').addEventListener('submit', event => {
    event.preventDefault();
    const v = visit, seconds = choices.value;
    if (!v || v.busy || v.review || v.expected === null || seconds === null) return;
    if (seconds === v.expected) close();
    // Off, or longer than the value read, deletes nothing that is not already due.
    else if (seconds === 0 || v.expected !== 0 && seconds > v.expected) void write(v, seconds);
    else void preview(v, seconds);
  });
  apply.addEventListener('click', () => {
    const v = visit;
    if (v?.review && !v.busy) void write(v, v.review.seconds);
  });
  // Disarm the destructive step when the page is backgrounded.
  document.addEventListener('visibilitychange', () => { if (document.hidden && visit?.review && !visit.busy) back(); });

  return {
    close,
    // available: the item belongs in More options; selecting: selection mode owns the chat bar.
    // Settings can hide both here; the server keeps applying a value already set.
    sync(available, selecting) {
      const room = timeline(), on = room?.retention || 0, shown = preferences['show-auto-cleanup'] !== false;
      item.hidden = !available || !shown;
      item.lastElementChild.textContent = on ? `Auto-cleanup: ${FerryDurations.compact(on)}` : 'Auto-cleanup';
      indicator.hidden = !shown || !room || !on || selecting;
      $('chat-auto-cleanup-value').textContent = on ? FerryDurations.compact(on) : '';
      const tip = on ? `Auto-cleanup: messages are deleted after ${FerryDurations.label(on)}` : '';
      if (indicator.title !== tip) { indicator.title = tip; indicator.setAttribute('aria-label', tip); }
      indicator.parentElement.classList.toggle('has-auto-cleanup', !indicator.hidden);
      if (visit && (!shown || room?.id !== visit.id)) close(false);
    },
  };
}
