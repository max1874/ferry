// Measure in CSS pixels, not row counts: a phone, a tall attachment and a
// collapsed batch have very different visible windows. Merely measuring this
// band never requests anything. The caller re-baselines after app-driven moves.
function createHistoryPrefetch({measure, canLoad, load}) {
  let last = null;
  const sync = () => (last = measure());
  function approaching(position, travel) {
    if (position && position.y - travel <= 1.5 * position.viewport && canLoad()) load();
  }
  return {
    sync,
    upward(travel) { if (travel > 0) approaching(sync(), travel); },
    scrolled() {
      // The native scrollbar and touch momentum need not dispatch wheel,
      // pointer or touchmove to the page. Require actual upward travel on an
      // unchanged layout; a mount, resize or shrinking document isn't travel.
      const old = last, now = sync();
      if (old && now && now.y < old.y && now.viewport === old.viewport && now.extent === old.extent) approaching(now, 0);
    },
  };
}

function historyAnchor(nodes, edge, scrollBy) {
  // Prefer the first readable original/tile; a collapsed batch anchors to its
  // summary. Capture at commit, not at request time (including a slow read).
  for (const node of nodes) {
    const box = node.getBoundingClientRect();
    if (!box.height || box.bottom <= edge) continue;
    return {node, restore() {
      if (!node.isConnected) return;
      // Native scroll anchoring may already have compensated for some or all
      // of the inserted height. Correct the residual, not the document height.
      const delta = node.getBoundingClientRect().top - box.top;
      if (delta) scrollBy(delta);
    }};
  }
}

// A poll can edit thousands of old, unmounted originals. A version floor is
// enough to reject a late snapshot; do not retain those text bodies. Only an
// edit *ahead of the creation cursor* is waiting for a specific future row.
// Bound even that overlap: a cache miss re-reads the same page, never skips it.
function createTimelineEdits(version, loaded, recalled, aheadLimit = 50) {
  const floors = new Map(), ahead = new Map();
  const floor = id => floors.get(id) || 0;
  function observe(m, creationCursor) {
    if (version(m) <= floor(m.id)) return false;
    floors.set(m.id, version(m));
    ahead.delete(m.id);
    if (m.sequence > creationCursor) {
      ahead.set(m.id, m);
      if (ahead.size > aheadLimit) ahead.delete(ahead.keys().next().value);
    }
    return true;
  }
  function reconcile(page, apply) {
    if (!Array.isArray(page?.messages)) return true; // The reader validates the envelope.
    const edits = new Map((page.edited_messages || []).map(m => [m.id, m]));
    const recalls = new Set(page.retracted_ids || []);
    const messages = [];
    for (const m of page.messages) {
      let best = m;
      const fileMenu = m?.kind === 'file' && m.agent === true;
      if ((m?.kind === 'text' || fileMenu) && !recalled.has(m.id) && !recalls.has(m.id)) {
        for (const candidate of [loaded(m.id), ahead.get(m.id), edits.get(m.id)]) {
          if (candidate?.id === m.id && candidate.kind === m.kind && (fileMenu ? candidate.agent === true : typeof candidate.text === 'string') &&
              version(candidate) > version(best)) best = candidate;
        }
        if (version(best) < floor(m.id)) return false;
      }
      // Preserve the identity, placement and sender of the creation row.
      if (apply) messages.push(best === m ? m : {...m, ...(!fileMenu && {text:best.text}), edit_sequence: version(best), edited_by: best.edited_by, reply_markup: best.reply_markup});
    }
    if (apply) page.messages = messages;
    return true;
  }
  const stale = () => new Error('A message changed while this page was loading. Retry to read the current page.');
  return {
    observe, floor, pending: id => ahead.get(id),
    commit(page) { if (!reconcile(page, true)) throw stale(); },
    async read(fetchPage, signal) {
      // Overlap with a newer poll is recoverable with a fresh atomic snapshot
      // (or exact forward lookup). No per-request backlog of edit bodies.
      for (let i = 0; i < 2; i++) {
        signal.throwIfAborted();
        const page = await fetchPage(); signal.throwIfAborted();
        if (reconcile(page, false)) return page;
      }
      throw stale(); // Existing boundary remains available, including on further contention/failure.
    },
    advanced(cursor) { for (const [id, m] of ahead) if (m.sequence <= cursor) ahead.delete(id); },
    forget(id) { floors.delete(id); ahead.delete(id); },
    clear() { floors.clear(); ahead.clear(); },
  };
}

