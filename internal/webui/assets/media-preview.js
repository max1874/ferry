// Native controls pattern adapted from MDN's Web Dictaphone (CC0-1.0):
// https://github.com/mdn/dom-examples/blob/main/media/web-dictaphone/scripts/app.js
// Ferry opens one protected attachment; the browser handles playback, seeking and fullscreen.
const FerryMedia = (() => {
  let active = null;
  function visible(root) {
    return root.isConnected && !document.hidden && !root.closest('[hidden], details:not([open]), .is-selecting') && !document.querySelector('dialog[open], .composer.is-recording');
  }
  function check() { if (active && !visible(active.root)) active.stop(); }
  document.addEventListener('toggle', check, true);
  document.addEventListener('visibilitychange', check);
  window.addEventListener('pagehide', () => active?.stop());
  customElements.define('ferry-media', class extends HTMLElement {
    disconnectedCallback() { if (active?.root === this) active.stop(); }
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

  function player(message, kind) {
    const root = document.createElement('ferry-media'), bar = document.createElement('div');
    const media = document.createElement(kind), gate = document.createElement('button'), note = document.createElement('small');
    root.className = `media-player ${kind}-player`; bar.className = 'media-bar';
    media.controls = true; media.preload = 'none'; media.inert = true;
    if (kind === 'video') media.playsInline = true;
    media.controlsList?.add('nodownload');
    media.setAttribute('aria-label', `${kind === 'video' ? 'Video' : 'Audio'}: ${message.file.name}`);
    gate.type = 'button'; gate.className = `media-toggle ${kind}-toggle`;
    gate.setAttribute('aria-label', `Play ${message.file.name}`); gate.title = gate.getAttribute('aria-label');
    note.setAttribute('role', 'status');
    bar.append(media, gate); root.append(bar, note);
    let resumeAt = 0;
    // Audio keeps this one button as its play/pause control, over the native one, so the
    // control never moves. Video hands over to the native controls once it opens.
    const label = () => {
      const pause = kind === 'audio' && active?.root === root && media.hasAttribute('src') && !media.paused;
      gate.classList.toggle('is-playing', pause);
      gate.setAttribute('aria-label', `${pause ? 'Pause' : 'Play'} ${message.file.name}`); gate.title = gate.getAttribute('aria-label');
    };
    gate.addEventListener('click', async () => {
      if (!visible(root) || !currentDevice || !localGate.open || !timelines.ready) return;
      if (active?.root === root) {
        if (kind !== 'audio' || !media.hasAttribute('src')) return; // Still opening.
        // paused flips synchronously; media events confirm it a task later (and cover native controls).
        if (media.paused) {
          const started = media.play(); label();
          await started.catch(() => { note.textContent = 'Press play to start.'; label(); });
        } else { media.pause(); label(); }
        return;
      }
      active?.stop();
      const request = new AbortController(), session = authController.signal;
      function stop() {
        if (active?.stop !== stop) return;
        active = null;
        request.abort(); session.removeEventListener('abort', stop);
        if (media.hasAttribute('src')) { media.pause(); media.removeAttribute('src'); media.load(); }
        media.inert = true; gate.hidden = false; note.textContent = ''; label();
      }
      const failed = () => { stop(); note.textContent = `Cannot play this ${kind}. Try again or download the original.`; };
      active = {root, stop}; session.addEventListener('abort', stop, {once: true});
      note.textContent = `Opening ${kind}…`;
      try {
        messageFilePath(message); // Reject malformed IDs/paths before issuing a scoped ticket.
        const ticket = await FerryExport.bounded(request.signal, signal => FerryExport.ticketFor(message, async (path, signal, method) => {
          const response = await authenticatedFetch(path, {method, signal, cache: 'no-store'});
          signal.throwIfAborted();
          if (response.status === 401) showAccess('This device is no longer connected.');
          if (response.status !== 201) throw new Error(`Request failed (${response.status}).`);
          return response;
        }, signal));
        if (request.signal.aborted || !visible(root)) return stop();
        const options = {signal: request.signal};
        media.addEventListener('error', () => { if (media.error) failed(); }, options);
        media.addEventListener('timeupdate', () => { if (media.currentTime > 0) resumeAt = media.currentTime; }, options);
        media.addEventListener('ended', () => { resumeAt = 0; }, options);
        media.addEventListener('playing', () => { note.textContent = ''; }, options);
        for (const type of ['play', 'pause', 'ended', 'emptied']) media.addEventListener(type, label, options);
        const focusPlayer = document.activeElement === gate && kind === 'video';
        media.src = `${ticket}?play=1${resumeAt ? `#t=${resumeAt}` : ''}`;
        media.inert = false; gate.hidden = kind === 'video'; note.textContent = '';
        if (focusPlayer) media.focus({preventScroll: true});
        await media.play();
      } catch (error) {
        if (request.signal.aborted) return;
        // Some browsers need another gesture after the asynchronous ticket request.
        if (error.name === 'NotAllowedError' && media.hasAttribute('src')) note.textContent = 'Press play to start.';
        else failed();
      }
    });
    return root;
  }
  return {kind, player, check, stop: () => active?.stop()};
})();
