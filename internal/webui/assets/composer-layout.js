// The composer arranges the same elements in two ways: one wide bar, or on a
// narrow row "+" beside a single field. The textarea keeps its place in the
// document: replacing or reparenting it would interrupt selection, focus and IME.
(() => {
  const composer = document.querySelector('#composer');
  const row = composer.querySelector('.composer-row');
  const editor = document.querySelector('#text');
  const trailing = row.querySelector('.composer-tools-end');
  // What the wide bar needs besides its text: four controls, a duration, gaps and insets.
  const WIDE_CONTROLS = 280;
  let pending = 0, lastEditorWidth = 0, lastFont = '', composing = false;

  function update() {
    pending = 0;
    if (!composer.offsetWidth) return; // Another view is open.
    const style = getComputedStyle(editor);
    const compact = composer.offsetWidth < WIDE_CONTROLS + Math.max(200, 12 * parseFloat(style.fontSize));
    const changed = compact !== composer.classList.contains('is-compact');
    if (changed) {
      composer.classList.toggle('is-compact', compact);
      setAttachmentMenuOpen(false); // Its items differ between the two.
      updateComposer();
    }
    const width = editor.clientWidth, font = [style.fontSize, style.lineHeight, style.fontFamily].join('/');
    if (changed || width !== lastEditorWidth || font !== lastFont) {
      lastEditorWidth = width;
      lastFont = font;
      // app.js owns auto-height and its existing scroll/clearance behavior.
      resizeComposer(changed);
    }
  }

  function schedule() {
    if (!pending) pending = requestAnimationFrame(update);
  }

  const sizes = new ResizeObserver(schedule);
  sizes.observe(composer); sizes.observe(editor);
  // An accessibility font change can alter the required space at the same width.
  const attributes = new MutationObserver(schedule);
  for (const element of [document.documentElement, document.body, editor]) {
    attributes.observe(element, {attributes: true, attributeFilter: ['class', 'style']});
  }
  editor.addEventListener('compositionstart', () => { composing = true; });
  editor.addEventListener('compositionend', () => { composing = false; });
  // A touch on non-focusable timeline content need not transfer browser focus.
  // Explicitly end the composer interaction without consuming the target action.
  document.addEventListener('pointerdown', event => {
    if (event.button !== 0 || event.composedPath().includes(composer)) return;
    if (row.contains(document.activeElement)) document.activeElement.blur();
  }, true);
  // Let menus, dialogs and an active IME consume Escape first. Browser Back
  // remains browser navigation; no history entry is added to dismiss a draft.
  document.addEventListener('keydown', event => {
    if (event.key !== 'Escape' || event.defaultPrevented || composing || event.isComposing || event.keyCode === 229 ||
        document.querySelector('dialog[open]') || event.target !== document.activeElement) return;
    if (event.target !== editor && !trailing.contains(event.target)) return;
    event.preventDefault();
    event.target.blur();
  });
  // A font transition may finish after the attribute observer measures its
  // starting size, without changing this fixed-height editor's observed box.
  editor.addEventListener('transitionend', schedule);
  editor.addEventListener('transitioncancel', schedule);
  window.addEventListener('resize', schedule);
  document.fonts.ready.then(schedule);
  document.fonts.addEventListener('loadingdone', schedule);
  window.arrangeComposer = update;
  update();
})();
