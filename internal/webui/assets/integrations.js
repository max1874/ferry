// Scoped API tokens share a verifier, confirmation, write and show-once lifecycle.
// Every device lists and revokes every token; only the issuing device regenerates one.
// Outside the open manager keep no rows and never a secret.
function createIntegrations({session, deviceId, request, lostSession}) {
  const $ = suffix => document.getElementById(`integration-${suffix}`);
  const dialog = $('dialog'), catalog = $('catalog'), list = $('list'), form = $('form'), reveal = $('reveal');
  const name = $('name'), scope = $('scope'), password = $('password'), secret = $('secret'), apply = $('apply');
  const heading = $('heading'), status = $('status'), notice = document.getElementById('integrations-notice');
  const base = '/api/v1/settings/integrations';
  const scopeName = {read:'Read only', read_write:'Read and write'};
  const redactName = value => value.replace(/ferry_int_[A-Za-z0-9_-]{43}/g, '[redacted]');
  let visit = null, pendingWrite = null;

  function metadata(row) {
    if (!row || typeof row.id !== 'string' || !/^[0-9a-f]{32}$/.test(row.id) || typeof row.name !== 'string' || !row.name.trim() ||
        typeof row.scope !== 'string' || !Object.hasOwn(scopeName, row.scope) ||
        typeof row.last4 !== 'string' || !/^[A-Za-z0-9_-]{4}$/.test(row.last4)) throw new Error('Invalid token details.');
    const {id, name, scope, last4} = row;
    return {id, name:redactName(name), scope, last4};
  }
  async function readRows(signal) {
    const response = await request(base, {method:'GET', cache:'no-store', signal});
    if (response.status !== 200) throw Object.assign(new Error(), {status:response.status});
    const data = await response.json(); signal.throwIfAborted();
    if (!Array.isArray(data?.tokens)) throw new Error();
    const rows = new Map();
    for (const item of data.tokens) {
      const row = metadata(item);
      if (rows.has(row.id) || 'token' in item || typeof item.device_id !== 'string' || typeof item.device_name !== 'string' ||
          !['undefined', 'string'].includes(typeof item.last_used_at)) throw new Error();
      rows.set(row.id, {...row, own:item.device_id === deviceId(), device:item.device_name, used:item.last_used_at || ''});
    }
    return rows;
  }
  function clearStep() {
    secret.value = password.value = name.value = '';
    secret.type = 'password'; $('show').hidden = true; $('show').textContent = 'Show token';
    scope.value = 'read'; password.disabled = true; $('cancel').disabled = false;
    catalog.hidden = form.hidden = reveal.hidden = true; $('scopes').hidden = false;
    $('review').textContent = status.textContent = '';
    if (visit) visit.action = null;
  }
  function close(message = '') {
    if (!visit) return;
    if (visit.action?.sent && !message) message = 'A change was submitted. Check the token list before making another change.';
    clearStep();
    visit.controller.abort(); visit.identity.removeEventListener('abort', disconnected);
    visit = null; list.replaceChildren(); heading.textContent = 'Manage API tokens';
    if (dialog.open) dialog.close();
    notice.textContent = message;
  }
  function disconnected() { close(); }
  function current(v) {
    if (!v || visit !== v) return false;
    try {
      if (dialog.open && !document.hidden && v.identity === session() && !v.identity.aborted &&
          v.verifier === localStorage.getItem(FerryLocalLock.key)) return true;
    } catch { /* Unreadable lock or identity must not authorize a change. */ }
    close('Token management closed. Check the connection and local app lock, then open it again.');
    return false;
  }
  function updateCatalog(v) { $('new').disabled = !v.rows; }
  function showList(v, message, focus = false) {
    clearStep(); heading.textContent = 'API tokens'; list.replaceChildren();
    for (const row of v.rows?.values() || []) {
      const li = document.createElement('li'), details = document.createElement('div'), buttons = document.createElement('div');
      const title = document.createElement('strong'), meta = document.createElement('small');
      title.textContent = row.name;
      meta.textContent = [scopeName[row.scope], `Ending in ${row.last4}`, row.own ? 'This device' : `Issued by ${row.device}`,
        row.used ? `Last used ${new Date(row.used).toLocaleString()}` : 'Never used'].join(' · ');
      details.append(title, meta); buttons.className = 'settings-buttons';
      for (const [kind, label] of row.own ? [['regenerate', 'Regenerate'], ['revoke', 'Revoke']] : [['revoke', 'Revoke']]) {
        const b = document.createElement('button'); b.type = 'button'; b.className = 'secondary'; b.textContent = label;
        b.setAttribute('aria-label', `${label} ${row.name} ending in ${row.last4}`);
        b.onclick = () => review(v, kind, row); buttons.append(b);
      }
      li.append(details, buttons); list.append(li);
    }
    catalog.hidden = false; updateCatalog(v);
    status.textContent = message || (v.rows?.size ? '' : 'No API tokens yet.');
    if (focus) (v.rows && !$('new').hidden ? $('new') : $('refresh')).focus();
  }
  async function load(v) {
    clearStep(); v.rows = null; list.replaceChildren(); status.textContent = 'Loading tokens…';
    heading.textContent = 'API tokens';
    try {
      if (pendingWrite) await pendingWrite;
      if (!current(v)) return;
      const rows = await FerryExport.bounded(v.controller.signal, readRows);
      if (!current(v)) return;
      v.rows = rows; showList(v, '');
    } catch (error) {
      if (!current(v)) return;
      if (error.status === 401) return lostSession();
      showList(v, error.status === 404 ? 'Token management is not available on this server. Check for a Ferry server update.' :
        'Could not load tokens. Check the connection and refresh the list.', true);
    }
  }
  function open() {
    if (visit || document.hidden) return;
    const identity = session();
    if (!identity || identity.aborted) { notice.textContent = 'Reconnect this browser before managing tokens.'; return; }
    if (document.getElementById('lock-new').disabled) { notice.textContent = 'Wait for the local app lock setting to finish.'; return; }
    let verifier;
    try { verifier = localStorage.getItem(FerryLocalLock.key); }
    catch { notice.textContent = 'Cannot check the local app lock in this browser.'; return; }
    visit = {identity, verifier, controller:new AbortController(), rows:null, action:null};
    identity.addEventListener('abort', disconnected, {once:true});
    notice.textContent = ''; dialog.showModal(); void load(visit);
  }
  document.getElementById('manage-integrations').onclick = () => open();
  $('new').onclick = () => review(visit, 'create');
  $('refresh').onclick = () => { if (!catalog.hidden && current(visit)) void load(visit); };

  function review(v, kind, row) {
    if (!current(v) || catalog.hidden || !v.rows || (row && v.rows.get(row.id) !== row)) return;
    const create = kind === 'create', regenerate = kind === 'regenerate', apiFields = create;
    clearStep(); v.action = {kind, row, busy:false, sent:false};
    heading.textContent = apply.textContent = `${create ? 'Generate' : regenerate ? 'Regenerate' : 'Revoke'} API token`;
    $('review').textContent = create ? 'Choose the least access your integration needs.' :
      `${row.name} · ${scopeName[row.scope]} · Ending in ${row.last4}${row.own ? '' : ` · Issued by ${row.device}`}. ` + (regenerate ?
        `The current token will stop working. Update your integration with the new token.` :
        'This token will stop working. This cannot be undone.');
    $('scopes').hidden = $('fields').hidden = name.disabled = scope.disabled = !apiFields;
    $('proof').hidden = password.disabled = v.verifier === null;
    password.required = !password.disabled;
    apply.classList.toggle('danger-quiet', !create);
    form.hidden = false; updateApply();
    (apiFields ? name : password.disabled ? (create ? apply : $('cancel')) : password).focus();
  }
  function updateApply() {
    const a = visit?.action;
    apply.disabled = !a || a.busy || (a.kind === 'create' && !name.value.trim()) || (visit.verifier !== null && !password.value);
  }
  form.oninput = updateApply;
  $('cancel').onclick = () => { if (current(visit) && visit.action && !visit.action.sent) showList(visit, '', true); };

  form.onsubmit = async event => {
    event.preventDefault();
    const v = visit, a = v?.action;
    if (!current(v) || !a || a.busy || form.hidden) return;
    const create = a.kind === 'create', regenerate = a.kind === 'regenerate';
    const expected = !create ? a.row : {name:name.value.trim(), scope:scope.value};
    if (!expected.name || redactName(expected.name) !== expected.name || !Object.hasOwn(scopeName, expected.scope)) {
      password.value = ''; status.textContent = 'Choose a name that does not contain a token, and a valid access scope.'; updateApply(); return;
    }
    const live = () => current(v) && v.action === a;
    a.busy = true; name.disabled = scope.disabled = apply.disabled = password.disabled = true;
    if (v.verifier !== null) {
      status.textContent = 'Checking the local password…';
      let verified = false;
      try {
        const proof = FerryLocalLock.verify(password.value);
        password.value = ''; verified = await proof;
      } catch { /* Never display verifier errors or send a password to the server. */ }
      if (!live()) return;
      if (verified !== true) {
        password.value = ''; password.disabled = a.busy = false; name.disabled = scope.disabled = !create;
        status.textContent = 'Could not verify the local password. Nothing was sent.';
        updateApply(); password.focus(); return;
      }
    }
    if (!live()) return;
    a.sent = true; $('cancel').disabled = true;
    status.textContent = create ? 'Generating token…' : regenerate ? 'Regenerating token…' : 'Revoking token…';
    const path = create ? base : `${base}/${a.row.id}${regenerate ? '/regenerate' : ''}`;
    let failure = 'Change not confirmed.', knownDenial = false;
    const write = pendingWrite = FerryExport.bounded(v.identity, async signal => {
      const response = await request(path, {method:create || regenerate ? 'POST' : 'DELETE', cache:'no-store', signal,
        ...(create ? {headers:{'Content-Type':'application/json'}, body:JSON.stringify(expected)} : {})});
      if (!live()) return;
      signal.throwIfAborted();
      if (response.status === 401) return lostSession();
      if (response.status !== (create ? 201 : regenerate ? 200 : 204)) {
        const code = response.status === 409 ? (await response.json().catch(() => null))?.error?.code : '';
        // Only known codes select local copy; never display arbitrary response text.
        knownDenial = code === 'integration_limit';
        failure = knownDenial ? 'The token limit for this device has been reached.' :
          !create && response.status === 404 ? 'This token is no longer available.' : `Change not confirmed (HTTP ${response.status}).`;
        throw new Error();
      }
      if (!create && !regenerate) {
        v.rows.delete(a.row.id); showList(v, 'Token revoked.', true); return;
      }
      const data = await response.json();
      if (!live()) return;
      signal.throwIfAborted();
      const row = metadata(data);
      if ((create ? v.rows.has(row.id) : row.id !== a.row.id) || row.name !== expected.name || row.scope !== expected.scope ||
          typeof data.token !== 'string' || !/^ferry_int_[A-Za-z0-9_-]{43}$/.test(data.token) || !data.token.endsWith(row.last4)) throw new Error();
      v.rows.set(row.id, {...row, own:true, device:'', used:''}); clearStep();
      heading.textContent = `API token for ${row.name}`;
      secret.type = 'text';
      secret.value = data.token; $('scopes').hidden = true; reveal.hidden = false; heading.focus();
    }).catch(() => {
      // A dropped reply or malformed ACK may follow a committed write. Never replay it.
      if (!live()) return;
      v.rows = null;
      showList(v, knownDenial ? failure : `${failure} Refresh the list before making another change. If you missed a new token, regenerate it.`, true);
    });
    await write;
    if (pendingWrite === write) pendingWrite = null;
  };
  $('done').onclick = () => { if (current(visit) && !reveal.hidden) showList(visit, '', true); };
  $('copy').onclick = () => {
    if (!current(visit) || reveal.hidden || !secret.value) return;
    // execCommand also works on LAN HTTP. Only unmask for the synchronous copy.
    const masked = secret.type === 'password';
    if (masked) secret.type = 'text';
    secret.focus(); secret.select();
    let copied = false;
    try { copied = document.execCommand('copy'); } catch { /* Allow explicit manual copy instead. */ }
    if (masked) secret.type = 'password';
    status.textContent = copied ? 'Token copied.' : masked ? 'Choose Show token, then select and copy it.' : 'Token selected. Use your device’s Copy command.';
  };
  $('close').onclick = () => close();
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(); });
  dialog.addEventListener('close', () => { if (!dialog.open) close(); });
  document.addEventListener('visibilitychange', () => { if (document.hidden) close(); });
  window.addEventListener('pagehide', () => close());
  window.addEventListener('storage', event => {
    if (visit && event.storageArea === localStorage && [null, FerryLocalLock.key, 'ferry_device_token'].includes(event.key)) close();
  });
  return {close};
}
