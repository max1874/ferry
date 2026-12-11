// Runs synchronously in the head, before styles or the application. Resolve the
// same local preference used by Settings while the document is still empty.
const FerryTheme = (() => {
  const dark = matchMedia('(prefers-color-scheme: dark)');
  function apply(value) {
    const theme = value === 'dark' || value === 'light' ? value : dark.matches ? 'dark' : 'light';
    document.documentElement.dataset.theme = theme;
    document.querySelector('meta[name="color-scheme"]').content = theme;
    document.querySelector('meta[name="theme-color"]').content = theme === 'dark' ? '#20242b' : '#f4f5f7';
  }
  let preference = 'system';
  try {
    const stored = JSON.parse(localStorage.getItem('ferry.web.v1.theme'));
    if (stored === 'dark' || stored === 'light') preference = stored;
  } catch { /* Settings reports unreadable preferences; boot follows the system. */ }
  apply(preference);
  return {apply};
})();
