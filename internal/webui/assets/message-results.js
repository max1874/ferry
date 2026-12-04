// Shared by Search, Favorites and the timeline filter. messageFrame/paintEditedText and fileBatchLayout
// also build the timeline: this adapter adds navigation, not a second bubble design.
// Filter first. Importing a whole timeline batch would expose nonmatching members.
function createResultList(element, {flat = false} = {}) {
  const rows = new Map();
  const layout = flat ? null : fileBatchLayout(element, () => preferences['group-files'], {newestFirst: true});

  function add(message, open, context = '') {
    const row = messageFrame(message);
    row.article.classList.add('message-result');
    if (message.kind === 'text') {
      paintEditedText(row.article, message);
      if (context) {
        const note = document.createElement('small');
        note.className = 'match-context'; note.textContent = `Match: ${context}`;
        row.body.before(note);
      }
    }
    const controls = row.controls = document.createElement('div');
    controls.className = 'result-controls';
    const go = document.createElement('button');
    go.type = 'button'; go.className = 'secondary go-to-message'; go.textContent = 'Go to message';
    go.addEventListener('click', open);
    controls.append(go); row.article.append(controls);
    rows.set(message.id, row);
    if (layout) layout.add(row);
    else { // Server order; no batch menus or actions on this surface.
      row.article.dataset.sequence = message.sequence;
      element.append(row.article);
    }
    return row;
  }

  function release(row) {
    for (const figure of row.article.querySelectorAll('.message-image')) disposeFigure(figure);
  }
  function remove(id) {
    const row = rows.get(id);
    if (!row) return;
    imageGallery?.removed(row.body);
    release(row); row.article.remove();
    layout?.removed(row); rows.delete(id);
  }
  function clear() {
    if (imageGallery?.origin === element) imageGallery.close();
    layout?.reset();
    for (const row of rows.values()) release(row);
    rows.clear(); element.replaceChildren(); // Disconnect site cards and thumbnails too.
  }
  function preferenceChanged(id) {
    if (id === 'group-files') layout?.refresh();
    if (!['images', 'show-media-players', 'links', 'auto-youtube-thumbnails'].includes(id)) return;
    for (const {message, body} of rows.values()) {
      if (message.kind === 'file' && (id === 'images' || id === 'show-media-players' && FerryMedia.kind(message.file))) displayFile(body, message);
      if ((id === 'links' || id === 'auto-youtube-thumbnails') && message.kind === 'text') renderPreviewText(body, message);
    }
  }
  return {rows, add, remove, clear, preferenceChanged};
}

function paintTextMessage(article, message) { paintEditedText(article, message); }
