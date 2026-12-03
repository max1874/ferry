// The shell is hidden in the HTML, not covered by an overlay. Unlock is a
// grant to this opening only: never write it to storage, even sessionStorage.
function createLocalGate({onOpen, onClose}) {
  const $ = id => document.getElementById(id);
  const shell = $('app-shell'), gate = $('local-gate'), unlock = $('unlock-password');
  const prompt = $('unlock-form'), submit = prompt.querySelector('button');
  const management = $('lock-settings'), save = $('lock-save'), disable = $('lock-disable');
  const status = $('lock-status'), field = $('lock-new'), cancel = $('lock-cancel');
  let open = false, suspended = false, epoch = 0, checking = null;
  let configured = null, proof = null, replacement = '', writing = null;
  function clearPasswords() {
    writing?.abort(); writing = null;
    configured = null; proof = null; replacement = '';
    unlock.value = field.value = status.textContent = '';
    render();
  }
  function close() {
    shell.hidden = true;
    shell.inert = true;
    checking?.abort(); checking = null;
    gate.hidden = true;
    ++epoch;
    const wasOpen = open;
    open = false;
    clearPasswords();
    submit.disabled = false;
    $('unlock-error').textContent = '';
    if (wasOpen) onClose();
  }
  function enter() {
    if (suspended) return;
    open = true;
    gate.hidden = true;
    shell.hidden = false;
    shell.inert = false;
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
    const attempt = epoch, attemptController = checking = new AbortController();
    submit.disabled = true;
    $('unlock-error').textContent = '';
    try {
      // The verifier checks that the record it tested is still current.
      if (await FerryLocalLock.verify(unlock.value, attemptController.signal) !== true) throw new Error();
      if (epoch !== attempt) return;
      unlock.value = '';
      enter();
    } catch {
      if (epoch === attempt) {
        unlock.value = '';
        $('unlock-error').textContent = 'Could not unlock. Check the password and browser storage.';
        unlock.focus();
      }
    } finally { if (checking === attemptController) checking = null; if (epoch === attempt) submit.disabled = false; }
  });
  function active() { return open && !$('settings-page').hidden && !document.hidden; }
  function updateSave() { save.disabled = field.disabled || !field.value; }
  function render() {
    field.disabled = configured === null || !!writing;
    field.placeholder = configured ? '********' : '';
    field.autocomplete = proof ? 'current-password' : 'new-password';
    $('lock-label').textContent = proof ? 'Current local password' : configured ? 'Replacement local password' : 'Local password';
    $('lock-state').textContent = proof ? `Enter your current password to ${proof} the local lock.` :
      configured === null ? '' : configured ? 'Local password set.' : 'No local password set.';
    save.textContent = proof ? (proof === 'remove' ? 'Confirm removal' : 'Confirm change') :
      configured ? 'Change local password' : 'Set local password';
    disable.hidden = !configured || !!proof;
    cancel.hidden = !proof;
    updateSave();
  }
  function settings() {
    clearPasswords();
    if (!active()) return;
    try { configured = FerryLocalLock.enabled(); render(); } catch { check(); }
  }
  function askCurrent(action) {
    if (!active() || !configured || writing || proof) return;
    proof = action;
    replacement = action === 'change' ? field.value : '';
    status.textContent = field.value = '';
    render(); field.focus();
  }
  async function submitSetting() {
    if (!active() || configured === null || writing || !field.value) return;
    if (configured && !proof) return askCurrent('change');
    const removing = proof === 'remove';
    writing = new AbortController();
    const signal = writing.signal, hadFocus = management.contains(document.activeElement);
    try {
      const result = removing ? FerryLocalLock.disable(field.value, signal) :
        FerryLocalLock.set(proof ? field.value : '', proof ? replacement : field.value, signal);
      field.value = ''; render(); status.textContent = 'Saving…';
      await result;
      if (signal.aborted) return;
      settings();
      if (hadFocus && !management.contains(document.activeElement)) field.focus();
      status.textContent = removing ? 'Local app lock removed.' : 'Local password saved. Required next time you open Ferry.';
    } catch {
      if (signal.aborted) return;
      writing = null; field.value = ''; render(); field.focus();
      status.textContent = 'Could not change the lock. Check the password and browser storage.';
    }
  }
  management.addEventListener('submit', event => { event.preventDefault(); void submitSetting(); });
  disable.addEventListener('click', () => askCurrent('remove'));
  cancel.addEventListener('click', () => { settings(); field.focus(); });
  field.addEventListener('input', updateSave);
  document.addEventListener('visibilitychange', () => {
    if (open && !$('settings-page').hidden) settings();
  });
  window.addEventListener('storage', event => {
    if (event.storageArea !== localStorage || (event.key !== null && (typeof FerryLocalLock === 'undefined' || event.key !== FerryLocalLock.key))) return;
    // A lock set in another tab applies when Ferry is next opened; an open tab keeps its session and sends.
    if (open) settings(); else check();
  });
  // Hide and invalidate *before* the browser can freeze the old document.
  window.addEventListener('pagehide', () => { suspended = true; close(); });
  window.addEventListener('pageshow', event => { if (event.persisted || suspended) { suspended = false; check(); } });
  return {check, get open() { return open; }, settings, clearPasswords};
}
