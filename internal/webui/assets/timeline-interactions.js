// The descriptor enables this layer for one active chat. Only explicit sends
// call POST. History, rendering, draft completion and receipt checks never do.
function createTimelineInteractions({context, input, send, prefill, accepted, currentRow, changed, request, lostSession, recheck}) {
  const $ = id => document.getElementById('interaction-' + id);
  const bar = $('bar'), opener = $('commands'), menu = $('menu'), check = $('check'), fresh = $('new');
  const normalHint = input.placeholder;
  let abandonReview = 0, pending = null, feedback = '', lastMenu = '', groupState = '', composing = false;
  const menus = new Map(); // Only mounted chat rows that actually offered actions.
  // /pick belongs only to an opaque reply button, never to the composer.
  const catalogue = c => c.cap?.commands.filter(e => e.command !== '/pick') || [];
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
  const canSend = c => c.active && !c.blocked && !c.files && c.cap?.can_operate && c.cap.online && !document.hidden && !pending;
  function closeMenu(focus = false) {
    const restore = focus || menu.contains(document.activeElement);
    menu.hidden = true; menu.replaceChildren(); lastMenu = '';
    opener.setAttribute('aria-expanded', 'false');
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
    return canSend(c) && (!value || /^\/[a-z0-9_]*$/.test(value)) ? catalogue(c).filter(e => e.command.startsWith(value)) : [];
  }
  function openMenu(focus = false) {
    const c = context(), entries = matches(c);
    if (!entries.length || composing) return closeMenu();
    const draft = input.value, key = JSON.stringify([c.cap.revision, draft, entries]);
    if (key !== lastMenu) {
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
    if (focus) [...menu.querySelectorAll('button')].at(focus === 'last' ? -1 : 0)?.focus();
  }
  opener.onclick = () => menu.hidden ? openMenu(true) : closeMenu(true);
  function navigateButtons(event, group, escape) {
    if (event.isComposing || event.keyCode === 229 || event.defaultPrevented) return;
    if (event.key === 'Escape') { event.preventDefault(); escape(); return; }
    const step = {ArrowDown:1, ArrowRight:1, ArrowUp:-1, ArrowLeft:-1}[event.key];
    if (step) {
      const items = [...group.querySelectorAll('button')];
      event.preventDefault(); items[(items.indexOf(event.target) + step + items.length) % items.length]?.focus();
    }
  }
  menu.onkeydown = e => navigateButtons(e, menu, () => closeMenu(true));
  input.addEventListener('compositionstart', () => { composing = true; closeMenu(); });
  input.addEventListener('compositionend', () => { composing = false; if (input.value === '/') openMenu(); });
  document.addEventListener('click', e => {
    if (!menu.hidden && !menu.contains(e.target) && e.target !== opener && e.target !== input) closeMenu();
  });
  function updateGroup(row, c) {
    const entry = menus.get(row.message.id);
    if (!entry) return;
    if (c.cap && !entry.revision) entry.revision = c.cap.revision;
    const hide = !c.active || !c.cap?.can_operate || c.cap.revision !== entry.revision;
    const disable = entry.used || !canSend(c) || !!input.value;
    if ((hide || disable) && c.active && !document.hidden && entry.group.contains(document.activeElement)) row.article.focus({preventScroll:true});
    if (hide) { entry.group.remove(); return; }
    entry.group.disabled = disable;
    if (entry.group.parentElement !== row.body) row.body.append(entry.group);
  }
  function remove(id) {
    const entry = menus.get(id);
    if (entry?.group.contains(document.activeElement)) entry.row.article.focus({preventScroll:true});
    entry?.group.remove(); menus.delete(id);
  }
  function markup(row, markup) {
    const m = row.message, c = context(); remove(m.id);
    const rows = markup?.inline_keyboard;
    if (c.ordinary || !Array.isArray(rows) || rows.length === 0 || rows.length > 8) return;
    const group = document.createElement('fieldset'); group.className = 'reply-keyboard'; group.setAttribute('aria-label', 'Reply options');
    group.onkeydown = e => navigateButtons(e, group, () => row.article.focus({preventScroll:true}));
    const entry = {row, group, revision:c.cap?.revision, used:false};
    const seen = new Set();
    for (const choices of rows) {
      if (!Array.isArray(choices) || !choices.length || choices.length > 4 || seen.size + choices.length > 16) return;
      const line = document.createElement('div');
      for (const choice of choices) {
        if (!choice || typeof choice.text !== 'string' || !choice.text.trim() || typeof choice.callback_data !== 'string' || !choice.callback_data || seen.has(choice.callback_data)) return;
        seen.add(choice.callback_data);
        const b = button(choice.text); line.append(b);
        b.onclick = () => {
          const now = context();
          if (entry.used || composing || document.querySelector('dialog[open]') || !b.isConnected || group.disabled || !canSend(now) || input.value ||
              now.cap.revision !== entry.revision || currentRow(m.id) !== row || row.message !== m || menus.get(m.id) !== entry) return;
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
  function sync() {
    const c = context(), ready = canSend(c), literal = input.value.startsWith('/') && !isCommandDraft(c, input.value);
    if (!c.active || document.hidden || pending?.busy) ++abandonReview;
    bar.hidden = c.ordinary || !c.active;
    input.placeholder = c.cap ? c.hint : normalHint;
    const label = !c.files && c.cap && literal ? 'Send as text' : 'Send';
    send.setAttribute('aria-label', label); send.title = label;
    send.classList.toggle('literal-send', label === 'Send as text');
    if (!c.ordinary && !c.files && !ready) send.disabled = true;
    const text = c.ordinary ? '' : c.status + (ready && literal ? ' · Send as text submits a literal prompt.' : '');
    if ($('state').textContent !== text) $('state').textContent = text;
    if ($('feedback').textContent !== feedback) $('feedback').textContent = feedback;
    check.hidden = fresh.hidden = !pending?.unknown; check.disabled = fresh.disabled = !!pending?.busy;
    opener.hidden = !c.cap?.can_operate || !catalogue(c).length;
    opener.disabled = !matches(c).length;
    if (!menu.hidden) { if (opener.disabled) closeMenu(); else openMenu(); }
    const next = JSON.stringify([c.active, !!c.cap, c.cap?.can_operate, c.cap?.revision, !!ready, !!input.value]);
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
            pending = null; feedback = `Not submitted: ${error.message}`; recheck(); return;
          }
          throw error;
        }
        const ack = await response.json(); signal.throwIfAborted(); if (!current(p)) return;
        if (ack?.id !== p.id || typeof ack.state !== 'string' || !ack.state.trim()) throw new Error('Invalid interaction receipt.');
        feedback = ack.state === 'unknown' ? 'Outcome unknown. Do not repeat this turn.' : !post ? `Receipt: ${ack.state}.` :
          body.kind === 'action' ? 'Choice submitted.' : body.kind === 'command' ? 'Command submitted.' : 'Turn submitted.';
        pending = null;
        accepted(p.draft); // Only the identical submitted draft may be cleared.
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
    const id = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('');
    const p = pending = {room:c.room, signal:c.signal, id, draft, releaseChoice, busy:true, unknown:false};
    feedback = 'Submitting…'; closeMenu(); changed();
    return exchange(p, {id, revision:c.cap.revision, ...payload});
  }
  check.onclick = () => {
    const p = pending;
    if (!p?.unknown || p.busy || !current(p) || !context().active || document.hidden) return;
    p.busy = true; feedback = 'Checking receipt…'; changed(); void exchange(p);
  };
  fresh.onclick = async () => {
    const p = pending, draft = input.value, review = ++abandonReview;
    const eligible = () => p?.unknown && !p.busy && current(p) && context().active && !document.hidden;
    if (!eligible()) return;
    const accepted = await requestConfirmation({title: 'Start a new draft?',
      message: 'The previous turn may already have run. Leave it unresolved and start a new draft? Nothing will be resent.',
      action: 'Start new draft', destructive: true});
    if (accepted !== true || review !== abandonReview || !eligible() || input.value !== draft) return;
    pending = null; feedback = 'Previous outcome unknown. Nothing was resent.';
    if (p.draft !== undefined && input.value === p.draft) prefill('');
    changed(); input.focus({preventScroll:true});
  };
  return {sync, markup, remove, closeMenu,
    reset() { pending = null; feedback = ''; composing = false; groupState = ''; menus.clear(); closeMenu(); },
    inputChanged() { if (!composing && input.value.startsWith('/')) openMenu(); else closeMenu(); },
    keydown(e) {
      if (e.defaultPrevented || e.isComposing || composing || e.keyCode === 229) return false;
      if (e.key === 'Enter' && e.repeat && !context().ordinary) { e.preventDefault(); return true; }
      if (!menu.hidden && ['Escape','ArrowDown','ArrowUp'].includes(e.key)) {
        e.preventDefault(); if (e.key === 'Escape') closeMenu(true); else openMenu(e.key === 'ArrowUp' ? 'last' : true); return true;
      }
      return false;
    },
    sendDraft() {
      const c = context(), text = input.value;
      if (!text.trim() || !canSend(c) || composing) return;
      if (new Blob([text]).size > 65536) { feedback = 'Text exceeds 64 KiB. Shorten the message.'; changed(); return; }
      return submit({kind:isCommandDraft(c,text) ? 'command' : 'prompt', text}, text);
    },
    get busy() { return !!pending?.busy; }, get unresolved() { return pending?.unknown ? pending.id : null; },
  };
}
