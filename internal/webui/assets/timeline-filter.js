// An in-place category is a server search, not a predicate on loaded chat rows.
// Each visit owns its exclusive cursor, reads and mounted previews. Only an
// explicit category change/refresh, More or user scroll starts a page read.
function createTimelineFilter({isActive, fetchPage, isStale, hydrate, reveal}) {
  const panel = document.getElementById('timeline-filter-panel'), list = document.getElementById('timeline-filter-results');
  const select = document.getElementById('timeline-filter');
  const status = document.getElementById('timeline-filter-status'), more = document.getElementById('timeline-filter-more');
  const refresh = document.getElementById('timeline-filter-refresh');
  const results = createResultList(list, {flat: true});
  let visit = null;
  const current = s => s && s === visit && !s.controller.signal.aborted && isActive();
  const resetScroll = onResultScroll(panel, list,
    () => current(visit) && visit.next && !visit.loading && !visit.jumping && !visit.pageError,
    () => void load(visit));

  function render(s) {
    const count = results.rows.size;
    const note = s.jumping ? 'Finding the original message…' : s.pageError || s.jumpError ||
      (s.loading ? 'Loading messages…' : count ? `${count} shown, newest first.` : s.next ? 'No matching messages on these pages.' : 'No matching messages.');
    const text = note + (s.changed ? ' The timeline changed. Refresh to check for matches.' : '');
    if (text !== status.textContent) status.textContent = text;
    more.hidden = !s.next;
    more.disabled = s.loading || s.jumping;
    refresh.hidden = !s.changed && !(s.pageError && !s.next);
  }

  async function open(s, m) {
    if (!current(s) || s.jumping || document.hidden || document.querySelector('dialog[open]')) return;
    const admitted = () => current(s) && !document.hidden && !document.querySelector('dialog[open]') && results.rows.get(m.id)?.message === m;
    if (!admitted()) return;
    resetScroll(); s.jumping = true; s.jumpError = ''; render(s);
    try {
      await FerryExport.bounded(s.controller.signal, signal => reveal(m.id, m.sequence, signal, admitted, editVersion(m)));
    } catch (error) {
      if (!current(s)) return;
      if (error.name === 'NotFoundError' && admitted()) invalidate(m.id);
      s.jumpError = error.message;
    } finally { if (current(s)) { s.jumping = false; render(s); } }
  }

  async function load(s) {
    if (!current(s) || s.loading || s.jumping || document.hidden) return;
    resetScroll(); s.loading = true; s.pageError = s.jumpError = ''; render(s);
    try {
      const page = await FerryExport.bounded(s.controller.signal, signal => fetchPage({kind: s.kind, limit: RESULT_PAGE_SIZE, before: s.next}, signal));
      if (!current(s)) return;
      validateResultPage(page, s.next, 'filtered timeline');
      hydrate(page);
      for (const m of page.messages) {
        if (isStale(m)) { s.changed = true; continue; }
        if (!results.rows.has(m.id)) results.add(m, () => void open(s, m));
      }
      s.next = page.next_before;
    } catch (error) {
      if (current(s)) s.pageError = `Could not load messages: ${error.message}`;
    } finally { if (current(s)) { s.loading = false; render(s); } }
  }

  function reset() {
    visit?.controller.abort(); visit = null; resetScroll();
    panel.hidden = true; results.clear(); status.textContent = '';
    refresh.hidden = more.hidden = true;
  }
  function show(kind) {
    reset();
    visit = {kind, controller: new AbortController(), next: 0};
    panel.hidden = false;
    window.scrollTo({top: 0, behavior: 'instant'});
    void load(visit);
  }
  function invalidate(id, version = Infinity) {
    const hit = results.rows.get(id);
    if (!hit || editVersion(hit.message) >= version) return;
    const hadFocus = hit.article.contains(document.activeElement);
    results.remove(id); visit.changed = true; render(visit);
    if (hadFocus) select.focus({preventScroll: true});
  }
  more.addEventListener('click', () => { if (visit?.next) void load(visit); });
  refresh.addEventListener('click', () => {
    if (!current(visit) || document.hidden) return;
    select.focus({preventScroll: true}); // Refresh disappears when its new visit starts.
    show(visit.kind);
  });
  return {show, reset, invalidate, get kind() { return visit?.kind || 'all'; }, has: id => results.rows.has(id),
    markChanged() { if (current(visit) && !visit.changed) { visit.changed = true; render(visit); } },
    preferenceChanged: results.preferenceChanged,
    feedChanged(page) {
      // Tag membership changes arrive as tag changes, not as new rows.
      if (!visit || visit.changed || visit.kind.startsWith('tag:')) return;
      // An edit can introduce a link into a previously non-matching message.
      // Leave exact membership (including attachment classifications) to the server.
      const links = visit.kind === 'link';
      if (links && page.edited_messages?.length || page.messages.some(m => m.kind === (links ? 'text' : 'file'))) {
        visit.changed = true; render(visit);
      }
    },
  };
}