// History walks backwards through live originals. Its watermarks describe the
// whole timeline, not this page: only the opening snapshot may seed the feed.
function createTimelinePager({session, read, favoriteQuery, applyHistory, applyFeed, changed, failed, captureAnchor}) {
  const HISTORY = 50, FEED = 200;
  let mode = 'opening', before = 0, paused = false, initialized = false;
  let creation = 0, recall = 0, edit = 0;
  let feed = null, older = null;
  const integer = n => Number.isSafeInteger(n) && n >= 0;

  function validate(page, boundary) {
    validateResultPage(page, boundary, 'timeline history'); // Same descending seek contract as Search and Favorites.
    if (![page.next_cursor, page.next_retraction_cursor, page.next_edit_cursor, page.next_favorite_cursor].every(integer) ||
        page.messages.some(m => m.sequence > page.next_cursor || (m.edit_sequence || 0) > page.next_edit_cursor)) {
      throw new Error('Invalid timeline history watermarks.');
    }
    // applyHistory calls favorites.seedHistory to validate all per-ID versions before mounting any rows.
  }

  async function load(back, manual) {
    const owner = session();
    if (!owner || owner.aborted || (back ? !before || older : feed || paused && !manual)) return;
    const request = new AbortController(), {signal} = request, abort = () => request.abort();
    if (back) older = request; else feed = request;
    owner.addEventListener('abort', abort, {once: true});
    const current = () => !signal.aborted && owner === session();
    let drain = false, restore;
    changed();
    try {
      if (back || mode === 'opening') {
        const page = await read(`/api/v1/messages?history=timeline&limit=${HISTORY}${back ? `&before=${before}` : ''}`, signal);
        if (!current()) return;
        validate(page, back ? before : 0);
        if (back) restore = captureAnchor();
        applyHistory(page, !back);
        before = page.next_before;
        if (!back) {
          mode = 'live'; initialized = true;
          creation = page.next_cursor; recall = page.next_retraction_cursor; edit = page.next_edit_cursor;
        }
        return;
      }
      const limit = mode === 'legacy' ? HISTORY : FEED;
      const page = await read(`/api/v1/messages?after=${creation}&after_retraction=${recall}&after_edit=${edit}${favoriteQuery()}&limit=${limit}${mode === 'live' ? '&live_only=1' : ''}`, signal);
      if (!current()) return;
      if (!Array.isArray(page?.messages) || !integer(page.next_cursor) || page.next_cursor < creation ||
          page.messages.length > limit || (mode === 'live' && (!Array.isArray(page.retracted_ids) || !Array.isArray(page.edited_messages) ||
            !Array.isArray(page.favorite_changes) || !integer(page.next_retraction_cursor) || page.next_retraction_cursor < recall ||
            !integer(page.next_edit_cursor) || page.next_edit_cursor < edit))) throw new Error('Invalid timeline feed page.');
      const more = (page.messages.length === limit && page.next_cursor > creation) ||
        (page.retracted_ids?.length === limit && page.next_retraction_cursor > recall) ||
        (page.edited_messages?.length === limit && page.next_edit_cursor > edit);
      const moreStars = applyFeed(page, limit, more);
      initialized = true;
      creation = page.next_cursor; recall = page.next_retraction_cursor || 0; edit = page.next_edit_cursor || 0;
      if (mode === 'legacy') {
        // No latest-page endpoint. Read from the beginning only one bounded
        // page at a time; timers cannot walk a large legacy store. Once all
        // streams catch up, their cursors are ordinary live checkpoints.
        paused = more || moreStars;
        if (!paused) mode = 'legacy-live';
      } else drain = more || moreStars;
    } catch (error) {
      if (current() && error.name !== 'AbortError') failed(error.message, back);
    } finally {
      owner.removeEventListener('abort', abort);
      if (back ? older === request : feed === request) {
        if (back) older = null; else feed = null;
        changed(); restore?.();
      }
    }
    if (drain && current()) void load(false, false);
  }

  function leave() {
    older?.abort(); older = null;
    if (paused) { feed?.abort(); feed = null; } // A manually requested legacy page also belongs to chat.
    changed();
  }
  function invalidate() { feed?.abort(); feed = null; before = 0; paused = false; leave(); }
  return {
    poll: () => load(false, false), more: () => paused ? load(false, true) : load(true, true),
    leave, cleared() { if (mode === 'legacy') mode = 'legacy-live'; invalidate(); },
    reset(supportsHistory = true) { initialized = false; mode = supportsHistory ? 'opening' : 'legacy'; creation = recall = edit = 0; invalidate(); },
    get before() { return before; }, get paused() { return paused; }, get busy() { return paused ? !!feed : !!older; },
    originalPath(sequence) { return `/api/v1/messages?after=${sequence - 1}&limit=1${mode === 'live' ? '&live_only=1' : ''}`; },
    get liveOnly() { return mode === 'live'; }, get opening() { return !initialized; },
  };
}
