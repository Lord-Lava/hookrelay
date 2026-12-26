// Applies the stored theme choice before first paint (plan 5.6, MW-D18). An external, synchronous
// script, so the CSP stays script-src 'self' without an inline hash. Without JavaScript, or with no
// stored choice, the document keeps no data-theme and tokens.css renders the dark-first default.
(function () {
  try {
    var theme = window.localStorage.getItem('hr-theme');
    if (theme === 'dark' || theme === 'light' || theme === 'system') {
      document.documentElement.setAttribute('data-theme', theme);
    }
  } catch (error) {
    // Storage can be unavailable (privacy modes); the default theme applies.
  }
})();
