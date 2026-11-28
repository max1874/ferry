// The capability header only negotiates the endpoint. The descriptor, not the
// room name, catalog, existence of a token or a chat message, owns readiness.
function createLocalAI({session, device, room, settingsOpen, request, lostSession, listed, openRoom, bindingChanged, changed}) {
  const $ = id => document.getElementById('ai-' + id);
  const toggle = $('enabled'), status = $('status'), open = $('open');
  const path = '/api/v1/settings/local-ai';
  let supported = false, descriptor = null, binding = null, managed = false;
  let operation = null, failure = '', published = '';
  function validate(d) {
    if (typeof d?.enabled !== 'boolean' || typeof d.can_operate !== 'boolean' || typeof d.online !== 'boolean' ||
        typeof d.revision !== 'string' || !d.revision || typeof d.timeline_id !== 'string' || typeof d.timeline_name !== 'string' ||
        (d.timeline_id ? !/^[a-f0-9]{32}$/.test(d.timeline_id) || !d.timeline_name.trim() : d.enabled) ||
        !Array.isArray(d.commands)) throw new Error('Invalid local AI settings.');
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
    if (!supported) return 'Local AI is not available on this server.';
    if (!descriptor) return failure || 'Checking local AI settings…';
    if (!descriptor.enabled) return 'Local AI is disabled.';
    return `${descriptor.timeline_name} timeline ready · Connector ${descriptor.online ? 'online' : 'offline'}`;
  }
  function canOpen() { return descriptor?.enabled && listed(descriptor.timeline_id); }
  function syncOpen() { open.hidden = !canOpen(); }
  function render() {
    const id = device()?.id;
    const key = JSON.stringify([id, supported, binding, managed, descriptor, failure, operation?.method === 'PUT' ? operation.enabled : null]);
    if (key === published) return;
    published = key;
    toggle.checked = operation?.method === 'PUT' ? operation.enabled : descriptor?.enabled === true;
    toggle.disabled = !descriptor?.can_operate || operation?.method === 'PUT';
    toggle.indeterminate = supported && !descriptor && operation?.method !== 'PUT';
    status.textContent = operation?.method === 'PUT' ? 'Changing local AI settings…' : bindingStatus();
    $('refresh').hidden = !supported || !failure;
    syncOpen();
    open.textContent = descriptor?.timeline_name ? `Open ${descriptor.timeline_name} timeline` : 'Open Agent timeline';
    $('setup').textContent = !supported || !id ? '' : `This device ID: ${id}. ` + (descriptor?.can_operate ?
      'Enable local AI, then use Integrations → Manage tokens to issue an AI bridge token for the connector.' :
      'To authorize this device, the server operator must add its ID to FERRY_AI_OPERATOR_DEVICE_IDS.');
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
    } catch (error) {
      if (current()) { descriptor = null; failure = `Local AI status not confirmed: ${error.message}`; }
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
  $('refresh').onclick = () => void exchange('GET');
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
    get bridgeBinding() { return descriptor?.enabled && descriptor.can_operate ? descriptor.timeline_id : ''; },
    chatStatus(files) {
      if (files) return bindingStatus() + ' · Files are shared in Ferry, not sent to Pi.';
      if (managed && descriptor && descriptor.timeline_id !== room()) return 'This timeline is no longer bound to local AI.';
      return bindingStatus() + (descriptor?.enabled && !descriptor.can_operate ? ' · This device cannot submit turns.' :
        descriptor?.enabled && !descriptor.online ? ' · Connect Pi to send.' : '');
    },
    get ordinary() { return !supported || room() === 'default' || !!binding && !managed; },
  };
}
