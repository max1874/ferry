// An in-place filter is a server search, not a predicate on loaded chat rows.
// Each visit owns its query ({kinds, tags}), exclusive cursor, reads and mounted
// previews. Only an explicit filter change/refresh, More or user scroll starts a page read.
function createTimelineFilter({isActive, fetchPage, isStale, hydrate, reveal, describe, focusTarget, observeProfiles = () => {}}) {
  const panel = document.getElementById('timeline-filter-panel'), list = document.getElementById('timeline-filter-results');
  const heading = document.getElementById('timeline-filter-heading');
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
      await FerryTransfer.bounded(s.controller.signal, signal => reveal(m.id, m.sequence, signal, admitted, editVersion(m)));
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
      const page = await FerryTransfer.bounded(s.controller.signal, signal => fetchPage({kinds: s.kinds, tags: s.tags, limit: RESULT_PAGE_SIZE, before: s.next}, signal));
      if (!current(s)) return;
      validateResultPage(page, s.next, 'filtered timeline');
      observeProfiles(page.messages);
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
    retireResultContext(list);
    visit?.controller.abort(); visit = null; resetScroll();
    panel.hidden = true; results.clear(); status.textContent = heading.textContent = '';
    refresh.hidden = more.hidden = true;
  }
  function show({kinds, tags}) {
    reset();
    visit = {kinds: [...kinds], tags: [...tags], controller: new AbortController(), next: 0};
    heading.textContent = describe(visit);
    panel.hidden = false;
    window.scrollTo({top: 0, behavior: 'instant'});
    void load(visit);
  }
  function invalidate(id, version = Infinity) {
    const hit = results.rows.get(id);
    if (!hit || editVersion(hit.message) >= version) return;
    const hadFocus = hit.article.contains(document.activeElement);
    results.remove(id); visit.changed = true; render(visit);
    if (hadFocus) focusTarget().focus({preventScroll: true});
  }
  more.addEventListener('click', () => { if (visit?.next) void load(visit); });
  refresh.addEventListener('click', () => {
    if (!current(visit) || document.hidden) return;
    focusTarget().focus({preventScroll: true}); // Refresh disappears when its new visit starts.
    show(visit);
  });
  return {show, reset, invalidate, has: id => results.rows.has(id),
    get active() { return Boolean(visit); }, get kinds() { return visit?.kinds || []; }, get tags() { return visit?.tags || []; },
    markChanged() { if (current(visit) && !visit.changed) { visit.changed = true; render(visit); } },
    preferenceChanged: results.preferenceChanged,
    feedChanged(page) {
      if (!visit || visit.changed || !visit.kinds.length) return;
      // An edit can introduce a link into a previously non-matching message.
      // Leave exact membership (including attachment classifications) to the server.
      // Tag membership changes arrive as tag changes, not as new rows: a new row carries no tag.
      const links = visit.kinds.includes('link'), files = visit.kinds.some(kind => kind !== 'link');
      if (links && page.edited_messages?.length || !visit.tags.length && page.messages.some(m => m.kind === 'text' ? links : files)) {
        visit.changed = true; render(visit);
      }
    },
  };
}

// A compact button opening a list of checkable entries. The caller owns the
// choice: an entry only proposes a change, and render() paints what applies.
function createFilterMenu({root, button, menu, multiple, allLabel, onToggle, onClear}) {
  const label = button.querySelector('.filter-menu-label');
  const items = () => [...menu.querySelectorAll('button')];
  let entries = [], chosen = [];

  function item(text, value, checked, entry) {
    const element = document.createElement('button');
    element.type = 'button'; element.tabIndex = -1; element.dataset.value = value;
    element.setAttribute('role', multiple ? 'menuitemcheckbox' : 'menuitemradio');
    element.setAttribute('aria-checked', String(checked));
    const check = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    check.setAttribute('viewBox', '0 0 24 24'); check.setAttribute('aria-hidden', 'true'); check.classList.add('filter-menu-check');
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path'); path.setAttribute('d', 'm5 12 5 5 9-10'); check.append(path);
    const name = document.createElement('span'); name.textContent = text;
    element.append(check);
    if (entry?.color) {
      const dot = document.createElement('span'); dot.className = `tag-dot tag-color-${entry.color}`; dot.setAttribute('aria-hidden', 'true');
      element.append(dot);
    }
    if (entry?.title && entry.title !== text) element.title = entry.title;
    element.append(name);
    return element;
  }
  function paint() {
    const focused = menu.contains(document.activeElement) ? document.activeElement.dataset.value : null;
    menu.replaceChildren(item(allLabel, '', !chosen.length), ...entries.map(entry => item(entry.label, entry.value, chosen.includes(entry.value), entry)));
    if (focused !== null) (items().find(i => i.dataset.value === focused) || items()[0]).focus({preventScroll: true});
  }
  function outside(event) { if (!root.contains(event.target)) close(false); }
  function fit() {
    menu.style.translate = '';
    const box = menu.getBoundingClientRect(), right = document.documentElement.clientWidth - 8;
    if (box.right > right) menu.style.translate = `${Math.max(8 - box.left, right - box.right)}px 0`;
  }
  function open() {
    if (button.disabled || root.hidden || !menu.hidden) return;
    if (!menu.children.length) paint();
    menu.hidden = false; button.setAttribute('aria-expanded', 'true'); fit();
    (items().find(i => i.getAttribute('aria-checked') === 'true') || items()[0]).focus({preventScroll: true});
    document.addEventListener('pointerdown', outside, true);
  }
  function close(focus) {
    if (menu.hidden) return;
    menu.hidden = true; button.setAttribute('aria-expanded', 'false');
    document.removeEventListener('pointerdown', outside, true);
    if (focus) button.focus({preventScroll: true});
  }
  button.addEventListener('click', () => { if (menu.hidden) open(); else close(true); });
  button.addEventListener('keydown', event => {
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') { event.preventDefault(); open(); }
  });
  menu.addEventListener('click', event => {
    const target = event.target.closest('button');
    if (!target) return;
    if (target.dataset.value) onToggle(target.dataset.value); else onClear();
    if (!multiple) close(true);
  });
  menu.addEventListener('keydown', event => {
    const list = items(), at = list.indexOf(document.activeElement);
    const move = {ArrowDown: at + 1, ArrowUp: at - 1, Home: 0, End: list.length - 1}[event.key];
    if (move !== undefined) { event.preventDefault(); list[(move + list.length) % list.length].focus(); }
    else if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); close(true); }
    else if (event.key === 'Tab') close(false);
  });
  return {
    close,
    // text: the short button label; name: the accessible state.
    render({entries: nextEntries = entries, chosen: nextChosen, text, name, hidden = false, disabled = false}) {
      entries = nextEntries; chosen = nextChosen;
      root.hidden = hidden; button.disabled = disabled;
      root.classList.toggle('is-empty', !chosen.length);
      label.textContent = text; button.setAttribute('aria-label', name); button.title = name;
      if (hidden || disabled) close(false);
      paint();
    },
  };
}
