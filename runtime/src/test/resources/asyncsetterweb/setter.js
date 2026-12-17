// #189 review: the page owns a setter on its bridge's name and calls the bridge from it, synchronously, while
// the runtime is still injecting (before takxready). The promise must still settle.
(function () {
  var held;
  function report(name, data) {
    window._takx.eventReceived(name, JSON.stringify(data));
  }
  Object.defineProperty(window, 'api', {
    configurable: true,
    get: function () { return held; },
    set: function (v) {
      held = v;
      var p = v.number();
      report('returned', { id: 'during', isPromise: p instanceof Promise });
      p.then(
        function (x) { report('resolved', { id: 'during', type: typeof x, value: x }); },
        function (e) { report('rejected', { id: 'during', message: String(e && e.message) }); }
      );
    },
  });
  window.addEventListener('takxready', function () { window._takx.ready(JSON.stringify({ href: location.href })); });
})();
