// One displayed raster owns its transform and pointers. No image bytes or cache state live here.
function createImageZoom(stage, image) {
  const controller = new AbortController(), {signal} = controller, pointers = new Map();
  const controls = document.createElement('div');
  controls.className = 'image-zoom-controls';
  controls.setAttribute('role', 'group'); controls.setAttribute('aria-label', 'Image zoom');
  const button = (label, text) => {
    const node = document.createElement('button');
    node.type = 'button'; node.className = 'gallery-control'; node.setAttribute('aria-label', label); node.textContent = text;
    controls.append(node); return node;
  };
  const out = button('Zoom out', '−'), resetButton = button('Reset image zoom', '100%'), into = button('Zoom in', '+');
  stage.append(controls);
  let scale = 1, x = 0, y = 0, moved = false, disposed = false;
  const available = () => !image.hidden && image.naturalWidth > 0 && image.naturalHeight > 0;
  function bounds() {
    const w = stage.clientWidth, h = stage.clientHeight;
    const fit = Math.min(w / image.naturalWidth, h / image.naturalHeight);
    return {x: Math.max(0, (image.naturalWidth * fit * scale - w) / 2),
      y: Math.max(0, (image.naturalHeight * fit * scale - h) / 2)};
  }
  function paint() {
    const b = available() ? bounds() : {x: 0, y: 0};
    x = Math.max(-b.x, Math.min(b.x, x)); y = Math.max(-b.y, Math.min(b.y, y));
    image.style.transform = `translate(${x}px, ${y}px) scale(${scale})`;
    stage.classList.toggle('is-zoomed', scale > 1);
    controls.hidden = !available();
    out.disabled = scale <= 1; into.disabled = scale >= 8;
    resetButton.textContent = Math.round(scale * 100) + '%';
  }
  function anchor(clientX, clientY) {
    const box = stage.getBoundingClientRect();
    return {x: clientX - box.left - box.width / 2, y: clientY - box.top - box.height / 2};
  }
  function zoom(to, point = {x: 0, y: 0}) {
    const next = Math.max(1, Math.min(8, to)), ratio = next / scale;
    x = point.x - (point.x - x) * ratio; y = point.y - (point.y - y) * ratio;
    scale = next; paint();
  }
  function releasePointers() {
    for (const id of pointers.keys()) if (stage.hasPointerCapture(id)) stage.releasePointerCapture(id);
    pointers.clear();
  }
  function reset() { releasePointers(); scale = 1; x = y = 0; moved = false; paint(); }
  out.addEventListener('click', () => zoom(scale / 1.5), {signal});
  into.addEventListener('click', () => zoom(scale * 1.5), {signal});
  resetButton.addEventListener('click', reset, {signal});
  image.addEventListener('load', paint, {signal});
  image.addEventListener('dragstart', event => event.preventDefault(), {signal});
  stage.addEventListener('wheel', event => {
    if (!available() || event.target.closest('button')) return;
    event.preventDefault();
    const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? stage.clientHeight : 1;
    const delta = Math.max(-240, Math.min(240, event.deltaY * unit));
    zoom(scale * Math.exp(-delta * 0.003), anchor(event.clientX, event.clientY));
  }, {passive: false, signal});
  stage.addEventListener('pointerdown', event => {
    if (!available() || event.target.closest('button') || event.button !== 0) return;
    if (!pointers.size) moved = false;
    pointers.set(event.pointerId, {x: event.clientX, y: event.clientY});
    stage.setPointerCapture(event.pointerId);
    if (pointers.size > 1) moved = true;
  }, {signal});
  function metrics() {
    const points = [...pointers.values()];
    const a = points[0], b = points[1] || a;
    return {x: (a.x + b.x) / 2, y: (a.y + b.y) / 2, distance: Math.hypot(b.x - a.x, b.y - a.y)};
  }
  stage.addEventListener('pointermove', event => {
    if (!pointers.has(event.pointerId)) return;
    const before = metrics();
    pointers.set(event.pointerId, {x: event.clientX, y: event.clientY});
    const after = metrics(), dx = after.x - before.x, dy = after.y - before.y;
    if (pointers.size > 1) {
      if (before.distance > 0) zoom(scale * after.distance / before.distance, anchor(before.x, before.y));
      x += dx; y += dy; moved = true; paint();
    } else if (scale > 1) {
      x += dx; y += dy;
      if (Math.abs(dx) + Math.abs(dy) > 0) moved = true;
      paint();
    }
  }, {signal});
  function end(event) { pointers.delete(event.pointerId); }
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) stage.addEventListener(type, end, {signal});
  // A completed pinch/pan must never bubble a synthetic click into the viewer's dismiss action.
  stage.addEventListener('click', event => {
    if (moved && !event.target.closest('button')) { event.preventDefault(); event.stopPropagation(); moved = false; }
  }, {capture: true, signal});
  stage.addEventListener('keydown', event => {
    if (!available() || event.altKey || event.ctrlKey || event.metaKey) return;
    if (['+', '=', '-', '0'].includes(event.key)) {
      event.preventDefault();
      if (event.key === '0') reset(); else zoom(scale * (event.key === '-' ? 1 / 1.5 : 1.5));
    }
  }, {signal});
  const observer = new ResizeObserver(() => { if (!disposed) paint(); }); observer.observe(stage);
  paint();
  return {reset, refresh: paint, dispose() {
    disposed = true; releasePointers(); controller.abort(); observer.disconnect(); controls.remove();
    image.style.removeProperty('transform'); stage.classList.remove('is-zoomed');
  }};
}
