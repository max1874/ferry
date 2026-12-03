// Local raster only. Bound the header before decode, then use the decoder's
// actual (orientation-aware) dimensions for every edit. Never persist the source.
async function decodeProfilePhoto(file) {
  if (file.size > 2 * 1024 * 1024) throw new Error('Choose a photo no larger than 2 MiB.');
  const bytes = new Uint8Array(await file.arrayBuffer());
  const header = rasterHeader(bytes);
  const fits = size => size && size.width > 0 && size.height > 0 && Math.max(size.width, size.height) <= 4096;
  if (!fits(header)) throw new Error('Choose a PNG or JPEG up to 4096 pixels on each side.');
  const bitmap = await createImageBitmap(new Blob([bytes], {type: header.type}), {imageOrientation: 'from-image'});
  if (!fits(bitmap)) { bitmap.close(); throw new Error('The decoded photo is too large.'); }
  return bitmap;
}

function createPhotoCrop({readBase, save, notice}) {
  const $ = id => document.getElementById(id);
  const dialog = $('photo-editor'), stage = $('crop-stage'), canvas = $('crop-preview');
  const zoom = $('crop-zoom'), angle = $('crop-angle'), rotate = $('crop-rotate'), reset = $('crop-reset'), commit = $('crop-save');
  const choose = $('choose-profile-photo'), input = $('profile-photo'), status = $('crop-status');
  const side = 128, margin = (canvas.width - side) / 2;
  let draft, picker, drag;
  const active = () => !choose.disabled && !choose.closest('[hidden]');

  function discard() {
    if (!draft) return false;
    draft.bitmap?.close();
    draft = drag = null;
    canvas.getContext('2d').clearRect(0, 0, canvas.width, canvas.height);
    setReady(false);
    status.textContent = '';
    dialog.close();
    if (active()) choose.focus({preventScroll:true});
    return true;
  }

  // Keep the subject in source coordinates. Project the square onto the two
  // source axes: its span along either is side*(|cos|+|sin|). Cover that span,
  // then clamp its centre so all four corners stay within the original image.
  function geometry() {
    const radians = angle.valueAsNumber * Math.PI / 180;
    const cos = Math.cos(radians), sin = Math.sin(radians);
    const span = side * (Math.abs(cos) + Math.abs(sin));
    const scale = span / Math.min(draft.bitmap.width, draft.bitmap.height) * zoom.valueAsNumber / 100;
    return {radians, cos, sin, scale, reach:span / (2 * scale)};
  }
  function draw() {
    const {bitmap} = draft, {radians, scale, reach} = geometry();
    const clamp = (center, size) => Math.max(reach, Math.min(center, size - reach));
    draft.cx = clamp(draft.cx, bitmap.width);
    draft.cy = clamp(draft.cy, bitmap.height);
    const g = canvas.getContext('2d');
    g.clearRect(0, 0, canvas.width, canvas.height);
    g.save();
    g.translate(canvas.width / 2, canvas.height / 2);
    g.rotate(radians);
    g.scale(scale, scale);
    g.drawImage(bitmap, -draft.cx, -draft.cy);
    g.restore();
  }
  function pan(dx, dy) {
    const {cos, sin, scale} = geometry();
    draft.cx -= (cos * dx + sin * dy) / scale;
    draft.cy -= (-sin * dx + cos * dy) / scale;
    draw();
  }
  stage.addEventListener('pointerdown', e => {
    if (!draft?.bitmap || commit.disabled || e.button !== 0 || drag) return;
    stage.setPointerCapture(e.pointerId);
    drag = {id:e.pointerId, x:e.clientX, y:e.clientY};
  });
  stage.addEventListener('pointermove', e => {
    if (commit.disabled || e.pointerId !== drag?.id) return;
    const scale = canvas.width / stage.getBoundingClientRect().width;
    pan((e.clientX - drag.x) * scale, (e.clientY - drag.y) * scale);
    drag.x = e.clientX; drag.y = e.clientY;
  });
  stage.addEventListener('lostpointercapture', e => { if (e.pointerId === drag?.id) drag = null; });
  const arrows = {ArrowLeft:[-1,0], ArrowRight:[1,0], ArrowUp:[0,-1], ArrowDown:[0,1]};
  stage.addEventListener('keydown', e => {
    if (!draft?.bitmap || commit.disabled || !Object.hasOwn(arrows, e.key)) return;
    e.preventDefault();
    const [dx, dy] = arrows[e.key], step = e.shiftKey ? 16 : 2;
    pan(dx * step, dy * step);
  });
  function setReady(ready) {
    stage.setAttribute('aria-disabled', String(!ready));
    if (!ready) drag = null;
    for (const control of [zoom, angle, rotate, reset, commit]) control.disabled = !ready;
  }
  function update() {
    for (const [input, suffix] of [[zoom,'%'], [angle,'°']]) {
      const text = input.value + suffix;
      $(input.id + '-value').textContent = text;
      input.setAttribute('aria-valuetext', text);
    }
    if (draft?.bitmap) draw();
  }
  function center() {
    zoom.value = '100'; angle.value = '0';
    if (draft?.bitmap) { draft.cx = draft.bitmap.width / 2; draft.cy = draft.bitmap.height / 2; }
    update();
  }
  zoom.addEventListener('input', update);
  angle.addEventListener('input', update);
  rotate.addEventListener('click', () => {
    if (!draft?.bitmap) return;
    const next = angle.valueAsNumber + 90;
    angle.value = next > 180 ? next - 360 : next;
    update();
  });
  reset.addEventListener('click', center);
  dialog.addEventListener('cancel', e => { e.preventDefault(); if (!$('crop-cancel').disabled) discard(); });
  $('crop-cancel').addEventListener('click', discard);
  commit.addEventListener('click', async () => {
    if (!draft?.bitmap || !active() || !dialog.open) return;
    const current = draft;
    setReady(false); $('crop-cancel').disabled = true;
    try {
      const crop = document.createElement('canvas');
      crop.width = crop.height = side;
      crop.getContext('2d').drawImage(canvas, margin, margin, side, side, 0, 0, side, side);
      const data = crop.toDataURL('image/png');
      // A storage event from a sibling can still be queued when Save is pressed.
      if (draft.base !== readBase()) {
        discard(); notice('Photo not saved. Local settings changed; choose the photo again.');
      } else {
        status.textContent = 'Saving photo…';
        const saved = await save(data);
        if (draft !== current) return;
        if (saved) discard();
        else status.textContent = 'Photo not confirmed. Read the current profile before trying again.';
      }
    } catch { if (draft === current) status.textContent = 'Photo not saved. Please try again.'; }
    finally { $('crop-cancel').disabled = false; if (draft === current) setReady(true); }
  });

  // A pick outlives the page being hidden: mobile browsers hide it behind the system chooser.
  // The base comparison is what rejects a pick made under other settings or another session.
  choose.addEventListener('click', () => {
    if (!active() || dialog.open) return;
    try { picker = {base:readBase()}; input.click(); }
    catch { notice('Photo not saved. Browser storage is unavailable.'); }
  });
  input.addEventListener('cancel', () => { picker = null; });
  input.addEventListener('change', async () => {
    const file = input.files[0], selection = picker;
    input.value = ''; picker = null;
    if (!file || !active()) return;
    discard();
    let visit;
    try {
      const base = readBase();
      if (selection && selection.base !== base) throw new Error('Local settings changed; choose the photo again.');
      visit = draft = {base, bitmap:null};
      center(); setReady(false);
      status.textContent = 'Opening photo…';
      dialog.showModal();
      const bitmap = await decodeProfilePhoto(file);
      if (draft !== visit) { bitmap.close(); return; }
      visit.bitmap = bitmap;
      center(); setReady(true);
      status.textContent = '';
    } catch (error) {
      if (visit && draft !== visit) return;
      discard(); notice(`Photo not saved. ${error.message}`);
    }
  });
  return {discard};
}
