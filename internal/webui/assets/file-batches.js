// A batch owns presentation, never message state. Keep the original articles,
// controls and IDs; only a canonical batch_id from the server identifies a send.
function fileBatchLayout(timeline, grouping, {
  newestFirst = false, selectable = false, articleAction, groupAction,
  withArticles = work => work(), location = article => article,
  articles = root => root.querySelectorAll('article.message'),
} = {}) {
  const groups = new Map();
  const actions = createGroupActions(timeline, {location, articles});
  const context = messageContext(timeline, () => currentDevice && localGate.open && !timeline.closest('[hidden], fieldset:disabled') &&
    !(selectable && selectingMessages) && !editor, line => withArticles(() => {
    const group = groups.get(line.dataset.batchId);
    if (group?.view?.line !== line) return null;
    // History pages and live stars can mount out of order. Freeze the action
    // queue in this view's creation order, not the order rows entered the Set.
    const rows = [...group.rows].sort((a, b) => order(a.article) - order(b.article));
    const popup = actions.menu(line, rows), extra = popup && groupAction?.(rows);
    if (extra) popup.querySelector('[title="Save group"]').after(extra);
    return popup;
  }), articleAction);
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
  function syncChoice(group) {
    const choice = group.view?.choice;
    if (!choice) return;
    const total = group.rows.size;
    const checked = selectingMessages ? group.view.line.querySelectorAll('.recall-choice:checked').length : 0;
    choice.checked = checked === total;
    choice.indeterminate = checked > 0 && checked < total;
    choice.disabled = recallingSelection || selectionActions.busy || forwarding.opened;
    choice.setAttribute('aria-label', `Select all ${total} files in this group`);
  }
  function createView(group) {
    const line = document.createElement('details');
    line.className = 'file-batch';
    line.dataset.batchId = group.id;
    const summary = document.createElement('summary');
    summary.setAttribute('role', 'button');
    summary.setAttribute('aria-keyshortcuts', 'Shift+F10');
    summary.title = 'Expand or collapse. Right-click, hold or press Shift+F10 for group actions.';
    const count = document.createElement('strong');
    const meta = document.createElement('span');
    meta.className = 'batch-meta';
    summary.append(meta);
    let choice;
    if (selectable) {
      choice = document.createElement('input');
      choice.type = 'checkbox'; choice.className = 'batch-choice';
      choice.addEventListener('change', () => {
        if (!selectingMessages || recallingSelection || selectionActions.busy || forwarding.opened ||
            activeMessageContainer() !== timeline || !timeline.contains(line)) return;
        for (const {article} of group.rows) {
          article.querySelector('.recall-choice').checked = choice.checked;
          article.querySelector('.recall-failure')?.remove();
        }
        setRecallResult(); renderRecallToolbar();
      });
    }
    summary.append(count);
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
    // The first member remains the owner of the rendered sender metadata.
    // Follow later name changes and asynchronous photo replacements as well.
    let metadataHead = null;
    function syncMetadata() {
      meta.replaceChildren(...Array.from(metadataHead?.children || [])
        .filter(node => node.matches('.message-source-icon, .sender, .time, .expiry-badge'))
        .map(node => node.cloneNode(true)));
    }
    const metadataObserver = new MutationObserver(syncMetadata);
    function followMetadata(article) {
      const head = article.querySelector(':scope > .message-head');
      if (head !== metadataHead) {
        metadataObserver.disconnect();
        metadataHead = head;
        if (head) metadataObserver.observe(head, {subtree: true, childList: true, characterData: true, attributes: true});
      }
      syncMetadata();
    }
    const view = {line, choice, count, meta, photos, files, followMetadata,
      disconnect() {
        observer.disconnect();
        metadataObserver.disconnect();
        metadataHead = null;
      },
    };
    for (const {article} of group.rows) place(view, article);
    observer.observe(members, {subtree: true, attributeFilter: ['class']});
    return view;
  }
  function draw(group, added) {
    const active = document.activeElement;
    // A menu describes the highlighted set. Redraws never retarget an open menu.
    if (group.view) context.removed(group.view.line);
    if (group.rows.size < 2 || !grouping()) {
      if (group.view) {
        group.view.disconnect();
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
        const outgoing = first.classList.contains('is-current-device');
        line.classList.toggle('is-current-device', outgoing);
        if (group.view.choice) {
          if (outgoing) meta.after(group.view.choice);
          else meta.before(group.view.choice);
        }
      }
      group.view.followMetadata(first);
      count.textContent = `${group.rows.size} files`;
      syncChoice(group);
      messageTags.paintGroup(line);
    }
    restoreFocus(active);
  }
  return {
    context,
    clearActions() { context.close(); actions.reset(); },
    syncSelection() { for (const group of groups.values()) syncChoice(group); },
    add(row) {
      row.article.dataset.sequence = row.message.sequence || 0;
      const id = key(row);
      if (!id) return insert(timeline, row.article);
      let group = groups.get(id);
      if (!group) groups.set(id, group = {id, rows: new Set(), view: null});
      group.rows.add(row);
      draw(group, row.article);
    },
    removed(row) {
      actions.removed(row);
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
      context.close(); actions.reset();
      for (const {view} of groups.values()) view?.disconnect();
      groups.clear();
    },
  };
}
