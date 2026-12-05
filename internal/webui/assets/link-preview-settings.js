// The server-wide link preview switch. A preview fetches links that any device
// sent, so the switch belongs to the server, not to this browser. A submitted
// change belongs to the session; a Settings visit owns only its reads and UI.
function createLinkPreviewSettings({toggle, status, request, active, session, lostSession, applied, writeSignal}) {
  let confirmed = null, visit = null, pendingWrite = null;

  function render(enabled, message) {
    confirmed = enabled;
    toggle.disabled = enabled === null || pendingWrite?.owner === session();
    toggle.checked = enabled === true;
    status.textContent = message;
  }
  async function exchange(view, options, message, sent) {
    const owner = session(), sameSession = () => session() === owner && !options.signal.aborted;
    const live = () => sameSession() && !view.aborted && active();
    const deadline = settingsRequestDeadline(options.signal);
    const failed = detail => render(null, `Could not confirm link previews. ${detail} Open Settings again to read the current value.`);
    try {
      const response = await request('/api/v1/settings/link-previews', {cache: 'no-store', ...options, signal: deadline.signal});
      if (!sameSession()) return;
      if (response.status === 401) return lostSession();
      if (response.status === 404 && sent === undefined) {
        if (live()) render(null, 'This server does not offer link previews.');
        return;
      }
      if (!response.ok) throw new Error(`Server returned HTTP ${response.status}.`);
      const {enabled} = await response.json();
      if (!sameSession()) return;
      if (typeof enabled !== 'boolean' || (sent !== undefined && enabled !== sent)) throw new Error('Unexpected server response.');
      // Navigation cannot undo a confirmed write, but an old read cannot paint a new visit.
      if (sent !== undefined || live()) applied(enabled);
      if (live()) render(enabled, message);
    } catch (error) {
      // A failed PUT may have reached the server. A fresh read must resolve it;
      // the last confirmed value must not authorize another change or a replay.
      if (live()) failed(deadline.timedOut ? 'The request timed out; the setting may have changed.' : error.message);
    } finally {
      deadline.finish();
    }
  }
  function clear() {
    visit?.abort();
    visit = null;
    render(null, '');
  }
  async function load() {
    clear();
    if (!active()) return;
    const view = (visit = new AbortController()).signal, owner = session();
    status.textContent = 'Checking link previews…';
    // A fresh visit cannot read an older value while its submitted change is pending.
    if (pendingWrite?.owner === owner) await pendingWrite.promise;
    if (!view.aborted && active() && session() === owner) await exchange(view, {signal: view}, '');
  }
  toggle.addEventListener('change', async () => {
    const view = visit?.signal, owner = session();
    if (!view || view.aborted || !active() || confirmed === null || pendingWrite?.owner === owner) return;
    const enabled = toggle.checked, operation = {owner};
    pendingWrite = operation;
    toggle.disabled = true;
    status.textContent = 'Saving…';
    operation.promise = exchange(view, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({enabled}), signal: writeSignal()},
      enabled ? 'On for every device on this server.' : 'Off for every device on this server.', enabled);
    await operation.promise;
    if (pendingWrite === operation) pendingWrite = null;
    if (!view.aborted && active() && session() === owner) toggle.disabled = confirmed === null;
  });
  return {load, clear};
}
