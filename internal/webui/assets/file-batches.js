// A group owns presentation only. Each article (and its original checkbox,
// download, star, etc.) remains the same node. Only server-issued batch IDs
// identify a send; timing, name, device label and adjacency are irrelevant.
function fileBatchLayout(timeline, grouping, selecting) {
  const groups = new Map();
  function key(row) {
    const {kind, batch_id} = row.message;
    return kind === 'file' && typeof batch_id === 'string' && /^[a-f0-9]{32}$/.test(batch_id) ? batch_id : null;
  }
  function insert(container, node) {
    let prev = container.lastElementChild;
    while (prev && Number(prev.dataset.sequence) > Number(node.dataset.sequence)) prev = prev.previousElementSibling;
    if (prev) prev.after(node); else container.prepend(node);
  }
  function setOpen(line, open) {
    line.open = open;
    line.firstElementChild.setAttribute('aria-expanded', String(open));
  }
  function draw(group) {
    // A later poll can add a batch sibling after Search focused a singleton.
    // Reparent its existing node without dropping that keyboard location.
    const active = document.activeElement;
    function restoreFocus() {
      if (active !== document.body && active?.isConnected && document.activeElement === document.body) active.focus({preventScroll: true});
    }
    if (group.rows.size < 2 || !grouping()) {
      if (group.line) {
        group.line.remove(); group.line = group.list = group.summary = null;
        for (const row of group.rows) insert(timeline, row.article);
        restoreFocus();
      }
      return;
    }
    if (!group.line) {
      group.line = document.createElement('details');
      group.line.className = 'file-batch';
      group.summary = document.createElement('summary');
      group.summary.setAttribute('role', 'button');
      const line = group.line, summary = group.summary;
      line.addEventListener('toggle', () => summary.setAttribute('aria-expanded', String(line.open)));
      group.list = document.createElement('div');
      group.list.className = 'batch-members';
      group.line.append(group.summary, group.list);
      setOpen(group.line, selecting() || [...group.rows].some(row => row.article.contains(document.activeElement)));
      for (const row of group.rows) insert(group.list, row.article);
    }
    const first = group.list.firstElementChild;
    const sequence = first.dataset.sequence;
    if (group.line.dataset.sequence !== sequence) {
      group.line.remove(); group.line.dataset.sequence = sequence;
      insert(timeline, group.line);
    }
    group.line.classList.toggle('is-current-device', first.classList.contains('is-current-device'));
    group.summary.textContent = `${group.rows.size} files · ${first.querySelector('.sender').textContent}`;
    restoreFocus();
  }
  return {
    add(row) {
      row.article.dataset.sequence = row.message.sequence || 0;
      const id = key(row);
      if (!id) return insert(timeline, row.article);
      let group = groups.get(id);
      if (!group) groups.set(id, group = {rows: new Set(), line: null});
      group.rows.add(row);
      if (group.line) insert(group.list, row.article);
      else if (group.rows.size === 1 || !grouping()) insert(timeline, row.article);
      draw(group);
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
    expandAll() { for (const group of groups.values()) if (group.line) setOpen(group.line, true); },
    reset() { groups.clear(); },
  };
}
