// The panel's page (#227): reports takxready through the custom bridge window.probe.
window.__ran = '';
window.addEventListener('takxready', function () {
  window.probe.ready(JSON.stringify({ probe: typeof window.probe, panel: typeof window._takxPanel }));
});
