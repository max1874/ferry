// A Settings visit owns its reads; a submitted change belongs to the session.
// The slider moves in whole MiB, but CAS always uses the exact bytes read.
function createImageLimitSettings({form, request, active, session, capable, lostSession, applied, writeSignal, changed = () => {}}) {
  const $ = id => form.querySelector('#image-limit-' + id);
  const slider = $('slider'), value = $('value'), save = $('save');
  const current = $('current'), status = $('status'), retry = $('retry');
  let confirmed = null, draft = null, visit = null, pendingWrite = null;

  function updateSave() {
    save.disabled = confirmed === null || pendingWrite?.owner === session() || draft === null || draft === confirmed;
  }
  function render(bytes, message, failed = false) {
    confirmed = draft = bytes;
    slider.disabled = bytes === null;
    current.textContent = bytes === null ? '' : `Current maximum: ${FerryImageLimit.format(bytes)} per photo.`;
    value.textContent = bytes === null ? '—' : FerryImageLimit.format(bytes);
    if (bytes !== null) {
      slider.value = String(Math.round(bytes / FerryImageLimit.MiB));
      slider.setAttribute('aria-valuetext', FerryImageLimit.format(bytes));
    } else slider.removeAttribute('aria-valuetext');
    status.textContent = message;
    retry.hidden = !failed;
    updateSave(); changed();
  }
  function clear() {
    visit?.abort(); visit = null;
    render(null, '');
  }
  async function exchange(view, options, message, sent) {
    const owner = session(), sameSession = () => session() === owner && !options.signal.aborted;
    const live = () => sameSession() && !view.aborted && active();
    const deadline = settingsRequestDeadline(options.signal);
    const failed = detail => render(null, `Could not confirm the maximum image size. ${detail}`, true);
    try {
      const response = await request('/api/v1/settings/image-limit', {cache:'no-store', ...options, signal:deadline.signal});
      if (!sameSession()) return;
      if (response.status === 401) { lostSession(); return; }
      if (response.status === 409) {
        // A conflict never replays the PUT. A fresh read becomes the next CAS base.
        deadline.finish();
        if (live()) await exchange(view, {signal:view}, 'The maximum image size was changed on another device. Review it and save again.');
        return;
      }
      if (response.status === 404 && sent === undefined) {
        if (live()) render(null, 'Update the Ferry server to change the maximum image size.');
        return;
      }
      if (!response.ok) throw new Error(`Server returned HTTP ${response.status}.`);
      const {max_image_bytes: bytes} = await response.json();
      if (!sameSession()) return;
      if (!FerryImageLimit.valid(bytes) || (sent !== undefined && bytes !== sent)) throw new Error('Unexpected server response.');
      // Navigation cannot undo a confirmed write, but an old read cannot paint a new visit.
      if (sent !== undefined || live()) applied(bytes);
      if (live()) render(bytes, message);
    } catch (error) {
      // The setting may have changed after a lost PUT response. Retry is read-only.
      if (live()) failed(deadline.timedOut ? 'The request timed out. Read the current value before trying again.' :
        `${error.message} Read the current value before trying again.`);
    } finally { deadline.finish(); }
  }
  async function load() {
    clear();
    if (!active()) return;
    if (!capable()) return render(null, 'Update the Ferry server to change the maximum image size. Older messages keep their existing preview limit.');
    const view = (visit = new AbortController()).signal, owner = session();
    status.textContent = 'Checking the maximum image size…';
    if (pendingWrite?.owner === owner) await pendingWrite.promise;
    if (!view.aborted && active() && session() === owner) await exchange(view, {signal:view}, '');
  }
  slider.addEventListener('input', () => {
    if (slider.disabled || confirmed === null || pendingWrite?.owner === session()) return;
    const bytes = Number(slider.value) * FerryImageLimit.MiB;
    draft = FerryImageLimit.valid(bytes) ? bytes : null;
    value.textContent = draft === null ? '—' : FerryImageLimit.format(draft);
    if (draft !== null) slider.setAttribute('aria-valuetext', FerryImageLimit.format(draft));
    status.textContent = '';
    updateSave(); changed();
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const view = visit?.signal, owner = session();
    if (!view || view.aborted || !active() || !capable() || pendingWrite?.owner === owner ||
        confirmed === null || draft === null || draft === confirmed) return;
    const sent = draft, body = JSON.stringify({max_image_bytes:sent, expected_max_image_bytes:confirmed});
    const focused = form.contains(document.activeElement), operation = {owner};
    pendingWrite = operation; slider.disabled = true;
    status.textContent = 'Saving the maximum image size…'; updateSave();
    operation.promise = exchange(view, {method:'PUT', headers:{'Content-Type':'application/json'}, body, signal:writeSignal()},
      `Saved. New photos up to ${FerryImageLimit.format(sent)} are sent as images; larger photos are sent as files.`, sent);
    await operation.promise;
    if (pendingWrite === operation) pendingWrite = null;
    if (!view.aborted && active() && session() === owner) {
      slider.disabled = confirmed === null; updateSave();
      if (focused && !form.contains(document.activeElement) && !slider.disabled) slider.focus();
    }
  });
  retry.addEventListener('click', load);
  return {load, clear, get draftBytes() { return draft; }, disconnect() { clear(); pendingWrite = null; }};
}
