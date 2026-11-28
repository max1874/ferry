// Native audio/controls pattern adapted from MDN's Web Dictaphone (CC0-1.0):
// https://github.com/mdn/dom-examples/blob/main/media/web-dictaphone/scripts/app.js
// Ferry supplies a scoped URL on demand; playback, scrubbing and keyboard controls belong to the browser.
const FerryAudio = (() => {
  let active = null;
  function visible(root) {
    return root.isConnected && !document.hidden && !root.closest('[hidden], details:not([open]), .is-selecting') && !document.querySelector('dialog[open]');
  }
  function check() { if (active && !visible(active.root)) active.stop(); }
  document.addEventListener('toggle', check, true);
  document.addEventListener('visibilitychange', check);
  window.addEventListener('pagehide', () => active?.stop());
  customElements.define('ferry-audio', class extends HTMLElement {
    disconnectedCallback() { if (active?.root === this) active.stop(); }
  });

  function matches(file) {
    const type = (file.media_type || '').split(';', 1)[0].trim().toLowerCase();
    if (type === 'application/octet-stream') return /\.(?:mp3|m4a|aac|wav|ogg|oga|opus|flac|weba)$/i.test(file.name);
    return /^audio\/(?:mpeg|mp3|x-mp3|mp4|m4a|x-m4a|aac|x-aac|wav|wave|x-wav|vnd\.wave|ogg|opus|flac|x-flac|webm)$/.test(type);
  }

  function player(message) {
    const root = document.createElement('ferry-audio'), bar = document.createElement('div');
    const audio = document.createElement('audio'), gate = document.createElement('button'), note = document.createElement('small');
    root.className = 'audio-player'; bar.className = 'audio-bar';
    audio.controls = true; audio.preload = 'none'; audio.inert = true;
    audio.controlsList?.add('nodownload');
    audio.setAttribute('aria-label', `Audio: ${message.file.name}`);
    gate.type = 'button'; gate.className = 'audio-toggle';
    gate.setAttribute('aria-label', `Play ${message.file.name}`); gate.title = gate.getAttribute('aria-label');
    note.setAttribute('role', 'status');
    bar.append(audio, gate); root.append(bar, note);
    let resumeAt = 0;
    gate.addEventListener('click', async () => {
      if (!visible(root) || active?.root === root || !currentDevice || !localGate.open || !timelines.ready) return;
      active?.stop();
      const request = new AbortController(), session = authController.signal;
      function stop() {
        if (active?.stop !== stop) return;
        active = null;
        request.abort(); session.removeEventListener('abort', stop);
        if (audio.hasAttribute('src')) { audio.pause(); audio.removeAttribute('src'); audio.load(); }
        audio.inert = true; gate.hidden = false; note.textContent = '';
      }
      const failed = text => { stop(); note.textContent = text; };
      active = {root, stop}; session.addEventListener('abort', stop, {once: true});
      note.textContent = 'Opening audio…';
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
        audio.addEventListener('error', () => {
          if (audio.error) failed('Cannot play this audio. Try again or download the original.');
        }, options);
        audio.addEventListener('timeupdate', () => { if (audio.currentTime > 0) resumeAt = audio.currentTime; }, options);
        audio.addEventListener('ended', () => { resumeAt = 0; }, options);
        audio.addEventListener('playing', () => { note.textContent = ''; }, options);
        const focusPlayer = document.activeElement === gate;
        audio.src = `${ticket}?play=1${resumeAt ? `#t=${resumeAt}` : ''}`;
        audio.inert = false; gate.hidden = true; note.textContent = '';
        if (focusPlayer) audio.focus({preventScroll: true});
        await audio.play();
      } catch (error) {
        if (request.signal.aborted) return;
        // Some browsers need another gesture after the asynchronous ticket request.
        if (error.name === 'NotAllowedError' && audio.hasAttribute('src')) note.textContent = 'Press play to start.';
        else failed('Cannot play this audio. Try again or download the original.');
      }
    });
    return root;
  }
  return {matches, player, check};
})();
