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
      if (apply) messages.push(best === m ? m : {...m, ...(!fileMenu && {text:best.text, dismissed_previews:best.dismissed_previews}), edit_sequence: version(best), edited_by: best.edited_by, edited_by_display_name: best.edited_by_display_name, reply_markup:best.reply_markup});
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
