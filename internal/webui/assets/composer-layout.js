// Keep the same editor alive while its controls move below it. Replacing or
// reparenting the textarea can interrupt selection, focus and IME composition.
(() => {
  const composer = document.querySelector('#composer');
  const row = composer.querySelector('.composer-row');
  const editor = document.querySelector('#text');
  const leading = row.querySelector('.composer-tools-start');
  const trailing = row.querySelector('.composer-tools-end');
  const send = row.querySelector('.send');
  const px = value => parseFloat(value) || 0;
  let pending = 0, lastEditorWidth = 0, lastFont = '', composing = false;

  function toolsWidth(group) {
    // The folded Send stays measurable while out of flow. Counting its full
    // width keeps the extra preview space from changing the layout boundary.
    const widths = Array.from(group.children, element => element.getBoundingClientRect().width).filter(width => width > 0);
    return widths.reduce((sum, width) => sum + width, 0) + Math.max(0, widths.length - 1) * px(getComputedStyle(group).columnGap);
  }

  function update() {
    pending = 0;
    if (!row.clientWidth) return; // Another view or the voice recorder is open.
    const rowStyle = getComputedStyle(row), editorStyle = getComputedStyle(editor);
    const contentWidth = row.clientWidth - px(rowStyle.paddingLeft) - px(rowStyle.paddingRight);
    const controlsWidth = toolsWidth(leading) + toolsWidth(trailing), gap = px(rowStyle.columnGap);
    // Include the native scrollbar gutter as well as the editor's padding and
    // borders: the minimum applies to the space in which characters are drawn.
    const editorInsets = px(editorStyle.paddingLeft) + px(editorStyle.paddingRight) +
      editor.offsetWidth - editor.clientWidth;
    const available = contentWidth - controlsWidth - 2 * gap - editorInsets;
    const minimum = Math.max(200, 12 * px(editorStyle.fontSize));
    // Only a composer that needs the upper writing row can fold at rest.
    // Keep a usable activation target; very narrow/large-text layouts retain
    // their existing stacked fallback instead of squeezing out the editor.
    const wasCollapsed = composer.classList.contains('is-collapsed');
    // Keep the keyboard path through Voice to Send open, and never hide a
    // pressed Send before its click reaches the form.
    const engaged = document.activeElement === editor || trailing.contains(document.activeElement) || send.matches(':active');
    // A draft with meaningful text remains open after dismissal. Whitespace
    // affects only this decision; never trim or replace the stored draft.
    const collapsed = available < minimum && available >= 44 && !engaged && !editor.value.trim();
    composer.classList.toggle('is-collapsed', collapsed);
    composer.classList.toggle('is-stacked', available < minimum && !collapsed);
    composer.classList.toggle('is-tools-wrapped', controlsWidth + gap > contentWidth);
    if (collapsed !== wasCollapsed) interactions.syncHint();

    const width = editor.clientWidth;
    const font = [editorStyle.fontSize, editorStyle.lineHeight, editorStyle.fontFamily].join('/');
    if (width !== lastEditorWidth || font !== lastFont || collapsed !== wasCollapsed) {
      lastEditorWidth = width;
      lastFont = font;
      // app.js owns auto-height and its existing scroll/clearance behavior.
      resizeComposer(collapsed !== wasCollapsed);
    }
  }

  function schedule() {
    if (!pending) pending = requestAnimationFrame(update);
  }

  const sizes = new ResizeObserver(schedule);
  [row, leading, trailing, editor].forEach(element => sizes.observe(element));
  // Hidden controls and accessibility font changes can alter the required
  // inline space even when the browser's viewport has not changed.
  const attributes = new MutationObserver(schedule);
  attributes.observe(row, {subtree: true, attributes: true, attributeFilter: ['hidden', 'class', 'style']});
  for (const element of [document.documentElement, document.body]) {
    attributes.observe(element, {attributes: true, attributeFilter: ['class', 'style']});
  }
  row.addEventListener('focusin', schedule);
  row.addEventListener('focusout', schedule);
  editor.addEventListener('input', schedule);
  editor.addEventListener('compositionstart', () => { composing = true; });
  editor.addEventListener('compositionend', () => { composing = false; schedule(); });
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
  // Some browsers activate a button without moving keyboard focus to it.
  send.addEventListener('pointerdown', schedule);
  window.addEventListener('pointerup', schedule);
  window.addEventListener('pointercancel', schedule);
  // A font transition may finish after the attribute observer measures its
  // starting size, without changing this fixed-height editor's observed box.
  editor.addEventListener('transitionend', schedule);
  editor.addEventListener('transitioncancel', schedule);
  window.addEventListener('resize', schedule);
  document.fonts.ready.then(schedule);
  document.fonts.addEventListener('loadingdone', schedule);
  update();
})();
