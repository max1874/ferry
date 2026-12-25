// One action scope per mounted list. An original can be rendered in more than
// one list; membership in the initiating view, not batch_id alone, grants scope.
function createGroupActions(list, {
  location = article => article, articles = root => root.querySelectorAll('article.message'),
} = {}) {
  let feedback, manualTicket, busy = false, visit = new AbortController();
  function reset() {
    visit.abort(); visit = new AbortController();
    feedback?.parentElement.remove(); feedback = manualTicket = null; busy = false;
  }
  function menu(line, rows) {
    if (busy) return null;
    const session = authController.signal, opened = visit, batch = line.dataset.batchId;
    const current = () => opened === visit && !session.aborted && localGate.open && !list.closest('[hidden]');
    const items = Array.from(rows, ({message, article}) => ({id: message.id, name: message.file.name, article, before: favorites.version(message.id)}));
    const live = item => list.contains(location(item.article)) && !retracted.has(item.id);
    const allStarred = items.every(item => item.before?.favorite);
    const ids = items.map(item => item.id);
    const valid = ids.every(id => typeof id === 'string' && /^[a-f0-9]{32}$/.test(id)) && new Set(ids).size === ids.length;
    const images = Array.from(rows, ({message}) => message).filter(({file}) => canPreviewImage(file.media_type, file.size, file.presentation));
    const scopeOfImages = images.length === 1 ? 'image' : `${images.length} images`;
    const popup = document.createElement('div');
    popup.className = 'message-actions'; popup.setAttribute('role', 'group'); popup.setAttribute('aria-label', 'Group actions');
    function button(label, icon, work) {
      const b = actionButton(label, icon);
      b.addEventListener('click', () => {
        if (!current() || busy || !list.contains(line) || !popup.isConnected) return;
        if (valid) void work();
        else { start('Invalid group members. Nothing was changed.'); finish(); }
      });
      popup.append(b);
    }
    function start(text) {
      manualTicket = null;
      feedback?.parentElement.remove();
      const panel = document.createElement('div'); panel.className = 'group-feedback-panel';
      feedback = document.createElement('div');
      feedback.className = 'group-feedback'; feedback.setAttribute('role', 'status');
      const dismiss = document.createElement('button');
      dismiss.type = 'button'; dismiss.className = 'secondary'; dismiss.textContent = 'Dismiss'; dismiss.hidden = true;
      dismiss.addEventListener('click', () => {
        if (feedback?.parentElement !== panel || busy) return;
        reset();
        const trigger = line.isConnected ? line.firstElementChild : list.querySelector('summary, article[tabindex], .go-to-message');
        trigger?.focus({preventScroll: true});
      });
      panel.append(feedback, dismiss);
      // Feedback survives dissolution and stays reachable deep in history,
      // without scrolling to the top or changing any message's position.
      if (list === messagesElement) composerShell.prepend(panel); else list.after(panel);
      feedback.textContent = text;
      busy = true;
      return feedback;
    }
    function finish() {
      busy = false;
      feedback.nextElementSibling.hidden = false;
      if (document.activeElement === document.body && !document.hidden) feedback.querySelector('a, button')?.focus({preventScroll: true});
    }
    // The write starts inside the click, as Safari requires; the images follow as promises.
    async function copyGroupImages() {
      const copying = copyImages(images, opened.signal), note = start(`Copying ${scopeOfImages}…`);
      try {
        const how = await copying;
        if (!current()) return;
        note.textContent = `${scopeOfImages[0].toUpperCase()}${scopeOfImages.slice(1)} copied${how}.`;
        busy = false;
        setTimeout(() => { if (note === feedback && !busy) reset(); }, 2500);
      } catch {
        if (current()) { note.textContent = `Couldn't copy the ${scopeOfImages}. Save the group instead.`; finish(); }
      }
    }
    async function save() {
      const note = start('Requesting group ZIP…');
      try {
        if (items.length > 200) throw new Error('A group ZIP supports up to 200 files. Nothing was downloaded.');
        const exact = () => items.every(live);
        if (!exact()) throw new Error('The group changed. Open its actions again.');
        const url = await FerryTransfer.bounded(opened.signal, async signal => {
          const response = await authenticatedFetch('/api/v1/export/group-zip-link', {method: 'POST', cache: 'no-store', signal,
            headers: {'Content-Type': 'application/json'}, body: JSON.stringify({message_ids: ids, batch_id: batch})});
          signal.throwIfAborted();
          if (response.status === 401 && current()) showAccess('This device is no longer connected.');
          if (response.status !== 201) throw await responseError(response);
          const ticket = await response.json();
          signal.throwIfAborted();
          return FerryTransfer.zipURL(ticket);
        });
        if (!current()) return;
        if (document.hidden || !exact()) throw new Error('The view changed. Request the group ZIP again.');
        FerryTransfer.handOffZIP(url, note, () => current() && note === feedback && !document.hidden && exact());
        const manual = note.querySelector('a');
        if (manual) {
          const members = manualTicket = new Set(items.map(item => item.article));
          manual.addEventListener('click', () => { if (manualTicket === members) manualTicket = null; }, {once: true});
        }
      } catch (error) {
        if (current()) note.textContent = `Could not save group: ${error.message}`;
      } finally { if (current()) finish(); }
    }
    async function change(mode, targets, retryButton) {
      if (!current() || busy) return;
      const deleting = mode === 'delete', favorite = mode === 'favorite';
      // Freeze the exact visible originals before asking. A collapsed details
      // still represents these rows. A fresh query or a new session does not.
      const frozen = targets.filter(item => live(item) && (deleting || !!item.before?.favorite !== favorite));
      const count = frozen.length, scope = `${count} ${count === 1 ? 'file' : 'files'}`;
      if (!count) { start('No remaining files need this change.'); finish(); return; }
      if (deleting || mode === 'unfavorite') {
        const surface = confirmationScope(list), previousFeedback = feedback;
        const eligible = () => surface && confirmationScope(list) === surface && current() && !busy && feedback === previousFeedback &&
          !(list === messagesElement && selectingMessages);
        const sameTargets = () => frozen.every(item => live(item) && (deleting || favorites.version(item.id) === item.before)) &&
          (retryButton ? retryButton.isConnected : list.contains(line) && articles(line).length === items.length &&
            items.every(item => line.contains(location(item.article))));
        if (!eligible() || !sameTargets()) return;
        const accepted = await requestConfirmation({title: deleting ? 'Delete group files?' : 'Remove group favorites?',
          message: deleting ? `This removes ${scope} in this group from all devices. Copies, downloads and backups outside Ferry will remain.` :
            `This removes ${scope} from favorites for all devices. The ${count === 1 ? 'file' : 'files'} will stay in the timeline.`,
          action: deleting ? 'Delete files' : 'Remove favorites', destructive: true, returnFocus: retryButton || line.firstElementChild,
          isCurrent: () => eligible() && sameTargets()});
        if (accepted !== true || !eligible()) return;
        if (!sameTargets()) { start('The group changed. Review the remaining files before trying again.'); finish(); return; }
      }
      if (!current()) return;
      const note = start((deleting ? `Deleting ${scope}…` : `Updating favorites for ${scope}…`) + ' Keep this view open.');
      const failures = [];
      let confirmed = 0;
      try {
        for (const item of frozen) {
          if (!current()) return;
          if (!live(item)) continue;
          try {
            if (deleting) await FerryTransfer.bounded(opened.signal, signal => recallMessage(item.id, signal));
            else {
              await FerryTransfer.bounded(opened.signal, signal => favorites.set(item.id, favorite, item.before, session, signal));
              if (retracted.has(item.id)) continue;
              if (!!favorites.version(item.id)?.favorite !== favorite) throw new Error('The favorite changed again.');
            }
            confirmed++;
          } catch (error) { failures.push({item, reason: error.message}); }
        }
        if (!current()) return;
        // A peer recall is definitive even after a lost DELETE reply. Never
        // retry an unstarred Favorites sibling or a result from an old query.
        const remaining = failures.filter(({item}) => live(item));
        const skipped = count - confirmed - remaining.length;
        note.textContent = `${deleting ? 'Deleted' : 'Updated'} ${confirmed} of ${scope}.` +
          (skipped ? ` ${skipped} no longer in this view.` : '');
        if (remaining.length) {
          const errors = document.createElement('ul');
          for (const {item, reason} of remaining) {
            const li = document.createElement('li');
            li.textContent = `${item.name}: ${reason} (message ${item.article.dataset.sequence})`;
            errors.append(li);
          }
          const retry = document.createElement('button'); retry.className = 'secondary'; retry.type = 'button';
          retry.textContent = deleting ? 'Retry failed deletions' : 'Retry failed favorites';
          retry.addEventListener('click', () => {
            if (current() && note === feedback) void change(mode, remaining.map(({item}) => ({...item, before: favorites.version(item.id)})), retry);
          });
          note.append(` ${remaining.length} not confirmed.`, errors, retry);
        }
      } finally { if (current()) finish(); }
    }
    if (imageClipboard && images.length && images.length <= 20) {
      button(images.length === 1 ? 'Copy image' : `Copy ${scopeOfImages}`, ACTION_ICON_PATHS.copy, copyGroupImages);
    }
    button('Save group', ACTION_ICON_PATHS.save, save);
    if (favorites.shown) button(allStarred ? 'Unfavorite group' : 'Favorite group', ACTION_ICON_PATHS.favorite,
      () => change(allStarred ? 'unfavorite' : 'favorite', items));
    if (messageTags.shown) popup.append(messageTags.menuItem(() => items.filter(live), () => current() && !busy && list.contains(line)));
    button('Select messages', ACTION_ICON_PATHS.copied, () => beginMessageSelection(rows));
    button('Delete group', ACTION_ICON_PATHS.recall, () => change('delete', items));
    return popup;
  }
  return {menu, reset, removed({article}) {
    // Withdraw a blocked ticket itself, not just its click handler: opening
    // a stale link in another tab would bypass a normal activation guard.
    if (manualTicket?.has(article)) {
      feedback.textContent = 'Group changed. Request the ZIP again.';
      manualTicket = null;
    }
  }};
}
