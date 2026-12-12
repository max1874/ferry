// API and AI use the same verifier, confirmation, write and show-once lifecycle.
// Every device lists and revokes tokens; only the issuing device regenerates.
// Outside the open manager keep only a presence flag, never rows or a secret.
function createIntegrations({session, deviceId, request, lostSession, bridgeBinding, bridgeTimeline, bridgeRevision}) {
  const $ = suffix => document.getElementById(`integration-${suffix}`);
  const dialog = $('dialog'), catalog = $('catalog'), list = $('list'), form = $('form'), reveal = $('reveal');
  const name = $('name'), scope = $('scope'), password = $('password'), secret = $('secret'), apply = $('apply');
  const heading = $('heading'), status = $('status'), notice = document.getElementById('integrations-notice');
  const aiOpener = document.getElementById('ai-token'), apiHint = $('reveal-hint').textContent;
  const base = '/api/v1/settings/integrations';
  const scopeName = {read:'Read only', read_write:'Read and write', ai_bridge:'AI token'};
  const redactName = value => value.replace(/ferry_int_[A-Za-z0-9_-]{43}/g, '[redacted]');
  let visit = null, pendingWrite = null, summary = null;

  function metadata(row) {
    if (!row || typeof row.id !== 'string' || !/^[0-9a-f]{32}$/.test(row.id) || typeof row.name !== 'string' || !row.name.trim() ||
        typeof row.scope !== 'string' || !Object.hasOwn(scopeName, row.scope) ||
        typeof row.last4 !== 'string' || !/^[A-Za-z0-9_-]{4}$/.test(row.last4)) throw new Error('Invalid token details.');
    const {id, name, scope, last4, timeline_id} = row;
    if (scope === 'ai_bridge' && (typeof timeline_id !== 'string' || !/^[a-f0-9]{32}$/.test(timeline_id))) throw new Error('Missing bridge binding.');
    return {id, name:redactName(name), scope, last4, timeline_id};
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
  function renderSummary() {
    aiOpener.hidden = !summary || summary.loading === true || (!bridgeBinding() && !summary.owned);
    aiOpener.disabled = summary?.loading === true;
    aiOpener.textContent = summary?.owned === false && !summary.conflict ? 'Generate AI token' : 'Manage AI token';
  }
  async function refreshSummary(force = false) {
    const identity = session(), timeline = bridgeTimeline();
    if (!identity || identity.aborted || document.hidden || !timeline) { summary = null; renderSummary(); return; }
    if (summary?.identity === identity && summary.timeline === timeline && (!force || summary.loading || visit)) {
      renderSummary(); return;
    }
    const snapshot = summary = {identity, timeline, loading:true}; renderSummary();
    const live = () => summary === snapshot && session() === identity && !identity.aborted && !document.hidden && bridgeTimeline() === timeline;
    try {
      // A closed dialog may still have a submitted write in flight. Don't list ahead of it.
      if (pendingWrite) await pendingWrite;
      if (!live()) return;
      const rows = await FerryExport.bounded(identity, readRows);
      if (live()) snapshot.owned = [...rows.values()].some(r => r.scope === 'ai_bridge' && r.timeline_id === timeline);
    } catch (error) {
      if (live() && error.status === 401) lostSession(); // Otherwise Manage opens the list and its retry control.
    } finally { if (live()) { snapshot.loading = false; renderSummary(); } }
  }
  function rememberAI(v) {
    if (v.timeline && bridgeTimeline() === v.timeline) {
      if (v.rows?.size) v.conflict = false;
      summary = {identity:v.identity, timeline:v.timeline, owned:!!v.rows?.size, conflict:v.conflict}; renderSummary();
    }
  }

  function clearStep() {
    secret.value = password.value = name.value = '';
    secret.type = 'password'; $('show').hidden = true; $('show').textContent = 'Show token';
    scope.value = 'read'; password.disabled = true; $('cancel').disabled = false;
    catalog.hidden = form.hidden = reveal.hidden = true; $('scopes').hidden = !!visit?.timeline;
    $('review').textContent = status.textContent = '';
    if (visit) visit.action = null;
  }
  function close(message = '') {
    if (!visit) return;
    const recheck = visit.timeline && visit.action?.sent;
    if (visit.action?.sent && !message) message = 'A change was submitted. Check the token list before making another change.';
    clearStep();
    visit.controller.abort(); visit.identity.removeEventListener('abort', disconnected);
    visit = null; list.replaceChildren(); heading.textContent = 'Manage API tokens';
    if (dialog.open) dialog.close();
    notice.textContent = message;
    if (recheck) void refreshSummary(true);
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
  function updateCatalog(v) {
    $('new').textContent = v.timeline ? 'Generate AI token' : 'Generate API token';
    $('new').disabled = !v.rows;
    $('new').hidden = !!v.timeline && (v.conflict || !!v.rows?.size || v.timeline !== bridgeBinding());
    for (const b of list.querySelectorAll('[data-ai-binding]')) {
      b.disabled = b.dataset.aiBinding !== bridgeBinding();
      b.title = b.disabled ? 'Enable AI compatibility on an authorized device to regenerate this token.' : '';
    }
  }
  function showList(v, message, focus = false) {
    clearStep(); heading.textContent = v.timeline ? 'AI token' : 'API tokens'; list.replaceChildren();
    for (const row of v.rows?.values() || []) {
      const li = document.createElement('li'), details = document.createElement('div'), buttons = document.createElement('div');
      const title = document.createElement('strong'), meta = document.createElement('small');
      title.textContent = row.name;
      const prefix = [scopeName[row.scope], `Ending in ${row.last4}`, row.own ? 'This device' : `Issued by ${row.device}`].join(' · ') + ' · ';
      if (row.used) FerryTimeDisplay.stamp(meta, row.used, 'full', {prefix:prefix + 'Last used '});
      else meta.textContent = prefix + 'Never used';
      details.append(title, meta); buttons.className = 'settings-buttons';
      for (const [kind, label] of row.own ? [['regenerate', 'Regenerate'], ['revoke', 'Revoke']] : [['revoke', 'Revoke']]) {
        const b = document.createElement('button'); b.type = 'button'; b.className = 'secondary'; b.textContent = label;
        b.setAttribute('aria-label', `${label} ${v.timeline ? 'AI token for ' : ''}${row.name} ending in ${row.last4}`);
        if (kind === 'regenerate' && v.timeline) b.dataset.aiBinding = row.timeline_id;
        b.onclick = () => review(v, kind, row); buttons.append(b);
      }
      li.append(details, buttons); list.append(li);
    }
    catalog.hidden = false; updateCatalog(v);
    status.textContent = message || (v.rows?.size ? '' : v.timeline ? 'No AI token on this server.' : 'No API tokens yet.');
    if (focus) (v.rows && !$('new').hidden ? $('new') : $('refresh')).focus();
  }
  async function load(v, generate = false) {
    clearStep(); v.rows = null; list.replaceChildren(); status.textContent = 'Loading tokens…';
    heading.textContent = v.timeline ? 'AI token' : 'API tokens';
    const revision = bridgeRevision();
    try {
      if (pendingWrite) await pendingWrite;
      if (!current(v)) return;
      const rows = await FerryExport.bounded(v.controller.signal, readRows);
      if (!current(v)) return;
      v.rows = new Map([...rows].filter(([,r]) => v.timeline ? r.scope === 'ai_bridge' && r.timeline_id === v.timeline : r.scope !== 'ai_bridge'));
      rememberAI(v);
      showList(v, v.conflict ? 'Refresh the list to review and revoke the existing AI token, then refresh status.' :
        v.timeline && v.rows.size && v.timeline !== bridgeBinding() ? 'You can revoke this token. To regenerate it, enable AI compatibility on an authorized device.' : '', !!v.timeline);
      if (generate && !v.rows.size && revision === bridgeRevision()) review(v, 'create');
    } catch (error) {
      if (!current(v)) return;
      if (error.status === 401) return lostSession();
      showList(v, error.status === 404 ? 'Token management is not available on this server. Check for a Ferry server update.' :
        'Could not load tokens. Check the connection and refresh the list.', true);
    }
  }
  function open(timeline = '', generate = false) {
    if (visit || document.hidden) return;
    const identity = session();
    if (!identity || identity.aborted) { notice.textContent = 'Reconnect this browser before managing tokens.'; return; }
    if (document.getElementById('lock-new').disabled) { notice.textContent = 'Wait for the local app lock setting to finish.'; return; }
    let verifier;
    try { verifier = localStorage.getItem(FerryLocalLock.key); }
    catch { notice.textContent = 'Cannot check the local app lock in this browser.'; return; }
    visit = {identity, verifier, timeline, conflict:!!timeline && !!summary?.conflict, controller:new AbortController(), rows:null, action:null};
    identity.addEventListener('abort', disconnected, {once:true});
    notice.textContent = ''; dialog.showModal(); void load(visit, generate);
  }
  document.getElementById('manage-integrations').onclick = () => open();
  aiOpener.onclick = () => {
    if (aiOpener.hidden || aiOpener.disabled || !summary || summary.timeline !== bridgeTimeline() || summary.identity !== session()) return;
    open(summary.timeline, summary.owned === false && !summary.conflict && summary.timeline === bridgeBinding());
  };
  $('new').onclick = () => review(visit, 'create');
  $('refresh').onclick = () => { if (!catalog.hidden && current(visit)) void load(visit); };

  function review(v, kind, row) {
    if (!current(v) || catalog.hidden || !v.rows || (row && v.rows.get(row.id) !== row)) return;
    const create = kind === 'create', regenerate = kind === 'regenerate', apiFields = create && !v.timeline;
    if (regenerate && !row?.own) return;
    if (v.timeline && kind !== 'revoke' && (bridgeBinding() !== v.timeline || (create && (v.rows.size || v.conflict)))) return;
    clearStep(); v.action = {kind, row, revision:bridgeRevision(), busy:false, sent:false};
    heading.textContent = apply.textContent = `${create ? 'Generate' : regenerate ? 'Regenerate' : 'Revoke'} ${v.timeline ? 'AI' : 'API'} token`;
    $('review').textContent = create ? (v.timeline ? 'Use this token in your AI connector to receive turns and reply in Agent.' : 'Choose the least access your integration needs.') :
      `${row.name} · ${scopeName[row.scope]} · Ending in ${row.last4}${row.own ? '' : ` · Issued by ${row.device}`}. ` + (regenerate ?
        `The current token will stop working. Update ${v.timeline ? 'your connector' : 'your integration'} with the new token.` :
        'This token will stop working. This cannot be undone.');
    $('scopes').hidden = $('fields').hidden = name.disabled = scope.disabled = !apiFields;
    $('proof').hidden = password.disabled = v.verifier === null;
    password.required = !password.disabled;
    apply.classList.toggle('danger-quiet', !create);
    form.hidden = false; updateApply();
    (apiFields ? name : password.disabled ? (create ? apply : $('cancel')) : password).focus();
  }
  function canIssue(v, a) {
    return !v.timeline || a.kind === 'revoke' || (!a.stale && v.timeline === bridgeBinding() && a.revision === bridgeRevision());
  }
  function bindingChanged() {
    void refreshSummary();
    const v = visit;
    if (!v?.timeline) return;
    if (v.timeline !== bridgeTimeline()) return close('AI settings changed. Check the current status.');
    if (!reveal.hidden && v.timeline !== bridgeBinding()) return close('AI compatibility is no longer available on this device.');
    updateCatalog(v);
    const a = v.action;
    if (a && !a.sent && !canIssue(v, a)) {
      a.stale = true; status.textContent = 'AI settings changed. Cancel and review the current settings.';
    }
    if (a) updateApply();
  }
  function updateApply() {
    const a = visit?.action;
    apply.disabled = !a || a.busy || !canIssue(visit, a) || (a.kind === 'create' && !visit.timeline && !name.value.trim()) || (visit.verifier !== null && !password.value);
  }
  form.oninput = updateApply;
  $('cancel').onclick = () => { if (current(visit) && visit.action && !visit.action.sent) showList(visit, '', true); };

  form.onsubmit = async event => {
    event.preventDefault();
    const v = visit, a = v?.action;
    if (!current(v) || !a || a.busy || form.hidden) return;
    const create = a.kind === 'create', regenerate = a.kind === 'regenerate';
    const expected = !create ? a.row : v.timeline ? {name:'AI connector', scope:'ai_bridge', timeline_id:v.timeline} : {name:name.value.trim(), scope:scope.value};
    if (!expected.name || redactName(expected.name) !== expected.name || !Object.hasOwn(scopeName, expected.scope) || (expected.scope === 'ai_bridge') !== !!v.timeline) {
      password.value = ''; status.textContent = 'Choose a name that does not contain a token, and a valid access scope.'; updateApply(); return;
    }
    if (!canIssue(v, a)) { status.textContent = 'AI settings changed. Cancel and review the current settings.'; updateApply(); return; }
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
        password.value = ''; password.disabled = a.busy = false; name.disabled = scope.disabled = !create || !!v.timeline;
        status.textContent = 'Could not verify the local password. Nothing was sent.';
        updateApply(); password.focus(); return;
      }
    }
    if (!live()) return;
    if (!canIssue(v, a)) return showList(v, 'AI settings changed. Nothing was sent.', true);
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
        v.conflict = create && !!v.timeline && code === 'ai_bridge_exists';
        knownDenial = v.conflict || code === 'integration_limit' || (!!v.timeline && response.status === 403);
        failure = v.conflict ? 'An AI token already exists. Refresh the list to review it.' :
          code === 'integration_limit' ? 'The token limit for this device has been reached.' :
          knownDenial ? 'Use an authorized device to manage this AI token.' :
          !create && response.status === 404 ? 'This token is no longer available.' : `Change not confirmed (HTTP ${response.status}).`;
        throw new Error();
      }
      if (!create && !regenerate) {
        v.rows.delete(a.row.id); rememberAI(v); showList(v, 'Token revoked.', true); return;
      }
      const data = await response.json();
      if (!live()) return;
      signal.throwIfAborted();
      const row = metadata(data);
      if ((create ? v.rows.has(row.id) : row.id !== a.row.id) || row.name !== expected.name || row.scope !== expected.scope ||
          (row.scope === 'ai_bridge' && row.timeline_id !== expected.timeline_id) || typeof data.token !== 'string' || !/^ferry_int_[A-Za-z0-9_-]{43}$/.test(data.token) || !data.token.endsWith(row.last4)) throw new Error();
      v.rows.set(row.id, {...row, own:true, device:'', used:''}); rememberAI(v); clearStep();
      if (v.timeline && v.timeline !== bridgeBinding()) return showList(v, 'AI settings changed. Refresh before managing this token.', true);
      heading.textContent = `${v.timeline ? 'AI' : 'API'} token for ${row.name}`;
      $('reveal-hint').textContent = v.timeline ? 'Copy this token into your connector, not into chat. Ferry won’t show it again after you leave.' : apiHint;
      $('show').hidden = !v.timeline; secret.type = v.timeline ? 'password' : 'text';
      secret.value = data.token; $('scopes').hidden = true; reveal.hidden = false; heading.focus();
    }).catch(() => {
      // A dropped reply or malformed ACK may follow a committed write. Never replay it.
      if (!live()) return;
      v.rows = null;
      if (v.conflict) rememberAI(v);
      showList(v, knownDenial ? failure : `${failure} Refresh the list before making another change. If you missed a new token, regenerate it.`, true);
    });
    await write;
    if (pendingWrite === write) pendingWrite = null;
  };
  $('done').onclick = () => { if (current(visit) && !reveal.hidden) showList(visit, '', true); };
  $('show').onclick = () => {
    if (!current(visit) || !visit.timeline || reveal.hidden || !secret.value) return;
    secret.type = secret.type === 'password' ? 'text' : 'password';
    $('show').textContent = secret.type === 'text' ? 'Hide token' : 'Show token';
  };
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
  return {close, bindingChanged, refreshSummary};
}
