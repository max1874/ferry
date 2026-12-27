// Native controls pattern adapted from MDN's Web Dictaphone (CC0-1.0):
// https://github.com/mdn/dom-examples/blob/main/media/web-dictaphone/scripts/app.js
// Ferry opens one protected attachment; the browser handles playback, seeking and fullscreen.
const FerryMedia = (() => {
  // The one session: its element, the message it plays and the row (if any) that shows it.
  // With the play bar (a preference, on by default), a row that leaves the DOM (another view, a
  // closed filter, a re-render) parks the element in the bar, and a new row for the same message
  // takes it back. Removing a media element pauses it; moving it within one task does not. Only the
  // session, timeline, lock, recall, the page being hidden, recording, Close or the end of playback
  // end it. Without the bar, playback stays with its row: hiding or removing that row ends it.
  let active = null;
  const barOn = () => preferences['play-bar'] !== false;
  // A tap may start playback only from a row that is shown and not covered.
  function startable(root) {
    return root.isConnected && !document.hidden && !root.closest('[hidden], details:not([open]), .is-selecting') && !document.querySelector('dialog[open], .composer.is-recording');
  }
  function check() {
    if (active && (document.hidden || !localGate.open || !currentDevice || document.querySelector('.composer.is-recording'))) active.stop();
    if (active && !barOn() && !(active.root && startable(active.root))) active.stop();
    render();
  }
  document.addEventListener('visibilitychange', check);
  document.addEventListener('toggle', check, true); // A closed <details> hides its row.
  window.addEventListener('pagehide', () => active?.stop());
  customElements.define('ferry-media', class extends HTMLElement {
    connectedCallback() { this.ferryAttach?.(); }
    disconnectedCallback() { this.ferryDetach?.(); }
  });

  // One play bar at the top of the screen, above every view's own top bar, while an attachment
  // opens or plays. Pausing keeps it; ending, Close or anything that ends the session removes it.
  const bar = document.createElement('div'), barInner = document.createElement('div'), barToggle = document.createElement('button');
  const barTrack = document.createElement('div'), barTitle = document.createElement('span'), barSeek = document.createElement('input');
  const barTime = document.createElement('span'), barClose = document.createElement('button'), parking = document.createElement('div');
  const barGo = document.createElement('button');
  bar.className = 'play-bar'; bar.hidden = true; bar.setAttribute('role', 'region'); bar.setAttribute('aria-label', 'Now playing');
  barInner.className = 'play-bar-inner'; parking.className = 'play-bar-parking'; parking.hidden = true;
  barToggle.type = barClose.type = barGo.type = 'button'; barToggle.className = 'play-bar-toggle'; barClose.className = 'play-bar-close'; barGo.className = 'play-bar-go';
  barTrack.className = 'play-bar-track'; barTitle.className = 'play-bar-title'; barTime.className = 'play-bar-time';
  barSeek.className = 'play-bar-seek'; barSeek.type = 'range'; barSeek.min = '0'; barSeek.step = 'any';
  barClose.innerHTML = '<svg class="action-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"></path></svg>';
  barGo.innerHTML = '<svg class="action-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M9 14l-4-4 4-4"></path><path d="M5 10h11a4 4 0 1 1 0 8h-1"></path></svg>';
  barTrack.append(barTitle, barSeek); barInner.append(barToggle, barTrack, barTime, barGo, barClose); bar.append(barInner, parking);
  let bound = null, scrubbing = false;
  const clock = s => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`;
  const named = (button, text) => { button.setAttribute('aria-label', text); button.title = text; };
  function render() {
    if (!bound) return;
    const {media, name} = bound, opening = !media.hasAttribute('src');
    const duration = Number.isFinite(media.duration) ? media.duration : 0, playing = !opening && !media.paused;
    bar.hidden = !barOn() || (!opening && media.ended);
    document.documentElement.classList.toggle('has-play-bar', !bar.hidden);
    barToggle.disabled = opening; barSeek.disabled = opening || !duration;
    barToggle.classList.toggle('is-playing', playing); named(barToggle, `${playing ? 'Pause' : 'Play'} ${name}`);
    if (!scrubbing) { barSeek.max = String(duration); barSeek.value = String(Math.min(media.currentTime, duration)); }
    barTime.textContent = opening ? 'Opening…' : `${clock(scrubbing ? Number(barSeek.value) : media.currentTime)} / ${clock(duration)}`;
    barTitle.textContent = bound.issue ? `${name} · ${bound.issue}` : name;
    barGo.disabled = Boolean(bound.going);
  }
  function unbind() {
    bound?.events.abort(); bound = null; scrubbing = false;
    bar.hidden = true; document.documentElement.classList.remove('has-play-bar');
  }
  function bind(session) {
    unbind();
    if (!bar.isConnected) document.getElementById('app-shell')?.append(bar);
    bound = {...session, events: new AbortController()};
    barTitle.textContent = session.name; barSeek.setAttribute('aria-label', `Seek in ${session.name}`); named(barClose, `Close ${session.name}`);
    named(barGo, `Go to message: ${session.name}`);
    for (const type of ['play', 'pause', 'playing', 'timeupdate', 'durationchange', 'loadedmetadata', 'seeked', 'ended', 'emptied']) {
      session.media.addEventListener(type, render, {signal: bound.events.signal});
    }
    render();
  }
  // paused flips synchronously, so draw the new state now; media events confirm it a task later.
  barToggle.addEventListener('click', () => { void active?.toggle(); render(); });
  barSeek.addEventListener('input', () => { scrubbing = true; render(); });
  barSeek.addEventListener('change', () => {
    scrubbing = false;
    if (bound?.media.hasAttribute('src')) bound.media.currentTime = Number(barSeek.value);
    render();
  });
  // Back to the playing message in the chat, from any view, as Search and Favorites' Go to message do.
  barGo.addEventListener('click', async () => {
    const session = active, shown = bound;
    if (!session || shown?.media !== session.media || shown.going) return;
    shown.going = true; shown.issue = ''; render();
    try {
      await openPlayingMessage(session.message, AbortSignal.any([shown.events.signal, authController.signal]));
      if (active !== session) return;
      // The chat row of this message shows the playing element, wherever it was.
      const row = document.querySelector(`#messages article.message[data-message-id="${CSS.escape(session.id)}"] ferry-media`);
      row?.ferryHost?.();
    } catch (error) {
      if (active === session && bound === shown && error.name !== 'AbortError') shown.issue = error.message || 'Could not open the message.';
    } finally { if (bound === shown) { shown.going = false; render(); } }
  });
  barClose.addEventListener('click', () => {
    const root = active?.root;
    active?.stop();
    root?.querySelector('.media-toggle')?.focus({preventScroll: true});
  });

  function kind(file) {
    // Some senders label MKV as another video type. Keep the original download, not an audio-only player.
    if (/\.mkv$/i.test(file.name)) return null;
    const type = (file.media_type || '').split(';', 1)[0].trim().toLowerCase();
    if (type === 'application/octet-stream') {
      if (/\.(?:mp3|m4a|aac|wav|ogg|oga|opus|flac|weba)$/i.test(file.name)) return 'audio';
      if (/\.(?:mp4|m4v|webm|mov|qt|ogv)$/i.test(file.name)) return 'video';
    }
    if (/^audio\/(?:mpeg|mp3|x-mp3|mp4|m4a|x-m4a|aac|x-aac|wav|wave|x-wav|vnd\.wave|ogg|opus|flac|x-flac|webm)$/.test(type)) return 'audio';
    if (/^video\/(?:mp4|x-m4v|webm|ogg|quicktime)$/.test(type)) return 'video';
    return null;
  }

  function element(message, kind) {
    const media = document.createElement(kind);
    media.controls = true; media.preload = 'none'; media.inert = true;
    if (kind === 'video') media.playsInline = true;
    media.controlsList?.add('nodownload');
    media.setAttribute('aria-label', `${kind === 'video' ? 'Video' : 'Audio'}: ${message.file.name}`);
    return media;
  }

  // One row's view of a message. While it shows the session, the session's element sits in its
  // holder; otherwise an idle element of its own does.
  function player(message, kind) {
    const root = document.createElement('ferry-media'), slot = document.createElement('div'), holder = document.createElement('div');
    const gate = document.createElement('button'), note = document.createElement('small');
    root.className = `media-player ${kind}-player`; slot.className = 'media-bar'; holder.className = 'media-holder';
    gate.type = 'button'; gate.className = `media-toggle ${kind}-toggle`;
    note.setAttribute('role', 'status');
    holder.append(element(message, kind)); slot.append(holder, gate); root.append(slot, note);
    const hosting = () => active?.root === root;
    let resumeAt = 0; // Play again in this row continues where it stopped.
    // Audio keeps this one button as its play/pause control, over the native one, so the
    // control never moves. Video hands over to the native controls once it opens.
    const view = {
      sync() {
        const open = hosting() && active.media.hasAttribute('src'), pause = kind === 'audio' && open && !active.media.paused;
        gate.classList.toggle('is-playing', pause); gate.hidden = kind === 'video' && open;
        named(gate, `${pause ? 'Pause' : 'Play'} ${message.file.name}`);
      },
      say(text) { note.textContent = text; },
      remember(at) { resumeAt = at; },
      get resumeAt() { return resumeAt; },
      // The session ended while shown here: its reset element stays as this row's idle one.
      release() { note.textContent = ''; view.sync(); },
      // The session moved to another row: show an idle element again.
      vacate() { holder.replaceChildren(element(message, kind)); note.textContent = ''; view.sync(); },
    };
    function host() {
      const from = active.view;
      holder.replaceChildren(active.media); // Moves it, from the parking spot or another row.
      active.root = root; active.view = view;
      from?.vacate(); view.sync();
    }
    root.ferryAttach = () => { if (active?.id === message.id && !active.root) host(); };
    root.ferryHost = () => { if (active?.id === message.id && !hosting()) host(); };
    root.ferryDetach = () => {
      if (!hosting()) return;
      if (!barOn()) { active.stop(); return; } // Without the bar, playback stays with its row.
      parking.append(active.media); // Same task as the removal, so it keeps playing.
      holder.replaceChildren(element(message, kind));
      active.root = active.view = null;
    };
    view.sync();
    gate.addEventListener('click', async () => {
      if (!startable(root) || !currentDevice || !localGate.open) return;
      if (active?.id === message.id && active.media.hasAttribute('src')) {
        // Shown elsewhere or parked: show it here, and Play means play.
        if (!hosting()) { host(); if (active.media.paused) await active.toggle(); }
        else if (kind === 'audio') await active.toggle();
        return;
      }
      if (hosting()) return; // Still opening.
      start(message, kind, root, view, holder.firstElementChild);
    });
    return root;
  }

  function start(message, kind, root, view, media) {
    active?.stop();
    const request = new AbortController(), events = new AbortController(), session = authController.signal;
    const s = {id: message.id, message, name: message.file.name, media, root, view, stop, toggle};
    function stop() {
      if (active !== s) return;
      active = null;
      request.abort(); events.abort(); session.removeEventListener('abort', stop);
      if (media.hasAttribute('src')) { media.pause(); media.removeAttribute('src'); media.load(); }
      media.inert = true;
      if (bound?.media === media) unbind();
      if (s.view) s.view.release(); else media.remove();
      s.view = s.root = null;
    }
    async function toggle() {
      if (active !== s || !media.hasAttribute('src')) return; // Still opening.
      // paused flips synchronously; media events confirm it a task later (and cover native controls).
      if (media.paused) {
        const started = media.play(); s.view?.sync();
        await started.catch(() => { s.view?.say('Press play to start.'); s.view?.sync(); });
      } else { media.pause(); s.view?.sync(); }
    }
    // A row shows its own failure; playback parked in the bar reports on the status line, never silently.
    const failed = () => {
      if (active !== s) return;
      const shown = s.view; stop();
      if (shown) shown.say(`Cannot play this ${kind}. Try again or download the original.`);
      else setAttachmentError(`Cannot play “${s.name}”. Try again or download the original.`);
    };
    active = s; session.addEventListener('abort', stop, {once: true});
    bind(s);
    view.say(`Opening ${kind}…`); view.sync();
    void (async () => {
      try {
        messageFilePath(message); // Reject malformed IDs/paths before issuing a scoped ticket.
        const ticket = await FerryExport.bounded(request.signal, signal => FerryExport.ticketFor(message, async (path, signal, method) => {
          const response = await authenticatedFetch(path, {method, signal, cache: 'no-store'});
          signal.throwIfAborted();
          if (response.status === 401) showAccess('This device is no longer connected.');
          if (response.status !== 201) throw new Error(`Request failed (${response.status}).`);
          return response;
        }, signal));
        if (request.signal.aborted) return stop();
        const options = {signal: events.signal}, at = view.resumeAt;
        media.addEventListener('error', () => { if (media.error) failed(); }, options);
        media.addEventListener('timeupdate', () => { if (media.currentTime > 0) s.view?.remember(media.currentTime); }, options);
        media.addEventListener('ended', () => { s.view?.remember(0); }, options);
        media.addEventListener('playing', () => { s.view?.say(''); }, options);
        for (const type of ['play', 'pause', 'ended', 'emptied']) media.addEventListener(type, () => s.view?.sync(), options);
        const focusPlayer = kind === 'video' && s.root && document.activeElement === s.root.querySelector('.media-toggle');
        media.src = `${ticket}?play=1${at ? `#t=${at}` : ''}`;
        media.inert = false; s.view?.say(''); s.view?.sync(); render();
        if (focusPlayer) media.focus({preventScroll: true});
        await media.play();
      } catch (error) {
        if (request.signal.aborted || active !== s) return;
        // Some browsers need another gesture after the asynchronous ticket request.
        if (error.name === 'NotAllowedError' && media.hasAttribute('src')) s.view?.say('Press play to start.');
        else failed();
      }
    })();
  }

  // A recalled message cannot keep playing anywhere.
  function forget(id) { if (active?.id === id) active.stop(); }
  return {kind, player, check, forget, clock, stop: () => active?.stop()};
})();
