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

const RESULT_PAGE_SIZE = 50;
const SEARCH_KINDS = ['all', 'media', 'document', 'link', 'music', 'voice', 'gif'];

// Both result streams use the last presented creation sequence as an exclusive cursor.
function validateResultPage(page, before, name) {
  if (!Array.isArray(page?.messages) || page.messages.length > RESULT_PAGE_SIZE || typeof page.has_more !== 'boolean') {
    throw new Error(`Invalid ${name} page. Update the server or try again.`);
  }
  const ids = new Set();
  let previous = before || Infinity;
  for (const m of page.messages) {
    if (!validSearchMessage(m) || m.sequence >= previous || ids.has(m.id)) throw new Error(`Invalid ${name} results.`);
    previous = m.sequence;
    ids.add(m.id);
  }
  if (page.has_more ? !ids.size || page.next_before !== previous : page.next_before !== 0) {
    throw new Error(`Invalid ${name} cursor. Try again.`);
  }
}

// Result views scroll the window. Geometry alone (including mount, native
// anchoring and image layout) must never start a request. Consume one downward
// input only after actual travel; More remains available on a short page.
function onResultScroll(page, list, ready, load) {
  let from = null, touchY = null, lastY = window.scrollY, extent = 0;
  function reset() { from = touchY = null; lastY = window.scrollY; }
  // Composited scrolling can move scrollY *before* the passive wheel listener
  // runs. Use the previous scroll event's position, not only the current one.
  function arm(down) {
    from = down && !page.hidden && ready() && !document.hidden && !document.querySelector('dialog[open]') ? Math.min(lastY, window.scrollY) : null;
    if (from !== null) extent = document.documentElement.scrollHeight;
  }
  page.addEventListener('wheel', e => arm(!e.ctrlKey && e.deltaY > 0), {passive:true});
  page.addEventListener('touchstart', e => { from = null; touchY = e.touches[0]?.clientY; }, {passive:true});
  page.addEventListener('touchmove', e => {
    const y = e.touches[0]?.clientY; arm(e.touches.length === 1 && touchY !== null && y < touchY); touchY = y;
  }, {passive:true});
  window.addEventListener('keydown', e => {
    if (e.defaultPrevented || (e.target !== document.body && !page.contains(e.target) && !e.target.closest?.('#sidebar')) ||
        e.target.closest?.('input,textarea,select,dialog,[contenteditable="true"]')) return;
    arm(['PageDown','End','ArrowDown'].includes(e.key) || e.key === ' ' && !e.shiftKey && !e.target.closest?.('button,a'));
  });
  // The window scrollbar belongs to the root, not the result list. Pressing
  // or dragging its thumb arms direction detection just like keyboard travel.
  function scrollbar(e) {
    if (e.target === document.documentElement && e.buttons === 1 &&
        (e.clientX >= document.documentElement.clientWidth - 1 || e.clientX <= 1)) arm(true);
  }
  window.addEventListener('pointerdown', scrollbar, {passive:true});
  window.addEventListener('pointermove', scrollbar, {passive:true});
  window.addEventListener('scroll', () => {
    lastY = window.scrollY;
    if (from === null) return;
    if (extent !== document.documentElement.scrollHeight || page.hidden || !ready()) return reset();
    if (lastY <= from) return;
    if (list.getBoundingClientRect().bottom - window.innerHeight > 1.25 * window.innerHeight) return;
    reset(); load();
  }, {passive:true});
  window.addEventListener('scrollend', reset);
  window.addEventListener('blur', reset);
  return reset;
}

// Usually the entire page appends below the reader. If an older file joins
// an already mounted group, preserve the article visible at commit time (the
// user may have scrolled farther while awaiting the response).
function resultAnchor(list) {
  for (const el of list.querySelectorAll('summary, article.message')) {
    const rect = el.getBoundingClientRect();
    if (!rect.height || rect.bottom <= 0 || rect.top >= window.innerHeight) continue;
    return () => {
      const delta = el.getBoundingClientRect().top - rect.top;
      if (el.isConnected && delta) window.scrollBy({top:delta, behavior:'instant'});
    };
  }
}

function createMessageSearch({isActive, fetchPage, isStale, goToMessage, hydrate, addStar, tagName}) {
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

  form.addEventListener("submit", event => {
    event.preventDefault();
    if (!isActive()) return;
    leave();
    const q = query.value.trim(); // Preserve literal punctuation and internal spaces.
    const tag = tagSelect.value; // Only a tag available in this timeline.
    if (tag && !tagName(tag)) { status.textContent = "Choose a tag from the list."; tagSelect.focus(); return; }
    // The same categories and wire values as the timeline filter. Only All without a tag needs text.
    if (!SEARCH_KINDS.includes(kind.value) || (!q && !tag && kind.value === "all") || new TextEncoder().encode(q).length > 256) {
      status.textContent = !SEARCH_KINDS.includes(kind.value) ? "Choose a message type from the list." :
        !q ? "Enter text or choose a type other than All messages." : "Search text must be 256 UTF-8 bytes or fewer.";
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
