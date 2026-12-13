// These keys belong to this browser only. Profile changes use the authenticated
// profile controls separately; none of these preferences are sent to the Server.
const browserSettings = (() => {
  const prefix = 'ferry.web.v1.';
  const defaults = {'custom-time-zone':false, 'device-time-zone':FerryTimeDisplay.device(), 'show-tags':true, 'show-expiry':true, 'show-auto-cleanup':true, 'play-bar':true, 'show-media-players':true, 'auto-youtube-thumbnails':false, 'group-files': true, 'show-favorites': true, theme: 'system', 'text-size': 'standard', density: 'comfortable', images: 'auto', 'enter-mode': 'enter', 'offer-long-paste': true, 'long-paste': 'ask', 'storage-enabled': true, 'storage-style': 'ring'};
  const values = {...defaults};
  const dark = matchMedia('(prefers-color-scheme: dark)');
  let changed = () => {};
  const control = id => document.getElementById(id);
  const notice = text => { document.getElementById('preferences-status').textContent = text; };
  const valid = (id, value) => id === 'device-time-zone' ? FerryTimeDisplay.identifier(value) : typeof defaults[id] === 'boolean' ? typeof value === 'boolean' : typeof value === 'string' && Array.from(control(id).options).some(option => option.value === value);

  function apply(id, value) {
    const previous = values[id];
    values[id] = value;
    if (id === 'device-time-zone' && !Array.from(control(id).options).some(option => option.value === value)) {
      const option = new Option(value, value);
      option.disabled = !FerryTimeDisplay.supported(value);
      control(id).add(option);
    }
    if (typeof value === 'boolean') control(id).checked = value;
    else control(id).value = value;
    if (id === 'offer-long-paste') control('long-paste').disabled = !value;
    if (id === 'storage-enabled') control('storage-style').disabled = !value;
    if (id === 'theme') FerryTheme.apply(value);
    if (id === 'text-size') document.documentElement.dataset.textSize = value;
    if (id === 'show-favorites') document.documentElement.classList.toggle('no-favorites', !value);
    if (id === 'density') document.documentElement.dataset.density = value;
    if (previous !== value) changed(id, value);
  }
  function load(id) {
    let value = id === 'device-time-zone' ? FerryTimeDisplay.device() : defaults[id];
    try {
      const raw = localStorage.getItem(prefix + id);
      if (raw !== null) {
        const saved = JSON.parse(raw);
        if (!valid(id, saved)) throw new Error();
        value = saved;
      }
    } catch { notice('Some local preferences could not be read.'); }
    apply(id, value);
  }
  function save(id, value) {
    try {
      if (!valid(id, value)) throw new Error();
      // A custom choice is a fixed IANA ID, not a moving alias for the OS zone.
      // Persist it even when it happens to match this launch's device default.
      let chosen;
      if (id === 'custom-time-zone' && value) {
        chosen = localStorage.getItem(prefix + 'device-time-zone') === null ? FerryTimeDisplay.device() : values['device-time-zone'];
        localStorage.setItem(prefix + 'device-time-zone', JSON.stringify(chosen));
      }
      if (value === defaults[id] && id !== 'device-time-zone') localStorage.removeItem(prefix + id);
      else localStorage.setItem(prefix + id, JSON.stringify(value));
      if (chosen !== undefined) apply('device-time-zone', chosen);
      apply(id, value);
      notice('Saved in this browser.');
    } catch { apply(id, values[id]); notice('This preference could not be saved in this browser.'); }
  }
  function bind(onChange) {
    changed = onChange;
    for (const id of Object.keys(defaults)) {
      load(id);
      control(id).addEventListener('change', () => save(id, typeof defaults[id] === 'boolean' ? control(id).checked : control(id).value));
    }
    dark.addEventListener('change', () => { if (values.theme === 'system') apply('theme', 'system'); });
    window.addEventListener('storage', event => {
      if (event.storageArea !== localStorage) return;
      for (const id of Object.keys(defaults)) if (event.key === null || event.key === prefix + id) load(id);
    });
  }
  return {values, bind};
})();

// Availability follows the confirmed server switch; the browser's opt-in is kept.
function renderYouTubeAvailability(enabled) {
  document.getElementById('auto-youtube-thumbnails').disabled = !enabled;
  const status = document.getElementById('youtube-preview-status');
  const message = enabled ? '' : 'YouTube video previews are disabled while “Show link previews” is off.';
  if (status.textContent !== message) status.textContent = message;
}
