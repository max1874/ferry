// Capture adapted from MDN Web Dictaphone (CC0-1.0), scripts/app.js:
// https://github.com/mdn/dom-examples/blob/b0f3c05e173c4a9e3434bc4d2933283fcf8d8d7b/media/web-dictaphone/scripts/app.js
// The recorder produces a local File. Only the existing composer Send can upload it.
function createVoiceRecorder({session, beforeStart, stage, report, changed}) {
  const $ = id => document.getElementById(`voice-${id}`);
  const record = $('record'), panel = $('controls'), stop = $('stop'), cancel = $('cancel');
  const label = $('state'), timer = $('time'), picker = $('picker');
  const maxSeconds = 600;
  const formats = [['audio/mp4;codecs=mp4a.40.2','m4a'], ['audio/mp4','m4a'], ['audio/ogg;codecs=opus','ogg'], ['audio/webm;codecs=opus','weba']];
  let active = null, pickerSession = null;
  const stopTracks = stream => stream?.getTracks().forEach(track => track.stop());
  function clear(visit) {
    if (active !== visit) return;
    active = null;
    visit.signal.removeEventListener('abort', visit.abort);
    clearInterval(visit.clock); clearTimeout(visit.deadline); clearTimeout(visit.finishing);
    const recorder = visit.recorder;
    if (recorder) {
      recorder.onstop = recorder.onerror = recorder.ondataavailable = null;
      if (recorder.state !== 'inactive') recorder.stop();
    }
    stopTracks(visit.stream);
    panel.hidden = true; changed();
  }
  function discard(reason = '') {
    if (!active) return;
    clear(active); if (reason) report(reason);
  }
  function check() { if (active && session() !== active.signal) discard(); }
  function finish() {
    const visit = active;
    if (visit?.recorder?.state !== 'recording' || visit.keep) return;
    visit.keep = true; stop.disabled = true; label.textContent = 'Preparing audio…';
    visit.finishing = setTimeout(() => { if (active === visit) discard('Could not finish this recording. Please try again.'); }, 5000);
    visit.recorder.stop();
  }
  async function start() {
    const signal = session();
    if (!signal || active) return;
    beforeStart(); report('');
    if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia || !window.MediaRecorder) {
      report(window.isSecureContext ? 'This browser cannot record here. Choose an audio file instead.' : 'Live microphone recording requires HTTPS or localhost. Choose an audio file instead.');
      pickerSession = signal; picker.value = ''; picker.click(); return;
    }
    const visit = active = {signal, abort: () => discard(), keep: false};
    signal.addEventListener('abort', visit.abort, {once: true});
    panel.hidden = false; label.textContent = 'Allow microphone access…'; timer.textContent = ''; stop.disabled = true;
    changed(); cancel.focus({preventScroll:true});
    try {
      const stream = await navigator.mediaDevices.getUserMedia({audio: true});
      if (active !== visit || session() !== signal) { stopTracks(stream); return clear(visit); }
      visit.stream = stream;
      const format = formats.find(([mime]) => MediaRecorder.isTypeSupported(mime));
      if (!format) return discard('No supported recording format. Attach an existing audio file instead.');
      const mediaRecorder = visit.recorder = new MediaRecorder(stream, {mimeType: format[0], audioBitsPerSecond: 64000});
      const chunks = [];
      mediaRecorder.ondataavailable = e => { if (e.data.size) chunks.push(e.data); };
      mediaRecorder.onstop = () => {
        if (active !== visit) return;
        const keep = visit.keep && session() === signal;
        const blob = new Blob(chunks, {type: mediaRecorder.mimeType.split(';')[0]});
        clear(visit);
        if (!keep || !blob.size) { report('No voice message was saved. Please try recording again.'); return; }
        const stamp = new Date().toISOString().replace(/[:.]/g, '-');
        stage(new File([blob], `Voice-${stamp}.${format[1]}`, {type: blob.type}), timer.textContent);
      };
      mediaRecorder.onerror = () => { if (active === visit) discard('Recording failed. Check the microphone and try again.'); };
      for (const track of stream.getAudioTracks()) track.addEventListener('ended', () => {
        if (active === visit && !visit.keep) discard('Microphone disconnected. Recording discarded.');
      }, {once:true});
      mediaRecorder.start(1000);
      label.textContent = 'Recording'; stop.disabled = false;
      const started = performance.now();
      const tick = () => {
        const elapsed = Math.min(maxSeconds, Math.floor((performance.now() - started) / 1000));
        timer.textContent = `${Math.floor(elapsed / 60)}:${String(elapsed % 60).padStart(2, '0')}`;
      };
      tick(); visit.clock = setInterval(tick, 1000); visit.deadline = setTimeout(finish, maxSeconds * 1000);
      if (document.activeElement === cancel) stop.focus({preventScroll:true});
    } catch (error) {
      if (active !== visit) return;
      discard(error.name === 'NotAllowedError' ? 'Microphone access was denied. Allow it in browser settings or attach an audio file.' : 'Could not start recording. Check the microphone or attach an audio file.');
      record.focus({preventScroll:true});
    }
  }
  record.addEventListener('click', start); stop.addEventListener('click', finish);
  cancel.addEventListener('click', () => { discard(); record.focus({preventScroll:true}); });
  picker.addEventListener('change', () => {
    const file = picker.files?.[0], owner = pickerSession; pickerSession = null; picker.value = '';
    if (!file || !owner || session() !== owner) return;
    if (FerryMedia.kind({name:file.name, media_type:file.type || 'application/octet-stream'}) === 'audio') stage(file);
    else report('Choose a supported audio recording.');
  });
  document.addEventListener('visibilitychange', () => { if (document.hidden) discard(); });
  document.addEventListener('toggle', event => { if (event.target.tagName === 'DIALOG') changed(); }, true);
  window.addEventListener('pagehide', () => { pickerSession = null; discard(); });
  return {get busy() { return !!active; }, check};
}
