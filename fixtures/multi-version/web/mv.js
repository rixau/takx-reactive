// The multi-version fixture's page (#312), the same for plugin A and plugin B: no SDK, no build. It reads which copy it
// is from window._mv, subscribes to its plugin's inbox topic through the core bridge (window._takx), and keeps what
// arrives in window.__mv.inbox for the e2e, which drives everything else through the panel test hook.
(function () {
  var state = { ready: 0, info: null, inbox: [], subscribed: null, loadedAt: Date.now() };
  window.__mv = state;

  function render() {
    document.getElementById('info').textContent = state.info ? JSON.stringify(state.info, null, 1) : 'waiting for the bridges';
    document.getElementById('inbox').textContent = state.inbox.length + ' inbox event(s)';
    if (!state.info) return;
    document.getElementById('title').textContent = 'multi-version ' + state.info.variant + ' (' + state.info.runtime + ')';
    // A colour of its own per copy: the e2e finds each page's 40 CSS px swatch on the display and measures it in
    // device pixels (40 at 1x, 80 at 2x).
    document.getElementById('swatch').style.background = state.info.variant === 'A' ? '#c92571' : '#1f8fc9';
  }

  // Host events come on the runtime's takx:<name> channel (#185), the envelope as the event's detail.
  window.addEventListener('takx:__takxHostEvent', function (e) {
    state.inbox.push(e.detail);
    render();
  });

  // The bridges arrive after the load event (takxready), and again after a reload; the runtime forgets a page's host
  // event subscriptions before each injection, so subscribe on every one.
  function onBridges() {
    if (!window._mv || !window._takx) return;
    state.info = JSON.parse(window._mv.info());
    var topic = state.info.plugin + '/inbox/mv';
    state.subscribed = window._takx.subscribeHostEvent(topic);
    state.ready++;
    console.log('mv-page ' + state.info.plugin + ' ready: runtime ' + state.info.runtime + ', inbox ' + topic);
    render();
  }
  window.addEventListener('takxready', onBridges);
  onBridges();
  render();
})();
