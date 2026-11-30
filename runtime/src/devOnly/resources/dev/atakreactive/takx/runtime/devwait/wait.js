// takx-reactive dev builds only (#77, docs/decisions/77-dev-server-reconnect.md): the waiting page's retry loop.
// The page's CSP only allows its own origin, so it asks the runtime (`status`, same origin), which probes the dev
// server and says how long to wait before the next try (1 s, 2 s, 4 s, then 5 s). It never stops: an error retries
// after the cap, and after navigating it keeps going in case the navigation didn't happen.
(function () {
  'use strict';
  var CAP_MS = 5000;
  var id = new URLSearchParams(location.search).get('p') || '';
  var status = document.getElementById('status');
  var stats = (window.__takxDevWait = { checks: 0, state: 'starting', navigations: 0 });

  function show(text) {
    if (status) status.textContent = text;
  }

  function later(ms) {
    setTimeout(check, ms > 0 ? ms : CAP_MS);
  }

  function check() {
    stats.checks++;
    fetch('status?p=' + encodeURIComponent(id), { cache: 'no-store' })
      .then(function (r) {
        if (!r.ok) throw new Error('status ' + r.status);
        return r.json();
      })
      .then(function (s) {
        stats.state = s.state;
        if (s.state === 'up' && typeof s.url === 'string') {
          stats.navigations++;
          show('The dev server answered; loading it…');
          location.replace(s.url);
        } else if (s.state === 'paused') {
          show('The panel is hidden; checking again when it is shown.');
        } else {
          show('Not answering yet; next try in ' + Math.max(1, Math.round(s.retryMs / 1000)) + ' s.');
        }
        later(s.retryMs);
      })
      .catch(function () {
        stats.state = 'error';
        show('Could not ask the runtime; next try in ' + CAP_MS / 1000 + ' s.');
        later(CAP_MS);
      });
  }

  check();
})();
