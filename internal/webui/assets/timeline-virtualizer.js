// The loaded message model outlives its DOM window. A spacer occupies the exact
// article slot, including a member of a large photo/file grid; a batch shell is
// never the eviction unit. Presentation owners release only transient resources
// in suspend(), then requeue that same presentation in resume().
function createTimelineVirtualizer(list, {
  nodes, beforeSuspend, suspend, resume, changed, visible = () => true, enabled = () => true,
  pinned = () => false, overscan = () => Math.max(600, window.innerHeight),
} = {}) {
  const entries = new Map(), placeholders = new WeakMap(), revealPins = new Set();
  const lifetime = new AbortController();
  let frame = 0, depth = 0, measuring = false, disposed = false, lastWidth = 0;

  function source() { return [...nodes()].filter(node => node instanceof HTMLElement); }
  function location(article) {
    const spacer = entries.get(article)?.spacer;
    return spacer?.isConnected ? spacer : article;
  }
  function resolve(node) { return placeholders.get(node) || node; }
  function articles(root = list) {
    const live = new Set(source());
    return [...root.querySelectorAll('article.message, [data-timeline-spacer]')]
      .map(resolve).filter(node => live.has(node));
  }
  function shown() {
    return !disposed && visible() && !document.hidden && list.isConnected &&
      !list.closest('[hidden]') && list.getClientRects().length > 0;
  }
  function selectionPins(article) {
    const selection = document.getSelection();
    if (!selection || selection.isCollapsed) return false;
    for (let i = 0; i < selection.rangeCount; i++) {
      if (selection.getRangeAt(i).intersectsNode(article)) return true;
    }
    return false;
  }
  function isPinned(article) {
    return revealPins.has(article) || pinned(article) || article.contains(document.activeElement) ||
      article.matches('.context-target') || !!location(article).closest('.file-batch.context-target') ||
      !!article.querySelector('.message-editor, .recall-choice:checked, iframe, [data-virtualization-pinned]') ||
      selectionPins(article) || [...article.querySelectorAll('audio, video')].some(media => !media.paused && !media.ended);
  }
  function anchor() {
    // Keep the first visible row (or collapsed summary) at the same pixel while
    // responsive remeasurement or a restored preview changes heights above it.
    const candidates = list.querySelectorAll('article.message, [data-timeline-spacer], .file-batch > summary');
    for (const node of candidates) {
      const rect = node.getBoundingClientRect();
      if (rect.height && rect.bottom > 0 && rect.top < window.innerHeight) {
        const item = resolve(node), top = rect.top;
        return () => {
          const current = location(item);
          if (!current.isConnected || !shown()) return;
          const delta = current.getBoundingClientRect().top - top;
          if (Math.abs(delta) > .25) window.scrollBy({top: delta, behavior: 'instant'});
        };
      }
    }
    return () => {};
  }
  function collect() {
    const rows = source(), live = new Set(rows);
    for (const [article, entry] of entries) if (!live.has(article)) {
      entry.spacer?.remove();
      entries.delete(article);
      revealPins.delete(article);
    }
    for (const article of rows) if (!entries.has(article)) {
      entries.set(article, {article, spacer: null, suspended: false, height: 0});
    }
    return rows;
  }
  function mount(entry) {
    const {article, spacer} = entry;
    if (!spacer?.isConnected) return;
    // Sender runs can change while this row is outside the DOM window.
    for (const name of ['sender-row', 'run-start']) article.classList.toggle(name, spacer.classList.contains(name));
    spacer.replaceWith(article);
    entry.spacer = null;
  }
  function activate(entry) {
    if (!entry.suspended || !entry.article.isConnected) return;
    entry.suspended = false;
    resume?.(entry.article);
  }
  function detach(entry) {
    const {article} = entry;
    if (!article.isConnected || !entry.height) return false;
    const spacer = document.createElement('div');
    spacer.className = article.className;
    spacer.dataset.timelineSpacer = '';
    spacer.dataset.sequence = article.dataset.sequence || '0';
    if (article.dataset.messageId) spacer.dataset.messageId = article.dataset.messageId;
    spacer.setAttribute('aria-hidden', 'true');
    spacer.inert = true;
    spacer.style.cssText = article.style.cssText;
    Object.assign(spacer.style, {
      boxSizing: 'border-box', height: entry.height + 'px', minHeight: entry.height + 'px',
      flexShrink: '0', visibility: 'hidden', pointerEvents: 'none', overflowAnchor: 'none',
    });
    placeholders.set(spacer, article);
    const snapshot = entry.suspended ? undefined : beforeSuspend?.(article);
    article.replaceWith(spacer);
    entry.spacer = spacer;
    // Temporary metadata remounts inside mutate() do not reacquire resources and
    // therefore do not release them a second time.
    if (!entry.suspended) {
      entry.suspended = true;
      suspend?.(article, snapshot);
    }
    return true;
  }
  function materialize() {
    for (const entry of entries.values()) mount(entry);
  }
  function update() {
    frame = 0;
    if (depth || !shown()) return;
    const restoreAnchor = anchor(), rows = collect();
    if (measuring) { materialize(); measuring = false; }
    const padding = Math.max(0, typeof overscan === 'function' ? overscan() : overscan);
    const full = !enabled();
    if (full) materialize();
    let altered = false;
    // Read the window before changing it. Heights and grid cells remain intact
    // on detach; all mounting/requeue work finishes before the next paint.
    const decisions = rows.map(article => {
      const entry = entries.get(article), node = location(article);
      if (!list.contains(node)) return {entry, keep: false, absent: true};
      const rect = node.getBoundingClientRect();
      if (rect.height > 0) entry.height = rect.height;
      const collapsed = !!node.closest('details:not([open])');
      const keep = full || isPinned(article) || (!collapsed && rect.bottom >= -padding && rect.top <= window.innerHeight + padding);
      return {entry, keep, absent: false};
    });
    for (const {entry, keep, absent} of decisions) {
      if (absent) continue;
      if (keep) {
        if (entry.spacer?.isConnected) { mount(entry); altered = true; }
        if (entry.suspended) { activate(entry); altered = true; }
      } else if (!entry.spacer?.isConnected) {
        altered = detach(entry) || altered;
      }
    }
    if (altered) changed?.();
    restoreAnchor();
  }
  function refresh({measure = false} = {}) {
    if (disposed) return;
    measuring ||= measure;
    if (!frame) frame = requestAnimationFrame(update);
  }
  function mutate(work) {
    // Grouping owns the original articles and reads first/last children and
    // sender metadata. Restore them synchronously, without reloading previews,
    // before it rearranges them. Nested history-page mutations share this pass.
    if (disposed) return work();
    if (!depth) { collect(); materialize(); }
    depth++;
    try { return work(); }
    finally {
      depth--;
      if (!depth) { collect(); refresh(); }
    }
  }
  function reveal(article) {
    collect();
    const entry = entries.get(article);
    if (!entry) return false;
    const group = location(article).closest('details.file-batch');
    if (group) group.open = true;
    revealPins.add(article);
    mount(entry); activate(entry);
    changed?.();
    // Callers can scroll and focus synchronously. That focus then pins the row
    // for as long as it is active, without a permanent "jumped" exemption.
    requestAnimationFrame(() => requestAnimationFrame(() => {
      revealPins.delete(article); refresh();
    }));
    return article.isConnected;
  }
  function reset() {
    cancelAnimationFrame(frame); frame = 0;
    for (const entry of entries.values()) entry.spacer?.remove();
    entries.clear(); revealPins.clear(); measuring = false;
  }
  const observer = new MutationObserver(() => refresh());
  observer.observe(list, {childList: true, subtree: true});
  const resize = new ResizeObserver(records => {
    const width = records[0]?.contentRect.width || 0;
    const measure = width > 0 && lastWidth > 0 && Math.abs(width - lastWidth) > .5;
    if (width > 0) lastWidth = width;
    refresh({measure});
  });
  resize.observe(list);
  for (const type of ['scroll', 'resize']) window.addEventListener(type,
    () => refresh({measure: type === 'resize'}), {passive: true, signal: lifetime.signal});
  for (const type of ['focusin', 'focusout', 'change', 'play', 'pause', 'ended']) list.addEventListener(type,
    () => refresh(), {capture: true, signal: lifetime.signal});
  list.addEventListener('toggle', () => refresh({measure: true}), {capture: true, signal: lifetime.signal});
  for (const type of ['selectionchange', 'visibilitychange']) document.addEventListener(type,
    () => refresh(), {signal: lifetime.signal});
  document.addEventListener('ferry-menu-closed', () => refresh(), {capture: true, signal: lifetime.signal});
  document.fonts?.addEventListener('loadingdone', () => refresh({measure: true}), {signal: lifetime.signal});
  refresh();
  return {
    articles, location, resolve, refresh, mutate, reveal, reset,
    isSuspended(article) { return entries.get(article)?.suspended === true; },
    dispose() {
      disposed = true;
      reset(); observer.disconnect(); resize.disconnect(); lifetime.abort();
    },
  };
}
