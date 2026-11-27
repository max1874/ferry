// The popup belongs to the original article: keyboard, pointer and touch all
// expose the very same buttons that receive edit/favorite/recall updates.
function messageContext(timeline, canOpen) {
  let popup = null, anchorOffset, hold, heldPointer;
  const surface = target => target.closest('.message-actions, .message-editor, .recall-choice') ? null : target.closest('article.message');
  function stopHold() {
    if (hold) clearTimeout(hold.timer);
    hold = null;
  }
  function close(restoreFocus = false) {
    stopHold();
    if (!popup) return;
    const article = popup.closest('article');
    popup.hidden = true;
    article.classList.remove('context-target');
    popup = null;
    if (restoreFocus) article.focus({preventScroll: true});
  }
  function place() {
    const rect = popup.closest('article').getBoundingClientRect();
    if (rect.bottom < 0 || rect.top > window.innerHeight) return close();
    const x = rect.left + anchorOffset.x, y = rect.top + anchorOffset.y;
    const clamp = (v, max) => Math.max(4, Math.min(v, max - 4));
    popup.style.left = `${clamp(x, document.documentElement.clientWidth - popup.offsetWidth)}px`;
    popup.style.top = `${clamp(y, window.innerHeight - popup.offsetHeight)}px`;
  }
  function controls() {
    return [...popup.querySelectorAll('button:enabled')].filter(el => el.getClientRects().length);
  }
  function open(article, x, y) {
    if (!article.isConnected || !canOpen()) return false;
    close();
    popup = article.querySelector('.message-actions');
    const rect = article.getBoundingClientRect(), body = article.querySelector('.message-body').getBoundingClientRect();
    anchorOffset = {x: (x ?? body.left) - rect.left, y: (y ?? body.bottom) - rect.top};
    popup.hidden = false;
    article.classList.add('context-target');
    // A smooth follow-to-bottom can still be running when the user acts on
    // an earlier message. Stop following; keep the chosen target on screen.
    window.scrollTo({top: window.scrollY, behavior: 'instant'});
    place();
    if (popup) controls()[0]?.focus({preventScroll: true});
    return true;
  }
  timeline.addEventListener('contextmenu', event => {
    if (popup?.contains(event.target)) { event.preventDefault(); return; }
    const article = surface(event.target);
    if (!article) return;
    event.preventDefault();
    // Some touch browsers deliver contextmenu before our timer, others after.
    const touch = event.pointerType === 'touch' || event.sourceCapabilities?.firesTouchEvents;
    if (touch && !hold && heldPointer == null) return; // Already panned or cancelled.
    if (hold) heldPointer = hold.id;
    if (!popup || popup.parentElement !== article) open(article, event.clientX, event.clientY);
  });
  document.addEventListener('pointerdown', event => {
    stopHold();
    heldPointer = null;
    if (popup && !popup.contains(event.target)) close();
    if (event.pointerType !== 'touch' || !event.isPrimary || !timeline.contains(event.target) || !canOpen()) return;
    const article = surface(event.target);
    if (!article) return;
    const {pointerId: id, clientX: x, clientY: y} = event;
    const timer = setTimeout(() => {
      if (open(article, x, y)) heldPointer = id;
    }, 550);
    hold = {timer, id, x, y, article};
  });
  document.addEventListener('pointermove', event => {
    if (hold?.id === event.pointerId && Math.hypot(event.clientX - hold.x, event.clientY - hold.y) > 8) stopHold();
  });
  for (const type of ['pointerup', 'pointercancel']) document.addEventListener(type, stopHold);
  // A completed hold can synthesize mousedown (moving focus back to the
  // article) before click. Cancel only its release, never touchstart/move.
  timeline.addEventListener('touchend', event => {
    if (heldPointer != null && event.cancelable) event.preventDefault();
  }, {passive: false});
  window.addEventListener('blur', () => close());
  window.addEventListener('resize', () => close());
  window.addEventListener('scroll', () => {
    stopHold();
    if (popup) place();
  }, true);
  document.addEventListener('click', event => {
    // Consume only the compatibility click from the completed hold, never
    // the next tap or a keyboard activation. Do not prevent native panning.
    if (heldPointer != null && event.detail && (event.pointerId === heldPointer || event.sourceCapabilities?.firesTouchEvents)) {
      heldPointer = null;
      event.preventDefault(); event.stopPropagation(); return;
    }
    // Close before the button runs so Edit can move focus into its form.
    if (popup?.contains(event.target) && event.target.closest('.message-action')) close(true);
  }, true);
  document.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.isComposing) return;
    const article = timeline.contains(event.target) && surface(event.target);
    if (article && (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10') ||
        (event.target === article && (event.key === 'Enter' || event.key === ' ')))) {
      event.preventDefault(); open(article); return;
    }
    if (popup && event.key === 'Escape') {
      event.preventDefault(); close(true);
    } else if (popup && ['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
      const items = controls(), i = items.indexOf(document.activeElement);
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1 : i + (event.key === 'ArrowDown' ? 1 : -1);
      event.preventDefault(); items[(next + items.length) % items.length]?.focus();
    }
  });
  // Native Tab navigation remains available. Leaving the group by keyboard
  // dismisses it without stealing focus.
  document.addEventListener('focusin', event => {
    if (popup && !popup.contains(event.target)) close();
  });
  return {close, removed(article) {
    if (article && (popup?.parentElement === article || hold?.article === article)) close();
  }};
}
