// The shell is hidden in the HTML, not covered by an overlay. Unlock is a
// grant to this opening only: never write it to storage, even sessionStorage.
function createLocalGate({onOpen, onClose}) {
  const $ = id => document.getElementById(id);
  const shell = $('app-shell'), gate = $('local-gate'), unlock = $('unlock-password');
  const prompt = $('unlock-form'), submit = prompt.querySelector('button');
  const management = $('lock-settings'), save = $('lock-save'), disable = $('lock-disable');
  const status = $('lock-status'), current = $('lock-current'), next = $('lock-new');
  let open = false, suspended = false, epoch = 0;
  function clearPasswords() { unlock.value = current.value = next.value = ''; }
  function close() {
    shell.hidden = true;
    gate.hidden = true;
    ++epoch;
    const wasOpen = open;
    open = false;
    clearPasswords();
    submit.disabled = save.disabled = disable.disabled = false;
    status.textContent = $('unlock-error').textContent = '';
    if (wasOpen) onClose();
  }
  function enter() {
    if (suspended) return;
    open = true;
    gate.hidden = true;
    shell.hidden = false;
    onOpen();
  }
  function check() {
    close();
    if (suspended) return;
    let locked = true;
    try { locked = FerryLocalLock.enabled() !== false; }
    catch { $('unlock-error').textContent = 'Local lock storage is unavailable. Ferry has not been opened.'; }
    if (!locked) { enter(); return; }
    gate.hidden = false;
    unlock.focus();
  }
  prompt.addEventListener('submit', async event => {
    event.preventDefault();
    if (open || suspended || submit.disabled) return;
    const attempt = epoch;
    submit.disabled = true;
    $('unlock-error').textContent = '';
    try {
      // The verifier checks that the record it tested is still current.
      if (await FerryLocalLock.verify(unlock.value) !== true) throw new Error();
      if (epoch !== attempt) return;
      unlock.value = '';
      enter();
    } catch {
      if (epoch === attempt) {
        unlock.value = '';
        $('unlock-error').textContent = 'Could not unlock. Check the password and browser storage.';
        unlock.focus();
      }
    } finally { if (epoch === attempt) submit.disabled = false; }
  });
  function refresh() {
    const enabled = FerryLocalLock.enabled();
    $('lock-current-field').hidden = !enabled;
    current.required = enabled;
    current.placeholder = enabled ? '********' : '';
    $('lock-state').textContent = enabled ? 'Password set. Enter your current password to change or remove it.' : 'No local password set.';
    save.textContent = enabled ? 'Change local password' : 'Set local password';
  }
  async function change(removing) {
    if (!open || save.disabled || (removing && !current.reportValidity())) return;
    const attempt = epoch;
    save.disabled = disable.disabled = true;
    status.textContent = 'Saving…';
    try {
      if (removing) await FerryLocalLock.disable(current.value);
      else await FerryLocalLock.set(current.value, next.value);
      if (epoch !== attempt) return check();
      clearPasswords();
      refresh();
      status.textContent = removing ? 'Local app lock removed.' : 'Local password saved. Required next time you open Ferry.';
    } catch {
      if (epoch === attempt) status.textContent = 'Could not change the lock. Check the current password and browser storage.';
    } finally { if (epoch === attempt) save.disabled = disable.disabled = false; }
  }
  management.addEventListener('submit', event => { event.preventDefault(); void change(false); });
  disable.addEventListener('click', () => { void change(true); });
  window.addEventListener('storage', event => {
    if (event.storageArea === localStorage && (event.key === null || (typeof FerryLocalLock !== 'undefined' && event.key === FerryLocalLock.key))) check();
  });
  // Hide and invalidate *before* the browser can freeze the old document.
  window.addEventListener('pagehide', () => { suspended = true; close(); });
  window.addEventListener('pageshow', event => { if (event.persisted || suspended) { suspended = false; check(); } });
  return {check, get open() { return open; }, settings() {
    clearPasswords(); status.textContent = '';
    try { refresh(); } catch { check(); }
  }, clearPasswords};
}
