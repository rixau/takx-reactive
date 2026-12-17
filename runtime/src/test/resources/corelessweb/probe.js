// A page for a panel without a core bridge (#188): it never touches window._takx. It reports through its custom
// bridge window.probe when it has one, and keeps everything it saw in window.__seen too, for a panel with no bridge.
window.__seen = { ready: 0, readyJson: null, events: [] };
function report(name, data) {
  window.__seen.events.push(name + ' ' + data);
  if (window.probe) window.probe.eventReceived(name, data);
}
function onReady() {
  window.__seen.ready++;
  const json = JSON.stringify({
    takx: typeof window._takx,
    takxOwn: Object.prototype.hasOwnProperty.call(window, '_takx'),
    panel: typeof window._takxPanel,
    visible: window._takxPanel ? window._takxPanel.isVisible() : null,
    probe: window.probe ? Object.getOwnPropertyNames(window.probe).sort().join(',') : null,
  });
  window.__seen.readyJson = json;
  if (window.probe) window.probe.ready(json);
}
window.addEventListener('takxready', onReady);
// Events on the runtime's channel (#185); nothing of the SDK and no window.__atakBridge.
window.addEventListener('takx:ping', (e) => report('ping', JSON.stringify(e.detail)));
// A hash route change keeps the page, so it keeps its bridges and the event channel.
window.addEventListener('takx:route', (e) => {
  location.hash = e.detail;
  report('route', location.hash);
});
window.addEventListener('takx:reload', () => location.reload());
