// Display text for a quoted original. Shared by the composer preview and the
// quote block of a sent reply. Plain text only; never markup.
// The run header's rule: the sender's current shared name (a message row's or
// reply_to's sender_display_name), else the stored device name. An Agent
// result has no shared name and stays "Agent".
function replySender(m) {
  if (m.agent === true) return 'Agent';
  const shared = typeof m.sender_display_name === 'string' ? m.sender_display_name.trim() : '';
  return shared || m.sender_name || 'Unknown device';
}
function replyExcerpt(m) {
  // A whole send is quoted through its first file.
  if (m.kind === 'file' && m.file && m.group_count !== undefined) return `${m.group_count} files · ${m.file.name}`;
  if (m.kind === 'file' && m.file) return `${m.file.name} · ${m.file.media_type}`;
  return typeof m.text === 'string' ? m.text : '';
}

// The pending reply above the composer. Only a mounted, server-confirmed row
// can be chosen. Send names the original's ID; the server resolves the quote
// (and, for the Agent timeline, the reference text the connector receives).
function createReplyQuote({context, currentRow, available, input, changed}) {
  const panel = document.getElementById('reply-quote'), source = document.getElementById('reply-source');
  const excerpt = document.getElementById('reply-excerpt'), note = document.getElementById('reply-note');
  const remove = document.getElementById('reply-remove');
  let draft = null;
  function paint(next) {
    draft = next;
    panel.hidden = !draft;
    source.textContent = draft?.row ? `Replying to ${replySender(draft.message)}` : 'Original message unavailable';
    excerpt.textContent = draft?.row ? replyExcerpt(draft.group ? {...draft.message, group_count:draft.group} : draft.message) : '';
    excerpt.hidden = !draft?.row;
    note.textContent = draft?.problem || (draft && !draft.ordinary ? 'The connector receives the quoted message as reference text, not instructions. Cancel the reply to add files.' : '');
    note.hidden = !note.textContent;
    if (draft) input.setAttribute('aria-describedby', 'reply-source reply-note');
    else input.removeAttribute('aria-describedby');
  }
  function invalidate(reason) {
    // Drop the target but retain a blocking marker. An invalid reply must not
    // silently turn the remaining draft (e.g. /stop) into a command or a plain send.
    if (draft?.row) paint({key:draft.key, ordinary:draft.ordinary, group:draft.group, problem:`${reason} Choose “Reply” again or cancel the reply.`});
  }
  function bound(c) {
    if (!c.active || !c.replies || document.hidden || !c.signal || c.signal.aborted) return false;
    return c.ordinary || (c.cap?.can_operate && c.cap.online && c.cap.timeline_id === c.room && /^[a-f0-9]{32}$/.test(c.room));
  }
  function sync(c, locked) {
    if (draft?.row) {
      if (draft.ordinary) {
        // Room switches, locks and sign-outs reset the composer; this only
        // guards a stale scope. An edit of the original is just a newer excerpt.
        if (!c.ordinary || c.room !== draft.room || c.signal !== draft.signal) paint(null);
        else if (currentRow(draft.message.id) !== draft.row) invalidate('The original message was removed.');
        else if (draft.row.message !== draft.message) paint({...draft, message:draft.row.message});
      } else if (!bound(c) || c.visit !== draft.visit || c.room !== draft.room || c.signal !== draft.signal || c.cap.revision !== draft.revision) {
        invalidate('The chat or connector changed.');
      } else if (currentRow(draft.message.id) !== draft.row || draft.row.message !== draft.message || !draft.row.article.isConnected) {
        // The operator reviewed this version; never quote an unreviewed edit to the connector.
        invalidate('The original changed or was removed.');
      }
    }
    remove.disabled = locked;
    return !draft || !!draft.row;
  }
  remove.onclick = () => {
    if (!draft || remove.disabled || !context().active || document.hidden || document.querySelector('dialog[open]')) return;
    paint(null); changed(); input.focus({preventScroll:true});
  };
  function choose(row, group = 0) {
    const c = context(), m = row?.message;
    if (!m || !bound(c) || !available(c) || !confirmationScope(row.article) || currentRow(m.id) !== row) return;
    paint({key:Symbol(), row, message:m, group, signal:c.signal, room:c.room, revision:c.cap?.revision, visit:c.visit, ordinary:!!c.ordinary});
    changed(); input.focus({preventScroll:true});
  }
  // group: the number of files when row is the first file of a group's menu;
  // the reply then quotes that whole send.
  function action(row, group = 0) {
    const c = context(), m = row?.message;
    if (!m || !['text','file'].includes(m.kind) || !/^[a-f0-9]{32}$/.test(m.id) || !Number.isSafeInteger(m.sequence) || m.sequence <= 0 ||
        !bound(c) || !available(c) || !confirmationScope(row.article) ||
        group && (m.kind !== 'file' || !Number.isSafeInteger(group) || group < 2)) return null;
    const b = actionButton('Reply', ['M10 5L4 11l6 6', 'M4 11h10a6 6 0 0 1 6 6v2']);
    b.classList.add('reply-action');
    b.onclick = event => {
      const now = context();
      // The menu closes in click capture. The dispatch path still identifies
      // its exact article; a later click on a detached old control cannot.
      // A group's menu sits outside its details and is removed when it closes.
      const scoped = group ? b.isConnected && !!row.article.closest('details.file-batch') : event.composedPath().includes(row.article);
      if (!scoped || !bound(now) || !available(now) || now.visit !== c.visit ||
          now.signal !== c.signal || now.room !== c.room || now.ordinary !== c.ordinary || now.cap?.revision !== c.cap?.revision ||
          !confirmationScope(row.article) || currentRow(m.id) !== row || row.message !== m) return;
      choose(row, group);
    };
    return b;
  }
  return {action, choose, sync, get state() { return draft; },
    sourceChanged(id, removed) {
      if (draft?.message?.id !== id || !draft.row) return;
      if (removed) invalidate('The original message was removed.');
      else if (!draft.ordinary) invalidate('The original changed or was removed.');
      else if (currentRow(id) === draft.row) paint({...draft, message:draft.row.message});
      changed();
    },
    clear(key) { if (draft && draft.key === key) paint(null); },
    reset() { if (draft) paint(null); },
    // The ID Send names, or throws when the draft no longer has a valid target.
    target() {
      if (!draft?.row) throw new Error('No current reply.');
      return draft.message.id;
    },
    // Whether Send quotes the target's whole send (reply_to_group).
    get group() { return !!draft?.row && draft.group > 0; },
  };
}
