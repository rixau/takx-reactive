// A classic script that runs before the module bundle and counts the runtime's `takxready` events from the start of
// the page. The runtime can inject window._takx and dispatch takxready before a large bundle has run, so a listener
// added by the bundle can miss the first one. src/connection.ts reads window.__takxreadyCount.
window.__takxreadyCount = 0;
window.addEventListener('takxready', function () {
  window.__takxreadyCount += 1;
});
