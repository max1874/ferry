// The poll cursor describes a whole stream. A PUT acknowledges only one ID;
// retain even an unstar's version so that an older poll cannot resurrect it.
function createFavorites({rows, recalled, messagesElement, put, session, reveal}) {
  const page = document.querySelector("#favorites-page"), list = document.querySelector("#favorites-results");
  const status = document.querySelector("#favorites-status");
  const versions = new Map(), pending = new Set(), results = createResultList(list);
  let cursor = 0, supported = null, catchingUp = true, syncError = "";

  function report() {
    if (page.hidden) return;
    let missing = false;
    for (const change of versions.values()) {
      if (change.favorite && !rows.has(change.id)) { missing = true; break; }
    }
    const text = supported === false ? "This server does not support favorites." :
      syncError ? `Could not sync favorites: ${syncError}` :
      catchingUp || missing ? "Catching up with the timeline…" :
      results.rows.size ? `${results.rows.size} favorite${results.rows.size === 1 ? "" : "s"}, newest messages first.` : "No favorites yet.";
    if (status.textContent !== text) status.textContent = text;
  }

  function updateResult(id) {
    if (page.hidden) return;
    const old = results.rows.get(id), original = rows.get(id);
    if (!original || !versions.get(id)?.favorite) return results.remove(id);
    const {message} = original;
    if (old) {
      if (old.message !== message) {
        old.message = message;
        paintTextMessage(old.article, message); // Edits are text-only; keep the jump and focus.
      }
      return;
    }
    const result = results.add(message, () => reveal(id));
    const unstar = result.unstar = document.createElement('button');
    unstar.type = 'button'; unstar.className = 'secondary unstar';
    setActionLabel(unstar, 'Remove from favorites');
    unstar.append(createIcon(ACTION_ICON_PATHS.favorite, 'action-icon'));
    const star = original.article.querySelector('.favorite-action');
    unstar.disabled = pending.has(id);
    unstar.addEventListener('click', () => {
      if (results.rows.get(id) === result && versions.get(id)?.favorite) void toggle(original, star);
    });
    result.controls.append(unstar);
  }

  function viewChanged() {
    results.clear();
    if (page.hidden) return;
    const starred = [...versions.values()].filter(c => c.favorite && rows.has(c.id));
    starred.sort((a, b) => rows.get(b.id).message.sequence - rows.get(a.id).message.sequence);
    for (const c of starred) updateResult(c.id);
    report();
  }

  function updateRow(id) {
    const button = rows.get(id)?.article.querySelector('.favorite-action');
    if (button) {
      const on = versions.get(id)?.favorite === true;
      setActionLabel(button, on ? "Remove from favorites" : "Add to favorites");
      button.setAttribute("aria-pressed", String(on));
      button.disabled = pending.has(id);
    }
    updateResult(id);
  }

  function valid(c) {
    return c && typeof c.id === "string" && c.id && typeof c.favorite === "boolean" &&
      Number.isSafeInteger(c.sequence) && (c.sequence > 0 || c.sequence === 0 && !c.favorite);
  }

  function merge(c) {
    if (recalled.has(c.id) || (versions.get(c.id)?.sequence ?? -1) >= c.sequence) return;
    versions.set(c.id, c);
    rows.get(c.id)?.article.querySelector(".favorite-error")?.remove();
    results.rows.get(c.id)?.article.querySelector('.favorite-error')?.remove();
    updateRow(c.id);
  }

  function readPage(payload, limit, otherStreamsHaveMore) {
    if (supported === false) return false;
    const changes = payload.favorite_changes, next = payload.next_favorite_cursor;
    if (changes === undefined && next === undefined) {
      reset(); supported = false; report(); return false;
    }
    if (!Array.isArray(changes) || changes.length > limit || !Number.isSafeInteger(next) || next < cursor) {
      failed("Invalid favorites page from server."); return false;
    }
    let previous = cursor;
    for (const c of changes) {
      if (!valid(c) || c.sequence <= previous || c.sequence > next) {
        failed("Invalid favorite changes from server."); return false;
      }
      previous = c.sequence;
    }
    supported = true;
    messagesElement.classList.add("supports-favorites");
    for (const c of changes) merge(c);
    cursor = next;
    const more = changes.length === limit;
    catchingUp = more || otherStreamsHaveMore;
    syncError = ""; report();
    return more;
  }

  // Search can contain originals not loaded in the timeline yet. The shared
  // mutation belongs to the ID/session, never to a particular mounted button.
  async function set(id, favorite, before, signal, requestSignal = signal) {
    const current = () => signal && !signal.aborted && session() === signal && supported && !recalled.has(id);
    if (!current()) throw new Error('Message no longer available.');
    if (pending.has(id)) throw new Error('Another favorite change is in progress.');
    if (!!versions.get(id)?.favorite === favorite) return;
    if (versions.get(id) !== before) throw new Error('Favorite changed. Review its current state.');
    pending.add(id);
    const busy = value => {
      const button = rows.get(id)?.article.querySelector('.favorite-action');
      if (button) button.disabled = value;
      const result = results.rows.get(id);
      if (result) result.unstar.disabled = value;
    };
    busy(true);
    try {
      const c = await put(id, favorite, requestSignal);
      requestSignal.throwIfAborted();
      if (!current()) throw new Error('Favorite no longer available.');
      if (!valid(c) || c.id !== id || c.favorite !== favorite) throw new Error('Invalid favorite confirmation.');
      merge(c); report();
    } finally {
      if (session() === signal) { pending.delete(id); busy(false); }
    }
  }

  async function toggle(row, button) {
    const signal = session();
    const {id} = row.message;
    const current = () => signal && !signal.aborted && session() === signal && supported && rows.get(id) === row;
    if (!current() || button.disabled) return;
    const before = versions.get(id), favorite = !before?.favorite;
    if (!favorite) {
      if (!window.confirm('Remove this favorite for all devices? The message will stay in the timeline.')) return;
      // Confirmation belongs to this session, original and star version only.
      if (!current() || button.disabled || versions.get(id) !== before) return;
    }
    row.article.querySelector('.favorite-error')?.remove();
    const result = results.rows.get(id);
    result?.article.querySelector('.favorite-error')?.remove();
    try {
      await set(id, favorite, before, signal);
    } catch (error) {
      if (!current()) return;
      for (const container of [row.article, results.rows.get(id)?.article]) {
        if (!container) continue;
        const note = document.createElement("p");
        note.className = "favorite-error"; note.setAttribute("role", "status");
        note.textContent = `Could not confirm favorite: ${error.message}`;
        container.append(note);
      }
    }
  }

  function forget(id) { versions.delete(id); updateResult(id); report(); }
  function failed(reason) { syncError = reason; report(); }
  function reset() {
    cursor = 0; supported = null; catchingUp = true; syncError = "";
    messagesElement.classList.remove("supports-favorites");
    versions.clear(); pending.clear(); results.clear();
    for (const button of messagesElement.querySelectorAll('.favorite-action:disabled, .favorite-action[aria-pressed="true"]')) {
      button.disabled = false;
      button.setAttribute("aria-pressed", "false");
      setActionLabel(button, "Add to favorites");
    }
    for (const note of messagesElement.querySelectorAll('.favorite-error')) note.remove();
    status.textContent = "";
    report();
  }
  return {query: () => supported === false ? "" : `&after_favorite=${cursor}`, viewChanged, readPage, toggle, updateRow, forget, failed, reset,
    set, version: id => versions.get(id), get supported() { return supported === true; }, preferenceChanged: results.preferenceChanged};
}
