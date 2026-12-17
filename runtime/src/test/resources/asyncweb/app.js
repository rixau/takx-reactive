// #189's test page: on a `takx:cmd` event (the runtime's channel) it calls window[bridge][method](...args) and reports
// what came back through the core test bridge: `returned` at once (was it a promise?), then `resolved` or `rejected`
// with what the page got. Nothing here knows Java: the page sees only its own JS values.
function report(name, data) {
  window._takx.eventReceived(name, JSON.stringify(data));
}
function describe(v) {
  return { type: typeof v, value: v === undefined ? '(undefined)' : v };
}
window.addEventListener('takx:cmd', (e) => {
  const c = e.detail;
  if (c.op === 'churn') {
    // Garbage, so the page's GC runs while calls are pending: a pending call's state must survive it.
    let keep = 0;
    for (let i = 0; i < 300000; i++) keep += [i, { i }, String(i)].length;
    report('churned', { id: c.id, keep });
    return;
  }
  if (c.op === 'bench') {
    // #190's benchmark: c.times synchronous calls of window[bridge][method](), timed in the page.
    const b = window[c.bridge];
    const t0 = performance.now();
    for (let i = 0; i < c.times; i++) b[c.method]();
    report('bench', { id: c.id, ms: performance.now() - t0, n: c.times });
    return;
  }
  if (c.op === 'go') {
    location.href = c.url;
    return;
  }
  if (c.op === 'reload') {
    location.reload();
    return;
  }
  const b = window[c.bridge];
  const n = c.times || 1;
  for (let i = 0; i < n; i++) {
    const id = n === 1 ? c.id : c.id + '#' + i;
    let out;
    try {
      out = b[c.method].apply(b, c.args || []);
    } catch (err) {
      report('threw', { id, message: String(err && err.message) });
      continue;
    }
    const isPromise = out instanceof Promise;
    report('returned', { id, isPromise, sync: isPromise ? null : describe(out) });
    if (!isPromise) continue;
    out.then(
      (v) => report('resolved', Object.assign({ id }, describe(v))),
      (err) => report('rejected', {
        id,
        isError: err instanceof Error,
        message: err && err.message,
        // Only what the runtime built: a plain JS Error with its message, no Java object anywhere on it.
        keys: Object.getOwnPropertyNames(err).sort(),
        proto: Object.getPrototypeOf(err) === Error.prototype,
      }),
    );
  }
});
// A plain event, to check the order of results and events.
window.addEventListener('takx:mark', (e) => report('mark', { id: String(e.detail) }));
function onReady() {
  window._takx.ready(JSON.stringify({ href: location.href }));
}
window.addEventListener('takxready', onReady);
if (window._takx) onReady();
