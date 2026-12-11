// The origin supplies admitted message bodies in presentation order. Only an
// explicitly selected image reads full-size bytes. The five-cell strip uses
// lightweight thumbnails, with ownership independent of the timeline's URLs.
function showImageGallery({origin, entries, initial, trigger, read, thumbnail, cached, download, automatic, schedule, onClose}) {
  const dialog = document.querySelector('#image-gallery-template').content.firstElementChild.cloneNode(true);
  const find = selector => dialog.querySelector(selector);
  const photo = find('.gallery-image'), save = find('.viewer-save'), strip = find('.gallery-strip');
  const previous = find('.gallery-prev'), next = find('.gallery-next'), closeButton = find('.gallery-close');
  const caption = find('.gallery-caption'), notice = find('.gallery-notice span'), retry = find('.gallery-retry');
  const zoom = createImageZoom(find('.gallery-stage'), photo);
  const slots = new Map(), radius = 2;
  let index = initial, closed = false, full = null;

  function releaseFull() {
    if (!full) return;
    full.controller.abort();
    photo.removeAttribute('src');
    if (full.url) URL.revokeObjectURL(full.url);
    full = null;
  }
  function release(entry, slot) {
    slots.delete(entry); slot.controller.abort();
    slot.thumb.removeAttribute('src'); slot.button.remove();
    if (slot.ownedURL) URL.revokeObjectURL(slot.ownedURL);
  }
  function dismiss() {
    if (closed) return;
    closed = true;
    zoom.dispose();
    dialog.close(); dialog.remove(); releaseFull();
    for (const [entry, slot] of slots) release(entry, slot);
    onClose();
    if (localGate.open && trigger.isConnected && !trigger.closest('[hidden], details:not([open])')) trigger.focus({preventScroll:true});
  }
  function paintPhoto() {
    const entry = entries[index], state = full?.entry === entry ? full : null, url = state?.url;
    photo.hidden = !url;
    if (url) { photo.alt = entry.message.file.name; if (photo.getAttribute('src') !== url) photo.src = url; }
    else photo.removeAttribute('src');
    save.hidden = !url;
    notice.textContent = url ? '' : state?.error || 'Loading image…';
    retry.hidden = !state?.error;
    zoom.refresh();
  }
  function loadFull(entry) {
    if (full?.entry === entry) return;
    releaseFull();
    const state = full = {entry, controller:new AbortController(), url:null, error:null};
    const current = () => !closed && full === state && !state.controller.signal.aborted;
    void (async () => {
      let url;
      try {
        await schedule(state.controller.signal, async () => {
          const blob = await read(entry.message, state.controller);
          if (!current()) return;
          url = URL.createObjectURL(blob);
          const probe = new Image(); probe.src = url;
          try { await decodeImagePreview(probe, state.controller.signal); imagePreviewPixels(probe); }
          finally { probe.removeAttribute('src'); }
          if (!current()) return;
          state.url = url; url = null;
        });
      } catch (error) {
        if (current()) state.error = `Could not open image. ${error.message}`;
      } finally {
        if (url) URL.revokeObjectURL(url);
        if (current()) paintPhoto();
      }
    })();
  }
  async function load(entry, slot) {
    slot.started = true;
    const current = () => !closed && slots.get(entry) === slot && !slot.controller.signal.aborted;
    try {
      await schedule(slot.controller.signal, async () => {
        if (!current()) return;
        let url = cached(entry);
        if (!url) {
          const blob = await thumbnail(entry.message, slot.controller);
          if (!current()) return;
          url = slot.ownedURL = URL.createObjectURL(blob);
        }
        slot.thumb.src = url;
        await decodeImagePreview(slot.thumb, slot.controller.signal);
        if (!current()) return;
        imagePreviewPixels(slot.thumb);
        slot.thumb.hidden = false;
      });
    } catch (error) {
      if (!current()) return;
      slot.thumb.removeAttribute('src'); slot.thumb.hidden = true;
      if (slot.ownedURL) URL.revokeObjectURL(slot.ownedURL);
      slot.ownedURL = null;
      slot.button.title = 'Thumbnail unavailable. Select to open the image.';
    } finally {
      if (current()) slot.settled = true;
    }
  }
  function makeSlot(entry) {
    const button = document.createElement('button'); button.type = 'button';
    const number = document.createElement('span'), thumb = document.createElement('img');
    thumb.alt = ''; thumb.hidden = true; button.append(number,thumb);
    button.addEventListener('click', () => { if (slots.get(entry)?.button === button) select(entries.indexOf(entry)); });
    const slot = {button,number,thumb,controller:new AbortController()};
    slots.set(entry,slot); return slot;
  }
  function select(i) {
    if (closed || i < 0 || i >= entries.length) return;
    const followFocus = strip.contains(document.activeElement) || document.activeElement === retry || document.activeElement === save ||
      (entries.length === 1 && [previous,next].includes(document.activeElement));
    index = i;
    const entry = entries[i];
    const selectionChanged = dialog.dataset.messageId !== entry.message.id;
    // A new explicit selection takes the shared read slot before unfinished
    // strip work. Completed thumbnails retain their element and owned URL.
    if (selectionChanged) zoom.reset();
    if (selectionChanged) for (const [item,slot] of slots) {
      if (slot.started && !slot.settled) release(item,slot);
    }
    dialog.dataset.messageId = entry.message.id;
    dialog.setAttribute('aria-label',entry.message.file.name);
    caption.textContent = `${i+1} / ${entries.length} · ${entry.message.file.name}`;
    previous.disabled = next.disabled = entries.length === 1;
    loadFull(entry); // Selection has priority over optional strip reads.
    const start = Math.max(i-radius,0), window = entries.slice(start,i+radius+1);
    for (const [item,slot] of slots) if (!window.includes(item)) release(item,slot);
    for (const [offset,item] of window.entries()) {
      const position = start+offset, active = position === i, slot = slots.get(item) || makeSlot(item);
      slot.number.textContent = position+1;
      slot.button.setAttribute('aria-label',`Show ${item.message.file.name}, ${position+1} of ${entries.length}`);
      slot.button.setAttribute('aria-current',String(active)); slot.button.tabIndex = active ? 0 : -1;
      slot.button.style.gridColumn = position-i+radius+1; strip.append(slot.button);
      if (!slot.started && (active || automatic || cached(item))) void load(item,slot);
    }
    paintPhoto();
    if (followFocus) slots.get(entry).button.focus({preventScroll:true});
  }
  save.addEventListener('click', () => { if (!closed && !save.hidden) void download(entries[index].message,save); });
  retry.addEventListener('click', () => { if (full?.error) { releaseFull(); select(index); } });
  function step(delta) { if (entries.length > 1) select((index+delta+entries.length)%entries.length); }
  previous.addEventListener('click', () => step(-1)); next.addEventListener('click', () => step(1));
  closeButton.addEventListener('click',dismiss);
  dialog.addEventListener('cancel',event => { event.preventDefault(); dismiss(); });
  dialog.addEventListener('click',event => { if (event.target === dialog || event.target.matches('.gallery-stage, .gallery-image')) dismiss(); });
  dialog.addEventListener('keydown',event => {
    if (event.altKey || event.ctrlKey || event.metaKey || !['ArrowLeft','ArrowRight'].includes(event.key)) return;
    event.preventDefault(); step(event.key === 'ArrowRight' ? 1 : -1);
  });
  document.querySelector('#app-shell').append(dialog); dialog.showModal(); select(initial);
  return {origin,close:dismiss,get activeIDs() { return [...new Set([...slots.keys(), ...(full ? [full.entry] : [])].map(entry => entry.message.id))]; },removed(body, id) {
    const at = entries.findIndex(entry => entry.body === body || id && entry.message.id === id);
    if (at < 0) return;
    if (at === index) return dismiss();
    const entry = entries[at],slot = slots.get(entry);
    if (slot) release(entry,slot);
    entries.splice(at,1); select(index-(at<index ? 1 : 0));
  }};
}
