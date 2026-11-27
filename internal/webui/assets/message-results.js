// Shared by Search and Favorites. messageFrame/paintTextMessage and fileBatchLayout
// also build the timeline: this adapter adds navigation, not a second bubble design.
// Filter first. Importing a whole timeline batch would expose nonmatching members.
function createResultList(element) {
  const rows = new Map();
  const layout = fileBatchLayout(element, () => preferences['group-files'], {newestFirst: true});

  function add(message, open, context = '') {
    const row = messageFrame(message);
    row.article.classList.add('message-result');
    if (message.kind === 'text') {
      paintTextMessage(row.article, message);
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
    layout.add(row);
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
    layout.removed(row); rows.delete(id);
  }
  function clear() {
    if (imageGallery?.origin === element) imageGallery.close();
    layout.reset();
    for (const row of rows.values()) release(row);
    rows.clear(); element.replaceChildren(); // Disconnect site cards and thumbnails too.
  }
  function preferenceChanged(id) {
    if (id === 'group-files') layout.refresh();
    if (!['images', 'links', 'auto-youtube-thumbnails'].includes(id)) return;
    for (const {message, body} of rows.values()) {
      if (id === 'images' && message.kind === 'file') displayFile(body, message);
      if (id !== 'images' && message.kind === 'text') renderPreviewText(body, message);
    }
  }
  return {rows, add, remove, clear, preferenceChanged};
}
