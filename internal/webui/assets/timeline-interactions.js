// The descriptor enables this layer for one active chat. Only explicit sends
// call POST. History, rendering, draft completion and receipt checks never do.
function createTimelineInteractions({quote: suppliedQuote, context, input, send, prefill, accepted, captureDraft = () => null, captureFiles, upload, fileError = () => '', recalled, currentRow, changed, request, lostSession, recheck}) {
  const $ = id => document.getElementById('interaction-' + id);
  const bar = $('bar'), opener = $('commands'), menu = $('menu'), check = $('check'), fresh = $('new');
  const normalHint = input.placeholder;
  let abandonReview = 0, pending = null, feedback = '', lastMenu = '', groupState = '', composing = false;
  // A settled notice describes one draft (or a reply button and an empty draft).
  // Pending/uncertain work owns feedback independently of edits in the textarea.
  let notice = null, edits = 0;
  const draftScope = () => ({edits, value:input.value, files:context().files, quote:quote.state?.key});
  const sameDraft = s => s.edits === edits && s.value === input.value && s.files === context().files && s.quote === quote.state?.key;
  const draftNotice = (message, scope = draftScope()) => { notice = {message, scope}; };
  const activity = createTurnActivity({context, request, lostSession, pending:() => !!pending});
  const menus = new Map(); // Only mounted chat rows that actually offered actions.
  // Opaque ticket verbs belong only to registered reply buttons, not the public catalogue.
  const catalogue = c => c.cap?.commands.filter(e => e.command !== '/pick' && e.command !== '/view') || [];
  function isCommandDraft(c, text) {
    if (!text.startsWith('/')) return false;
    const entries = catalogue(c), space = text.indexOf(' ');
    const stem = space < 0 ? text : text.slice(0, space);
    if (!entries.some(e => e.command === stem)) return false;
    if (space < 0) return true;
    // Match only the public single-line wire forms. Never trim/rewrite a draft
    // or resolve an ID, model, setting or button locally; the server decides.
    const arg = text.slice(space + 1);
    switch (stem) {
    case '/sessions': return /^(?:active|archived|(?:page )?[1-9][0-9]{0,2}|[a-zA-Z0-9-]{8,80})$/.test(arg);
    case '/name': return arg.length <= 80 && /^[^\p{White_Space}\p{Cc}]+(?: +[^\p{White_Space}\p{Cc}]+)*$/u.test(arg) && new Blob([arg]).size <= 80;
    case '/model': return /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$/.test(arg);
    case '/thinking': return /^(?:off|minimal|low|medium|high|xhigh|max)$/.test(arg);
    // Only the expanded catalogue has /next. Legacy /queue takes no argument.
    case '/queue': return arg === 'clear' && entries.some(e => e.command === '/next');
    default: return false; // /settings and other bare commands use server menus.
    }
  }
  const canOperate = c => c.active && !c.blocked && c.cap?.can_operate && c.cap.online && !document.hidden;
  const canSend = c => canOperate(c) && !c.files && !pending;
  // Ordinary timelines reply through the normal text send; files are not combined with a reply.
  const quote = suppliedQuote || createReplyQuote({context, currentRow, input, changed,
    available:c => !composing && (c.ordinary ? c.active && !c.blocked && !c.files : canSend(c))});
  const mediaReady = c => !quote.state && canOperate(c) && c.files && c.cap.media_version === 1 && c.cap.timeline_id === c.room && /^[a-f0-9]{32}$/.test(c.room);
  const canSendMedia = c => mediaReady(c) && (!pending || pending.media && !pending.busy && !pending.unknown && !pending.uploadUnknown &&
    current(pending) && pending.revision === c.cap.revision && pending.media.current() && !pending.ids.some(recalled));
  const newID = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('');
  function closeMenu(focus = false) {
    const restore = focus || menu.contains(document.activeElement);
    menu.hidden = true; menu.replaceChildren(); lastMenu = '';
    opener.setAttribute('aria-expanded', 'false');
    if (input.getAttribute('aria-describedby') === 'interaction-menu-hint') input.removeAttribute('aria-describedby');
    if (restore && !document.hidden && context().active) input.focus({preventScroll:true});
  }
  function button(label) {
    const b = document.createElement('button'); b.type = 'button'; b.className = 'secondary'; b.textContent = label;
    return b;
  }
  function matches(c) {
    const value = input.value;
    // Completion is not a second composer. Never discard a sentence, a multiline
    // draft, or queued files to make room for a command.
    return !quote.state && canSend(c) && (!value || /^\/[a-z0-9_]*$/.test(value)) ? catalogue(c).filter(e => e.command.startsWith(value)) : [];
  }
  function openMenu(focus = false) {
    const c = context(), entries = matches(c);
    if (!entries.length || composing) return closeMenu();
    const draft = input.value, key = JSON.stringify([c.cap.revision, draft, entries]);
    const rebuild = key !== lastMenu;
    if (rebuild) {
      if (menu.contains(document.activeElement)) input.focus({preventScroll:true});
      lastMenu = key; menu.replaceChildren();
      for (const {command, description} of entries) {
        const li = document.createElement('li'), b = button(command), detail = document.createElement('small');
        detail.textContent = description; b.append(detail); li.append(b); menu.append(li);
        b.onclick = () => {
          const now = context();
          if (!b.isConnected || menu.hidden || lastMenu !== key || input.value !== draft || c.cap.revision !== now.cap?.revision ||
              !matches(now).some(e => e.command === command)) return;
          closeMenu(); prefill(command); input.focus({preventScroll:true});
        };
      }
    }
    menu.hidden = false; opener.setAttribute('aria-expanded', 'true');
    input.setAttribute('aria-describedby', 'interaction-menu-hint');
    if (rebuild) menu.scrollTop = 0;
    if (focus) [...menu.querySelectorAll('button')].at(focus === 'last' ? -1 : 0)?.focus();
  }
  opener.onclick = () => menu.hidden ? openMenu(true) : closeMenu(true);
  function navigateButtons(event, group, escape) {
    if (event.isComposing || event.keyCode === 229 || event.defaultPrevented) return;
    if (event.key === 'Escape') { event.preventDefault(); escape(); return; }
    if (!['ArrowDown','ArrowRight','ArrowUp','ArrowLeft','Home','End'].includes(event.key)) return;
    const items = [...group.querySelectorAll('button')], index = items.indexOf(event.target);
    if (index < 0) return;
    // The tray's column count depends on available width, not the device type.
    const columns = group === menu ? items.findIndex(b => b.offsetTop !== items[0].offsetTop) : 1;
    const stride = Math.max(1, columns);
    const next = {Home:0, End:items.length-1, ArrowRight:(index+1)%items.length, ArrowLeft:(index+items.length-1)%items.length,
      ArrowDown:Math.min(index+stride, items.length-1), ArrowUp:Math.max(0, index-stride)}[event.key];
    event.preventDefault(); items[next].focus();
  }
  menu.onkeydown = e => navigateButtons(e, menu, () => closeMenu(true));
  input.addEventListener('compositionstart', () => { composing = true; closeMenu(); });
  function suggest() {
    const entries = matches(context());
    if (!composing && input.value.startsWith('/') && entries.some(e => e.command !== input.value)) openMenu();
    else closeMenu(); // No completion needed for a fully typed, unambiguous command.
  }
  input.addEventListener('compositionend', () => { composing = false; suggest(); });
  function closeOutside(e) {
    if (!menu.hidden && !menu.contains(e.target) && !opener.contains(e.target) && e.target !== input) closeMenu();
  }
  document.addEventListener('click', closeOutside);
  document.addEventListener('focusin', closeOutside);
  function updateGroup(row, c) {
    const entry = menus.get(row.message.id);
    if (!entry) return;
    if (c.cap && !entry.revision) entry.revision = c.cap.revision;
    const hide = !c.active || !c.cap?.can_operate || c.cap.revision !== entry.revision;
    const disable = entry.used || !canSend(c) || !!input.value || !!quote.state;
    if ((hide || disable) && c.active && !document.hidden && entry.group.contains(document.activeElement)) row.article.focus({preventScroll:true});
    if (hide) { entry.group.remove(); return; }
    entry.group.disabled = disable;
    // Repainting an image preview replaces the entire file body. Keep the
    // original buttons on the same article, including inside a batch tile.
    const host = row.message.kind === 'file' ? row.article : row.body;
    if (entry.group.parentElement !== host) host.append(entry.group);
  }
  function remove(id, removed = true) {
    quote.sourceChanged(id, removed);
    const entry = menus.get(id);
    if (entry?.group.contains(document.activeElement)) entry.row.article.focus({preventScroll:true});
    entry?.group.remove(); menus.delete(id);
  }
  function markup(row) {
    const m = row.message, c = context(); remove(m.id, false);
    const rows = m.agent === true && m.reply_markup?.inline_keyboard;
    if (c.ordinary || !Array.isArray(rows) || rows.length === 0 || rows.length > 8) return;
    const group = document.createElement('fieldset'); group.className = 'reply-keyboard'; group.setAttribute('aria-label', 'Reply options');
    group.onkeydown = e => navigateButtons(e, group, () => row.article.focus({preventScroll:true}));
    const entry = {row, group, revision:c.cap?.revision, used:false};
    const seen = new Set();
    for (const choices of rows) {
      if (!Array.isArray(choices) || !choices.length || choices.length > 4 || seen.size + choices.length > 16) return;
      const line = document.createElement('div');
      if (choices.length > 1) line.className = 'reply-action-row';
      for (const choice of choices) {
        if (!choice || typeof choice.text !== 'string' || !choice.text.trim() || typeof choice.callback_data !== 'string' || !choice.callback_data || seen.has(choice.callback_data)) return;
        seen.add(choice.callback_data);
        const b = button(choice.text); line.append(b);
        b.onclick = () => {
          const now = context();
          if (entry.used || composing || quote.state || document.querySelector('dialog[open]') || !b.isConnected || group.disabled || !canSend(now) || input.value ||
              (m.kind === 'file' && b.closest('details:not([open])')) || now.cap.revision !== entry.revision ||
              currentRow(m.id) !== row || row.message !== m || menus.get(m.id) !== entry) return;
          // All siblings refer to this one choice. Fence the whole row even
          // before its edit delta arrives. A new version has fresh callback IDs.
          entry.used = true; row.article.focus({preventScroll:true});
          void submit({kind:'action', callback_data:choice.callback_data}, undefined, () => { entry.used = false; });
        };
      }
      group.append(line);
    }
    menus.set(m.id, entry); updateGroup(row, c);
  }
  function syncHint(c = context()) {
    input.placeholder = input.form?.classList.contains('is-collapsed') ? 'Message' :
      quote.state ? 'Write your reply' : c.cap ? c.files ? 'Optional caption' : c.hint : normalHint;
  }
  function sync() {
    const c = context(), ready = canSend(c), validQuote = quote.sync(c, !!pending);
    const literal = !!quote.state || input.value.startsWith('/') && !isCommandDraft(c, input.value);
    if (!c.active || document.hidden || pending?.busy) ++abandonReview;
    bar.hidden = c.ordinary || !c.active;
    activity.sync(c);
    syncHint(c);
    if (pending?.uploading && !sameSend(pending, c)) pending.uploading.stopped = true;
    const label = !c.ordinary && !c.files && c.cap && literal ? 'Send as text' : 'Send';
    send.setAttribute('aria-label', label); send.title = label;
    send.classList.toggle('literal-send', label === 'Send as text');
    if (!validQuote || !c.ordinary && !(c.files ? canSendMedia(c) : ready)) send.disabled = true;
    if (notice && !sameDraft(notice.scope)) notice = null;
    const message = [feedback, notice?.message].filter(Boolean).join(' ');
    const staleBatch = pending?.media && c.cap && pending.revision !== c.cap.revision;
    const text = c.ordinary ? '' : pending?.media && pending.ids.some(recalled) ? 'An uploaded file was deleted. This set cannot be submitted.' :
      staleBatch ? 'The connector binding changed. This file draft cannot be submitted.' :
      !c.files && c.cap?.can_operate && c.cap.online ? '' : c.status;
    if ($('state').textContent !== text) $('state').textContent = text;
    if ($('feedback').textContent !== message) $('feedback').textContent = message;
    check.hidden = !pending?.unknown;
    fresh.hidden = !pending?.unknown && !(pending?.media && !pending.busy);
    fresh.textContent = pending?.media ? 'Discard file draft' : 'Start a new turn';
    check.disabled = fresh.disabled = !!pending?.busy;
    opener.hidden = !c.cap?.can_operate || !catalogue(c).length;
    opener.disabled = !matches(c).length;
    if (!menu.hidden) { if (opener.disabled) closeMenu(); else openMenu(); }
    const next = JSON.stringify([c.active, !!c.cap, c.cap?.can_operate, c.cap?.revision, !!ready, !!input.value, !!quote.state]);
    if (groupState !== next) { groupState = next; for (const {row} of menus.values()) updateGroup(row, c); }
  }
  const path = p => `/api/v1/timelines/${p.room}/interactions`;
  function current(p) { return pending === p && !p.signal.aborted && context().signal === p.signal; }
  async function exchange(p, body) {
    const post = !!body;
    try {
      await FerryExport.bounded(p.signal, async signal => {
        const response = await request(path(p) + (post ? '' : '/' + p.id), {method:post ? 'POST' : 'GET', cache:'no-store', signal,
          ...(post ? {headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)} : {})});
        signal.throwIfAborted(); if (!current(p)) return;
        if (response.status === 401) { lostSession(); return; }
        if (!response.ok) {
          const error = await responseError(response); signal.throwIfAborted(); if (!current(p)) return;
          // Only a server-owned rejection is definite. A proxy error, timeout,
          // malformed ACK or missing receipt is not proof that no turn ran.
          if (post && error.code && response.status >= 400 && response.status < 500 && response.status !== 408) {
            // A busy session rejected admission without consuming the choice.
            if (response.status === 429 || error.code === 'ai_offline' || error.code === 'ai_session_busy') p.releaseChoice?.();
            if (!p.media) pending = null; // A rejected file turn still owns all its upload ACKs.
            // Older servers report a session choice even for a rejected queue read.
            // Keep a newer server's more specific explanation when available.
            const legacyBusy = error.code === 'ai_session_busy' && error.message === 'session choice requires settled work; check the queue and retry';
            const reason = !legacyBusy ? error.message : body.text === '/queue' ? 'Session busy. Wait for current work to finish.' :
              'Session busy. Wait for current work to finish or inspect /queue.';
            if (p.media) feedback = `Not submitted: ${reason}`;
            else { feedback = ''; draftNotice(`Not submitted: ${reason}`, p.scope); }
            recheck(); return;
          }
          throw error;
        }
        const ack = await response.json(); signal.throwIfAborted(); if (!current(p)) return;
        if (ack?.id !== p.id || typeof ack.state !== 'string' || !ack.state.trim()) throw new Error('Invalid interaction receipt.');
        feedback = ''; // From here the receipt, not an admission banner, owns the reported outcome.
        const edited = !sameDraft(p.scope);
        pending = null;
        p.media?.clear();
        quote.clear(p.quoteKey);
        accepted(edited ? undefined : p.draft, p.savedDraft);
        activity.remember(p, ack.state);
      });
    } catch (e) {
      if (current(p)) { p.unknown = true; feedback = `Outcome unknown: ${e.message} Check the receipt before starting another turn.`; }
    } finally {
      if (!p.signal.aborted && context().signal === p.signal) { p.busy = false; changed(); }
    }
  }
  function submit(payload, draft, releaseChoice) {
    const c = context();
    if (!canSend(c) || document.querySelector('dialog[open]') || !/^[a-f0-9]{32}$/.test(c.room) || c.cap.timeline_id !== c.room || c.signal?.aborted || !c.signal || composing) return;
    const id = newID();
    notice = null;
    const p = pending = {room:c.room, signal:c.signal, id, draft, scope:draftScope(), savedDraft:captureDraft(draft), releaseChoice, quoteKey:quote.state?.key, busy:true, unknown:false};
    feedback = 'Submitting…'; closeMenu(); changed();
    return exchange(p, {id, revision:c.cap.revision, ...payload});
  }
  // Each explicit Send owns its scope through the *last* byte ACK. A later
  // visit/heartbeat may enable a fresh user decision, never resume this one.
  function sameSend(p, c) {
    return current(p) && mediaReady(c) && p.revision === c.cap.revision && p.uploading.visit === c.visit &&
      p.draft === input.value && p.media.current() && !p.ids.some(recalled) && !composing && !document.querySelector('dialog[open]');
  }
  async function sendMedia() {
    const c = context(), draft = input.value;
    if (!canSendMedia(c) || composing || document.querySelector('dialog[open]') || !c.signal || c.signal.aborted) return;
    notice = null;
    const media = pending?.media || captureFiles(), {files} = media;
    if (!files.length || files.length > 16 || files.some(f => f.size > 50 * 1024 ** 2) || files.reduce((n,f) => n + f.size, 0) > 64 * 1024 ** 2) {
      draftNotice('Choose 1–16 files, up to 50 MiB each and 64 MiB together. Nothing was submitted.'); changed(); return;
    }
    // The server's own maximum file size can be lower than the connector's.
    const tooLarge = files.map(fileError).find(Boolean);
    if (tooLarge) { draftNotice(`${tooLarge} Nothing was submitted.`); changed(); return; }
    if (draft && !draft.trim()) { draftNotice('Enter a caption or leave it empty.'); changed(); return; }
    if (new Blob([draft]).size > 65536) { draftNotice('Caption exceeds 64 KiB. Shorten it before sending.'); changed(); return; }
    const p = pending ||= {media, room:c.room, revision:c.cap.revision, signal:c.signal, ids:[], batch:files.length > 1 ? newID() : ''};
    p.busy = true; p.draft = draft; p.scope = draftScope(); p.savedDraft = captureDraft(draft); p.uploading = {visit:c.visit}; closeMenu();
    const eligible = () => !p.uploading.stopped && sameSend(p, context());
    let inFlight = false;
    try {
      while (p.ids.length < files.length && eligible()) {
        const file = files[p.ids.length];
        feedback = `Uploading ${p.ids.length + 1} of ${files.length}: ${file.name}…`; changed();
        inFlight = true;
        const ack = await upload(file, p.batch, p.signal);
        if (!current(p)) return;
        // Ferry qualifies the grouping key by device; it is not an echo of
        // our header. Check consistency, but submit only individual file IDs.
        if (p.ids.includes(ack.id) || (p.ids.length && p.serverBatch !== ack.batch_id)) throw new Error('Inconsistent upload receipt.');
        p.serverBatch = ack.batch_id;
        p.ids.push(ack.id); // Keep even if the view or grant changed while awaiting this ACK.
        p.media.confirmed?.(ack, p.ids.length - 1);
        inFlight = false;
      }
      if (!eligible()) throw new Error('Send interrupted. Review the draft before sending.');
    } catch (error) {
      if (current(p)) {
        p.busy = false;
        feedback = `${p.ids.length} of ${files.length} uploads confirmed. No turn submitted. ` + error.message;
        if (!error.rejected && inFlight) {
          p.uploadUnknown = true;
          feedback += ` Upload outcome unknown for “${files[p.ids.length].name}”. Check the timeline; this set cannot be resent.`;
        }
        changed();
      }
      return;
    } finally { p.uploading = null; if (current(p)) p.media.report?.(); }
    p.id = newID(); feedback = 'Submitting…'; changed();
    return exchange(p, {id:p.id, revision:p.revision, kind:'prompt', text:draft, file_ids:p.ids});
  }
  check.onclick = () => {
    const p = pending;
    if (!p?.unknown || p.busy || !current(p) || !context().active || document.hidden) return;
    p.busy = true; feedback = 'Checking receipt…'; changed(); void exchange(p);
  };
  fresh.onclick = async () => {
    const p = pending, draft = input.value, review = ++abandonReview;
    const eligible = () => (p?.unknown || p?.media) && !p.busy && current(p) && context().active && !document.hidden;
    if (!eligible()) return;
    const accepted = await requestConfirmation({title: p.media ? 'Discard file draft?' : 'Start a new draft?',
      message: (p.unknown ? 'The previous turn may already have run. ' : '') + (p.media ?
        'Discard this file set and its submitted caption? Files already shared on Ferry will remain. Nothing will be resent.' :
        'Leave it unresolved and start a new draft? Nothing will be resent.'),
      action: p.media ? 'Discard file draft' : 'Start new draft', destructive: true, returnFocus:fresh,
      isCurrent:() => review === abandonReview && eligible() && input.value === draft});
    if (accepted !== true || review !== abandonReview || !eligible() || input.value !== draft) return;
    pending = null; p.media?.clear(); quote.clear(p.quoteKey);
    feedback = p.media ? 'File draft discarded. Nothing was resent.' : 'Previous outcome unknown. Nothing was resent.';
    if (p.draft !== undefined && input.value === p.draft) prefill('');
    changed(); input.focus({preventScroll:true});
  };
  return {sync, syncHint, markup, remove, closeMenu, sendMedia,
    quoteAvailable:c => !composing && (c.ordinary ? c.active && !c.blocked && !c.files : canSend(c)),
    quoteAction:quote.action, get quoteDraft() { return quote.state; },
    get attachmentsLocked() { return !!pending || !!quote.state; },
    reset() { quote.reset(); activity.reset(); pending = notice = null; feedback = ''; composing = false; groupState = ''; menus.clear(); closeMenu(); },
    inputChanged() { ++edits; suggest(); },
    keydown(e) {
      if (e.defaultPrevented || e.isComposing || composing || e.keyCode === 229) return false;
      if (e.key === 'Enter' && e.repeat && !context().ordinary) { e.preventDefault(); return true; }
      if (!menu.hidden && ['Escape','ArrowDown','ArrowUp'].includes(e.key)) {
        e.preventDefault(); if (e.key === 'Escape') closeMenu(true); else openMenu(e.key === 'ArrowUp' ? 'last' : true); return true;
      }
      return false;
    },
    sendDraft() {
      const c = context(), draft = input.value;
      if (!quote.sync(c, !!pending)) { changed(); return; }
      if (!draft.trim() || !canSend(c) || composing) return;
      // The server derives the connector's reference text from reply_to.
      const replyTo = quote.state ? quote.target() : '', replyGroup = !!replyTo && quote.group;
      if (new Blob([draft]).size > 65536) { draftNotice('Text exceeds 64 KiB. Shorten the message.'); changed(); return; }
      return submit({kind:!replyTo && isCommandDraft(c,draft) ? 'command' : 'prompt', text:draft, ...(replyTo ? {reply_to:replyTo} : {}),
        ...(replyGroup ? {reply_to_group:true} : {})}, draft);
    },
    // Ordinary timelines: null without a reply, false while it has no valid target.
    replyTarget() {
      if (!quote.state) return null;
      return quote.sync(context(), false) ? {id:quote.target(), group:quote.group, key:quote.state.key} : false;
    },
    replySent(key) { quote.clear(key); },
    get busy() { return !!pending?.busy; }, get unresolved() { return pending?.unknown ? pending.id : null; },
  };
}
