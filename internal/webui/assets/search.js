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

const SEARCH_KINDS = ['all', 'text', 'link', 'image', 'file', 'media', 'document', 'music', 'voice', 'gif'];

function createMessageSearch({isActive, fetchPage, isStale, goToMessage, hydrate, addStar, tagName, observeProfiles = () => {}, queryChanged = () => {}}) {
  const form = document.querySelector("#search-form");
  const query = document.querySelector("#search-query"), kind = document.querySelector("#search-kind");
  const tagSelect = document.querySelector("#search-tag");
  const heading = document.querySelector("#search-heading"), status = document.querySelector("#search-status");
  const actions = document.querySelector('#search-actions'), list = document.querySelector('#search-results');
  const results = createResultList(list);
  const more = document.querySelector("#search-more");
  let submitted = null;
  const resetScroll = onResultScroll(document.querySelector('#search-page'), list,
    () => isActive() && submitted?.next && !submitted.paging && !submitted.jumping && !submitted.pageNotice,
    () => void load(submitted, submitted.next, true));

  function render() {
    const s = submitted;
    actions.disabled = Boolean(s?.jumping);
    more.disabled = Boolean(s?.paging);
    more.hidden = !s?.next;
    const text = s ? [s.jumpNotice || s.pageNotice || (results.rows.size || s.changed ? `${results.rows.size} shown, newest first.` : "No matching messages."),
      s.changed ? "The timeline changed. Search again to refresh these results." : ""].filter(Boolean).join(" ") :
      "Enter text or choose a message type, then search.";
    if (status.textContent !== text) status.textContent = text;
  }

  function leave() {
    resetScroll(); submitted?.controller.abort();
    submitted = null;
    results.clear();
    heading.hidden = true;
    heading.textContent = "";
    render();
  }

  // Search stays available while an earlier request is pending. Only this
  // submitted query owns its cursor, including retries of a failed next page.
  async function action(s, paging, notice, work) {
    const busy = paging ? 'paging' : 'jumping', feedback = paging ? 'pageNotice' : 'jumpNotice';
    if (submitted !== s || s[busy] || !isActive()) return;
    resetScroll(); s[busy] = true;
    s[feedback] = notice;
    render();
    try {
      await work(s.controller.signal);
      s[feedback] = '';
    } catch (error) {
      s[feedback] = error.message || 'Request failed.';
    } finally {
      if (submitted === s) { s[busy] = false; render(); }
    }
  }

  function load(s, before, quiet = false) {
    return action(s, true, quiet ? '' : before ? 'Loading more results…' : 'Searching…', async signal => {
      const page = await fetchPage({q: s.q, kind: s.kind, ...(s.tag && {tag: s.tag}), before, limit: RESULT_PAGE_SIZE}, signal);
      if (signal.aborted || !isActive()) return;
      validateResultPage(page, before, 'search');
      observeProfiles(page.messages);
      const restore = before ? resultAnchor(list) : null;
      hydrate(page); // Hit versions, not a poll checkpoint.
      for (const m of page.messages) {
        if (isStale(m)) { s.changed = true; continue; }
        if (results.rows.has(m.id)) continue;
        const {id, sequence} = m;
        const context = m.kind === 'text' ? lateMatchContext(m.text, s.q) : '';
        const row = results.add(m, () => action(s, false, "Finding the message in the timeline…", signal => goToMessage(id, sequence, signal)), context);
        addStar(row);
      }
      s.next = page.next_before;
      restore?.();
    });
  }

  form.addEventListener('input', queryChanged);
  form.addEventListener("submit", event => {
    event.preventDefault();
    if (!isActive()) return;
    leave();
    const q = query.value.trim(); // Preserve literal punctuation and internal spaces.
    const tag = tagSelect.value; // Only a tag available in this timeline.
    if (tag && !tagName(tag)) { status.textContent = 'Choose a tag from the list.'; tagSelect.focus(); return; }
    // The same categories and wire values as the timeline filter. Only All without a tag needs text.
    if (!SEARCH_KINDS.includes(kind.value) || (!q && !tag && kind.value === "all") || new TextEncoder().encode(q).length > 256) {
      status.textContent = !SEARCH_KINDS.includes(kind.value) ? "Choose a message type from the list." :
        !q ? "Enter text or choose a type other than All." : "Search text must be 256 UTF-8 bytes or fewer.";
      query.focus();
      return;
    }
    const s = submitted = {q, kind: kind.value, tag, next: 0, controller: new AbortController()};
    heading.textContent = `Results: ${kind.selectedOptions[0].textContent}${tag ? ` · Tag: ${tagName(tag)}` : ""}${q ? ` · “${q}”` : ""}`;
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
  return {leave, reset() { leave(); form.reset(); }, invalidate, row: id => results.rows.get(id), preferenceChanged: results.preferenceChanged,
    get tag() { return submitted?.tag || ''; }, has: id => results.rows.has(id),
    markChanged() { if (submitted && !submitted.changed) { submitted.changed = true; render(); } }};
}
