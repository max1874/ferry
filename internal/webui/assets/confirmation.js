// One decision at a time; a second action never waits behind an earlier prompt.
const {requestConfirmation, cancelConfirmation} = (() => {
  const dialog = document.getElementById('app-confirm-dialog');
  const title = document.getElementById('app-confirm-title');
  const message = document.getElementById('app-confirm-message');
  const accept = document.getElementById('app-confirm-accept');
  const cancel = document.getElementById('app-confirm-cancel');
  let pending = null;

  function finish(choice) {
    if (!pending) return;
    const {resolve, returnFocus, isCurrent} = pending;
    pending = null;
    // A stale confirmation must never authorize a new session or selection.
    if (choice !== null && !isCurrent()) choice = null;
    if (dialog.open) dialog.close();
    if (choice !== null && returnFocus?.isConnected) returnFocus.focus({preventScroll: true});
    resolve(choice);
  }
  cancel.addEventListener('click', () => finish(false));
  accept.addEventListener('click', () => finish(true));
  dialog.addEventListener('cancel', event => { event.preventDefault(); finish(false); });
  // The previous close event may arrive after a new dialog has opened.
  dialog.addEventListener('close', () => { if (!dialog.open) finish(null); });
  document.addEventListener('visibilitychange', () => { if (document.hidden) finish(null); });
  window.addEventListener('pagehide', () => finish(null));

  return {
    requestConfirmation(options) {
      if (pending || dialog.open || document.hidden || !dialog.isConnected) return Promise.resolve(null);
      title.textContent = options.title;
      message.textContent = options.message;
      accept.textContent = options.action;
      cancel.textContent = options.cancelLabel || 'Cancel';
      accept.classList.toggle('non-destructive', options.destructive === false);
      return new Promise(resolve => {
        pending = {resolve, returnFocus: options.returnFocus, isCurrent: options.isCurrent};
        dialog.showModal();
      });
    },
    cancelConfirmation() { finish(null); },
  };
})();
