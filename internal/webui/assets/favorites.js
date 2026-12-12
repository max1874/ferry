// The live feed, a PUT acknowledgement and a history page have different scopes.
// Only the opening chat snapshot and the ordered feed own the poll cursor.
function createFavorites({rows, recalled, messagesElement, put, session, actionScope = session, reveal, fetchPage, latest, searchRow, checkOriginals, observeProfiles = () => {}, actionRows = () => [], canAct = () => true}) {
  const page = document.querySelector('#favorites-page'), list = document.querySelector('#favorites-results');
  const status = document.querySelector('#favorites-status'), more = document.querySelector('#favorites-more');
  const versions = new Map(), pending = new Set(), results = createResultList(list);
  const saved = new Map(); // Originals admitted by the Favorites page or a subsequent shared change, not chat rows.
  let cursor = 0, supported = null, paged = false, catchingUp = true, syncError = '';
  let loaded = false, before = 0, snapshot = 0, refreshAfter = 0, reviewBefore = 0;
  const unlocated = new Set();
  let visit = null, reading = false, quietRead = false, pageError = '', jump = null, jumpError = '';
  const resetScroll = onResultScroll(page, list, () => visit && paged && loaded && (before || reviewBefore) && !reading && !pageError && !jump,
    () => void load(true));

  function valid(c) {
    return c && typeof c.id === 'string' && c.id && typeof c.favorite === 'boolean' &&
      Number.isSafeInteger(c.sequence) && (c.sequence > 0 || c.sequence === 0 && !c.favorite);
  }

  function states(page, onlyStars = false) {
    const ids = new Set(page.messages.map(m => m.id)), byID = new Map();
    if (!Array.isArray(page.favorite_changes)) throw new Error('Update the server to read favorite states.');
    for (const c of page.favorite_changes) {
      if (!valid(c) || !ids.has(c.id) || byID.has(c.id) || (onlyStars && !c.favorite) || c.sequence > page.next_favorite_cursor) {
        throw new Error('Invalid favorite state in results.');
      }
      byID.set(c.id, c);
    }
    if (onlyStars && byID.size !== ids.size) throw new Error('Missing favorite state in results.');
    return byID;
  }

  function report() {
    if (!visit) return;
    const count = results.rows.size;
    const text = supported === false ? 'This server does not support favorites.' :
      pageError || (syncError && `Could not sync favorites: ${syncError}`) || jumpError ||
      (jump ? 'Finding the message in the timeline…' : reading && !quietRead ? 'Loading favorites…' :
        !paged && supported && (catchingUp || rows.size > RESULT_PAGE_SIZE) ? 'Update the server to browse paged favorites. This timeline is not fully listed here.' :
        supported === null || (paged && !loaded) || catchingUp ? 'Catching up with the timeline…' :
        reviewBefore ? `${count} favorites shown. A shared star changed in older results. Load more to locate it.` :
        count ? `${count} favorite${count === 1 ? '' : 's'}, newest messages first.${before ? ' More available.' : ''}` :
        before ? 'No remaining favorites on these pages. Load more to continue.' : 'No favorites yet.');
    if (status.textContent !== text) status.textContent = text;
    more.hidden = !(paged && (before || reviewBefore || pageError));
    more.disabled = reading;
    more.textContent = pageError ? 'Retry loading favorites' : 'More favorites';
  }

  function owners(id) {
    return new Set([rows.get(id), results.rows.get(id), searchRow(id), ...actionRows(id)].filter(Boolean));
  }

  function updateButtons(id) {
    const on = versions.get(id)?.favorite === true;
    const buttons = [...owners(id)].flatMap(row => [row.article.querySelector('.favorite-action'), row.star]);
    for (const button of new Set(buttons)) {
      if (!button) continue;
      setActionLabel(button, on ? 'Remove from favorites' : 'Add to favorites');
      button.setAttribute('aria-pressed', String(on));
      button.disabled = pending.has(id);
      if (button === searchRow(id)?.star) button.classList.toggle('unstar', on);
    }
  }

  function addStar(row) {
    if (!supported) return;
    const button = row.star = document.createElement('button');
    button.type = 'button'; button.className = 'secondary unstar favorite-star';
    button.append(createIcon(ACTION_ICON_PATHS.favorite, 'action-icon'));
    button.addEventListener('click', () => void toggle(row, button));
    row.controls.append(button);
    updateButtons(row.message.id);
  }

  async function open(id) {
    const row = results.rows.get(id);
    if (!row || !visit) return;
    jump?.abort();
    const request = jump = new AbortController();
    jumpError = ''; report();
    try { await reveal(id, row.message.sequence, request.signal); }
    catch (error) { if (jump === request) jumpError = error.message; }
    finally { if (jump === request) { jump = null; report(); } }
  }

  function draw(id) {
    if (!visit) return;
    const old = results.rows.get(id), message = saved.get(id);
    if (!message) return results.remove(id);
    if (!old) addStar(results.add(message, () => open(id)));
    else if (editVersion(message) > editVersion(old.message)) {
      old.message = message;
      // File edits change only a chat-only reply keyboard, never the file preview.
      if (message.kind === 'text') paintTextMessage(old.article, message);
    }
  }

  // A pending edit of an unloaded original can be newer than a delayed history page.
  function remember(m) {
    const existing = saved.get(m.id), edited = latest(m.id);
    if (editVersion(edited) > editVersion(m)) m = edited;
    if (!existing || editVersion(m) > editVersion(existing)) saved.set(m.id, m);
    unlocated.delete(m.id);
    if (!unlocated.size) reviewBefore = 0;
    draw(m.id);
  }

  function merge(c, original, live = false) {
    if (recalled.has(c.id)) return;
    const prior = versions.get(c.id);
    if (prior && prior.sequence >= c.sequence) return;
    versions.set(c.id, c);
    if (!c.favorite) forgetOriginal(c.id);
    else if (paged && (loaded || reading) && (live || saved.has(c.id) || loaded && c.sequence > snapshot && original?.sequence >= before)) {
      const m = original || latest(c.id) || searchRow(c.id)?.message || saved.get(c.id);
      if (m) remember(m);
      // The feed carries star versions, not original bodies. If an unknown star
      // changes our loaded range, take one new first page, never walk the chat.
      else if (c.sequence > snapshot) { unlocated.add(c.id); refreshAfter = Math.max(refreshAfter, c.sequence); }
    }
    for (const row of [rows.get(c.id), results.rows.get(c.id), searchRow(c.id)]) row?.article.querySelector('.favorite-error')?.remove();
    updateButtons(c.id);
  }

  function hydrate(page, byID) {
    for (const m of page.messages) {
      merge(byID.get(m.id) || {id:m.id, sequence:0, favorite:false}, m);
      if (saved.has(m.id)) remember(m); // A newer edit need not have a newer star version.
    }
  }

  function seedHistory(page, initial = false) {
    const byID = states(page);
    if (initial) {
      if (!Number.isSafeInteger(page.next_favorite_cursor) || page.next_favorite_cursor < 0) throw new Error('Invalid favorite snapshot cursor.');
      cursor = page.next_favorite_cursor;
      paged = supported = true; catchingUp = false; syncError = '';
      messagesElement.classList.add('supports-favorites');
    }
    hydrate(page, byID);
    startIfNeeded();
  }

  function seedSearch(page) {
    // A legacy search has no states: only a completed legacy feed knows them.
    if (page.favorite_changes === undefined && !paged && (supported === false || supported && !catchingUp)) return;
    hydrate(page, states(page));
  }

  async function load(quiet = false) {
    if (!visit || !paged || reading) return;
    const boundary = refreshAfter > snapshot || !loaded ? 0 : reviewBefore || before;
    const append = !loaded || boundary !== 0 && boundary === before && !reviewBefore;
    const needed = refreshAfter;
    const owner = visit, {signal} = owner;
    resetScroll(); reading = true; quietRead = quiet; pageError = jumpError = ''; report();
    try {
      const p = await fetchPage(boundary, signal);
      if (visit !== owner || signal.aborted) return;
      validateResultPage(p, boundary, 'favorites');
      const byID = states(p, true);
      if (![p.next_cursor, p.next_retraction_cursor, p.next_edit_cursor, p.next_favorite_cursor].every(n => Number.isSafeInteger(n) && n >= 0) ||
          (!boundary && p.next_favorite_cursor < needed)) throw new Error('Invalid favorites snapshot.');
      checkOriginals(p); // A poll can advance an edit floor even after the read resolved.
      observeProfiles(p.messages);
      const restore = loaded ? resultAnchor(list) : null;
      if (!boundary) snapshot = p.next_favorite_cursor;
      if (append || !p.has_more) before = p.next_before;
      loaded = true;
      for (const m of p.messages) {
        merge(byID.get(m.id), m);
        if (!recalled.has(m.id) && versions.get(m.id)?.favorite) remember(m);
      }
      // A feed without original positions may require revisiting a previously
      // read range. Keep every mounted row and the real older-page cursor. Only
      // revisit on demand, and stop as soon as the changed ID is found.
      reviewBefore = unlocated.size && !append && p.has_more && (!before || p.next_before > before) ? p.next_before : 0;
      if (!p.has_more) for (const id of unlocated) if (versions.get(id)?.sequence <= p.next_favorite_cursor) unlocated.delete(id);
      restore?.();
    } catch (error) {
      if (owner === visit) pageError = `Could not load favorites: ${error.message}`;
    } finally {
      if (owner === visit) { reading = false; startIfNeeded(); }
    }
  }

  function startIfNeeded() {
    if (visit && paged && !reading && !pageError && (!loaded || refreshAfter > snapshot)) void load();
    report();
  }
  more.addEventListener('click', () => { if (pageError || before || reviewBefore) void load(); });

  function legacyResults() {
    // Older servers have no backward history. A short, fully consumed feed is
    // still exact. Never claim a partial replay is the user's Favorites list.
    if (paged || !visit) return;
    saved.clear();
    if (supported && !catchingUp && rows.size <= RESULT_PAGE_SIZE) {
      const starred = [...rows.values()].map(row=>row.message).filter(m=>versions.get(m.id)?.favorite);
      for (const m of starred.sort((a,b)=>b.sequence-a.sequence)) remember(m);
    }
    for (const id of results.rows.keys()) if (!saved.has(id)) draw(id);
  }

  function viewChanged() {
    if (Boolean(visit) === (!page.hidden && Boolean(session()))) return;
    resetScroll(); visit?.abort(); jump?.abort(); visit = jump = null; jumpError = ''; reading = false;
    results.clear();
    if (page.hidden || !session()) return;
    visit = new AbortController();
    if (paged) for (const id of saved.keys()) draw(id);
    else legacyResults();
    startIfNeeded();
  }

  function updateRow(id, message = latest(id)) {
    if (saved.has(id) && message) remember(message);
    updateButtons(id);
  }

  function readPage(payload, limit, otherStreamsHaveMore) {
    if (supported === false) return false;
    const changes = payload.favorite_changes, next = payload.next_favorite_cursor;
    if (!paged && changes === undefined && next === undefined) {
      supported = false; report(); return false;
    }
    if (!Array.isArray(changes) || changes.length > limit || !Number.isSafeInteger(next) || next < cursor) {
      failed('Invalid favorites page from server.'); return false;
    }
    let previous = cursor;
    for (const c of changes) {
      if (!valid(c) || c.sequence <= previous || c.sequence > next) {
        failed('Invalid favorite changes from server.'); return false;
      }
      previous = c.sequence;
    }
    supported = true; paged = true; messagesElement.classList.add('supports-favorites');
    for (const c of changes) merge(c, null, true);
    cursor = next;
    const full = changes.length === limit;
    catchingUp = full || otherStreamsHaveMore;
    syncError = ''; legacyResults(); startIfNeeded();
    return full;
  }

  async function set(id, favorite, before, signal, requestSignal = signal) {
    const current = () => signal && !signal.aborted && session() === signal && supported && !recalled.has(id);
    if (!current()) throw new Error('Message no longer available.');
    if (pending.has(id)) throw new Error('Another favorite change is in progress.');
    if (!!versions.get(id)?.favorite === favorite) return;
    if (versions.get(id) !== before) throw new Error('Favorite changed. Review its current state.');
    pending.add(id); updateButtons(id);
    try {
      const c = await put(id, favorite, requestSignal);
      requestSignal.throwIfAborted();
      if (!current()) throw new Error('Favorite no longer available.');
      if (!valid(c) || c.id !== id || c.favorite !== favorite) throw new Error('Invalid favorite confirmation.');
      merge(c, null, true); legacyResults(); startIfNeeded();
    } finally {
      if (session() === signal) { pending.delete(id); updateButtons(id); }
    }
  }

  async function toggle(row, button) {
    const signal = session(), {id} = row.message;
    const current = () => signal && !signal.aborted && session() === signal && supported && !recalled.has(id) &&
      owners(id).has(row) && canAct(row);
    if (!current() || button.disabled) return;
    const before = versions.get(id), favorite = !before?.favorite;
    if (!favorite) {
      // A chat row stays mounted behind Search/Favorites, sometimes for the
      // same original. Never accept a click or a late decision for that copy.
      const scope = actionScope(row.article);
      if (!scope || await requestConfirmation({title: 'Remove from favorites?',
        message: 'The star will be removed for all devices. The message will stay in the timeline.',
        action: 'Remove favorite', destructive: true, returnFocus: rows.get(id) === row ? row.article : button,
        isCurrent: () => current() && !button.disabled && versions.get(id) === before && actionScope(row.article) === scope}) !== true ||
        actionScope(row.article) !== scope) return;
    }
    if (!current() || button.disabled || versions.get(id) !== before) return;
    row.article.querySelector('.favorite-error')?.remove();
    try { await set(id, favorite, before, signal); }
    catch (error) {
      if (!current()) return;
      const note = document.createElement('p');
      note.className = 'favorite-error'; note.setAttribute('role', 'status');
      note.textContent = `Could not confirm favorite: ${error.message}`;
      row.article.append(note);
    }
  }

  function forgetOriginal(id) {
    unlocated.delete(id); if (!unlocated.size) reviewBefore = 0;
    saved.delete(id); draw(id);
  }
  function forget(id) { versions.delete(id); forgetOriginal(id); report(); }
  function failed(reason) { syncError = reason; report(); }
  function reset() {
    resetScroll(); visit?.abort(); jump?.abort(); visit = jump = null; reading = false;
    cursor = before = snapshot = refreshAfter = reviewBefore = 0; paged = loaded = false;
    unlocated.clear();
    supported = null; catchingUp = true; pageError = syncError = jumpError = '';
    messagesElement.classList.remove('supports-favorites');
    versions.clear(); saved.clear(); pending.clear(); results.clear();
    for (const button of messagesElement.querySelectorAll('.favorite-action:disabled, .favorite-action[aria-pressed="true"]')) {
      button.disabled = false; button.setAttribute('aria-pressed', 'false'); setActionLabel(button, 'Add to favorites');
    }
    for (const note of messagesElement.querySelectorAll('.favorite-error')) note.remove();
    status.textContent = ''; more.hidden = true;
  }
  return {query: () => supported === false ? '' : `&after_favorite=${cursor}`, viewChanged, readPage, seedHistory, seedSearch,
    has: id => results.rows.has(id), addStar, toggle, updateRow, forget, failed, reset,
    set, refreshButtons: updateButtons, version: id => versions.get(id), get supported() { return supported === true; },
    get shown() { return supported === true && preferences['show-favorites'] !== false; }, preferenceChanged: results.preferenceChanged};
}
