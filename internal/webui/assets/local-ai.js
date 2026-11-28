// The capability header only negotiates the endpoint. The descriptor, not the
// room name, catalog, existence of a token or a chat message, owns readiness.
function createLocalAI({session, room, settingsOpen, request, lostSession, listed, openRoom, bindingChanged, changed, refreshTokens}) {
  const $ = id => document.getElementById('ai-' + id);
  const toggle = $('enabled'), status = $('status'), open = $('open');
  const path = '/api/v1/settings/local-ai';
  let supported = false, descriptor = null, binding = null, managed = false;
  let operation = null, failure = '', published = '';
  function validate(d) {
    if (typeof d?.enabled !== 'boolean' || typeof d.can_operate !== 'boolean' || typeof d.online !== 'boolean' ||
        typeof d.revision !== 'string' || !d.revision || typeof d.timeline_id !== 'string' || typeof d.timeline_name !== 'string' ||
        (d.timeline_id ? !/^[a-f0-9]{32}$/.test(d.timeline_id) || !d.timeline_name.trim() : d.enabled) ||
        !Array.isArray(d.commands)) throw new Error('Invalid AI compatibility settings.');
    const seen = new Set();
    const commands = d.commands.map(c => {
      if (typeof c?.command !== 'string' || !/^\/?[a-z][a-z0-9_]*$/.test(c.command) || typeof c.description !== 'string') throw new Error('Invalid command list.');
      const command = '/' + c.command.replace(/^\//, '');
      if (seen.has(command)) throw new Error('Duplicate command.');
      seen.add(command); return {command, description:c.description};
    });
    return {...d, commands};
  }
  function bindingStatus() {
    if (!supported) return 'AI compatibility is not available on this server.';
    if (!descriptor) return failure || 'Checking AI compatibility…';
    if (!descriptor.enabled) return 'AI compatibility is off.';
    return `Connector ${descriptor.online ? 'online' : 'offline'}`;
  }
  function canOpen() { return descriptor?.enabled && listed(descriptor.timeline_id); }
  function syncOpen() { open.hidden = !canOpen(); }
  function render() {
    const key = JSON.stringify([supported, binding, managed, descriptor, failure, operation?.method === 'PUT' ? operation.enabled : null]);
    if (key === published) return;
    published = key;
    toggle.checked = operation?.method === 'PUT' ? operation.enabled : descriptor?.enabled === true;
    toggle.disabled = !descriptor?.can_operate || operation?.method === 'PUT';
    toggle.indeterminate = supported && !descriptor && operation?.method !== 'PUT';
    status.textContent = operation?.method === 'PUT' ? 'Updating…' : !descriptor ? bindingStatus() :
      (descriptor.enabled ? `${descriptor.timeline_name} · Connector ${descriptor.online ? 'online' : 'offline'}` : 'Off') +
      (descriptor.can_operate ? '' : ' · Use an authorized device to change this setting.');
    // A soft green or red dot beside a confirmed online/offline connector; none while off, checking or updating.
    if (operation?.method !== 'PUT' && descriptor?.enabled) status.dataset.connector = descriptor.online ? 'online' : 'offline';
    else delete status.dataset.connector;
    $('refresh').hidden = !supported;
    $('refresh').disabled = operation?.method === 'PUT';
    syncOpen();
    changed();
  }
  function reset(capable) {
    operation = null; supported = capable; descriptor = binding = null; managed = false; failure = '';
    render();
  }
  async function exchange(method, enabled) {
    const identity = session();
    if (!supported || !identity || identity.aborted || document.hidden) return;
    const write = method === 'PUT';
    if (write && (!settingsOpen() || !descriptor?.can_operate || enabled === descriptor.enabled)) return;
    if (operation && (!write || operation.method === 'PUT')) return;
    const body = write && JSON.stringify({enabled, revision: descriptor.revision});
    const token = operation = {method, enabled, identity};
    const current = () => operation === token && identity === session() && !identity.aborted;
    let notifyBinding = false;
    if (write) { descriptor = null; failure = ''; render(); }
    try {
      const d = await FerryExport.bounded(identity, async signal => {
        const r = await request(path, {method, cache:'no-store', signal, ...(write ? {headers:{'Content-Type':'application/json'}, body} : {})});
        signal.throwIfAborted();
        if (!current()) return;
        if (r.status === 401) { lostSession(); return; }
        if (r.status !== 200) throw await responseError(r);
        const data = validate(await r.json()); signal.throwIfAborted(); return data;
      });
      if (!current()) return;
      if (write && d.enabled !== enabled) throw new Error('Unexpected switch confirmation.');
      descriptor = d;
      notifyBinding = binding?.id !== d.timeline_id || binding?.enabled !== d.enabled ||
        (!d.enabled && d.timeline_id && listed(d.timeline_id));
      binding = {id:d.timeline_id, enabled:d.enabled};
      // A document owns one immutable timeline ID. Never downgrade a known
      // managed conversation (or its draft/links) to ordinary text on failure.
      managed ||= !!d.timeline_id && d.timeline_id === room();
      failure = '';
    } catch {
      if (current()) { descriptor = null; failure = 'Status not confirmed. Refresh to check.'; }
    } finally {
      if (current()) {
        operation = null; render();
        if (notifyBinding) bindingChanged(descriptor);
      }
    }
  }
  toggle.onchange = () => {
    const desired = toggle.checked;
    toggle.checked = descriptor?.enabled === true; // No binding or navigation until the ACK.
    void exchange('PUT', desired);
  };
  $('refresh').onclick = async () => {
    if (!settingsOpen() || document.hidden) return;
    await exchange('GET'); await refreshTokens();
  };
  open.onclick = () => { if (settingsOpen() && !document.hidden && canOpen()) openRoom(descriptor.timeline_id, status); };
  return {reset, syncOpen, refresh: () => exchange('GET'),
    get disabledRoom() { return binding && !binding.enabled ? binding.id : ''; },
    invalidate() {
      // A suspended tab or confirmed clear can outlive its heartbeat/generation.
      // Preserve the classification for routing/privacy, never the dispatch grant.
      if (!supported || (operation?.method === 'PUT' && operation.identity === session())) return;
      operation = descriptor = null; failure = ''; render();
    },
    get managed() { return managed; },
    get capability() { return managed && descriptor?.timeline_id === room() && descriptor.enabled ? descriptor : null; },
    get bridgeTimeline() { return descriptor?.timeline_id || ''; },
    get bridgeRevision() { return descriptor?.revision || ''; },
    get bridgeBinding() { return descriptor?.enabled && descriptor.can_operate ? descriptor.timeline_id : ''; },
    chatStatus(files) {
      if (managed && descriptor && descriptor.timeline_id !== room()) return 'This timeline is no longer connected to an AI connector.';
      if (files && descriptor?.enabled && descriptor.online && descriptor.can_operate) return descriptor.media_version === 1 ?
        'Send shares the selected files on Ferry and submits them together with the optional caption to the connector.' :
        'This connector does not support file turns. Files are not sent to the connector or uploaded to Ferry.';
      return bindingStatus() + (descriptor?.enabled && !descriptor.can_operate ? ' · This device cannot submit turns.' :
        descriptor?.enabled && !descriptor.online ? ' · Start your connector to send.' : '');
    },
    get ordinary() { return !supported || room() === 'default' || !!binding && !managed; },
  };
}
