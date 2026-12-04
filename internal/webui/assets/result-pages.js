function validSearchMessage(m) {
  return m && typeof m.id === "string" && m.id && Number.isSafeInteger(m.sequence) && m.sequence > 0 &&
    (m.kind === "text" && typeof m.text === "string" || m.kind === "file" && typeof m.file?.name === "string");
}

const RESULT_PAGE_SIZE = 50;

// Both result streams use the last presented creation sequence as an exclusive cursor.
function validateResultPage(page, before, name) {
  if (!Array.isArray(page?.messages) || page.messages.length > RESULT_PAGE_SIZE || typeof page.has_more !== 'boolean') {
    throw new Error(`Invalid ${name} page. Update the server or try again.`);
  }
  const ids = new Set();
  let previous = before || Infinity;
  for (const m of page.messages) {
    if (!validSearchMessage(m) || m.sequence >= previous || ids.has(m.id)) throw new Error(`Invalid ${name} results.`);
    previous = m.sequence;
    ids.add(m.id);
  }
  if (page.has_more ? !ids.size || page.next_before !== previous : page.next_before !== 0) {
    throw new Error(`Invalid ${name} cursor. Try again.`);
  }
}

// Result views scroll the window. Geometry alone (including mount, native
// anchoring and image layout) must never start a request. Consume one downward
// input only after actual travel; More remains available on a short page.
function onResultScroll(page, list, ready, load) {
  let from = null, touchY = null, lastY = window.scrollY, extent = 0;
  function reset() { from = touchY = null; lastY = window.scrollY; }
  // Composited scrolling can move scrollY *before* the passive wheel listener
  // runs. Use the previous scroll event's position, not only the current one.
  function arm(down) {
    from = down && !page.hidden && ready() && !document.hidden && !document.querySelector('dialog[open]') ? Math.min(lastY, window.scrollY) : null;
    if (from !== null) extent = document.documentElement.scrollHeight;
  }
  page.addEventListener('wheel', e => arm(!e.ctrlKey && e.deltaY > 0), {passive:true});
  page.addEventListener('touchstart', e => { from = null; touchY = e.touches[0]?.clientY; }, {passive:true});
  page.addEventListener('touchmove', e => {
    const y = e.touches[0]?.clientY; arm(e.touches.length === 1 && touchY !== null && y < touchY); touchY = y;
  }, {passive:true});
  window.addEventListener('keydown', e => {
    if (e.defaultPrevented || (e.target !== document.body && !page.contains(e.target) && !e.target.closest?.('#sidebar')) ||
        e.target.closest?.('input,textarea,select,dialog,[contenteditable="true"]')) return;
    arm(['PageDown','End','ArrowDown'].includes(e.key) || e.key === ' ' && !e.shiftKey && !e.target.closest?.('button,a'));
  });
  // The window scrollbar belongs to the root, not the result list. Pressing
  // or dragging its thumb arms direction detection just like keyboard travel.
  function scrollbar(e) {
    if (e.target === document.documentElement && e.buttons === 1 &&
        (e.clientX >= document.documentElement.clientWidth - 1 || e.clientX <= 1)) arm(true);
  }
  window.addEventListener('pointerdown', scrollbar, {passive:true});
  window.addEventListener('pointermove', scrollbar, {passive:true});
  window.addEventListener('scroll', () => {
    lastY = window.scrollY;
    if (from === null) return;
    if (extent !== document.documentElement.scrollHeight || page.hidden || !ready()) return reset();
    if (lastY <= from) return;
    if (list.getBoundingClientRect().bottom - window.innerHeight > 1.25 * window.innerHeight) return;
    reset(); load();
  }, {passive:true});
  window.addEventListener('scrollend', reset);
  window.addEventListener('blur', reset);
  return reset;
}

// Usually the entire page appends below the reader. If an older file joins
// an already mounted group, preserve the article visible at commit time (the
// user may have scrolled farther while awaiting the response).
function resultAnchor(list) {
  for (const el of list.querySelectorAll('summary, article.message')) {
    const rect = el.getBoundingClientRect();
    if (!rect.height || rect.bottom <= 0 || rect.top >= window.innerHeight) continue;
    return () => {
      const delta = el.getBoundingClientRect().top - rect.top;
      if (el.isConnected && delta) window.scrollBy({top:delta, behavior:'instant'});
    };
  }
}
