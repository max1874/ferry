// Tags. The catalog is server-wide; a timeline sees its shared tags and its own.
// Per-message state follows favorites: the opening snapshot owns the poll
// cursor, a change applies only when its sequence is newer, a recall wins, and
// an acknowledgement never advances the cursor.
const TAG_COLORS = Object.freeze([
  ['gray', 'Gray'], ['red', 'Red'], ['orange', 'Orange'], ['yellow', 'Yellow'], ['green', 'Green'], ['teal', 'Teal'], ['blue', 'Blue'], ['purple', 'Purple'], ['pink', 'Pink'],
  ['slate', 'Slate'], ['coral', 'Coral'], ['amber', 'Amber'], ['lime', 'Lime'], ['mint', 'Mint'], ['cyan', 'Cyan'], ['sky', 'Sky'], ['violet', 'Violet'], ['rose', 'Rose'],
  ['brown', 'Brown'], ['maroon', 'Maroon'], ['gold', 'Gold'], ['olive', 'Olive'], ['tan', 'Tan'], ['navy', 'Navy'], ['indigo', 'Indigo'], ['lavender', 'Lavender'], ['magenta', 'Magenta'],
]);
const TAG_ICON_PATHS = Object.freeze(['M3 6v5.2a2 2 0 0 0 .6 1.4l7.7 7.7a2.4 2.4 0 0 0 3.4 0l5.6-5.6a2.4 2.4 0 0 0 0-3.4L12.6 3.6A2 2 0 0 0 11.2 3H6a3 3 0 0 0-3 3z',
  'M8.5 7.5a1 1 0 1 1-2 0a1 1 0 1 1 2 0']);
const TAG_ID = /^[a-f0-9]{32}$/;
const MAX_TAG_PILLS = 2, TAG_PILL_CHARACTERS = 12, MAX_TAGGED_MESSAGES = 200;

// At most 12 characters, then an ellipsis. The full names stay in the label.
function tagPillName(name) {
  const characters = Array.from(name);
  return characters.length <= TAG_PILL_CHARACTERS ? name : characters.slice(0, TAG_PILL_CHARACTERS).join('') + '…';
}

function tagNameProblem(value) {
  const name = value.trim();
  if (!name) return 'Enter a tag name.';
  if (Array.from(name).length > 32) return 'Use at most 32 characters for the name.';
  if (/[\u0000-\u001f\u007f-\u009f]/.test(name)) return 'Remove control characters from the name.';
  if (name.includes('ferry_int_')) return 'Choose a name that does not look like an API token.';
  return '';
}

function validTagIDs(ids) {
  return Array.isArray(ids) && ids.length <= 64 && ids.every(id => typeof id === 'string' && TAG_ID.test(id)) && new Set(ids).size === ids.length;
}

function tagCount(n, one, many) { return `${n} ${n === 1 ? one : many}`; }

// One metadata slot per mounted message (chat, Search, Favorites, filter).
// Sent messages are right-aligned: their pills lead the line; others trail it.
function attachTagPills(head, message) {
  const pills = document.createElement('span');
  pills.className = 'message-tags'; pills.hidden = true;
  pills.dataset.tagsFor = message.id; // Not data-message-id: that attribute identifies the message element itself.
  pills.rowTags = validTagIDs(message.tags) ? message.tags : [];
  if (message.is_current_device === true) head.prepend(pills); else head.append(pills);
  messageTags.paint(pills);
}

