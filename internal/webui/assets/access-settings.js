// Keep the deadline alive through response-body reads. The parent signal still
// owns navigation/session cancellation; a timeout only leaves the result unknown.
function settingsRequestDeadline(parent) {
  const controller = new AbortController();
  let timedOut = false;
  const abort = () => controller.abort();
  parent.addEventListener('abort', abort, {once: true});
  if (parent.aborted) abort();
  const timer = setTimeout(() => { timedOut = true; controller.abort(); }, 30000);
  return {signal: controller.signal, get timedOut() { return timedOut; },
    finish() { clearTimeout(timer); parent.removeEventListener('abort', abort); controller.abort(); }};
}

// Reads belong to a Settings visit. A submitted write belongs to its session:
// leaving the screen cannot tell us whether the server has already applied it.
function createAccessSettings({form, request, session, active, lostSession, readError, writeSignal}) {
  const input = form.querySelector('#settings-password');
  const save = form.querySelector('#save-access');
  const remove = form.querySelector('#remove-access');
  const retry = form.querySelector('#retry-access');
  const status = form.querySelector('#access-settings-status');
  let visit = 0, controller = null, confirmed = null, pendingWrite = null;
  let reading = false, confirming = false;
  const owner = () => ({visit, session: session()});
  const current = value => value.visit === visit && value.session !== null &&
    value.session === session() && active();

  function render() {
    const busy = reading || pendingWrite?.session === session();
    input.disabled = busy || confirmed === null;
    save.disabled = input.disabled || !input.value.trim();
    remove.disabled = busy || confirmed !== true;
    remove.hidden = confirmed !== true;
    input.placeholder = confirmed === true ? "********" : "";
    save.textContent = confirmed === null ? "Save new password" : confirmed ? "Change shared password" : "Set shared password";
    retry.disabled = busy;
    retry.hidden = confirmed !== null || reading;
  }

  function close() {
    visit++;
    controller?.abort();
    controller = null;
    confirmed = null;
    reading = confirming = false;
    input.value = '';
    status.textContent = '';
    render();
  }

  async function load() {
    const context = owner();
    if (!current(context)) return;
    reading = true;
    confirmed = null;
    status.textContent = 'Reading access setting…';
    render();
    // A fresh read must not race an earlier write from this session.
    if (pendingWrite?.session === context.session) await pendingWrite.promise;
    if (!current(context)) return;
    controller?.abort();
    const read = new AbortController();
    controller = read;
    const deadline = settingsRequestDeadline(read.signal);
    try {
      const response = await request('/api/v1/settings/access', {cache: 'no-store', signal: deadline.signal});
      if (!current(context)) return;
      if (response.status === 401) { lostSession(); return; }
      if (!response.ok) throw new Error(await readError(response));
      const setting = await response.json();
      if (!current(context)) return;
      if (typeof setting.password_required !== 'boolean') throw new Error('Invalid access setting.');
      confirmed = setting.password_required;
      status.textContent = confirmed ? 'Password is enabled for new devices.' : 'New devices can join without a password.';
    } catch (error) {
      if (!current(context) || (error.name === 'AbortError' && !deadline.timedOut)) return;
      status.textContent = deadline.timedOut ? 'The request timed out. Read the current setting again.' : error.message;
    } finally {
      deadline.finish();
      if (current(context)) { reading = false; render(); }
    }
  }

  async function write(password, context) {
    if (!current(context)) return;
    const operation = {session: context.session};
    // Disabling the focused control would drop keyboard focus to the page; it comes back when the write settles.
    const hadFocus = form.contains(document.activeElement);
    pendingWrite = operation;
    status.textContent = 'Saving…';
    render();
    operation.promise = (async () => {
      const deadline = settingsRequestDeadline(writeSignal());
      try {
        const response = await request('/api/v1/settings/access', {
          method: 'PUT', headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({password}), signal: deadline.signal,
        });
        if (!current(context)) return;
        if (response.status === 401) { lostSession(); return; }
        if (!response.ok) throw new Error(await readError(response));
        const setting = await response.json();
        if (!current(context)) return;
        if (typeof setting.password_required !== 'boolean') throw new Error('Invalid access setting.');
        confirmed = setting.password_required;
        input.value = '';
        status.textContent = confirmed ? 'Password enabled for new devices.' : 'Password removed; new devices can join directly.';
      } catch (error) {
        if (!current(context)) return;
        // A lost response is not evidence that the write failed on the server.
        confirmed = null;
        status.textContent = `${deadline.timedOut ? 'The request timed out; the change may have been saved.' : error.message} Read the current setting before trying again.`;
      } finally {
        deadline.finish();
        if (pendingWrite === operation) pendingWrite = null;
        if (current(context)) {
          render();
          if (hadFocus && !form.contains(document.activeElement)) (input.disabled ? retry : input).focus();
        }
      }
    })();
    await operation.promise;
  }

  input.addEventListener('input', render);
  retry.addEventListener('click', load);
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (!confirming && !save.disabled) void write(input.value, owner());
  });
  remove.addEventListener('click', async () => {
    if (remove.disabled || confirming) return;
    const context = owner();
    confirming = true;
    render();
    const accepted = await requestConfirmation({
      title: 'Remove shared password?',
      message: 'New devices on this network will be able to join without a password. Already connected devices stay connected.',
      action: 'Remove password', returnFocus: remove,
      isCurrent: () => current(context),
    });
    if (!current(context)) return;
    confirming = false;
    render();
    if (accepted === true) await write('', context);
  });
  render();
  return {open() { close(); return load(); }, close};
}
