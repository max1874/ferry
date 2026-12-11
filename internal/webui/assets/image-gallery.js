// The origin supplies a snapshot of admitted message bodies in presentation order.
// Keep only the current original and two neighbors per side; the strip is a moving
// five-cell window with the selected button in its middle cell, even at either end.
function showImageGallery({origin, entries, initial, trigger, read, cached, download, automatic, schedule, onClose}) {
  const dialog = document.querySelector('#image-gallery-template').content.firstElementChild.cloneNode(true);
  const find = selector => dialog.querySelector(selector);
  const photo = find('.gallery-image'), save = find('.viewer-save'), strip = find('.gallery-strip');
  const previous = find('.gallery-prev'), next = find('.gallery-next'), closeButton = find('.gallery-close');
  const caption = find('.gallery-caption'), notice = find('.gallery-notice span'), retry = find('.gallery-retry');
  const zoom = createImageZoom(find('.gallery-stage'), photo);
  const slots = new Map(), radius = 2;
  let index = initial, closed = false;

  function release(entry, slot) {
    slots.delete(entry);
    slot.controller.abort();
    slot.thumb.removeAttribute('src');
    slot.button.remove();
    if (slot.ownedURL) URL.revokeObjectURL(slot.ownedURL);
  }
  function dismiss() {
    if (closed) return;
    closed = true;
    zoom.dispose();
    dialog.close(); dialog.remove();
    photo.removeAttribute('src');
    for (const [entry, slot] of slots) release(entry, slot);
    onClose();
    if (localGate.open && trigger.isConnected && !trigger.closest('[hidden], details:not([open])')) trigger.focus({preventScroll: true});
  }
  function paintPhoto() {
    const entry = entries[index], slot = slots.get(entry), {name} = entry.message.file;
    const url = slot.url;
    photo.hidden = !url;
    if (url) {
      photo.alt = name;
      if (photo.getAttribute('src') !== url) photo.src = url;
      // Save uses the original download route, even when this is a HEIC rendering.
    } else {
      photo.removeAttribute('src');
    }
    save.hidden = !url;
    notice.textContent = url ? '' : slot.error || 'Loading image…';
    retry.hidden = !slot.error;
    zoom.refresh();
  }
  function unload(slot) {
    slot.thumb.removeAttribute('src'); slot.thumb.hidden = true;
    if (slot.ownedURL) URL.revokeObjectURL(slot.ownedURL);
    slot.ownedURL = slot.url = null; slot.bytes = slot.pixels = 0;
    slot.started = false;
  }
  function admit(entry, slot) {
    let bytes = 0, pixels = 0;
    for (const value of slots.values()) { bytes += value.bytes || 0; pixels += value.pixels || 0; }
    for (const [other, value] of slots) {
      if (bytes <= FerryImageLimit.maxBytes && pixels <= FerryImageLimit.previewPixels) return true;
      if (other === entries[index] || value === slot) continue;
      bytes -= value.bytes || 0; pixels -= value.pixels || 0; unload(value);
    }
    if (bytes <= FerryImageLimit.maxBytes && pixels <= FerryImageLimit.previewPixels) return true;
    // A neighboring thumbnail cannot evict the selected original.
    if (entry !== entries[index]) { unload(slot); return false; }
    return true;
  }
  async function load(entry, slot) {
    slot.started = true;
    const current = () => slots.get(entry) === slot && !slot.controller.signal.aborted;
    try {
      await schedule(slot.controller.signal, async () => {
        if (!current()) return;
        let url = cached(entry);
        if (!url) {
          const blob = await read(entry.message, slot.controller);
          if (!current()) return;
          url = slot.ownedURL = URL.createObjectURL(blob); slot.bytes = blob.size;
        }
        slot.thumb.src = url;
        await slot.thumb.decode();
        if (!current()) return;
        const pixels = imagePreviewPixels(slot.thumb);
        slot.pixels = slot.ownedURL ? pixels : 0;
        if (!admit(entry, slot)) return;
        slot.url = url; slot.thumb.hidden = false;
      });
    } catch (error) {
      if (!current()) return;
      unload(slot);
      slot.error = `Could not preview image. ${error.message}`;
      slot.button.title = slot.error;
    }
    if (entry === entries[index]) paintPhoto();
  }
  function makeSlot(entry) {
    const button = document.createElement('button');
    button.type = 'button';
    const number = document.createElement('span'), thumb = document.createElement('img');
    thumb.alt = ''; thumb.hidden = true;
    button.append(number, thumb);
    button.addEventListener('click', () => {
      if (slots.get(entry)?.button === button) select(entries.indexOf(entry));
    });
    const slot = {button, number, thumb, controller: new AbortController()};
    slots.set(entry, slot);
    return slot;
  }
  function select(i) {
    if (closed || i < 0 || i >= entries.length) return;
    const followFocus = strip.contains(document.activeElement) || document.activeElement === retry || document.activeElement === save ||
      (entries.length === 1 && [previous, next].includes(document.activeElement));
    index = i;
    const entry = entries[i];
    if (dialog.dataset.messageId !== entry.message.id) zoom.reset();
    dialog.dataset.messageId = entry.message.id;
    dialog.setAttribute('aria-label', entry.message.file.name);
    caption.textContent = `${i + 1} / ${entries.length} · ${entry.message.file.name}`;
    previous.disabled = next.disabled = entries.length === 1;
    const start = Math.max(i - radius, 0), window = entries.slice(start, i + radius + 1);
    for (const [item, slot] of slots) {
      if (!window.includes(item)) release(item, slot);
      else if (item !== entry && (entry.message.file.size > FerryImageLimit.legacyPreviewBytes ||
        item.message.file.size > FerryImageLimit.legacyPreviewBytes)) {
        // A large original is loaded only when selected, never as a neighbor.
        // Replace a queued slot as well, so an old read cannot repopulate it.
        release(item, slot);
      }
    }
    for (const [offset, item] of window.entries()) {
      const position = start + offset, active = position === i;
      const slot = slots.get(item) || makeSlot(item);
      slot.number.textContent = position + 1;
      slot.button.setAttribute('aria-label', `Show ${item.message.file.name}, ${position + 1} of ${entries.length}`);
      slot.button.setAttribute('aria-current', String(active));
      slot.button.tabIndex = active ? 0 : -1;
      slot.button.style.gridColumn = position - i + radius + 1;
      strip.append(slot.button);
      // Tap-to-preview doesn't authorize fetching neighboring files. Their numbered
      // buttons remain navigable, becoming thumbnails when explicitly selected.
      const nearby = item.message.file.size <= FerryImageLimit.legacyPreviewBytes && entry.message.file.size <= FerryImageLimit.legacyPreviewBytes;
      if (!slot.started && (active || nearby && (automatic || cached(item)))) void load(item, slot);
    }
    paintPhoto();
    if (followFocus) slots.get(entry).button.focus({preventScroll: true});
  }
  save.addEventListener('click', () => {
    if (!closed && !save.hidden) void download(entries[index].message, save);
  });
  retry.addEventListener('click', () => {
    const entry = entries[index], slot = slots.get(entry);
    if (slot?.error) { release(entry, slot); select(index); }
  });
  function step(delta) {
    if (entries.length > 1) select((index + delta + entries.length) % entries.length);
  }
  previous.addEventListener('click', () => step(-1));
  next.addEventListener('click', () => step(1));
  closeButton.addEventListener('click', dismiss);
  dialog.addEventListener('cancel', event => { event.preventDefault(); dismiss(); });
  dialog.addEventListener('click', event => { if (event.target === dialog || event.target.matches('.gallery-stage, .gallery-image')) dismiss(); });
  dialog.addEventListener('keydown', event => {
    if (event.altKey || event.ctrlKey || event.metaKey || !['ArrowLeft', 'ArrowRight'].includes(event.key)) return;
    event.preventDefault(); step(event.key === 'ArrowRight' ? 1 : -1);
  });
  document.querySelector('#app-shell').append(dialog);
  dialog.showModal(); select(initial);
  return {origin, close: dismiss, removed(body) {
    const at = entries.findIndex(entry => entry.body === body);
    if (at < 0) return;
    if (at === index) return dismiss();
    entries.splice(at, 1); select(index - (at < index ? 1 : 0));
  }};
}