function createTags({
  session, request, lostSession, room, refreshRooms, recalled, messagesElement, openPage, changed, filterChanged,
  busyChanged = () => {}, articles = root => root.querySelectorAll('article.message'), location = article => article,
}) {
  const $ = id => document.getElementById(id);
  const page = $('tags-page'), button = $('tags-button'), subtitle = $('tags-subtitle'), pageStatus = $('tags-status');
  const retry = $('tags-retry'), empty = $('tags-empty'), addButton = $('tag-add'), copyButton = $('tag-copy'), copyNote = $('tag-copy-note');
  const sharedSection = $('tags-shared'), localSection = $('tags-local'), localTitle = $('tags-local-title');
  const editor = $('tag-editor'), editorForm = $('tag-form'), editorTitle = $('tag-editor-title'), nameInput = $('tag-name');
  const shareBox = $('tag-shared'), scopeNote = $('tag-scope-note'), editorStatus = $('tag-editor-status');
  const keepStep = $('tag-keep'), keepMessage = $('tag-keep-message'), saveButton = $('tag-save');
  const copyDialog = $('tag-copy-dialog'), copyForm = $('tag-copy-form'), copyTarget = $('tag-copy-target');
  const copyList = $('tag-copy-list'), copyStatus = $('tag-copy-status'), copySubmit = $('tag-copy-submit');
  const searchField = $('search-tag-field'), searchSelect = $('search-tag');
  const states = new Map(), pending = new Set(), asked = new Set(), unknown = new Set(), menus = new Set();
  let waiters = []; // Page writes waiting for a catalog read begun after them.
  let supported = null, catalog = null, cursor = null, catalogRead = null, readAgain = false, askedRevision = null;
  let catalogError = '', syncError = '', notice = '', busy = '', generation = 0, editing = null, copying = null;

  const available = tag => tag.scope === 'all' || tag.timeline_id === room().id;
  // Settings can hide tags in this browser. Sync keeps running so turning them back on needs no reload.
  const shown = () => supported === true && preferences['show-tags'] !== false;
  const availableTags = () => catalog ? catalog.tags.filter(available) : [];
  const ownTags = () => catalog ? catalog.tags.filter(tag => tag.scope === 'timeline' && tag.timeline_id === room().id) : [];
  const idsOf = (id, fallback) => states.get(id)?.tags ?? fallback ?? [];
  const pillsOf = article => article.querySelector(':scope > .message-head > .message-tags');
  const idsFor = article => idsOf(article.dataset.messageId, pillsOf(article)?.rowTags);

  function validTag(t) {
    return !!t && typeof t === 'object' && TAG_ID.test(t.id) && typeof t.name === 'string' && t.name === t.name.trim() && !tagNameProblem(t.name) &&
      TAG_COLORS.some(([color]) => color === t.color) && (t.scope === 'all' ? t.timeline_id === undefined :
        t.scope === 'timeline' && (t.timeline_id === 'default' || TAG_ID.test(t.timeline_id))) &&
      (t.count === undefined || Number.isSafeInteger(t.count) && t.count >= 0);
  }
  function parseCatalog(body) {
    if (typeof body?.revision !== 'string' || !body.revision || !Array.isArray(body.tags) || body.tags.length > 64 ||
        !body.tags.every(validTag) || new Set(body.tags.map(t => t.id)).size !== body.tags.length) throw new Error('Invalid tag list from server.');
    const tags = body.tags.map(t => ({id: t.id, name: t.name, color: t.color, scope: t.scope, timeline_id: t.timeline_id, count: t.count || 0}));
    return {revision: body.revision, tags, byID: new Map(tags.map(t => [t.id, t]))};
  }
  function validChange(c) {
    return !!c && typeof c.id === 'string' && !!c.id && validTagIDs(c.tags) && Number.isSafeInteger(c.sequence) && c.sequence >= 0;
  }

  // Bound headers and body; a dropped reply is not a confirmation.
  function call(path, signal, {method = 'GET', body, expect = 200} = {}) {
    return FerryExport.bounded(signal, async pending => {
      const response = await request(path, {method, cache: 'no-store', signal: pending,
        ...(body ? {headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)} : {})});
      pending.throwIfAborted();
      if (response.status === 401) { lostSession(); throw new DOMException('This device is no longer connected.', 'AbortError'); }
      if (response.status !== expect) {
        const error = await responseError(response); pending.throwIfAborted();
        error.status = response.status; throw error;
      }
      const data = await response.json(); pending.throwIfAborted();
      return data;
    });
  }

  // Catalog reads: one per new revision and one per unseen tag ID, never a retry loop.
  async function loadCatalog() {
    const owner = session();
    if (!owner || supported !== true) return;
    if (catalogRead) { readAgain = true; return; }
    readAgain = false;
    for (const id of unknown) asked.add(id);
    unknown.clear();
    const controller = catalogRead = new AbortController(), abort = () => controller.abort();
    const served = waiters; waiters = [];
    owner.addEventListener('abort', abort, {once: true});
    renderPage();
    try {
      const next = parseCatalog(await call('/api/v1/tags', controller.signal));
      if (owner !== session()) return;
      catalog = next; catalogError = '';
    } catch (error) {
      if (owner === session() && !controller.signal.aborted) catalogError = `Could not load tags: ${error.message}`;
    } finally {
      owner.removeEventListener('abort', abort);
      for (const resolve of served) resolve();
      if (catalogRead === controller) {
        catalogRead = null;
        if (owner === session()) { catalogChanged(); if (readAgain) void loadCatalog(); }
      }
    }
  }
  function noteRevision(revision) {
    if (typeof revision !== 'string' || revision === catalog?.revision || revision === askedRevision) return;
    askedRevision = revision;
    void loadCatalog();
  }
  function noteUnknown(id) {
    if (!catalog || asked.has(id) || unknown.has(id)) return; // The first read already speaks for it.
    unknown.add(id);
    queueMicrotask(() => { if (unknown.size) void loadCatalog(); });
  }

  function pill(text, color) {
    const el = document.createElement('span');
    el.className = `tag-pill${color ? ` tag-color-${color}` : ' tag-more'}`;
    el.setAttribute('aria-hidden', 'true');
    el.textContent = text;
    return el;
  }
  function known(ids) {
    if (!shown() || !catalog || !ids.length) return [];
    const set = new Set(ids);
    for (const id of set) if (!catalog.byID.has(id)) noteUnknown(id);
    return availableTags().filter(tag => set.has(tag.id));
  }
  function render(container, list) {
    container.hidden = !list.length;
    if (!list.length) { container.replaceChildren(); container.removeAttribute('title'); return; }
    const label = `Tags: ${list.map(tag => tag.name).join(', ')}`;
    const spoken = document.createElement('span');
    spoken.className = 'sr-only'; spoken.textContent = label;
    container.replaceChildren(spoken, ...list.slice(0, MAX_TAG_PILLS).map(tag => pill(tagPillName(tag.name), tag.color)));
    if (list.length > MAX_TAG_PILLS) container.append(pill(`+${list.length - MAX_TAG_PILLS}`));
    container.title = label;
  }
  function paint(container) { render(container, known(idsOf(container.dataset.tagsFor, container.rowTags))); }
  // A group header shows the union of the originals represented in this view,
  // including virtualized cells. It never expands a Search/Favorites result.
  function paintGroup(line) {
    const summary = line.querySelector(':scope > summary'), meta = summary?.querySelector(':scope > .batch-meta');
    if (!meta) return;
    let pills = summary.querySelector(':scope > .message-tags');
    if (!pills) { pills = document.createElement('span'); pills.className = 'message-tags'; pills.hidden = true; }
    if (line.classList.contains('is-current-device')) { if (pills.nextElementSibling !== meta) meta.before(pills); }
    else if (meta.nextElementSibling !== pills) meta.after(pills);
    const ids = new Set();
    for (const article of articles(line)) for (const id of idsFor(article)) ids.add(id);
    render(pills, known([...ids]));
  }
  function repaint(id) {
    const lines = new Set();
    for (const article of articles(document)) {
      if (article.dataset.messageId !== id) continue;
      const container = pillsOf(article);
      if (container) paint(container);
      const line = location(article).closest('details.file-batch');
      if (line) lines.add(line);
    }
    for (const line of lines) paintGroup(line);
    for (const menu of menus) updateMenu(menu);
  }
  function paintAll() {
    for (const article of articles(document)) { const container = pillsOf(article); if (container) paint(container); }
    for (const line of document.querySelectorAll('details.file-batch')) paintGroup(line);
  }

  function merge(c) {
    if (recalled.has(c.id)) return;
    const prior = states.get(c.id);
    if (prior && prior.sequence >= c.sequence) return;
    states.set(c.id, {tags: c.tags, sequence: c.sequence});
    for (const article of articles(document)) if (article.dataset.messageId === c.id) article.querySelector(':scope > .tag-error')?.remove();
    repaint(c.id);
    changed(c.id, c.tags);
  }
  // A history page's rows carry tag state as of its timeline-wide tag high-water mark.
  function seed(id, tags, version) {
    if (recalled.has(id)) return;
    const prior = states.get(id);
    if (prior && prior.sequence >= version) return;
    states.set(id, {tags, sequence: version});
    if (!prior || prior.tags.join() !== tags.join()) repaint(id);
  }

  function syncSupport() {
    const on = shown();
    button.hidden = !on;
    messagesElement.classList.toggle('supports-tags', on);
    searchField.hidden = !on;
    renderOptions();
  }
  function seedHistory(page, initial) {
    const offered = typeof page.tags_revision === 'string' && !!page.tags_revision && Number.isSafeInteger(page.next_tag_cursor) && page.next_tag_cursor >= 0;
    if (initial ? offered || page.next_tag_cursor !== undefined || page.tags_revision !== undefined : supported) {
      if (!offered) throw new Error('Invalid tag snapshot.');
      if (page.messages.some(m => m.tags !== undefined && !validTagIDs(m.tags))) throw new Error('Invalid message tags.');
    }
    if (initial) {
      supported = offered; cursor = offered ? page.next_tag_cursor : null; syncError = '';
      syncSupport();
    }
    if (!supported) return;
    for (const m of page.messages) seed(m.id, m.tags || [], page.next_tag_cursor);
    noteRevision(page.tags_revision);
  }
  function readPage(payload, limit) {
    if (supported !== true || cursor === null) return false;
    const changes = payload.tag_changes, next = payload.next_tag_cursor;
    const failed = reason => { syncError = reason; renderPage(); return false; };
    if (!Array.isArray(changes) || changes.length > limit || !Number.isSafeInteger(next) || next < cursor ||
        typeof payload.tags_revision !== 'string' || !payload.tags_revision) return failed('Invalid tags page from server.');
    let previous = cursor;
    for (const c of changes) {
      if (!validChange(c) || c.sequence <= previous || c.sequence > next) return failed('Invalid tag changes from server.');
      previous = c.sequence;
    }
    if (syncError) { syncError = ''; renderPage(); }
    for (const c of changes) merge(c);
    cursor = next;
    noteRevision(payload.tags_revision);
    return changes.length === limit;
  }

  // Search's Tag picker and the chat's tag filter list the tags available here.
  function renderOptions() {
    const tags = shown() ? availableTags() : [];
    const chosen = searchSelect.value;
    searchSelect.replaceChildren(new Option('Any tag', ''), ...tags.map(tag => new Option(tag.name, tag.id)));
    searchSelect.value = tags.some(tag => tag.id === chosen) ? chosen : '';
    // Without a catalog (a reset) nothing is known to be gone: a reset leaves the filter to its caller.
    filterChanged(catalog !== null);
  }

  function catalogChanged() {
    paintAll(); renderOptions(); renderPage();
    for (const menu of menus) buildMenu(menu);
  }

  // ---- Tags ▸ submenu (message and group menus) ----
  function menuItem(targets, current, report = () => {}, {explicit = false} = {}) {
    const trigger = actionButton('Tags', TAG_ICON_PATHS);
    trigger.classList.add('tags-action');
    trigger.dataset.keepOpen = '';
    trigger.setAttribute('aria-haspopup', 'true');
    trigger.setAttribute('aria-expanded', 'false');
    const open = () => { if (current() && shown()) openMenu(trigger, targets, current, report, explicit); };
    trigger.addEventListener('click', open);
    trigger.addEventListener('keydown', event => {
      if (event.key === 'ArrowRight' && !event.defaultPrevented) { event.preventDefault(); open(); }
    });
    return trigger;
  }
  function liveTargets(menu) { return menu.targets().filter(target => !recalled.has(target.id) && location(target.article)?.isConnected); }
  function openMenu(trigger, targets, current, report, explicit) {
    const popup = trigger.closest('.message-actions');
    if (!popup) return;
    for (const menu of menus) if (menu.popup === popup) leave(menu, false);
    const panel = document.createElement('div');
    panel.className = 'tag-submenu'; panel.setAttribute('role', 'group'); panel.setAttribute('aria-label', 'Tags');
    const back = document.createElement('button');
    back.type = 'button'; back.className = 'tag-menu-back'; back.dataset.keepOpen = '';
    back.setAttribute('aria-label', 'Back to actions');
    back.innerHTML = '<span aria-hidden="true">‹</span><span aria-hidden="true">Tags</span>';
    const list = document.createElement('div'); list.className = 'tag-menu-items';
    const status = document.createElement('p'); status.className = 'tag-menu-status'; status.setAttribute('role', 'status');
    const manage = actionButton('Manage tags…', TAG_ICON_PATHS);
    manage.classList.add('tag-manage');
    manage.addEventListener('click', () => { if (current()) openPage(); });
    panel.append(back, list, status, manage);
    const menu = {popup, panel, trigger, targets, current, report, explicit, list, status, buttons: new Map(), error: ''};
    menus.add(menu);
    back.addEventListener('click', () => leave(menu, true));
    panel.addEventListener('keydown', event => {
      if (event.defaultPrevented || event.isComposing || (event.key !== 'ArrowLeft' && event.key !== 'Escape')) return;
      event.preventDefault(); leave(menu, true);
    });
    popup.addEventListener('ferry-menu-closed', () => leave(menu, false), {once: true});
    popup.classList.add('showing-tags'); popup.append(panel);
    trigger.setAttribute('aria-expanded', 'true');
    buildMenu(menu);
    (list.querySelector('button') || manage).focus({preventScroll: true});
    popup.dispatchEvent(new Event('ferry-menu-resized', {bubbles: true}));
    if (!catalog && !catalogRead) void loadCatalog();
  }
  function leave(menu, restoreFocus) {
    if (!menus.delete(menu)) return;
    menu.panel.remove(); menu.popup.classList.remove('showing-tags');
    menu.trigger.setAttribute('aria-expanded', 'false');
    if (restoreFocus && menu.trigger.isConnected) menu.trigger.focus({preventScroll: true});
    if (menu.popup.isConnected) menu.popup.dispatchEvent(new Event('ferry-menu-resized', {bubbles: true}));
  }
  function buildMenu(menu) {
    const focused = menu.list.contains(document.activeElement) ? document.activeElement.dataset.tagId : null;
    const focusedAction = focused && document.activeElement.dataset.tagOperation;
    menu.buttons.clear();
    const tags = availableTags(), items = [];
    for (const tag of tags) {
      const item = document.createElement(menu.explicit ? 'div' : 'button');
      if (!menu.explicit) item.type = 'button';
      item.className = 'tag-menu-item' + (menu.explicit ? ' selection-tag-item' : '');
      item.dataset.keepOpen = ''; item.dataset.tagId = tag.id;
      if (menu.explicit) item.setAttribute('role', 'group');
      const check = document.createElement('span'); check.className = 'tag-check'; check.setAttribute('aria-hidden', 'true');
      const dot = document.createElement('span'); dot.className = `tag-dot tag-color-${tag.color}`; dot.setAttribute('aria-hidden', 'true');
      const name = document.createElement('span'); name.className = 'tag-menu-name'; name.textContent = tag.name;
      item.append(check, dot, name);
      if (menu.explicit) {
        const actions = document.createElement('div'); actions.className = 'selection-tag-buttons';
        for (const [operation, label] of [['add', 'Apply'], ['remove', 'Remove']]) {
          const action = document.createElement('button'); action.type = 'button';
          action.className = 'tag-' + operation; action.dataset.keepOpen = '';
          action.dataset.tagId = tag.id; action.dataset.tagOperation = operation;
          action.textContent = label; action.setAttribute('aria-label', label + ' ' + tag.name);
          action.addEventListener('click', () => void toggle(menu, tag.id, operation));
          actions.append(action);
        }
        item.append(actions);
      } else item.addEventListener('click', () => void toggle(menu, tag.id));
      menu.buttons.set(tag.id, item); items.push(item);
    }
    if (catalog && !tags.length) {
      const none = document.createElement('p'); none.className = 'tag-menu-empty'; none.textContent = 'No tags for this timeline';
      items.push(none);
    }
    menu.list.replaceChildren(...items);
    if (focused && menu.buttons.has(focused)) {
      const item = menu.buttons.get(focused);
      (focusedAction ? item.querySelector('[data-tag-operation="' + focusedAction + '"]') : item)?.focus({preventScroll: true});
    }
    else if (focused) menu.panel.querySelector('button').focus({preventScroll: true});
    updateMenu(menu);
    if (menu.popup.isConnected) menu.popup.dispatchEvent(new Event('ferry-menu-resized', {bubbles: true}));
  }
  function updateMenu(menu) {
    const targets = liveTargets(menu), locked = !targets.length || targets.some(target => pending.has(target.id)) || cursor === null;
    for (const [id, item] of menu.buttons) {
      const have = targets.filter(target => idsFor(target.article).includes(id)).length;
      const state = targets.length && have === targets.length ? 'true' : have ? 'mixed' : 'false';
      if (menu.explicit) {
        item.dataset.state = state;
        item.setAttribute('aria-label', item.querySelector('.tag-menu-name').textContent + ': ' +
          (state === 'true' ? 'all selected messages' : state === 'mixed' ? 'some selected messages' : 'no selected messages'));
        item.querySelector('.tag-add').setAttribute('aria-disabled', String(locked || have === targets.length));
        item.querySelector('.tag-remove').setAttribute('aria-disabled', String(locked || !have));
      } else item.setAttribute('aria-pressed', state);
      item.firstElementChild.textContent = state === 'true' ? '✓' : state === 'mixed' ? '–' : '';
      item.setAttribute('aria-disabled', String(locked));
    }
    const text = targets.some(target => pending.has(target.id)) ? 'Updating tags…' : menu.error ||
      (!catalog ? catalogError || 'Loading tags…' : !targets.length ? 'These messages are no longer available.' : '');
    if (menu.status.textContent !== text) menu.status.textContent = text;
  }
  async function toggle(menu, tagID, operation) {
    const owner = session(), tag = catalog?.byID.get(tagID);
    if (!owner || !menus.has(menu) || !menu.current() || !tag || !available(tag) || cursor === null) return;
    const targets = liveTargets(menu);
    if (!targets.length || targets.length > MAX_TAGGED_MESSAGES || targets.some(target => pending.has(target.id))) return;
    const ids = targets.map(target => target.id), adding = operation ? operation === 'add' : !targets.every(target => idsFor(target.article).includes(tagID));
    if (operation && targets.every(target => idsFor(target.article).includes(tagID) === adding)) return;
    for (const target of targets) target.article.querySelector(':scope > .tag-error')?.remove();
    menu.error = '';
    for (const id of ids) pending.add(id);
    for (const open of menus) updateMenu(open);
    busyChanged();
    let failure = '';
    try {
      const reply = await call('/api/v1/messages/tags', owner, {method: 'POST', body: {message_ids: ids, [adding ? 'add' : 'remove']: [tagID]}});
      if (owner !== session()) return;
      const acks = reply?.changes;
      if (!Array.isArray(acks) || acks.length !== ids.length || !acks.every((c, i) => validChange(c) && c.id === ids[i] &&
          c.tags.includes(tagID) === adding)) throw new Error('The server did not confirm this tag change.');
      for (const c of acks) merge(c);
    } catch (error) {
      if (owner !== session() || error.name === 'AbortError') return;
      failure = error.code === 'tag_not_allowed' ? 'This tag is no longer available in this timeline.' :
        error.code === 'not_found' ? 'A message is no longer available. Nothing was changed.' : error.message;
      if (error.code === 'tag_not_allowed') void loadCatalog();
    } finally {
      if (owner === session()) {
        for (const id of ids) pending.delete(id);
        if (failure) {
          const text = `Could not change tags: ${failure}`;
          if (menus.has(menu)) menu.error = text;
          else if (targets.length === 1) {
            const note = document.createElement('p');
            note.className = 'tag-error'; note.setAttribute('role', 'status'); note.textContent = text;
            targets[0].article.append(note);
          } else notice = text;
        }
        for (const open of menus) updateMenu(open);
        menu.report(failure ? 'Could not change tags: ' + failure : 'Updated tags for ' + ids.length + ' selected ' + (ids.length === 1 ? 'message.' : 'messages.'), !!failure);
        busyChanged();
        renderPage();
      }
    }
  }

  // ---- Tags page ----
  function messageCount(n) { return tagCount(n, 'message', 'messages'); }
  function row(tag) {
    const li = document.createElement('li');
    li.className = 'tag-row'; li.dataset.tagId = tag.id;
    const dot = document.createElement('span'); dot.className = `tag-dot tag-color-${tag.color}`; dot.setAttribute('aria-hidden', 'true');
    const name = document.createElement('span'); name.className = 'tag-name'; name.textContent = tag.name;
    const count = document.createElement('span'); count.className = 'tag-count'; count.textContent = messageCount(tag.count);
    const edit = document.createElement('button');
    edit.type = 'button'; edit.className = 'secondary'; edit.textContent = 'Edit'; edit.dataset.action = 'edit';
    edit.setAttribute('aria-label', `Edit ${tag.name}`);
    edit.addEventListener('click', () => openEditor(tag.id, edit));
    const remove = document.createElement('button');
    remove.type = 'button'; remove.className = 'secondary danger-quiet'; remove.textContent = 'Delete'; remove.dataset.action = 'delete';
    remove.setAttribute('aria-label', `Delete ${tag.name}`);
    remove.addEventListener('click', () => void deleteTag(tag.id, remove));
    edit.disabled = remove.disabled = !!busy;
    li.append(dot, name, count, edit, remove);
    return li;
  }
  function renderPage() {
    if (page.hidden) return;
    const {name} = room();
    subtitle.textContent = `Timeline: ${name}`;
    localTitle.textContent = `Only in “${name}”`;
    const shared = catalog ? catalog.tags.filter(tag => tag.scope === 'all') : [], own = ownTags();
    const active = document.activeElement?.closest?.('.tag-row button');
    const focus = active && {id: active.closest('.tag-row').dataset.tagId, action: active.dataset.action};
    sharedSection.querySelector('ul').replaceChildren(...shared.map(row));
    localSection.querySelector('ul').replaceChildren(...own.map(row));
    sharedSection.hidden = !shared.length; localSection.hidden = !own.length;
    empty.hidden = !catalog || shared.length > 0 || own.length > 0;
    if (focus) page.querySelector(`.tag-row[data-tag-id="${focus.id}"] [data-action="${focus.action}"]`)?.focus({preventScroll: true});
    const text = busy || (syncError && `Could not sync tags: ${syncError}`) || (!catalog && catalogError) ||
      (!catalog ? 'Loading tags…' : '') || catalogError || notice;
    if (pageStatus.textContent !== text) pageStatus.textContent = text;
    retry.hidden = !catalogError || !!catalogRead;
    addButton.disabled = !catalog || !!busy;
    copyButton.disabled = !catalog || !!busy || !own.length;
    copyNote.textContent = catalog && !own.length ? 'This timeline has no tags of its own.' : '';
  }
  function pageChanged() {
    if (page.hidden) { closeEditor(); closeCopy(); notice = ''; return; }
    renderPage();
    void loadCatalog(); // Counts change with every assignment; the revision does not.
  }
  // A page write is a single explicit request. Its result arrives through the catalog it replaces.
  async function write(label, work) {
    const owner = session(), mine = generation;
    if (!owner || busy) return false;
    busy = label; notice = ''; renderPage();
    try { notice = await work(owner) || ''; return true; }
    catch (error) {
      if (owner !== session() || mine !== generation || error.name === 'AbortError') return false;
      notice = writeError(error);
      return false;
    } finally {
      // The page stays busy until it shows the catalog this write produced (or the one
      // that refused it): the next action must carry that revision, not the old one.
      if (owner === session() && mine === generation) await new Promise(resolve => { waiters.push(resolve); void loadCatalog(); });
      if (owner === session() && mine === generation) { busy = ''; renderPage(); }
    }
  }
  function writeError(error) {
    return {tags_changed: 'Tags changed on another device. Review them and try again.',
      not_found: 'This tag no longer exists.', tag_name_taken: 'Another tag already uses this name here.',
      tag_limit: 'Ferry allows at most 64 tags. Delete one first.', timeline_not_found: 'That timeline no longer exists.',
      tag_not_allowed: 'Only this timeline’s own tags can be copied.'}[error.code] || `Could not save: ${error.message}`;
  }

  function selectedColor() { return editorForm.querySelector('input[name="tag-color"]:checked')?.value || 'gray'; }
  function syncScopeNote() { scopeNote.textContent = shareBox.checked ? 'Available in every timeline.' : `Only in “${room().name}”.`; }
  function showKeep(show) {
    keepStep.hidden = !show;
    $('tag-fields').hidden = $('tag-form-buttons').hidden = show;
  }
  function openEditor(id, opener) {
    const tag = id ? catalog?.byID.get(id) : null;
    if (!catalog || busy || !session() || editing || (id && !tag)) return;
    editing = {tag, revision: catalog.revision, opener, saving: false, changes: null};
    editorTitle.textContent = tag ? 'Edit tag' : 'Add tag';
    nameInput.value = tag?.name || '';
    for (const input of editorForm.querySelectorAll('input[name="tag-color"]')) input.checked = input.value === (tag?.color || 'gray');
    shareBox.checked = tag ? tag.scope === 'all' : true;
    editorStatus.textContent = ''; syncScopeNote(); showKeep(false); syncEditor();
    editor.showModal(); nameInput.focus();
  }
  function syncEditor() {
    const saving = !!editing?.saving;
    for (const el of editorForm.querySelectorAll('input, button')) el.disabled = saving && el.id !== 'tag-editor-cancel' && el.id !== 'tag-keep-cancel';
  }
  function closeEditor(restoreFocus = false) {
    const e = editing;
    if (!e) return;
    editing = null;
    if (editor.open) editor.close();
    if (restoreFocus && e.opener?.isConnected && !page.hidden) e.opener.focus({preventScroll: true});
  }
  function changesFor(e) {
    const name = nameInput.value.trim(), color = selectedColor(), shared = shareBox.checked, timeline = room().id;
    const scope = shared ? {scope: 'all'} : {scope: 'timeline', timeline_id: timeline};
    if (!e.tag) return {name, color, ...scope};
    const changes = {};
    if (name !== e.tag.name) changes.name = name;
    if (color !== e.tag.color) changes.color = color;
    if (shared !== (e.tag.scope === 'all')) Object.assign(changes, scope);
    return changes;
  }
  async function saveEditor() {
    const e = editing;
    if (!e || e.saving || busy) return;
    const problem = tagNameProblem(nameInput.value);
    if (problem) { editorStatus.textContent = problem; nameInput.focus(); return; }
    const changes = changesFor(e);
    if (!Object.keys(changes).length) { closeEditor(true); return; }
    if (e.tag?.scope === 'all' && changes.scope === 'timeline') {
      // Exact count before taking a shared tag out of every other timeline.
      e.saving = true; syncEditor(); editorStatus.textContent = 'Checking messages in other timelines…';
      const owner = session();
      try {
        const usage = await call(`/api/v1/tags/${e.tag.id}/usage`, owner);
        if (editing !== e || owner !== session()) return;
        const here = usage?.timelines?.[room().id] ?? 0;
        if (!Number.isSafeInteger(usage?.total) || typeof usage.timelines !== 'object' || !Number.isSafeInteger(here) || here < 0 || here > usage.total) {
          throw new Error('Invalid tag usage from server.');
        }
        const outside = usage.total - here, start = `“${e.tag.name}” will belong only to “${room().name}”.`;
        keepMessage.textContent = outside ? `${start} It will be removed from ${messageCount(outside)} in other timelines. The messages stay.` :
          `${start} No messages in other timelines use it.`;
        e.changes = changes; editorStatus.textContent = '';
        showKeep(true); $('tag-keep-cancel').focus();
      } catch (error) {
        if (editing === e && owner === session() && error.name !== 'AbortError') editorStatus.textContent = writeError(error);
      } finally { if (editing === e) { e.saving = false; syncEditor(); } }
      return;
    }
    await submitEditor(e, changes);
  }
  async function submitEditor(e, changes) {
    e.saving = true; syncEditor(); editorStatus.textContent = 'Saving…';
    let keepOpen = false;
    const done = await write(e.tag ? 'Saving tag…' : 'Adding tag…', async owner => {
      try {
        if (!e.tag) {
          await call('/api/v1/tags', owner, {method: 'POST', body: changes, expect: 201});
          return `Added “${changes.name}”.`;
        }
        const reply = await call(`/api/v1/tags/${e.tag.id}`, owner, {method: 'PATCH', body: {expected_revision: e.revision, ...changes}});
        const removed = Number.isSafeInteger(reply?.removed) ? reply.removed : 0;
        return `Saved “${changes.name || e.tag.name}”.` + (removed ? ` Removed it from ${messageCount(removed)} in other timelines.` : '');
      } catch (error) {
        // A name clash or a bad name is fixable in place; anything else needs a fresh review.
        if (editing === e && (error.code === 'tag_name_taken' || error.status === 400)) {
          keepOpen = true; editorStatus.textContent = writeError(error);
        }
        throw error;
      }
    });
    if (editing !== e) return;
    e.saving = false; syncEditor();
    if (done || !keepOpen) closeEditor(true);
    else { showKeep(false); nameInput.focus(); notice = ''; renderPage(); }
  }

  async function deleteTag(id, clicked) {
    const tag = catalog?.byID.get(id), owner = session();
    if (!tag || busy || !owner) return;
    // Rows are rebuilt on every repaint: consent follows this tag's current Delete button.
    const origin = () => page.querySelector(`.tag-row[data-tag-id="${id}"] [data-action="delete"]`);
    const scope = confirmationScope(clicked), revision = catalog.revision;
    if (!scope) return;
    busy = 'Checking messages…'; renderPage();
    let total;
    try {
      const usage = await call(`/api/v1/tags/${id}/usage`, owner);
      if (!Number.isSafeInteger(usage?.total) || usage.total < 0) throw new Error('Invalid tag usage from server.');
      total = usage.total;
    } catch (error) {
      if (owner === session() && error.name !== 'AbortError') notice = writeError(error);
      return;
    } finally { if (owner === session()) { busy = ''; renderPage(); } }
    const eligible = () => owner === session() && origin() && confirmationScope(origin()) === scope && !busy && catalog?.byID.get(id)?.scope === tag.scope;
    if (!eligible() || await requestConfirmation({title: 'Delete tag?',
      message: `Delete tag “${tag.name}”? It will be removed from ${messageCount(total)}${tag.scope === 'all' ? ', in all timelines' : ''}. The messages stay.`,
      action: 'Delete tag', destructive: true, returnFocus: origin(), isCurrent: eligible}) !== true || !eligible()) return;
    await write('Deleting tag…', async signal => {
      const reply = await call(`/api/v1/tags/${id}`, signal, {method: 'DELETE', body: {expected_revision: revision}});
      const removed = Number.isSafeInteger(reply?.removed) ? reply.removed : 0;
      return `Deleted “${tag.name}”. Removed it from ${messageCount(removed)}.`;
    });
    if (!page.hidden) (page.querySelector('.tag-row button') || addButton).focus({preventScroll: true});
  }

  function openCopy() {
    const own = ownTags();
    if (!catalog || busy || !session() || copying || !own.length) return;
    copying = {revision: catalog.revision, from: room().id, own};
    copyTarget.replaceChildren();
    const targets = renderCopyTargets();
    copyList.replaceChildren(...own.map(tag => {
      const label = document.createElement('label'), box = document.createElement('input');
      box.type = 'checkbox'; box.value = tag.id; box.checked = true;
      const dot = document.createElement('span'); dot.className = `tag-dot tag-color-${tag.color}`; dot.setAttribute('aria-hidden', 'true');
      label.append(box, dot, tag.name);
      return label;
    }));
    syncCopy(); copyDialog.showModal(); (targets ? copyTarget : $('tag-copy-cancel')).focus();
    refreshRooms(); // A timeline added on another device is a valid target.
  }
  // The other timelines of the last catalog read. A choice survives a refresh only while its timeline does.
  function renderCopyTargets() {
    const here = room(), targets = here.rooms.filter(r => r.id !== here.id), chosen = copyTarget.value;
    const choose = new Option('Choose a timeline', ''); choose.disabled = true;
    copyTarget.replaceChildren(choose, ...targets.map(r => new Option(r.name, r.id)));
    copyTarget.value = targets.some(r => r.id === chosen) ? chosen : '';
    if (!copying.saving) copyStatus.textContent = targets.length ? '' : 'There are no other timelines.';
    return targets.length;
  }
  function syncCopy() {
    const saving = !!copying?.saving;
    copyTarget.disabled = saving;
    for (const box of copyList.querySelectorAll('input')) box.disabled = saving;
    copySubmit.disabled = saving || !copyTarget.value || !copyList.querySelector('input:checked');
  }
  function closeCopy() {
    if (!copying) return;
    copying = null;
    if (copyDialog.open) copyDialog.close();
  }
  async function submitCopy() {
    const c = copying;
    if (!c || c.saving || copySubmit.disabled) return;
    const to = copyTarget.value, target = copyTarget.selectedOptions[0]?.textContent || '';
    const ids = Array.from(copyList.querySelectorAll('input:checked'), box => box.value);
    c.saving = true; syncCopy(); copyStatus.textContent = 'Copying…';
    await write('Copying tags…', async owner => {
      const reply = await call('/api/v1/tags/copy', owner, {method: 'POST',
        body: {expected_revision: c.revision, from_timeline: c.from, to_timeline: to, tag_ids: ids}});
      if (!Array.isArray(reply?.created) || !Array.isArray(reply.skipped)) throw new Error('Invalid copy result from server.');
      const n = reply.created.length, m = reply.skipped.length;
      return `Copied ${tagCount(n, 'tag', 'tags')} to “${target}”.` + (m ? ` Skipped ${m} already there.` : '');
    });
    if (copying !== c) return;
    closeCopy();
    copyButton.focus({preventScroll: true});
  }

  editorForm.addEventListener('submit', event => { event.preventDefault(); void saveEditor(); });
  shareBox.addEventListener('change', syncScopeNote);
  $('tag-editor-cancel').addEventListener('click', () => { if (editing) closeEditor(true); });
  $('tag-keep-cancel').addEventListener('click', () => {
    if (!editing || editing.saving) return;
    editing.changes = null; showKeep(false); saveButton.focus();
  });
  $('tag-keep-accept').addEventListener('click', () => {
    const e = editing;
    if (e?.changes && !e.saving) void submitEditor(e, e.changes);
  });
  editor.addEventListener('cancel', event => { event.preventDefault(); if (editing && !editing.saving) closeEditor(true); });
  editor.addEventListener('close', () => { if (editing && !editor.open) editing = null; });
  copyForm.addEventListener('submit', event => { event.preventDefault(); void submitCopy(); });
  copyForm.addEventListener('change', syncCopy);
  $('tag-copy-cancel').addEventListener('click', () => { if (copying && !copying.saving) { closeCopy(); copyButton.focus({preventScroll: true}); } });
  copyDialog.addEventListener('cancel', event => { event.preventDefault(); if (copying && !copying.saving) closeCopy(); });
  copyDialog.addEventListener('close', () => { if (copying && !copyDialog.open) copying = null; });
  addButton.addEventListener('click', () => openEditor(null, addButton));
  copyButton.addEventListener('click', openCopy);
  retry.addEventListener('click', () => { catalogError = ''; void loadCatalog(); });

  function reset() {
    generation++;
    catalogRead?.abort(); catalogRead = null; readAgain = false;
    for (const resolve of waiters.splice(0)) resolve();
    supported = catalog = cursor = askedRevision = null;
    catalogError = syncError = notice = busy = '';
    states.clear(); pending.clear(); asked.clear(); unknown.clear();
    for (const menu of [...menus]) leave(menu, false);
    closeEditor(); closeCopy();
    for (const article of articles(document)) for (const note of article.querySelectorAll(':scope > .tag-error')) note.remove();
    // A hidden page is not repainted: take the old session's rows and messages off it now.
    for (const list of page.querySelectorAll('.tag-list')) list.replaceChildren();
    sharedSection.hidden = localSection.hidden = empty.hidden = retry.hidden = true;
    pageStatus.textContent = copyNote.textContent = ''; subtitle.textContent = 'Ferry timeline';
    syncSupport(); paintAll(); renderPage();
  }

  return {
    paint, paintGroup, menuItem, seedHistory, readPage, reset, pageChanged,
    query: () => supported === true && cursor !== null ? `&after_tag=${cursor}` : '',
    forget(id) { states.delete(id); pending.delete(id); },
    filterTag: id => shown() && availableTags().some(tag => tag.id === id),
    filterTags: () => (shown() ? availableTags() : []).map(tag => ({value: tag.id, label: tagPillName(tag.name), title: tag.name, color: tag.color})),
    tagName: id => availableTags().find(tag => tag.id === id)?.name || '',
    timelinesChanged() { renderOptions(); renderPage(); if (copying) { renderCopyTargets(); syncCopy(); } },
    get supported() { return supported === true; },
    get busy() { return pending.size > 0; },
    get shown() { return shown(); },
    // Off: close open Tags submenus, hide pills, menus, the page button and both tag pickers.
    preferenceChanged() {
      if (!shown()) for (const menu of [...menus]) leave(menu, false);
      syncSupport(); paintAll();
    },
  };
}
