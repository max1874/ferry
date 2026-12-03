// Result surfaces reuse the chat frame and its presentation preferences.
function createResultList(element) {
  const rows = new Map();
  function add(message, open, context = '') {
    const row = messageFrame(message);
    row.article.classList.add('message-result');
    if (message.kind === 'text') {
      paintEditedText(row.article, message);
      if (context) { const note = document.createElement('small'); note.className = 'match-context';
        note.textContent = 'Match: ' + context; row.body.before(note); }
    }
    const controls = row.controls = document.createElement('div'); controls.className = 'result-controls';
    const go = document.createElement('button'); go.type = 'button'; go.className = 'secondary go-to-message'; go.textContent = 'Go to message';
    go.addEventListener('click', open); controls.append(go); row.article.append(controls);
    rows.set(message.id, row); row.article.dataset.sequence = message.sequence;
    const next = [...element.children].find(node => Number(node.dataset.sequence) < message.sequence);
    element.insertBefore(row.article, next || null);
    return row;
  }
  function remove(id) { const row = rows.get(id); if (!row) return;
    for (const figure of row.article.querySelectorAll('.message-image')) disposeFigure(figure);
    row.article.remove(); rows.delete(id);
  }
  function clear() { for (const id of [...rows.keys()]) remove(id); }
  function preferenceChanged(id) {
    if (id !== 'images') return;
    for (const {message, body} of rows.values()) if (message.kind === 'file') displayFile(body, message);
  }
  return {rows, add, remove, clear, preferenceChanged};
}
function paintTextMessage(article, message) { paintEditedText(article, message); }
