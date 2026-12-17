// The page's first script (#185): a classic script in <head>, so it runs synchronously while the page parses,
// before the runtime injects anything. No SDK and no window.__atakBridge unless an event asks for one. (Inline
// scripts are refused by the asset server's CSP, script-src 'self'.)
// The synchronous host check: the user agent already carries TakxReactive/<version> here.
window.uaAtFirstScript = navigator.userAgent;
window.takxAtFirstScript = typeof window._takx;
window.inTakxAtFirstScript = navigator.userAgent.indexOf('TakxReactive/') >= 0;
function report(kind, e) {
  window._takx.eventReceived(kind, JSON.stringify(e.detail === undefined ? null : e.detail));
}
// Subscribed before the injection: the channel needs no page code and no takxready.
window.addEventListener('takx:early', function (e) { report('early', e); });
window.addEventListener('takx:twice', function (e) { report('channel-twice', e); });
// The runtime's delivering flag (#185): set to the event's name only while it calls a page's own __atakBridge.emit.
window.addEventListener('takx:flag-check', function () {
  window._takx.eventReceived('channel-flag', String(window.__takxDelivering));
});
// own-bridge {shim}: the page defines window.__atakBridge itself (0.1 pages, #146's workaround); shim marks it
// as one that re-dispatches on the channel (the SDK's), which the runtime then skips.
window.addEventListener('takx:own-bridge', function (e) {
  window.__atakBridge = {
    emit: function (name, data) {
      if (name === 'flag-check') window._takx.eventReceived('own-flag', String(window.__takxDelivering));
      window._takx.eventReceived('own-' + name, JSON.stringify(data));
    },
  };
  if (e.detail && e.detail.shim) window.__atakBridge._takxShim = true;
  window._takx.eventReceived('own-bridge-set', String(!!(e.detail && e.detail.shim)));
});
// wrap-shim (#221): a shim like the SDK's (sdk/src/events.ts: marked, re-dispatches on the channel, ignores a call for
// the event the runtime is delivering), wrapped by an unmarked 0.1 adapter that forwards every event to it and also
// emits map-b through it when map-a arrives.
window.addEventListener('takx:wrap-shim', function () {
  var shim = {
    _takxShim: true,
    emit: function (name, data) {
      if (window.__takxDelivering === name) return;
      window.dispatchEvent(new CustomEvent('takx:' + name, { detail: data }));
    },
  };
  window.__atakBridge = {
    emit: function (name, data) {
      shim.emit(name, data);
      if (name === 'map-a') shim.emit('map-b', data);
    },
  };
  window._takx.eventReceived('wrap-shim-set', 'true');
});
window.addEventListener('takx:map-a', function (e) { report('channel-map-a', e); });
window.addEventListener('takx:map-b', function (e) { report('channel-map-b', e); });
window.addEventListener('takx:fwd', function (e) { report('channel-fwd', e); });
window.addEventListener('takx:no-bridge', function () {
  delete window.__atakBridge;
  window._takx.eventReceived('no-bridge-set', 'true');
});
// A listener that throws doesn't stop the others.
window.addEventListener('takx:throws', function () { throw new Error('listener threw'); });
window.addEventListener('takx:throws', function (e) { report('after-throw', e); });
window.addEventListener('takxready', function () {
  // A script that starts only after takxready (a late bundle): it subscribes now and still gets events.
  setTimeout(function () {
    window.addEventListener('takx:late', function (e) { report('late', e); });
    window._takx.ready(JSON.stringify({
      uaAtFirstScript: window.uaAtFirstScript,
      takxAtFirstScript: window.takxAtFirstScript,
      inTakxAtFirstScript: window.inTakxAtFirstScript,
      atakBridge: typeof window.__atakBridge,
    }));
  }, 0);
});
