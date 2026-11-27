// Each preference has its own same-origin key. None is part of a Ferry API payload.
const browserSettings = (() => {
  const prefix = 'ferry.web.v1.';
  const defaults = {'profile-name': '', 'profile-photo': '', theme: 'system', 'text-size': 'standard', density: 'comfortable',
    images: 'auto', links: 'card', 'auto-youtube-thumbnails': true, 'group-files': true, 'offer-long-paste': true, 'long-paste': 'ask', 'enter-mode': 'enter'};
  const values = {...defaults};
  const $ = id => document.getElementById(id);
  const notice = text => { $('preferences-status').textContent = text; };
  const pngPrefix = 'data:image/png;base64,';
  let onChange, photoRevision = 0;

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
      ++photoRevision;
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
    } catch { apply(id, values[id]); notice('This setting could not be saved in this browser.'); }
  }
  async function photoData(file) {
    if (file.size > 2 * 1024 * 1024) throw new Error('Choose a photo no larger than 2 MiB.');
    const bytes = new Uint8Array(await file.arrayBuffer());
    const header = rasterHeader(bytes);
    if (!header || !header.width || !header.height || Math.max(header.width, header.height) > 4096) {
      throw new Error('Choose a PNG or JPEG up to 4096 pixels on each side.');
    }
    const bitmap = await createImageBitmap(new Blob([bytes], {type: header.type}));
    try {
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 128;
      const side = Math.min(bitmap.width, bitmap.height);
      canvas.getContext('2d').drawImage(bitmap, (bitmap.width-side)/2, (bitmap.height-side)/2, side, side, 0, 0, 128, 128);
      return canvas.toDataURL('image/png'); // re-encoded raster only; no metadata or external references
    } finally { bitmap.close(); }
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
    $('choose-profile-photo').addEventListener('click', () => $('profile-photo').click());
    $('profile-photo').addEventListener('change', async event => {
      const file = event.target.files[0]; event.target.value = '';
      if (!file) return;
      const revision = ++photoRevision;
      try {
        const data = await photoData(file);
        if (photoRevision === revision) save('profile-photo', data);
      } catch (error) { if (photoRevision === revision) notice(`Photo not saved. ${error.message}`); }
    });
    $('remove-photo').addEventListener('click', () => save('profile-photo', ''));
    window.addEventListener('storage', event => {
      if ($('app-shell').hidden) return;
      if (event.key === null) reload();
      else if (event.key.startsWith(prefix) && Object.hasOwn(defaults, event.key.slice(prefix.length))) load(event.key.slice(prefix.length));
    });
  }
  function reload() { Object.keys(defaults).forEach(load); }
  return {values, bind, reload, suspend() { ++photoRevision; }};
})();
