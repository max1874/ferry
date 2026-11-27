// A batch owns presentation, never message state. Keep the original articles,
// controls and IDs; only a canonical batch_id from the server identifies a send.
function fileBatchLayout(timeline, grouping, {newestFirst = false} = {}) {
  const groups = new Map();
  const order = node => (newestFirst ? -1 : 1) * Number(node.dataset.sequence);
  function key(row) {
    const {kind, batch_id} = row.message;
    return kind === 'file' && typeof batch_id === 'string' && /^[a-f0-9]{32}$/.test(batch_id) ? batch_id : null;
  }
  function insert(container, node) {
    let prev = container.lastElementChild;
    while (prev && order(prev) > order(node)) prev = prev.previousElementSibling;
    if (prev) prev.after(node); else container.prepend(node);
  }
  function restoreFocus(active) {
    // Reparenting a focused Search result, checkbox or action can blur it.
    if (active !== document.body && active?.isConnected && document.activeElement === document.body) active.focus({preventScroll: true});
  }
  function setOpen(line, open) {
    line.open = open;
    line.firstElementChild.setAttribute('aria-expanded', String(open));
  }
  function div(className) {
    const el = document.createElement('div');
    el.className = className;
    return el;
  }
  function place(view, article) {
    // displayFile owns eligibility, tap-to-preview, loading, and fallback. Only
    // actual preview bodies belong in the mosaic; never request an image here.
    const list = article.querySelector('.message-body.has-image') ? view.photos : view.files;
    if (article.parentElement !== list) insert(list, article);
  }
  function sizeMosaic(photos) {
    photos.toggleAttribute('data-many', photos.childElementCount > 4);
  }
  function createView(group) {
    const line = document.createElement('details');
    line.className = 'file-batch';
    const summary = document.createElement('summary');
    summary.setAttribute('role', 'button');
    const count = document.createElement('strong');
    const meta = document.createElement('span');
    meta.className = 'batch-meta';
    summary.append(meta, count);
    const members = div('batch-members'), photos = div('batch-photos'), files = div('batch-files');
    members.append(photos, files);
    line.append(summary, members);
    setOpen(line, true);
    line.addEventListener('toggle', () => summary.setAttribute('aria-expanded', String(line.open)));

    // User-requested previews and failed decodes can change a file's actual
    // presentation after arrival. Reflect the renderer's decision, not its MIME.
    const observer = new MutationObserver(records => {
      const active = document.activeElement;
      for (const {target} of records) {
        if (target.matches('.message-body') && members.contains(target)) place(view, target.closest('.message'));
      }
      sizeMosaic(photos);
      restoreFocus(active);
    });
    const view = {line, count, meta, photos, files, observer};
    for (const {article} of group.rows) place(view, article);
    observer.observe(members, {subtree: true, attributeFilter: ['class']});
    return view;
  }
  function draw(group, added) {
    const active = document.activeElement;
    if (group.rows.size < 2 || !grouping()) {
      if (group.view) {
        group.view.observer.disconnect();
        group.view.line.remove();
        group.view = null;
        for (const {article} of group.rows) insert(timeline, article);
      } else if (added) insert(timeline, added);
    } else {
      if (!group.view) group.view = createView(group);
      else if (added) place(group.view, added);
      const {line, photos, files, meta, count} = group.view;
      sizeMosaic(photos);
      const photo = photos.firstElementChild, file = files.firstElementChild;
      const first = !file || (photo && order(photo) < order(file)) ? photo : file;
      // Anchor to the first remaining member in this view's order (newest
      // matching/starred member in result views; earliest send in chat).
      if (line.dataset.sequence !== first.dataset.sequence) {
        line.dataset.sequence = first.dataset.sequence;
        line.remove();
        insert(timeline, line);
        line.classList.toggle('is-current-device', first.classList.contains('is-current-device'));
        meta.replaceChildren(...Array.from(first.querySelectorAll('.message-head > .message-source-icon, .message-head > .time'), node => node.cloneNode(true)));
      }
      count.textContent = `${group.rows.size} files`;
    }
    restoreFocus(active);
  }
  return {
    add(row) {
      row.article.dataset.sequence = row.message.sequence || 0;
      const id = key(row);
      if (!id) return insert(timeline, row.article);
      let group = groups.get(id);
      if (!group) groups.set(id, group = {rows: new Set(), view: null});
      group.rows.add(row);
      draw(group, row.article);
    },
    removed(row) {
      const id = key(row), group = groups.get(id);
      if (!group) return;
      group.rows.delete(row);
      draw(group);
      if (!group.rows.size) groups.delete(id);
    },
    refresh() { for (const group of groups.values()) draw(group); },
    reveal(article) { const line = article.closest('details.file-batch'); if (line) setOpen(line, true); },
    expandAll() { for (const {view} of groups.values()) if (view) setOpen(view.line, true); },
    reset() {
      for (const {view} of groups.values()) view?.observer.disconnect();
      groups.clear();
    },
  };
}
