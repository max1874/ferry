// The poll cursor describes a whole stream. A PUT acknowledges only one ID;
// retain even an unstar's version so that an older poll cannot resurrect it.
function createFavorites({rows, recalled, messagesElement, put, session, reveal}) {
  const page = document.querySelector("#favorites-page"), list = document.querySelector("#favorites-results");
  const status = document.querySelector("#favorites-status");
  const versions = new Map(), summaries = new Map();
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
      summaries.size ? `${summaries.size} favorite${summaries.size === 1 ? "" : "s"}, newest messages first.` : "No favorites yet.";
    if (status.textContent !== text) status.textContent = text;
  }

  function updateSummary(id, append = false) {
    if (page.hidden) return;
    const old = summaries.get(id), message = rows.get(id)?.message;
    if (!message || !versions.get(id)?.favorite) {
      old?.node.remove(); summaries.delete(id); return;
    }
    if (old?.message === message) return;
    const node = messageResultRow(message, "", () => reveal(id));
    if (old) {
      const focused = old.node.contains(document.activeElement);
      old.node.replaceWith(node);
      if (focused) node.querySelector("button").focus({preventScroll: true});
    } else {
      let next = append ? null : list.firstElementChild;
      while (next && summaries.get(next.dataset.messageId).message.sequence > message.sequence) next = next.nextElementSibling;
      list.insertBefore(node, next);
    }
    summaries.set(id, {node, message});
  }

  function viewChanged() {
    summaries.clear(); list.replaceChildren();
    if (page.hidden) return;
    const starred = [...versions.values()].filter(c => c.favorite && rows.has(c.id));
    starred.sort((a, b) => rows.get(b.id).message.sequence - rows.get(a.id).message.sequence);
    for (const c of starred) updateSummary(c.id, true);
    report();
  }

  function updateRow(id) {
    const button = rows.get(id)?.article.querySelector('.favorite-action');
    if (button) {
      const on = versions.get(id)?.favorite === true;
      setActionLabel(button, on ? "Remove from favorites" : "Add to favorites");
      button.setAttribute("aria-pressed", String(on));
    }
    updateSummary(id);
  }

  function valid(c) {
    return c && typeof c.id === "string" && c.id && typeof c.favorite === "boolean" &&
      Number.isSafeInteger(c.sequence) && (c.sequence > 0 || c.sequence === 0 && !c.favorite);
  }

  function merge(c) {
    if (recalled.has(c.id) || (versions.get(c.id)?.sequence ?? -1) >= c.sequence) return;
    versions.set(c.id, c);
    rows.get(c.id)?.article.querySelector(".favorite-error")?.remove();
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

  async function toggle(row, button) {
    const signal = session();
    const {id} = row.message;
    if (!signal || !supported || button.disabled || rows.get(id) !== row) return;
    const favorite = !versions.get(id)?.favorite;
    row.article.querySelector('.favorite-error')?.remove();
    button.disabled = true;
    try {
      const c = await put(id, favorite, signal);
      if (signal.aborted || !supported || rows.get(id) !== row) return;
      if (!valid(c) || c.id !== id || c.favorite !== favorite) throw new Error("Invalid favorite confirmation.");
      merge(c); report();
    } catch (error) {
      if (signal.aborted || rows.get(id) !== row) return;
      const note = document.createElement("p");
      note.className = "favorite-error"; note.setAttribute("role", "status");
      note.textContent = `Could not confirm favorite: ${error.message}`;
      row.article.append(note);
    } finally {
      if (!signal.aborted) button.disabled = false;
    }
  }

  function forget(id) { versions.delete(id); updateSummary(id); report(); }
  function failed(reason) { syncError = reason; report(); }
  function reset() {
    cursor = 0; supported = null; catchingUp = true; syncError = "";
    messagesElement.classList.remove("supports-favorites");
    versions.clear(); summaries.clear(); list.replaceChildren();
    for (const button of messagesElement.querySelectorAll('.favorite-action:disabled, .favorite-action[aria-pressed="true"]')) {
      button.disabled = false;
      button.setAttribute("aria-pressed", "false");
      setActionLabel(button, "Add to favorites");
    }
    for (const note of messagesElement.querySelectorAll('.favorite-error')) note.remove();
    status.textContent = "";
    report();
  }
  return {query: () => supported === false ? "" : `&after_favorite=${cursor}`, viewChanged, readPage, toggle, updateRow, forget, failed, reset};
}
