// The Settings snapshot is deliberately separate from the live display default.
// Polling may change the latter while the user is editing the former.
function createTimeZoneSettings({root, store, preferences, active}) {
  const $ = id => root.querySelector('#' + id);
  const form = $('server-time-zone-settings'), select = $('default-time-zone'), save = $('time-zone-save');
  const retry = $('time-zone-retry'), status = $('time-zone-status');
  const device = $('device-time-zone'), deviceField = $('device-time-zone-field');
  let visit = 0, expected = null, draft = null, pendingSave = null;
  function include(control, zone) {
    if (!FerryTimeDisplay.identifier(zone) || [...control.options].some(option => option.value === zone)) return;
    const option = new Option(zone, zone);
    option.disabled = !FerryTimeDisplay.supported(zone);
    control.add(option);
  }
  for (const zone of FerryTimeDisplay.catalog()) {
    include(select, zone); include(device, zone);
  }
  function updateSave() {
    save.disabled = expected === null || !FerryTimeDisplay.supported(draft) || draft === expected || !!pendingSave || store.state.writing;
    select.disabled = expected === null || !!pendingSave || store.state.writing;
  }
  function text(element, value) { if (element.textContent !== value) element.textContent = value; }
  function sync() {
    const state = store.state, custom = preferences['custom-time-zone'];
    deviceField.hidden = !custom;
    device.disabled = !custom;
    text($('time-zone-current'), state.status === 'ready' ? 'Current default: ' + state.zone : '');
    const chosen = custom ? preferences['device-time-zone'] : state.zone;
    const warning = !FerryTimeDisplay.supported(chosen) ? 'This time zone is not supported by this browser. Times are shown in UTC.' : '';
    text($('time-zone-effective'), [custom ? 'Only this browser uses ' + FerryTimeDisplay.zone + '.' :
      'Following the server default: ' + FerryTimeDisplay.zone + '.', warning, state.issue].filter(Boolean).join(' '));
    updateSave();
  }
  async function load() {
    const owner = ++visit;
    expected = draft = null;
    select.value = store.state.zone; updateSave();
    status.textContent = 'Reading the default timezone…'; retry.hidden = true;
    if (pendingSave) await pendingSave;
    if (owner !== visit || !active()) return;
    const result = await store.refresh(true);
    if (owner !== visit || !active()) return;
    if (result?.status === 'ready') {
      expected = draft = result.zone; include(select, draft); select.value = draft;
      status.textContent = ''; retry.hidden = true;
    } else {
      status.textContent = store.state.issue || 'Could not read the default timezone.';
      retry.hidden = false;
    }
    sync();
  }
  select.addEventListener('change', () => {
    if (select.disabled) return;
    draft = select.value; status.textContent = ''; updateSave();
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (save.disabled || !active()) return;
    const owner = visit, value = draft, base = expected;
    status.textContent = 'Saving the default timezone…';
    const promise = pendingSave = store.save(value, base);
    updateSave();
    const result = await promise;
    if (pendingSave === promise) pendingSave = null;
    if (owner !== visit || !active()) return;
    if (result?.ok) {
      expected = draft = result.zone; select.value = draft;
      status.textContent = 'Default timezone saved.'; retry.hidden = true;
    } else {
      // The PUT may have committed before its reply was lost. Only an explicit
      // read can establish a new expected value; never silently retry the PUT.
      expected = null;
      status.textContent = result?.message || 'Change not confirmed. Read the current value before saving again.';
      retry.hidden = false;
    }
    sync();
  });
  retry.addEventListener('click', () => void load());
  return {load, sync, clear() { visit++; expected = draft = null; status.textContent = ''; retry.hidden = true; updateSave(); }};
}
