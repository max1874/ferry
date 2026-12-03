// Native controls pattern adapted from MDN's Web Dictaphone (CC0-1.0):
// https://github.com/mdn/dom-examples/blob/main/media/web-dictaphone/scripts/app.js
// Ferry opens one protected attachment; the browser handles playback, seeking and fullscreen.
const FerryMedia = (() => {
  // One foreground player. Leaving its row ends the original-file transport.
  let active = null;
  const barOn = () => false;
  // A tap may start playback only from a row that is shown and not covered.
  function startable(root) {
    return root.isConnected && !document.hidden && !root.closest('[hidden], details:not([open]), .is-selecting') && !document.querySelector('dialog[open], .composer.is-recording');
  }
  function check() {
    if (active && (document.hidden || !localGate.open || !currentDevice || document.querySelector('.composer.is-recording'))) active.stop();
    if (active && !barOn() && !(active.root && startable(active.root))) active.stop();

  }
  document.addEventListener('visibilitychange', check);
  document.addEventListener('toggle', check, true); // A closed <details> hides its row.
  window.addEventListener('pagehide', () => active?.stop());
  customElements.define('ferry-media', class extends HTMLElement {
    connectedCallback() { this.ferryAttach?.(); }
    disconnectedCallback() { this.ferryDetach?.(); }
  });

  const named = (button,text) => { button.setAttribute('aria-label',text);button.title=text; };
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
    const failed = () => { const shown = s.view; stop(); shown?.say(`Cannot play this ${kind}. Try again or download the original.`); };
    active = s; session.addEventListener('abort', stop, {once: true});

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
        media.inert = false; s.view?.say(''); s.view?.sync();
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
  return {kind, player, check, forget, stop: () => active?.stop()};
})();
