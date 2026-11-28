// At most one decision is live. Never queue a later action behind a prompt.
const {requestConfirmation, cancelConfirmation} = (() => {
  const dialog = document.getElementById('app-confirm-dialog');
  const title = document.getElementById('app-confirm-title');
  const message = document.getElementById('app-confirm-message');
  const accept = document.getElementById('app-confirm-accept');
  const cancel = document.getElementById('app-confirm-cancel');
  let pending = null;

  // false means the user chose the alternative (e.g. keep pasted text).
  // null means the context was lost: neither action should run.
  function finish(choice) {
    if (!pending) return;
    const {resolve, returnFocus, isCurrent} = pending;
    pending = null;
    // Validate state such as a paste selection before close() restores focus.
    if (choice !== null && isCurrent && !isCurrent()) choice = null;
    if (dialog.open) dialog.close();
    if (choice !== null && returnFocus?.isConnected) returnFocus.focus({preventScroll: true});
    resolve(choice);
  }
  cancel.addEventListener('click', () => finish(false));
  accept.addEventListener('click', () => finish(true));
  dialog.addEventListener('cancel', event => { event.preventDefault(); finish(false); });
  // A previously closed dialog can deliver its close event after reopening.
  dialog.addEventListener('close', () => { if (!dialog.open) finish(null); });
  document.addEventListener('visibilitychange', () => { if (document.hidden) finish(null); });
  window.addEventListener('pagehide', () => finish(null));

  return {
    requestConfirmation(options) {
      if (pending || dialog.open || document.hidden || !dialog.isConnected) return Promise.resolve(null);
      title.textContent = options.title;
      message.textContent = options.message;
      cancel.textContent = options.cancelLabel || 'Cancel';
      accept.textContent = options.action;
      accept.classList.toggle('danger-quiet', Boolean(options.destructive));
      return new Promise(resolve => {
        pending = {resolve, returnFocus: options.returnFocus, isCurrent: options.isCurrent};
        dialog.showModal();
      });
    },
    cancelConfirmation() { finish(null); }
  };
})();
