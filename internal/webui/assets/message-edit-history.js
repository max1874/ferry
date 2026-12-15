// A history version only restores the editor draft. Publishing still uses the
// editor's explicit Save and its current conflict/version check.
function createMessageEditHistory({host, message, request, current, restore, lostSession}) {
  const details = document.createElement('details'); details.className = 'edit-history';
  const summary = document.createElement('summary'); summary.textContent = 'Edit history';
  const status = document.createElement('p'); status.className = 'edit-status'; status.setAttribute('role', 'status');
  const list = document.createElement('ol'); list.className = 'edit-history-list';
  const more = document.createElement('button'); more.type = 'button'; more.className = 'secondary'; more.textContent = 'Load older versions'; more.hidden = true;
  details.append(summary, status, list, more); host.append(details);
  const integer = n => Number.isSafeInteger(n) && n >= 0;
  let controller = null, loaded = false, before = null, next = false, locked = false, disposed = false;
  const seen = new Set();
  function usable() { return !disposed && current() && details.isConnected; }
  function sync(busy = locked) {
    locked = busy;
    more.disabled = !!controller || locked;
    for (const b of list.querySelectorAll('button')) b.disabled = locked;
  }
  async function read() {
    if (!usable() || controller || loaded && !next) return;
    const owner = controller = new AbortController(), cursor = before;
    status.textContent = 'Loading edit history…'; sync();
    try {
      const data = await FerryExport.bounded(owner.signal, async signal => {
        const response = await request('/api/v1/messages/' + message.id + '/text-history?limit=50' + (cursor === null ? '' : '&before=' + cursor), {signal, cache:'no-store'});
        signal.throwIfAborted();
        if (response.status === 401) { lostSession(); throw new DOMException('Disconnected', 'AbortError'); }
        if (!response.ok) throw await responseError(response);
        const value = await response.json(); signal.throwIfAborted(); return value;
      });
      if (!usable() || owner.signal.aborted) return;
      if (data?.message_id !== message.id || !integer(data.current_edit_sequence) || !Array.isArray(data.revisions) ||
          data.revisions.length > 50 || typeof data.has_more !== 'boolean' ||
          data.revisions.some((r, i, all) => !integer(r?.edit_sequence) || typeof r.text !== 'string' ||
            new TextEncoder().encode(r.text).byteLength > 65536 || r.edit_sequence > data.current_edit_sequence ||
            cursor !== null && r.edit_sequence >= cursor || i > 0 && r.edit_sequence >= all[i-1].edit_sequence) ||
          data.has_more && (!data.revisions.length || !integer(data.next_before) || data.next_before <= 0 ||
            data.next_before !== data.revisions.at(-1).edit_sequence)) throw new Error('Invalid edit history response.');
      for (const revision of data.revisions) {
        if (seen.has(revision.edit_sequence)) continue;
        seen.add(revision.edit_sequence);
        const item = document.createElement('li'), label = document.createElement('strong'), text = document.createElement('pre');
        const when = revision.edited_at && new Date(revision.edited_at);
        const author = revision.edited_by_display_name || revision.edited_by;
        const version = revision.edit_sequence === data.current_edit_sequence ? 'Current version' : revision.edit_sequence === 0 ? 'Original version' : 'Previous version';
        const suffix = typeof author === 'string' && author ? ' · ' + author : '';
        if (when && Number.isFinite(when.valueOf())) FerryTimeDisplay.stamp(label, revision.edited_at, 'full', {prefix:version + ' · ', suffix});
        else label.textContent = version + suffix;
        text.textContent = revision.text;
        const button = document.createElement('button'); button.type = 'button'; button.className = 'secondary'; button.textContent = 'Restore to editor';
        button.addEventListener('click', () => {
          if (usable() && !locked) restore(revision.text);
        });
        item.append(label, text, button); list.append(item);
      }
      loaded = true; next = data.has_more; before = next ? data.next_before : null; more.hidden = !next;
      status.textContent = seen.size ? 'Restoring changes only your draft. Choose Save to publish.' : 'No saved versions are available.';
    } catch (error) {
      if (usable() && !owner.signal.aborted) {
        status.textContent = 'Could not read edit history: ' + error.message;
        more.hidden = false; more.textContent = 'Retry history';
      }
    } finally {
      if (controller === owner) { controller = null; sync(); }
    }
  }
  details.addEventListener('toggle', () => { if (details.open && !loaded) void read(); });
  more.addEventListener('click', () => { more.textContent = 'Load older versions'; void read(); });
  return {
    sync,
    open() { details.open = true; void read(); },
    dispose() { disposed = true; controller?.abort(); },
  };
}
