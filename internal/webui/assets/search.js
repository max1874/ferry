// Each result surface owns only the originals admitted by its own stream. Never
// import a timeline batch: another member may not be starred or match the query.
function createResultList(element) {
  const rows = new Map();
  const layout = fileBatchLayout(element, () => preferences['group-files'], {newestFirst: true});

  function add(message, open, query = '') {
    const row = messageFrame(message);
    row.article.classList.add('message-result');
    if (message.kind === 'text') {
      paintTextMessage(row.article, message);
      const context = lateMatchContext(message.text, query);
      if (context) {
        const note = document.createElement('small');
        note.className = 'match-context'; note.textContent = `Match: ${context}`;
        row.body.before(note);
      }
    }
    const controls = row.controls = document.createElement('div');
    controls.className = 'result-controls';
    const go = document.createElement('button');
    go.type = 'button'; go.className = 'secondary go-to-message'; go.textContent = 'Go to message';
    go.addEventListener('click', open);
    controls.append(go); row.article.append(controls);
    rows.set(message.id, row);
    layout.add(row);
    return row;
  }

  function release(row) {
    for (const figure of row.article.querySelectorAll('.message-image')) disposeFigure(figure);
  }
  function remove(id) {
    const row = rows.get(id);
    if (!row) return;
    release(row); row.article.remove();
    layout.removed(row); rows.delete(id);
  }
  function clear() {
    layout.reset();
    for (const row of rows.values()) release(row);
    rows.clear(); element.replaceChildren(); // Disconnect site cards and thumbnails too.
  }
  function preferenceChanged(id) {
    if (id === 'group-files') layout.refresh();
    if (!['images', 'links', 'auto-youtube-thumbnails'].includes(id)) return;
    for (const {message, body} of rows.values()) {
      if (id === 'images' && message.kind === 'file') displayFile(body, message);
      if (id !== 'images' && message.kind === 'text') renderPreviewText(body, message);
    }
  }
  return {rows, add, remove, clear, preferenceChanged};
}

// Help locate a late hit without truncating the actual message/link tokens.
function lateMatchContext(text, query) {
  if (!query || text.length <= 180) return '';
  const literal = query.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = text.search(new RegExp(literal, 'iu'));
  if (match < 132) return '';
  let start = match - 48, end = Math.min(text.length, match + query.length + 48);
  if (/[\uDC00-\uDFFF]/.test(text[start])) start--;
  if (end < text.length && /[\uDC00-\uDFFF]/.test(text[end])) end++;
  return '…' + text.slice(start, end) + (end < text.length ? '…' : '');
}

function validSearchMessage(m) {
  return m && typeof m.id === "string" && m.id && Number.isSafeInteger(m.sequence) && m.sequence > 0 &&
    (m.kind === "text" && typeof m.text === "string" || m.kind === "file" && typeof m.file?.name === "string");
}

function createMessageSearch({isActive, fetchPage, isStale, goToMessage}) {
  const form = document.querySelector("#search-form");
  const query = document.querySelector("#search-query"), kind = document.querySelector("#search-kind");
  const heading = document.querySelector("#search-heading"), status = document.querySelector("#search-status");
  const actions = document.querySelector("#search-actions"), results = createResultList(document.querySelector("#search-results"));
  const more = document.querySelector("#search-more");
  let submitted = null;

  function render() {
    const s = submitted;
    actions.disabled = Boolean(s?.busy);
    more.hidden = !s?.next;
    status.textContent = s ? [s.notice || (results.rows.size || s.changed ? `${results.rows.size} shown, newest first.` : "No matching messages."),
      s.changed ? "The timeline changed. Search again to refresh these results." : ""].filter(Boolean).join(" ") :
      "Enter text or choose a message type, then search.";
  }

  function leave() {
    submitted?.controller.abort();
    submitted = null;
    results.clear();
    heading.hidden = true;
    heading.textContent = "";
    render();
  }

  // Search stays available while an earlier request is pending. Only this
  // submitted query owns its cursor, including retries of a failed next page.
  async function action(s, notice, work) {
    if (submitted !== s || s.busy || !isActive()) return;
    s.busy = true;
    s.notice = notice;
    render();
    try {
      await work(s.controller.signal);
      s.notice = "";
    } catch (error) {
      s.notice = error.message || "Request failed.";
    } finally {
      if (submitted === s) { s.busy = false; render(); }
    }
  }

  function load(s, before) {
    return action(s, before ? "Loading more results…" : "Searching…", async signal => {
      const page = await fetchPage({q: s.q, kind: s.kind, before, limit: 20}, signal);
      if (signal.aborted) return;
      if (!Array.isArray(page?.messages) || page.messages.length > 20 || typeof page.has_more !== "boolean" ||
          !Number.isSafeInteger(page.next_before) || page.next_before < 0 ||
          (page.has_more ? !page.messages.length || !page.next_before : page.next_before !== 0)) {
        throw new Error("Invalid search page. Try searching again.");
      }
      // Validate the page as a whole before touching the previous results.
      let previous = before || Infinity;
      for (const m of page.messages) {
        if (!validSearchMessage(m) || m.sequence >= previous) {
          throw new Error("Invalid search results. Try searching again.");
        }
        previous = m.sequence;
      }
      if (page.next_before > previous) throw new Error("Invalid search cursor. Try searching again.");
      for (const m of page.messages) {
        if (isStale(m)) { s.changed = true; continue; }
        if (results.rows.has(m.id)) continue;
        const {id, sequence} = m;
        results.add(m, () => action(s, "Finding the message in the timeline…", signal => goToMessage(id, sequence, signal)), s.q);
      }
      s.next = page.has_more ? page.next_before : 0;
    });
  }

  form.addEventListener("submit", event => {
    event.preventDefault();
    if (!isActive()) return;
    leave();
    const q = query.value.trim(); // Preserve literal punctuation and internal spaces.
    if ((!q && kind.value === "all") || new TextEncoder().encode(q).length > 256) {
      status.textContent = !q ? "Enter text or choose a type other than All." : "Search text must be 256 UTF-8 bytes or fewer.";
      query.focus();
      return;
    }
    const s = submitted = {q, kind: kind.value, next: 0, controller: new AbortController()};
    heading.textContent = `Results: ${kind.selectedOptions[0].textContent}${q ? ` · “${q}”` : ""}`;
    heading.hidden = false;
    void load(s, 0);
  });
  more.addEventListener("click", () => { if (submitted?.next) void load(submitted, submitted.next); });

  // Never guess server matching rules after edits. Drop an observed stale
  // hit, and let the user submit again for the authoritative current set.
  function invalidate(id, version = Infinity) {
    const hit = results.rows.get(id);
    if (!hit || version <= editVersion(hit.message)) return;
    results.remove(id);
    submitted.changed = true;
    render();
  }
  render();
  return {leave, reset() { leave(); form.reset(); }, invalidate, has: id => results.rows.has(id), preferenceChanged: results.preferenceChanged};
}
