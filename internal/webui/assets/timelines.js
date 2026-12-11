// A document owns exactly one timeline. Switching opens a fresh document; no
// routing change for another tab, a queued file or a late callback. The local
// startup preference is consulted only before this document opens any content.
function createTimelines({session, deviceID = () => null, request, lostSession, onReadyChange, onLost, onClear, busy, dirty, leaveDirty = dirty, saveDraft = () => true, draftState, ordinary, disabledRoom, onListChange}) {
  const $ = id => document.getElementById(id);
  const ids = new URLSearchParams(location.search).getAll('timeline');
  const id = !ids.length ? 'default' : ids.length === 1 ? ids[0] : '';
  const hex = /^[a-f0-9]{32}$/;
  const validID = value => value === 'default' || typeof value === 'string' && hex.test(value);
  const validRoom = room => validID(room?.id) && typeof room.name === 'string' && !!room.name.trim() &&
    (room.protected === undefined || typeof room.protected === 'boolean');
  const base = '/api/v1/timelines', detailPath = `${base}/${id}`;
  const chooser = $('timeline-chooser'), select = $('timeline-select');
  const switcher = $('timeline-switcher'), manage = $('timeline-manage'), menu = $('timeline-menu');
  const overview = $('timeline-overview'), form = $('timeline-create'), input = $('timeline-name'), submit = $('timeline-add');
  const confirm = $('timeline-confirm-dialog'), field = $('timeline-confirmation'), apply = $('timeline-confirm');
  const phraseLabel = $('timeline-confirm-phrase');
  const summary = $('timeline-confirm-summary'), feedback = $('timeline-confirm-status');
  const pickerStatus = $('timeline-picker-status'), switchStatus = $('timeline-switch-status'), problem = $('timeline-problem-status');
  const addButton = $('timeline-new'), renameButton = $('timeline-rename'), removeButton = $('timeline-remove');
  let rooms = [], refreshing = null, lastCheck = 0, expectedName = null, leaveReview = 0;
  let supported = false, ready = false, name = '', leaving = false, visit = null, writing = false, removing = false, proof = null;

  function preferenceKey() {
    const device = deviceID();
    return typeof device === 'string' && device ? 'ferry_last_timeline_v1:' + device : null;
  }
  function remembered() {
    try {
      const key = preferenceKey(), saved = key && localStorage.getItem(key);
      return validID(saved) ? saved : 'default';
    } catch { return 'default'; } // Private/disabled storage still permits navigation.
  }
  function remember(target) {
    try { const key = preferenceKey(); if (key) localStorage.setItem(key, target); }
    catch { switchStatus.textContent = 'This browser could not remember the selected timeline.'; }
  }

  function label(value) {
    name = value;
    $('timeline-current').textContent = value ? `Current timeline: ${value}` : 'No timeline is open.';
    select.title = value || 'Choose timeline';
    switcher.title = value ? `Choose timeline: ${value}` : 'Choose timeline';
    switcher.setAttribute('aria-label', switcher.title);
    $('composer-timeline').textContent = value ? `Timeline: ${value}` : '';
    $('composer-timeline').hidden = !supported || !value;
    for (const header of document.querySelectorAll(':is(#favorites-page, #search-page, #export-page) .devices-head > p')) {
      header.textContent = supported && value ? `Timeline: ${value}` : 'Ferry timeline';
    }
  }
  function endVisit() {
    ++leaveReview;
    visit?.abort(); visit = null; proof = expectedName = null; writing = removing = false;
    field.value = input.value = ''; field.disabled = apply.disabled = true;
    $('timeline-cancel').disabled = false;
    form.hidden = true; overview.hidden = false;
    summary.textContent = feedback.textContent = pickerStatus.textContent = $('timeline-form-info').textContent = '';
    delete pickerStatus.dataset.error;
    syncControls();
    if (confirm.open) confirm.close();
  }
  function close() {
    endVisit();
    if (menu.open) menu.close();
  }
  function stopRefresh() {
    refreshing?.abort(); refreshing = null;
  }
  function showChooser(show) { switcher.hidden = chooser.hidden = !show; }
  function disconnect() {
    stopRefresh(); close(); supported = ready = leaving = false; showChooser(false); label('');
    rooms = []; lastCheck = 0; switchStatus.textContent = ''; delete switchStatus.dataset.error;
    select.options.length = 0; syncControls(); onListChange();
    problem.textContent = ''; $('timeline-problem').hidden = true;
  }
  function unavailable(reason) {
    const wasReady = ready;
    ready = false;
    stopRefresh(); close(); label(''); problem.textContent = reason;
    $('timeline-problem-title').textContent = 'Timeline unavailable';
    renderRooms(); $('timeline-default').hidden = id === 'default';
    if (wasReady) onLost();
    onReadyChange();
  }
  function missing() {
    rooms = rooms.filter(room => room.id !== id);
    unavailable(`This timeline${name ? ` (${name})` : ''} is no longer available. No other timeline has been opened.`);
  }

  // The only content paths accepted by the named router. Never prefix catalog,
  // session, device, settings or issued ticket URLs (including ticket status).
  const content = /^\/api\/v1\/(?:messages(?:\/(?:text|file|tags|[a-f0-9]{32}(?:\/(?:text|favorite|link-preview))?))?|files\/[a-f0-9]{32}(?:\/(?:link|preview|thumbnail))?|search|export(?:\/(?:zip-link|group-zip-link))?)$/;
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
    // return control to the user; never retry a mutation in the background.
    return FerryExport.bounded(signal, async pending => {
      const current = () => {
        identity.throwIfAborted(); pending.throwIfAborted();
        if (identity !== session() || leaving) throw new DOMException('Timeline request cancelled.', 'AbortError');
      };
      const response = await request(path, {method, signal: pending, cache: 'no-store', ...(body ? {
        headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
      } : {})});
      current();
      if (response.status === 401) { lostSession(); current(); }
      if (response.status !== (method === 'POST' && path === base ? 201 : 200)) {
        const error = await responseError(response); current(); error.status = response.status;
        if (error.code === 'timeline_not_found' && path !== base) { missing(); current(); }
        throw error;
      }
      const data = await response.json(); current(); return data;
    });
  }
  async function catalog(signal) {
    const disabledAtStart = disabledRoom();
    const {timelines} = await json(base, {signal});
    if (!Array.isArray(timelines) || timelines[0]?.id !== 'default' || !timelines.every(validRoom) ||
        new Set(timelines.map(room => room.id)).size !== timelines.length) throw new Error('Invalid timeline list.');
    // Older catalogs include the disabled room, without a marker. A fresh
    // marked entry is evidence of a peer re-enable; a pre-disable read isn't.
    const disabled = disabledRoom();
    return timelines.filter(room => room.id !== disabled || room.protected === true && disabled === disabledAtStart);
  }
  async function connect(capability) {
    disconnect(); supported = capability;
    showChooser(supported);
    if (!validID(id)) { unavailable('Invalid timeline address. No timeline was opened.'); return; }
    if (!supported && id !== 'default') { unavailable('This server does not support named timelines.'); return; }
    if (supported) {
      $('timeline-problem-title').textContent = 'Opening timeline';
      problem.textContent = 'Checking the selected timeline…'; $('timeline-default').hidden = id === 'default';
      onReadyChange();
      const {signal} = refreshing = new AbortController(); lastCheck = Date.now();
      try {
        const list = await catalog(signal); signal.throwIfAborted();
        rooms = list; lastCheck = Date.now();
        // Explicit links keep their exact target. A plain startup URL restores
        // only a room still admitted by the fresh catalog, before any feed read.
        const saved = !ids.length ? remembered() : id;
        if (!ids.length && saved !== id && rooms.some(room => room.id === saved)) {
          leaving = true;
          location.replace('/?timeline=' + saved);
          return;
        }
        const selected = rooms.find(room => room.id === id);
        if (!selected) { missing(); return; }
        label(selected.name);
      } catch (error) {
        if (!signal.aborted) unavailable(`Could not open the selected timeline: ${error.message}`);
        return;
      } finally { if (refreshing?.signal === signal) refreshing = null; }
    }
    remember(id);
    ready = true; renderRooms(); onReadyChange();
  }
  // The clean path proceeds synchronously. On the dirty path, consent belongs
  // to one initiating control, session and snapshot of the work being lost.
  async function reviewLeave(status, eligible, proceed) {
    const review = ++leaveReview, identity = session();
    const current = () => review === leaveReview && identity && !identity.aborted && identity === session() &&
      !leaving && !document.hidden && eligible();
    const idle = () => {
      if (!busy()) return true;
      status.textContent = 'Wait for the current transfer or change to finish, or cancel it first.'; return false;
    };
    if (!current() || !idle()) return;
    if (!saveDraft()) { status.textContent = 'The text draft could not be saved. Try again, shorten it, or copy and clear the text before leaving this timeline.'; return; }
    if (leaveDirty()) {
      const before = draftState();
      const accepted = await requestConfirmation({title: 'Leave this timeline?',
        message: 'Your text draft stays saved on this device. Leave this timeline and discard other unsent work, including edits and queued attachments? Nothing will be sent to another timeline.',
        action: 'Discard and leave', destructive: true, isCurrent: current});
      if (accepted !== true || !current() || !idle()) return;
      const now = draftState();
      if (before.length !== now.length || before.some((item, i) => item !== now[i])) return;
    }
    return proceed();
  }
  function navigate(target) {
    if (!validID(target) || leaving || !session()) return;
    if (!saveDraft()) { switchStatus.textContent = 'The text draft could not be saved. Try again, shorten it, or copy and clear the text before leaving this timeline.'; return; }
    leaving = true; stopRefresh();
    location.assign('/?timeline=' + target);
  }
  window.addEventListener('beforeunload', event => {
    const saved = saveDraft();
    if (supported && !leaving && (!saved || leaveDirty() || busy())) { event.preventDefault(); event.returnValue = ''; }
  });
  const problemOpen = () => !ready && !$('timeline-problem').hidden;
  $('timeline-retry').onclick = () => reviewLeave(problem, problemOpen, () => { leaving = true; location.reload(); });
  $('timeline-default').onclick = () => reviewLeave(problem, () => problemOpen() && id !== 'default', () => navigate('default'));

  function listed(target) { return rooms.some(room => room.id === target); }
  function canChangeRoom() {
    if (!ready || id === 'default') return false;
    const entry = rooms.find(room => room.id === id);
    // Without a descriptor, a positive marker still identifies the managed ID.
    return !!entry && !entry.protected && (ordinary() ?? rooms.some(room => room.protected));
  }
  function syncControls() {
    select.disabled = addButton.disabled = manage.disabled = switcher.disabled = !rooms.length || leaving;
    const mutable = canChangeRoom();
    renameButton.disabled = removeButton.disabled = !mutable || leaving || select.value !== id;
    renameButton.title = ready && !mutable ? `${name} cannot be renamed` : 'Rename timeline';
    removeButton.title = ready && !mutable ? `${name} cannot be removed` : 'Remove timeline';
    input.disabled = writing;
    const value = input.value.trim();
    submit.disabled = writing || !value || (expectedName !== null && (!mutable || name !== expectedName || value === expectedName));
    $('timeline-picker-close').disabled = writing;
  }
  function renderRooms() {
    const options = rooms.map(room => new Option(room.name, room.id));
    if (!ready) {
      const placeholder = new Option('Choose timeline…', '');
      placeholder.disabled = true; options.unshift(placeholder);
    }
    select.options.length = 0; // Preserve the native select's selectedcontent button.
    select.append(...options);
    select.value = ready ? id : ''; syncControls(); onListChange();
  }
  function updateRooms(list) {
    const selected = list.find(room => room.id === id);
    if (ready && !selected) { rooms = list; missing(); return; }
    if (list.length === rooms.length && list.every((room, i) => room.id === rooms[i].id && room.name === rooms[i].name && room.protected === rooms[i].protected &&
      room.retention_seconds === rooms[i].retention_seconds)) return;
    rooms = list;
    if (ready) label(selected.name);
    renderRooms();
    if (expectedName !== null && name !== expectedName) {
      pickerStatus.textContent = `Timeline name has changed to “${name}”. Cancel and reopen Rename timeline to review the new name.`;
    }
  }
  // Polls update labels, not the form's draft or its captured rename precondition.
  // A read begun before a mutation must never overwrite its acknowledgment.
  async function refresh(force = false) {
    if (!supported || !session() || leaving || writing || confirm.open || document.hidden || refreshing ||
        (!force && Date.now() - lastCheck < 15000)) return;
    const {signal} = refreshing = new AbortController(); lastCheck = Date.now();
    try {
      const list = await catalog(signal); signal.throwIfAborted();
      if (switchStatus.dataset.error) { delete switchStatus.dataset.error; switchStatus.textContent = ''; }
      if (pickerStatus.dataset.error) { delete pickerStatus.dataset.error; pickerStatus.textContent = ''; }
      updateRooms(list);
    } catch (error) {
      if (!signal.aborted && !leaving) {
        const status = menu.open && form.hidden && !menu.contains(chooser) ? pickerStatus : switchStatus;
        status.dataset.error = 'true'; status.textContent = `Could not refresh timelines: ${error.message}`;
      }
    } finally { if (refreshing?.signal === signal) refreshing = null; }
  }
  select.onfocus = () => void refresh(true);
  select.onchange = () => {
    const target = select.value;
    // Until navigation succeeds the document still owns its original timeline.
    select.value = ready ? id : ''; delete switchStatus.dataset.error; switchStatus.textContent = '';
    const option = rooms.find(room => room.id === target), inMenu = menu.open;
    return reviewLeave(switchStatus, () => supported && !visit && inMenu === menu.open && select.value === (ready ? id : '') &&
      option && rooms.some(room => room.id === target && room.name === option.name) && !(ready && target === id), () => navigate(target));
  };
  manage.onclick = switcher.onclick = () => {
    if (!supported || !session() || leaving || visit || menu.open) return;
    menu.showModal();
    (menu.contains(chooser) ? select : addButton).focus();
    void refresh(true);
  };
  function closeMenu() {
    close();
    (menu.contains(chooser) ? switcher : manage).focus({preventScroll: true});
  }
  $('timeline-menu-close').onclick = closeMenu;
  function editName(rename) {
    if (!menu.open || !session() || leaving || visit || (rename ? !canChangeRoom() || renameButton.disabled : addButton.disabled)) return;
    visit = new AbortController(); expectedName = rename ? name : null;
    input.value = expectedName ?? '';
    overview.hidden = true; form.hidden = false;
    pickerStatus.textContent = ''; delete pickerStatus.dataset.error;
    $('timeline-form-title').textContent = rename ? 'Rename timeline' : 'Add timeline';
    $('timeline-name-label').textContent = rename ? 'Timeline name' : 'New timeline name';
    $('timeline-form-info').textContent = rename ? `Change “${name}” for all joined devices. Its history stays here.` :
      'All devices joined to this server can open this timeline.';
    submit.textContent = rename ? 'Save name' : 'Add and open';
    syncControls(); input.focus(); if (rename) input.select();
  }
  function backToActions(message = '') {
    const trigger = expectedName === null ? addButton : renameButton;
    endVisit(); pickerStatus.textContent = message;
    trigger.focus();
  }
  addButton.onclick = () => editName(false);
  renameButton.onclick = () => editName(true);
  $('timeline-picker-close').onclick = () => { if (!writing) backToActions(); };
  input.oninput = syncControls;
  form.onsubmit = event => {
    event.preventDefault();
    const newName = input.value.trim(), rename = expectedName !== null, signal = visit?.signal;
    const eligible = () => signal && !signal.aborted && signal === visit?.signal && menu.open && !form.hidden && session() &&
      !leaving && !document.hidden && !writing && rooms.length && newName && newName === input.value.trim() && !submit.disabled;
    if (!eligible()) return;
    if (!rename) return reviewLeave(pickerStatus, eligible, () => writeName(newName, false, signal));
    if (canChangeRoom() && name === expectedName) return writeName(newName, true, signal);
  };
  async function writeName(newName, rename, signal) {
    stopRefresh(); writing = true; syncControls(); pickerStatus.textContent = rename ? 'Renaming timeline…' : 'Adding timeline…';
    try {
      const room = rename ? await json(detailPath, {method: 'PATCH', body: {name: newName, expected_name: expectedName}, signal}) :
        await json(base, {method: 'POST', body: {name: newName}, signal});
      signal.throwIfAborted();
      if (!validRoom(room) || room.name !== newName || room.id === 'default' || (rename ? room.id !== id : rooms.some(other => other.id === room.id))) {
        throw new Error('Invalid timeline response.');
      }
      if (rename) {
        backToActions(`Renamed timeline to “${room.name}”.`);
        updateRooms(rooms.map(other => other.id === id ? room : other));
      } else navigate(room.id);
    } catch (error) {
      if (signal.aborted) return;
      pickerStatus.textContent = `Could not confirm the ${rename ? 'rename' : 'new timeline'}: ${error.message}`;
      if (error.status === 409) {
        try {
          const list = await catalog(signal); signal.throwIfAborted(); updateRooms(list);
        } catch (readError) {
          if (!signal.aborted) pickerStatus.textContent += ` Could not refresh timelines: ${readError.message}`;
        }
      }
    } finally {
      if (!signal.aborted) { writing = false; syncControls(); if (!leaving) input.focus(); }
    }
  }

  function updateConfirm() { apply.disabled = !proof || (proof.remove && !canChangeRoom()) || writing || field.value !== proof.phrase; }
  field.oninput = updateConfirm;
  async function review(remove) {
    if (!ready || !supported || !session() || leaving || visit || confirm.open || (remove ? !menu.open || !canChangeRoom() || removeButton.disabled : menu.open)) return;
    stopRefresh(); endVisit();
    const signal = (visit = new AbortController()).signal;
    const phrase = remove ? 'Delete timeline' : 'Delete all';
    phraseLabel.textContent = phrase;
    const title = remove ? 'Permanently remove timeline' : 'Clear history';
    $('timeline-confirm-title').textContent = title; apply.textContent = title;
    summary.textContent = `Checking “${name}”…`;
    confirm.showModal(); $('timeline-cancel').focus();
    try {
      const detail = await json(detailPath, {signal}); signal.throwIfAborted();
      if (!validRoom(detail) || detail.id !== id || typeof detail.revision !== 'string' || !hex.test(detail.revision) || !Number.isSafeInteger(detail.message_count) || detail.message_count < 0) {
        throw new Error('Invalid timeline detail.');
      }
      updateRooms(rooms.map(other => other.id === id ? {...other, name: detail.name, protected: other.protected || detail.protected} : other));
      if (remove && !canChangeRoom()) { feedback.textContent = 'This timeline cannot be removed.'; return; }
      const count = detail.message_count;
      summary.textContent = `“${detail.name}” — ${count} ${count === 1 ? 'message' : 'messages'}. ` + (remove ?
        'This permanently removes the timeline itself and deletes its entire history from joined devices.' :
        'This deletes its entire history, including attachments and favorites, from joined devices. The timeline itself stays.');
      if (busy() || remove && dirty()) {
        feedback.textContent = busy() ? 'Wait for the current change or transfer to finish, then reopen this dialog.' :
          'Send or discard your draft, edits and queued files before permanently removing this timeline.';
        return;
      }
      proof = {revision: detail.revision, remove, phrase}; field.disabled = false; updateConfirm();
    } catch (error) { if (!signal.aborted) feedback.textContent = `Could not review this timeline: ${error.message}`; }
  }
  $('clear-history').onclick = () => review(false);
  $('timeline-remove').onclick = () => review(true);
  confirm.addEventListener('keydown', event => { if (event.key === 'Enter' && event.target !== $('timeline-cancel')) event.preventDefault(); });
  apply.onclick = async () => {
    if (!ready || !supported || !session() || !confirm.open || !proof || !visit || field.value !== proof.phrase || writing || busy() || document.hidden) return;
    const {remove, revision} = proof, confirmation = field.value, signal = visit.signal;
    if (remove && (!canChangeRoom() || dirty())) return;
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
  function cancelReview() {
    if (writing) return;
    endVisit();
    if (menu.open) removeButton.focus();
    else $('chat-more').focus(); // Clear history lives in this closed menu.
  }
  $('timeline-cancel').onclick = cancelReview;
  confirm.addEventListener('cancel', event => { event.preventDefault(); cancelReview(); });
  menu.addEventListener('cancel', event => {
    event.preventDefault();
    if (!writing && !confirm.open) { if (form.hidden) closeMenu(); else backToActions(); }
  });
  // Disarm destructive consent on backgrounding. A name draft can wait for the
  // user to return; disconnect/lock, unlike a tab change, wipes both dialogs.
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) return;
    ++leaveReview;
    if (!writing && confirm.open) cancelReview();
  });
  window.addEventListener('pagehide', () => { ++leaveReview; });
  return {connect, disconnect, route, refresh, listed, id,
    get rooms() { return rooms.slice(); }, // The last catalog read, for notification preferences and checks.
    bindingChanged({enabled, timeline_id: target}) {
      if (!rooms.length || leaving) return; // connect() will read the catalog after initial classification.
      if (!enabled && listed(target)) { stopRefresh(); updateRooms(rooms.filter(room => room.id !== target)); }
      else {
        syncControls(); updateConfirm();
        if (enabled && !listed(target)) { stopRefresh(); void refresh(true); }
      }
    },
    // Synchronous boolean: only an already-open room may switch views in place.
    openManaged(target, status, settingsCurrent) {
      const eligible = () => supported && !visit && hex.test(target) && listed(target) && settingsCurrent();
      if (!session() || leaving || document.hidden || !eligible()) return false;
      if (ready && target === id) return true;
      void reviewLeave(status, eligible, () => navigate(target));
      return false;
    },
    // A poll may observe our own DELETE before its cleanup ACK arrives. The
    // modal is inert to other writes; let that explicit operation report its result.
    contentMissing() { if (!removing) missing(); },
    // Auto-cleanup of the open timeline in seconds, 0 when off. A value the server just
    // returned replaces the catalog's; a catalog read begun before it must not win.
    get name() { return name; },
    get retention() {
      const seconds = rooms.find(room => room.id === id)?.retention_seconds;
      return Number.isSafeInteger(seconds) && seconds >= 60 && seconds <= 31536000 ? seconds : 0;
    },
    noteRetention(target, seconds) {
      if (target !== id || !listed(id)) return;
      stopRefresh();
      rooms = rooms.map(room => {
        if (room.id !== id) return room;
        const {retention_seconds: _, ...rest} = room;
        return seconds ? {...rest, retention_seconds: seconds} : rest;
      });
      onListChange();
    },
    get ready() { return ready && !leaving; }, get managed() { return supported && ready; }};
}
