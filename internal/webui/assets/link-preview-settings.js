// The server-wide link preview switch. A preview fetches links that any device
// sent, so the switch belongs to the server, not to this browser. Every value
// the server confirms goes to applied(); a failed write shows the last one.
function createLinkPreviewSettings({toggle, status, request, active, session, lostSession, applied, writeSignal}) {
  let confirmed = null, visit = null;

  function render(enabled, message) {
    confirmed = enabled;
    toggle.disabled = enabled === null;
    toggle.checked = enabled === true;
    status.textContent = message;
    if (enabled !== null) applied(enabled);
  }
  async function exchange(options, message) {
    // Leaving Settings cancels a read, not a write: a confirmed change still applies.
    const owner = session(), live = () => session() === owner && !options.signal.aborted;
    try {
      const response = await request('/api/v1/settings/link-previews', {cache: 'no-store', ...options});
      if (!live()) return;
      if (response.status === 401) return lostSession();
      if (response.status === 404) return render(null, 'This server does not offer link previews.');
      const {enabled} = response.ok ? await response.json() : {};
      if (!live()) return;
      if (typeof enabled !== 'boolean') return render(confirmed, `Could not confirm link previews. Server returned HTTP ${response.status}.`);
      render(enabled, message);
    } catch {
      // A failed PUT may have reached the server: show the last confirmed value and say so.
      if (live()) render(confirmed, 'Could not confirm link previews. Check the connection, then open Settings again.');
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
    visit = new AbortController();
    await exchange({signal: visit.signal}, '');
  }
  toggle.addEventListener('change', () => {
    const enabled = toggle.checked;
    toggle.disabled = true;
    status.textContent = 'Saving…';
    void exchange({method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({enabled}), signal: writeSignal()},
      enabled ? 'On for every device on this server.' : 'Off for every device on this server.');
  });
  return {load, clear};
}
