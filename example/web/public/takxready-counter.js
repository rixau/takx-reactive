// A classic script that runs before the page's module bundle: counts the runtime's `takxready` events from the very
// start of the page. JavaFX can report the page loaded, and the runtime inject window._takx and dispatch takxready,
// before a large module bundle has run, so a listener added by the bundle can miss the first one. The Home page and
// the headless check `takxready-received` read window.__exampleTakxreadyCount. (A file, not an inline script: the
// runtime's CSP allows only script-src 'self'.)
window.__exampleTakxreadyCount = 0;
window.addEventListener('takxready', function () {
  window.__exampleTakxreadyCount += 1;
});
