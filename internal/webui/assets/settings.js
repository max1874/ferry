// Each preference has its own same-origin key. Only the profile name and photo leave the browser:
// app.js shares them as this device's display name and photo (sender-runs.js).
const browserSettings = (() => {
  const prefix = 'ferry.web.v1.';
  const defaults = {'profile-name': '', 'profile-photo': '', theme: 'system', 'text-size': 'standard', density: 'comfortable',
    'storage-enabled': true, 'storage-style': 'ring', images: 'auto', links: 'card', 'auto-youtube-thumbnails': true, 'group-files': true, 'play-bar': true, 'offer-long-paste': true, 'long-paste': 'ask', 'enter-mode': 'enter'};
  const values = {...defaults};
  const $ = id => document.getElementById(id);
  const notice = text => { $('preferences-status').textContent = text; };
  const pngPrefix = 'data:image/png;base64,';
  let onChange, crop;

  function valid(id, value) {
    if (typeof defaults[id] === 'boolean') return typeof value === 'boolean';
    if (typeof value !== 'string') return false;
    if (id === 'profile-name') return value.length <= 64;
    if (id === 'profile-photo') {
      if (!value) return true;
      if (value.length > 128 * 1024 || !value.startsWith(pngPrefix) || !/^[A-Za-z0-9+/]+=*$/.test(value.slice(pngPrefix.length))) return false;
      const head = Uint8Array.from(atob(value.slice(pngPrefix.length, pngPrefix.length + 32)), c => c.charCodeAt(0));
      const dims = rasterHeader(head);
      return dims?.type === 'image/png' && dims.width === 128 && dims.height === 128;
    }
    return Array.from($(id).options).some(opt => opt.value === value);
  }
  function showPhoto(value) {
    const viewer = document.querySelector('.profile-viewer');
    if (viewer && viewer.querySelector('img').getAttribute('src') !== value) viewer.click();
    $('expand-profile-photo').disabled = true; // Enable only after the saved raster decodes.
    $('sidebar-photo').src = value || '/ferry-icon-64.png';
    $('profile-preview').src = value || '/ferry-icon-256.png';
    $('profile-preview').alt = value ? 'Local profile photo' : 'Default Ferry icon';
  }
  function apply(id, value) {
    const old = values[id];
    values[id] = value;
    if (id === 'profile-photo') {
      showPhoto(value);
      $('remove-photo').disabled = !value;
    } else if (typeof value === 'boolean') $(id).checked = value;
    else if ($(id).value !== value) $(id).value = value;
    if (id === 'profile-name') {
      const name = value.trim() || 'Ferry';
      $('sidebar-name').textContent = name;
      $('profile-button').title = `${name} — Open local profile settings`;
    }
    if (id === 'theme') document.documentElement.dataset.theme = value === 'system' ? (dark.matches ? 'dark' : 'light') : value;
    if (id === 'storage-enabled') $('storage-style').disabled = !value;
    if (id === 'links') $('auto-youtube-thumbnails').disabled = value === 'address';
    if (id === 'offer-long-paste') $('long-paste').disabled = !value;
    if (id === 'text-size') document.documentElement.dataset.textSize = value;
    if (id === 'density') document.documentElement.dataset.density = value;
    if (['images', 'group-files', 'links', 'auto-youtube-thumbnails'].includes(id)) renderTimelineExample(values);
    if (old !== value) onChange?.(id);
  }
  function load(id) {
    let value = defaults[id];
    try {
      const raw = localStorage.getItem(prefix + id);
      if (raw !== null) {
        const saved = JSON.parse(raw);
        if (!valid(id, saved)) throw new Error();
        value = saved;
      }
    } catch { notice('Some local settings could not be read.'); }
    apply(id, value);
  }
  function save(id, value) {
    try {
      if (!valid(id, value)) throw new Error();
      if (value === defaults[id]) localStorage.removeItem(prefix + id);
      else localStorage.setItem(prefix + id, JSON.stringify(value));
      apply(id, value);
      notice('Saved in this browser.');
      return true;
    } catch { apply(id, values[id]); notice('This setting could not be saved in this browser.'); return false; }
  }
  const dark = window.matchMedia('(prefers-color-scheme: dark)');
  dark.addEventListener('change', () => { if (values.theme === 'system') apply('theme', 'system'); });
  function bind(changed) {
    onChange = changed;
    load('theme'); // Style the local gate without reading or displaying a profile.
    $('profile-name').addEventListener('input', () => save('profile-name', $('profile-name').value));
    for (const id of Object.keys(defaults)) {
      if (id === 'profile-photo') continue;
      $(id).addEventListener('change', () => save(id, typeof defaults[id] === 'boolean' ? $(id).checked : $(id).value.trim()));
    }
    for (const image of [$('sidebar-photo'), $('profile-preview')]) image.addEventListener('error', () => {
      // A damaged stored PNG may still have a valid header. Keep it removable.
      if (image.getAttribute('src') === values['profile-photo'] && image.complete && !image.naturalWidth) {
        showPhoto('');
        notice('The saved profile photo could not be displayed.');
      }
    });
    const preview = $('profile-preview'), expand = $('expand-profile-photo');
    preview.addEventListener('load', () => { expand.disabled = preview.getAttribute('src') !== values['profile-photo']; });
    expand.addEventListener('click', () => {
      if (!expand.disabled) openViewer(values['profile-photo'], preview.alt, expand);
    });
    const baseKeys = [prefix + 'profile-photo', prefix + 'profile-name', FerryLocalLock.key, 'ferry_device_token'];
    crop = createPhotoCrop({readBase: () => JSON.stringify(baseKeys.map(key => localStorage.getItem(key))),
      save: data => save('profile-photo', data), notice});
    $('remove-photo').addEventListener('click', () => save('profile-photo', ''));
    window.addEventListener('storage', event => {
      if ($('app-shell').hidden || event.storageArea !== localStorage) return;
      if (event.key === null || baseKeys.includes(event.key)) {
        if (crop.discard()) notice('Photo not saved. Local settings changed; choose the photo again.');
      }
      if (event.key === null) reload();
      else if (event.key.startsWith(prefix) && Object.hasOwn(defaults, event.key.slice(prefix.length))) load(event.key.slice(prefix.length));
    });
  }
  function reload() { Object.keys(defaults).forEach(load); }
  return {values, bind, reload, suspend() { crop.discard(); }};
})();
