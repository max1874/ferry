// Selected actions share the context-menu domains. A menu owns the exact
// selected rows it disclosed; a later selection never authorizes that menu.
function selectedText(rows) {
  return rows.length && rows.every(row => row.message.kind === 'text')
    ? rows.map(row => row.message.text).join('\n\n') : null;
}

function createSelectionActions({context, selectedRows, live, favorites, tags, forwarding, copy, selectionChanged, changed, report}) {
  const button = document.getElementById('selection-actions');
  const menu = document.getElementById('selection-actions-menu');
  let opened = null, tagOwner = null, operation = null, retry = null, lastSelection = '', copyDialog = null;
  const signature = rows => rows.map(row => row.message.id).join(',');
  const current = owner => {
    const now = context();
    return owner && now.selected && now.session === owner.session && now.visit === owner.visit && !owner.session?.aborted;
  };
  const exact = owner => current(owner) && context().active && signature(selectedRows()) === owner.key && owner.rows.every(live);
  const busy = () => !!operation || tags.busy;
  const controls = () => [...menu.querySelectorAll('button')].filter(item => !item.disabled && item.getClientRects().length);

  function close(focus = false) {
    const hadFocus = menu.contains(document.activeElement);
    menu.dispatchEvent(new Event('ferry-menu-closed'));
    menu.hidden = true; button.setAttribute('aria-expanded', 'false'); opened = null;
    if (focus && hadFocus && !button.hidden) button.focus({preventScroll:true});
  }
  function place() {
    if (menu.hidden) return;
    const rect = button.getBoundingClientRect();
    const width = document.documentElement.clientWidth, height = window.innerHeight;
    menu.style.maxHeight = Math.max(80, height - 8) + 'px';
    menu.style.left = Math.max(4, Math.min(rect.right - menu.offsetWidth, width - menu.offsetWidth - 4)) + 'px';
    menu.style.top = Math.max(4, Math.min(rect.bottom + 4, height - menu.offsetHeight - 4)) + 'px';
  }
  function action(label, icon, work) {
    const item = actionButton(label, icon);
    item.addEventListener('click', () => {
      const owner = opened;
      if (!exact(owner) || busy() || context().blocked || forwarding.opened) return;
      close(true);
      work(owner);
    });
    menu.append(item);
    return item;
  }
  const copying = action('Copy', ACTION_ICON_PATHS.copy, owner => {
    const text = selectedText(owner.rows);
    if (text === null) return;
    if (copy(text)) {
      report('Copied ' + owner.rows.length + ' selected ' + (owner.rows.length === 1 ? 'message.' : 'messages.'));
      button.focus({preventScroll:true});
      return;
    }
    // Keep a manual fallback for browsers that refuse clipboard writes.
    copyDialog?.remove();
    const dialog = copyDialog = document.createElement('dialog');
    dialog.className = 'timeline-dialog selection-copy-dialog';
    dialog.setAttribute('aria-label', 'Copy selected messages');
    const title = document.createElement('h2'); title.textContent = 'Copy selected messages';
    const hint = document.createElement('p'); hint.textContent = 'Automatic copying is unavailable. Copy the selected text with your device’s copy command.';
    const textArea = document.createElement('textarea'); textArea.readOnly = true; textArea.value = text;
    textArea.setAttribute('aria-label', 'Selected message text');
    const dismiss = document.createElement('button'); dismiss.type = 'button'; dismiss.className = 'secondary'; dismiss.textContent = 'Close';
    const leave = () => { dialog.close(); dialog.remove(); if (copyDialog === dialog) copyDialog = null; if (current(owner)) button.focus({preventScroll:true}); };
    dismiss.addEventListener('click', leave); dialog.addEventListener('cancel', event => { event.preventDefault(); leave(); });
    dialog.append(title, hint, textArea, dismiss); document.body.append(dialog); dialog.showModal(); textArea.focus(); textArea.select();
  });
  const forwardingButton = action('Forward', ['M9 10h-4v10M5 15c0-5 4-8 9-8V3l7 6-7 6v-4c-4 0-7 1-9 4'], owner => {
    forwarding.open(owner.rows.map(row => row.message), button, {
      selected:true, isCurrent:() => current(owner),
      confirmed(id) {
        const row = owner.rows.find(row => row.message.id === id);
        if (!live(row)) return changed();
        row.article.querySelector('.recall-choice').checked = false;
        selectionChanged(row.article);
      },
    });
  });
  const favorite = action('Add to favorites', ACTION_ICON_PATHS.favorite, owner => void changeFavorites(owner));
  const tagging = tags.menuItem(
    () => opened?.rows.map(row => ({id:row.message.id, article:row.article})) || [],
    () => exact(opened) && !operation && !context().blocked,
    (text, error) => { if (current(tagOwner)) report(text, error); }, {explicit:true});
  menu.append(tagging);

  function sync() {
    const c = context(), rows = selectedRows(), key = signature(rows);
    if (key !== lastSelection) { close(); retry = null; lastSelection = key; }
    button.hidden = !c.selected || !!c.blocked;
    button.disabled = !c.active || !rows.length || c.blocked || busy() || forwarding.opened;
    const textOnly = rows.length > 0 && rows.every(row => row.message.kind === 'text');
    copying.hidden = !textOnly;
    forwardingButton.hidden = !forwarding.available(rows.map(row => row.message));
    favorite.hidden = !favorites.shown;
    tagging.hidden = !tags.shown;
    // The shared tags endpoint explicitly bounds one atomic operation.
    tagging.disabled = rows.length > MAX_TAGGED_MESSAGES;
    tagging.title = tagging.disabled ? 'Select up to ' + MAX_TAGGED_MESSAGES + ' messages to change tags.' : 'Tags';
    const allStarred = rows.length && rows.every(row => favorites.version(row.message.id)?.favorite);
    setActionLabel(favorite, retry ? 'Retry favorites' : allStarred ? 'Remove from favorites' : 'Add to favorites');
    favorite.setAttribute('aria-pressed', String(!!allStarred));
    if (opened && (!exact(opened) || c.blocked || operation || forwarding.opened)) close();
    else if (opened) place();
  }
  function open(last = false) {
    sync();
    if (button.disabled || button.hidden) return;
    const rows = selectedRows();
    tagOwner = opened = {...context(), rows, key:signature(rows)};
    menu.hidden = false; button.setAttribute('aria-expanded', 'true'); place();
    const items = controls(); (last ? items.at(-1) : items[0])?.focus({preventScroll:true});
  }
  function failure(row, text) {
    if (!live(row)) return;
    const note = row.article.querySelector('.selection-failure') || document.createElement('p');
    note.className = 'selection-failure'; note.textContent = text; note.setAttribute('role', 'status');
    row.body.after(note);
  }
  async function changeFavorites(owner) {
    if (!exact(owner) || !favorites.shown || busy()) return;
    const saved = retry;
    const desired = saved ? saved.favorite : !owner.rows.every(row => favorites.version(row.message.id)?.favorite);
    const candidates = saved ? owner.rows.filter(row => saved.ids.has(row.message.id)) : owner.rows;
    const items = candidates.map(row => ({row, id:row.message.id, before:favorites.version(row.message.id)}));
    const stable = () => exact(owner) && !busy() && retry === saved && items.every(item => favorites.version(item.id) === item.before);
    if (!desired && (await requestConfirmation({
      title:'Remove selected favorites?',
      message:'Remove ' + items.length + ' selected ' + (items.length === 1 ? 'message' : 'messages') + ' from favorites for all devices? The messages stay in the timeline.',
      action:'Remove favorites', destructive:true, returnFocus:button, isCurrent:stable,
    }) !== true || !stable())) return;
    if (!stable()) return;
    const attempt = operation = {owner, controller:new AbortController(), stopping:false};
    retry = null;
    for (const item of items) item.row.article.querySelector('.selection-failure')?.remove();
    const remaining = new Set(items.map(item => item.id));
    let confirmed = 0, failed = '';
    report('Updating favorites…'); changed();
    try {
      for (const item of items) {
        if (!current(owner) || operation !== attempt) return;
        if (attempt.stopping || document.hidden) break;
        if (!live(item.row)) { remaining.delete(item.id); continue; }
        if (favorites.version(item.id) !== item.before) {
          failed = '1 changed before sending.';
          failure(item.row, 'Favorite changed. No update was sent. Review before retrying.');
          break;
        }
        try {
          await FerryTransfer.bounded(attempt.controller.signal,
            signal => favorites.set(item.id, desired, item.before, owner.session, signal));
          if (!current(owner) || operation !== attempt) return;
          if (!live(item.row)) { remaining.delete(item.id); continue; }
          // A valid ACK confirms this attempt even if a newer peer change won the live state.
          remaining.delete(item.id); confirmed++;
        } catch (error) {
          if (!current(owner) || operation !== attempt) return;
          if (live(item.row)) {
            failed = '1 not confirmed.';
            failure(item.row, 'Favorite not confirmed: ' + error.message + ' The change may already have been applied. Review before retrying.');
          }
          break;
        }
      }
      if (!current(owner) || operation !== attempt) return;
      for (const item of items) if (!live(item.row)) remaining.delete(item.id);
      if (remaining.size) retry = {favorite:desired, ids:remaining};
      const unsent = remaining.size - (failed ? 1 : 0);
      report('Updated favorites for ' + confirmed + ' of ' + items.length + ' messages.' +
        (failed ? ' ' + failed : '') +
        (unsent > 0 ? ' ' + unsent + ' not sent.' : '') +
        (remaining.size ? ' Choose Retry favorites for the remaining messages.' : ''), !!failed);
    } finally {
      if (operation === attempt) { operation = null; changed(); }
    }
  }
  button.addEventListener('click', () => { if (menu.hidden) open(); else close(true); });
  button.addEventListener('keydown', event => {
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') { event.preventDefault(); open(event.key === 'ArrowUp'); }
  });
  menu.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.isComposing) return;
    if (event.key === 'Escape') { event.preventDefault(); close(true); return; }
    if (event.key === 'Tab') { close(true); return; }
    const items = controls(), at = items.indexOf(document.activeElement);
    const next = {ArrowDown:at+1, ArrowUp:at-1, Home:0, End:items.length-1}[event.key];
    if (next === undefined || !items.length) return;
    event.preventDefault(); items[(next + items.length) % items.length].focus({preventScroll:true});
  });
  document.addEventListener('pointerdown', event => {
    if (!menu.hidden && event.target !== button && !button.contains(event.target) && !menu.contains(event.target)) close();
  });
  document.addEventListener('focusin', event => {
    if (!menu.hidden && event.target !== button && !button.contains(event.target) && !menu.contains(event.target)) close();
  });
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) { close(); if (operation) operation.stopping = true; }
  });
  window.addEventListener('resize', place);
  window.addEventListener('scroll', place, true);
  menu.addEventListener('ferry-menu-resized', place);
  return {sync, close,
    get busy() { return busy(); }, get stoppable() { return !!operation; },
    get stopping() { return !!operation?.stopping; },
    stop() { if (operation) { operation.stopping = true; report('Stopping after the current request.'); changed(); } },
    reset() {
      close(); operation?.controller.abort(); operation = retry = tagOwner = null; lastSelection = '';
      copyDialog?.close(); copyDialog?.remove(); copyDialog = null;
      for (const note of document.querySelectorAll('.selection-failure')) note.remove();
    },
  };
}
