// A menu button (WAI-ARIA APG pattern). Its items stay ordinary buttons whose
// features own their hidden/disabled state and click handlers; this only
// discloses them, moves focus and hides the trigger when no item is available.
// `returnTo` names the control that takes focus back when it is not the trigger.
function createMenuButton(button, menu, returnTo = () => button) {
  const control = button.parentElement;
  let pointerClosed = false;
  const item = '[role="menuitem"], [role="menuitemradio"]';
  const items = () => Array.from(menu.querySelectorAll(item));
  const usable = () => items().filter(item => !item.hidden && !item.disabled);
  const isOpen = () => !menu.hidden;
  function focusItem(last = false) {
    const list = usable();
    (last ? list.at(-1) : list[0] || menu).focus({preventScroll: true});
  }
  function open(last = false) {
    menu.hidden = false; button.setAttribute('aria-expanded', 'true');
    focusItem(last);
  }
  function close(returnFocus) {
    if (!isOpen()) return;
    const focused = control.contains(document.activeElement);
    menu.hidden = true; button.setAttribute('aria-expanded', 'false');
    if (returnFocus && focused && !button.hidden) returnTo().focus({preventScroll: true});
  }
  button.addEventListener('click', () => { if (isOpen()) close(true); else open(); });
  button.addEventListener('keydown', event => {
    if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
    event.preventDefault(); open(event.key === 'ArrowUp');
  });
  control.addEventListener('keydown', event => {
    if (!isOpen() || event.defaultPrevented || event.isComposing) return;
    if (event.key === 'Escape') { event.preventDefault(); close(true); return; }
    // Continue Tab from the trigger, as if the closed menu were not there.
    if (event.key === 'Tab') { close(true); return; }
    const list = usable(), at = list.indexOf(document.activeElement);
    const next = {ArrowDown: at + 1, ArrowUp: (at < 0 ? list.length : at) - 1, Home: 0, End: list.length - 1}[event.key];
    if (next === undefined || !list.length) return;
    event.preventDefault();
    list[(next + list.length) % list.length].focus({preventScroll: true});
  });
  // The item's own handler runs first and may move focus (selection bar, dialog).
  menu.addEventListener('click', event => { if (event.target.closest(item)) close(true); });
  control.addEventListener('focusout', event => {
    if (isOpen() && event.relatedTarget && !control.contains(event.relatedTarget)) close(false);
  });
  // An outside press closes the menu. Whatever it pressed may take focus;
  // only if nothing did, focus returns to the trigger. A mouse moves focus on
  // mousedown and a tap on its compatibility mousedown after pointerup, so
  // decide on the click (or on a cancelled touch, which has no click).
  document.addEventListener('pointerdown', event => {
    pointerClosed = false;
    if (!isOpen() || control.contains(event.target)) return;
    pointerClosed = control.contains(document.activeElement);
    close(false);
  }, true);
  function settle() {
    if (!pointerClosed) return;
    pointerClosed = false;
    const active = document.activeElement;
    if ((!active || active === document.body || menu.contains(active)) && !button.hidden) returnTo().focus({preventScroll: true});
  }
  document.addEventListener('click', settle, true);
  document.addEventListener('pointercancel', settle, true);
  return {
    button,
    // Call after an item's state changes. A hidden toolbar or trigger closes
    // the menu; a focused item that vanished hands focus to the next usable one.
    sync() {
      button.hidden = !items().some(item => !item.hidden);
      if (!isOpen()) return;
      if (button.hidden || button.closest('[hidden]')) { close(false); return; }
      const active = document.activeElement;
      if (!active || active === document.body || menu.contains(active) && (active.hidden || active.disabled)) focusItem();
      else if (!control.contains(active)) close(false); // Focus moved on without a focusout target.
    },
    open, close,
  };
}
