// #189 review round 2: a same-origin page the previous page navigated to, which stops its own load, so the runtime
// never injects it. It records any async result the runtime would run in it: there must be none.
window.__got = [];
window.addEventListener('takx:__takxAsyncResult', function (e) {
  window.__got.push(JSON.stringify(e.detail));
});
window.stop();
