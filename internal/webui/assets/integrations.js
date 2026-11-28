// The open dialog owns its metadata and the reveal input is the only UI copy of an issued token.
function createIntegrations({session, request, lostSession, bridgeBinding}) {
  const $ = suffix => document.getElementById(`integration-${suffix}`);
  const dialog = $('dialog'), catalog = $('catalog'), list = $('list'), form = $('form'), reveal = $('reveal');
  const name = $('name'), scope = $('scope'), password = $('password'), secret = $('secret'), apply = $('apply');
  const heading = $('heading'), status = $('status'), notice = document.getElementById('integrations-notice');
  const base = '/api/v1/settings/integrations';
  const scopeName = {read: 'Read only', read_write: 'Read and write', ai_bridge: 'AI bridge'};
  const redactName = value => value.replace(/ferry_int_[A-Za-z0-9_-]{43}/g, '[redacted]');
  let visit = null, pendingWrite = null;

  function metadata(row) {
    if (!row || typeof row.id !== 'string' || !/^[0-9a-f]{32}$/.test(row.id) || typeof row.name !== 'string' || !row.name.trim() ||
        typeof row.scope !== 'string' || !Object.hasOwn(scopeName, row.scope) ||
        typeof row.last4 !== 'string' || !/^[A-Za-z0-9_-]{4}$/.test(row.last4)) throw new Error('Invalid token details.');
    const {id, name, scope, last4, timeline_id} = row;
    if (scope === 'ai_bridge' && (typeof timeline_id !== 'string' || !/^[a-f0-9]{32}$/.test(timeline_id))) throw new Error('Missing bridge binding.');
    return {id, name: redactName(name), scope, last4, timeline_id}; // Never retain the issuance response as a list entry.
  }

  function clearStep() {
    secret.value = password.value = name.value = '';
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
    visit = null; list.replaceChildren(); heading.textContent = 'Integration tokens';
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
  function showList(v, message, focus = false) {
    clearStep(); heading.textContent = 'Integration tokens'; list.replaceChildren();
    for (const row of v.rows?.values() || []) {
      const li = document.createElement('li'), details = document.createElement('div'), buttons = document.createElement('div');
      const title = document.createElement('strong'), meta = document.createElement('small');
      title.textContent = row.name; meta.textContent = `${scopeName[row.scope]} · Ending in ${row.last4}`;
      details.append(title, meta); buttons.className = 'settings-buttons';
      for (const [kind, label] of [['regenerate', 'Regenerate'], ['revoke', 'Revoke']]) {
        const b = document.createElement('button'); b.type = 'button'; b.className = 'secondary'; b.textContent = label;
        b.setAttribute('aria-label', `${label} ${row.name} ending in ${row.last4}`);
        if (kind === 'regenerate' && row.scope === 'ai_bridge') {
          b.dataset.aiBinding = row.timeline_id; updateRotation(b);
        }
        b.onclick = () => review(v, kind, row); buttons.append(b);
      }
      li.append(details, buttons); list.append(li);
    }
    catalog.hidden = false; $('new').disabled = !v.rows;
    status.textContent = message || (v.rows?.size ? '' : 'No integration tokens yet.');
    if (focus) (v.rows ? $('new') : $('refresh')).focus();
  }
  async function load(v) {
    clearStep(); v.rows = null; list.replaceChildren(); status.textContent = 'Loading tokens…';
    try {
      // Closing doesn't undo a submitted write. A new visit reads after its response, not before it.
      if (pendingWrite) await pendingWrite;
      if (!current(v)) return;
      await FerryExport.bounded(v.controller.signal, async signal => {
        const response = await request(base, {method: 'GET', cache: 'no-store', signal});
        if (!current(v)) return;
        signal.throwIfAborted();
        if (response.status === 401) return lostSession();
        if (response.status === 404) return showList(v, 'Token management is not available on this server. Check for a Ferry server update.', true);
        if (response.status !== 200) throw new Error();
        const data = await response.json();
        if (!current(v)) return;
        signal.throwIfAborted();
        if (!Array.isArray(data?.tokens)) throw new Error();
        const rows = new Map();
        for (const item of data.tokens) {
          const row = metadata(item);
          if (rows.has(row.id) || 'token' in item) throw new Error();
          rows.set(row.id, row);
        }
        v.rows = rows; showList(v);
      });
    } catch { if (current(v)) showList(v, 'Could not load tokens. Check the connection and refresh the list.', true); }
  }
  document.getElementById('manage-integrations').onclick = () => {
    if (visit || document.hidden) return;
    const identity = session();
    if (!identity || identity.aborted) { notice.textContent = 'Reconnect this browser before managing tokens.'; return; }
    // A same-tab lock update may already be deriving a replacement verifier when the opener is clicked.
    if (document.getElementById('lock-new').disabled) { notice.textContent = 'Wait for the local app lock setting to finish.'; return; }
    let verifier;
    try { verifier = localStorage.getItem(FerryLocalLock.key); }
    catch { notice.textContent = 'Cannot check the local app lock in this browser.'; return; }
    visit = {identity, verifier, controller: new AbortController(), rows: null, action: null};
    identity.addEventListener('abort', disconnected, {once: true});
    notice.textContent = ''; dialog.showModal(); void load(visit);
  };
  $('new').onclick = () => review(visit, 'create');
  $('refresh').onclick = () => { if (!catalog.hidden && current(visit)) void load(visit); };

  function review(v, kind, row) {
    if (!current(v) || catalog.hidden || !v.rows || (row && v.rows.get(row.id) !== row)) return;
    clearStep();
    v.action = {kind, row, binding:bridgeBinding(), busy: false, sent: false};
    const create = kind === 'create', regenerate = kind === 'regenerate';
    heading.textContent = apply.textContent = create ? 'Generate token' : regenerate ? 'Regenerate token' : 'Revoke token';
    $('review').textContent = create ? 'Choose the least access your integration needs.' :
      `${row.name} · ${scopeName[row.scope]} · Ending in ${row.last4}. ` + (regenerate ?
        'The current token will stop working. Update your integration with the new token.' :
        'This token will stop working. This cannot be undone.');
    $('scopes').hidden = $('fields').hidden = name.disabled = scope.disabled = !create;
    $('proof').hidden = password.disabled = v.verifier === null;
    password.required = !password.disabled;
    apply.classList.toggle('danger-quiet', !create);
    form.hidden = false; bindingChanged();
    (create ? name : password.disabled ? $('cancel') : password).focus();
  }
  function canIssue(a, scope) {
    if (scope !== 'ai_bridge' || a.kind === 'revoke') return true;
    const target = a.kind === 'create' ? a.binding : a.row.timeline_id;
    return !!target && target === bridgeBinding();
  }
  function updateRotation(b) {
    b.disabled = b.dataset.aiBinding !== bridgeBinding();
    b.title = b.disabled ? 'Only an authorized operator can regenerate a token for the enabled binding.' : '';
  }
  function bindingChanged() {
    const binding = bridgeBinding(), a = visit?.action;
    const allow = !!binding && (!a || a.kind !== 'create' || a.binding === binding);
    $('ai-option').disabled = $('ai-option').hidden = !allow;
    $('ai-hint').hidden = !allow;
    // Do not silently fall back to issuing a generic token after a peer disables AI.
    if (visit) for (const b of list.querySelectorAll('[data-ai-binding]')) updateRotation(b);
    if (a) updateApply();
  }
  function updateApply() {
    const a = visit?.action;
    apply.disabled = !a || a.busy || !canIssue(a, a.kind === 'create' ? scope.value : a.row.scope) || (a.kind === 'create' && !name.value.trim()) || (visit.verifier !== null && !password.value);
  }
  form.oninput = updateApply;
  $('cancel').onclick = () => { if (current(visit) && visit.action && !visit.action.sent) showList(visit, '', true); };

  form.onsubmit = async event => {
    event.preventDefault();
    const v = visit, a = v?.action;
    if (!current(v) || !a || a.busy || form.hidden) return;
    const create = a.kind === 'create', regenerate = a.kind === 'regenerate';
    const expected = create ? {name: name.value.trim(), scope: scope.value} : a.row;
    if (!expected.name || redactName(expected.name) !== expected.name || !Object.hasOwn(scopeName, expected.scope)) {
      password.value = ''; status.textContent = 'Choose a name that does not contain a token, and a valid access scope.'; updateApply(); return;
    }
    if (!canIssue(a, expected.scope)) { status.textContent = 'The AI binding is not available. Review the current settings.'; updateApply(); return; }
    if (create && expected.scope === 'ai_bridge') expected.timeline_id = a.binding;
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
    if (!canIssue(a, expected.scope)) return showList(v, 'The AI binding changed. Nothing was sent.', true);
    a.sent = true; $('cancel').disabled = true;
    status.textContent = create ? 'Generating token…' : regenerate ? 'Regenerating token…' : 'Revoking token…';
    const path = create ? base : `${base}/${a.row.id}${regenerate ? '/regenerate' : ''}`;
    let failure = 'Change not confirmed.';
    const write = pendingWrite = FerryExport.bounded(v.identity, async signal => {
      // Only creation has a body. The device credential is attached by authenticatedFetch.
      const response = await request(path, {method: create || regenerate ? 'POST' : 'DELETE', cache: 'no-store', signal,
        ...(create ? {headers: {'Content-Type': 'application/json'}, body: JSON.stringify(expected)} : {})});
      if (!live()) return;
      signal.throwIfAborted();
      if (response.status === 401) return lostSession();
      if (response.status !== (create ? 201 : regenerate ? 200 : 204)) {
        failure = create && expected.scope !== 'ai_bridge' && response.status === 409 ? 'The token limit for this device has been reached.' :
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
          (row.scope === 'ai_bridge' && row.timeline_id !== expected.timeline_id) || typeof data.token !== 'string' || !/^ferry_int_[A-Za-z0-9_-]{43}$/.test(data.token) || !data.token.endsWith(row.last4)) throw new Error();
      v.rows.set(row.id, row); clearStep();
      heading.textContent = `Token for ${row.name}`;
      secret.value = data.token; $('scopes').hidden = true; reveal.hidden = false; heading.focus();
    }).catch(() => {
      // A dropped reply or malformed ACK may follow a committed write. Never replay it or expose error bodies.
      if (!live()) return;
      v.rows = null;
      showList(v, `${failure} Refresh the list before making another change. If you missed a new token, regenerate it.`, true);
    });
    await write;
    if (pendingWrite === write) pendingWrite = null;
  };
  $('done').onclick = () => { if (current(visit) && !reveal.hidden) showList(visit, '', true); };
  $('copy').onclick = () => {
    if (!current(visit) || reveal.hidden || !secret.value) return;
    // Keep the actual input selected for manual copy on HTTP LAN origins or if the browser denies copying.
    secret.focus(); secret.select();
    let copied = false;
    try { copied = document.execCommand('copy'); } catch { /* The user's Copy command still works. */ }
    status.textContent = copied ? 'Token copied.' : 'Token selected. Use your device’s Copy command.';
  };
  $('close').onclick = () => close();
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(); });
  dialog.addEventListener('close', () => { if (!dialog.open) close(); });
  document.addEventListener('visibilitychange', () => { if (document.hidden) close(); });
  window.addEventListener('pagehide', () => close());
  window.addEventListener('storage', event => {
    if (visit && event.storageArea === localStorage && [null, FerryLocalLock.key, 'ferry_device_token'].includes(event.key)) close();
  });
  return {close, bindingChanged};
}
