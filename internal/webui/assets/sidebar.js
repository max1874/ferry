// Resizing is presentation only: keep the same navigation, timeline and draft.
function createSidebar(sidebar, storage) {
  const shell = document.getElementById('app-shell'), toggle = document.getElementById('sidebar-toggle');
  const shade = document.getElementById('sidebar-shade'), footer = createServerFooter(sidebar, storage);
  const chooser = document.getElementById('timeline-chooser'), switcher = document.getElementById('timeline-switcher');
  const menu = document.getElementById('timeline-menu'), current = document.getElementById('timeline-current');
  const select = document.getElementById('timeline-select'), manage = document.getElementById('timeline-manage');
  const narrow = matchMedia('(max-width: 640px)'), key = 'ferry.sidebar.collapsed';
  let collapsed = false, drawer = false;
  try { collapsed = localStorage.getItem(key) === 'true'; } catch { /* Keep an in-memory preference. */ }
  function render() {
    const compact = narrow.matches ? !drawer : collapsed;
    const focused = document.activeElement;
    shell.classList.toggle('compact-sidebar', compact);
    // Move only the quick switcher. Never close the manager or move its active
    // text input (or an overlaid removal review) just because the rail resized.
    if (compact && !menu.contains(chooser)) {
      current.before(chooser);
      if (chooser.contains(focused)) (menu.open ? select : switcher).focus({preventScroll:true});
      else if (focused.id === 'profile-button') toggle.focus({preventScroll:true});
    } else if (!compact && menu.contains(chooser)) {
      switcher.before(chooser);
      if (menu.open && chooser.contains(focused)) {
        const add = document.getElementById('timeline-new');
        (add.disabled ? document.getElementById('timeline-menu-close') : add).focus({preventScroll:true});
      } else if (focused === switcher) (manage.disabled ? toggle : manage).focus({preventScroll:true});
    }
    shade.hidden = !drawer;
    const action = compact ? 'Expand sidebar' : 'Collapse sidebar';
    toggle.setAttribute('aria-expanded', String(!compact));
    toggle.setAttribute('aria-label', action); toggle.title = action;
    footer.layout(compact);
  }
  function reset() { drawer = false; render(); }
  function closeDrawer() { reset(); toggle.focus({preventScroll:true}); }
  toggle.onclick = () => {
    if (narrow.matches) drawer = !drawer;
    else {
      collapsed = !collapsed;
      try { localStorage.setItem(key, String(collapsed)); } catch { /* Still works for this tab. */ }
    }
    render();
  };
  narrow.addEventListener('change', reset);
  window.addEventListener('storage', e => {
    if (e.key === key || e.key === null) { collapsed = e.newValue === 'true'; if (!narrow.matches) render(); }
  });
  shade.onclick = closeDrawer;
  sidebar.addEventListener('click', e => {
    if (drawer && e.target.closest('#profile-button, nav button')) reset();
  });
  // This is a disclosure, not a focus-trapping dialog. Tabbing back to content
  // closes the overlay; a timeline confirmation keeps its own focus and Escape.
  document.addEventListener('focusin', e => {
    if (drawer && e.target !== shade && !sidebar.contains(e.target) && !e.target.closest('dialog[open]')) reset();
  });
  document.addEventListener('keydown', e => {
    if (e.key !== 'Escape' || e.defaultPrevented || document.querySelector('dialog[open]')) return;
    // The first Escape belongs to an open timeline list, not the drawer behind it.
    if (CSS.supports('selector(select:open)') && sidebar.querySelector('select:open')) return;
    if (!footer.dismiss()) { if (!drawer) return; closeDrawer(); }
    e.preventDefault();
  });
  render();
  return {reset, sync: footer.poll, appearance: footer.appearance};
}
