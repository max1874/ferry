// Result lists show inert summaries. Only the timeline owns message controls,
// attachment observers and link cards. All message/user content is plain text.
function messageResultRow(message, query, open) {
  const row = document.createElement("li");
  row.className = "message-result";
  row.dataset.messageId = message.id;
  const meta = document.createElement("div");
  meta.className = "result-meta";
  const time = document.createElement("time");
  time.dateTime = message.created_at;
  time.textContent = new Date(message.created_at).toLocaleString();
  meta.append(message.sender_name, " · ", time);
  if (message.edited_by) meta.append(` · Edited by ${message.edited_by}`);
  const snippet = document.createElement("p");
  snippet.className = "result-snippet";
  if (message.kind === "file") {
    snippet.textContent = message.file.name;
  } else {
    // Center enough context on a late match, rather than always truncating
    // before the words the user is trying to find.
    const text = message.text;
    // Unicode simple folding, without changing the original string's offsets.
    const literal = query.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    const match = query ? text.search(new RegExp(literal, "iu")) : 0;
    let start = Math.max(0, match - 48);
    let end = Math.min(text.length, start + Math.max(180, query.length + 96));
    if (start && /[\uDC00-\uDFFF]/.test(text[start])) start--;
    if (end < text.length && /[\uDC00-\uDFFF]/.test(text[end])) end++;
    snippet.textContent = (start ? "…" : "") + text.slice(start, end) + (end < text.length ? "…" : "");
  }
  const button = document.createElement("button");
  button.type = "button";
  button.className = "secondary go-to-message";
  button.textContent = "Go to message";
  button.addEventListener("click", open);
  row.append(meta, snippet, button);
  return row;
}

function validSearchMessage(m) {
  return m && typeof m.id === "string" && m.id && Number.isSafeInteger(m.sequence) && m.sequence > 0 &&
    (m.kind === "text" && typeof m.text === "string" || m.kind === "file" && typeof m.file?.name === "string");
}

function createMessageSearch({isActive, fetchPage, isStale, goToMessage}) {
  const form = document.querySelector("#search-form");
  const query = document.querySelector("#search-query"), kind = document.querySelector("#search-kind");
  const heading = document.querySelector("#search-heading"), status = document.querySelector("#search-status");
  const actions = document.querySelector("#search-actions"), results = document.querySelector("#search-results");
  const more = document.querySelector("#search-more");
  let submitted = null;

  function render() {
    const s = submitted;
    actions.disabled = Boolean(s?.busy);
    more.hidden = !s?.next;
    status.textContent = s ? [s.notice || (s.rows.size || s.changed ? `${s.rows.size} shown, newest first.` : "No matching messages."),
      s.changed ? "The timeline changed. Search again to refresh these results." : ""].filter(Boolean).join(" ") :
      "Enter text or choose a message type, then search.";
  }

  function leave() {
    submitted?.controller.abort();
    submitted = null;
    results.replaceChildren();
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
        if (s.rows.has(m.id)) continue;
        const {id, sequence} = m;
        const node = messageResultRow(m, s.q, () => action(s, "Finding the message in the timeline…", signal => goToMessage(id, sequence, signal)));
        s.rows.set(m.id, {node, version: m.edit_sequence || 0});
        results.append(node);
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
    const s = submitted = {q, kind: kind.value, next: 0, rows: new Map(), controller: new AbortController()};
    heading.textContent = `Results: ${kind.selectedOptions[0].textContent}${q ? ` · “${q}”` : ""}`;
    heading.hidden = false;
    void load(s, 0);
  });
  more.addEventListener("click", () => { if (submitted?.next) void load(submitted, submitted.next); });

  // Never guess server matching rules after edits. Drop an observed stale
  // hit, and let the user submit again for the authoritative current set.
  function invalidate(id, version = Infinity) {
    const hit = submitted?.rows.get(id);
    if (!hit || version <= hit.version) return;
    hit.node.remove();
    submitted.rows.delete(id);
    submitted.changed = true;
    render();
  }
  render();
  return {leave, reset() { leave(); form.reset(); }, invalidate};
}
