// Tries to leave the page or reach another origin in every way the navigation lock and CSP must stop, one attempt
// per 'attempt' event from Java, and reports what the page saw back through window._takx.eventReceived.
console.log('hardening page at ' + location.href);

function report(how, result) {
  window._takx.eventReceived('attempt', JSON.stringify({ how, result: String(result) }));
}

const attempts = {
  location: (url) => { location.href = url; },
  assign: (url) => { location.assign(url); },
  replace: (url) => { location.replace(url); },
  link: (url) => { const a = document.createElement('a'); a.href = url; document.body.appendChild(a); a.click(); },
  blank: (url) => {
    const a = document.createElement('a'); a.href = url; a.target = '_blank'; document.body.appendChild(a); a.click();
  },
  open: (url) => { report('open', window.open(url) === null ? 'null' : 'window'); },
  form: (url) => {
    const f = document.createElement('form'); f.method = 'post'; f.action = url;
    const i = document.createElement('input'); i.name = 'q'; i.value = 'secret'; f.appendChild(i);
    document.body.appendChild(f); f.submit();
  },
  iframe: (url) => { const f = document.createElement('iframe'); f.src = url; document.body.appendChild(f); },
  top: (url) => { window.top.location = url; },
  fetch: (url) => { fetch(url).then((r) => report('fetch', 'status ' + r.status), (e) => report('fetch', 'rejected')); },
  xhr: (url) => {
    const x = new XMLHttpRequest();
    x.onload = () => report('xhr', 'status ' + x.status);
    x.onerror = () => report('xhr', 'error');
    try { x.open('GET', url); x.send(); } catch (e) { report('xhr', 'threw'); }
  },
  script: (url) => {
    const s = document.createElement('script'); s.src = url;
    s.onload = () => report('script', 'loaded'); s.onerror = () => report('script', 'error');
    document.head.appendChild(s);
  },
  img: (url) => {
    const i = new Image(); i.onload = () => report('img', 'loaded'); i.onerror = () => report('img', 'error'); i.src = url;
  },
  style: (url) => {
    const l = document.createElement('link'); l.rel = 'stylesheet'; l.href = url;
    l.onload = () => report('style', 'loaded'); l.onerror = () => report('style', 'error');
    document.head.appendChild(l);
  },
  inline: () => { report('inline', window.inlineRan === true ? 'ran' : 'blocked'); },
  eval: () => { try { report('eval', eval('1 + 1')); } catch (e) { report('eval', 'blocked'); } },
  // Same origin, but without the session token: the server must refuse it.
  tokenless: () => {
    fetch(location.origin + '/index.html').then((r) => report('tokenless', 'status ' + r.status), () => report('tokenless', 'rejected'));
  },
  // Same origin, with the token (a relative URL): must work.
  own: () => { fetch('./index.html').then((r) => report('own', 'status ' + r.status), () => report('own', 'rejected')); },
};

window.__atakBridge = {
  emit(event, data) {
    if (event === 'attempt') {
      attempts[data.how](data.url);
      return;
    }
    window._takx.eventReceived(event, JSON.stringify(data));
  },
};

// The bridge may already be there when this module runs (JavaFX reports the load before module scripts finish).
let readySent = false;
function ready() {
  if (readySent || !window._takx) return;
  readySent = true;
  window._takx.ready(JSON.stringify({ href: location.href }));
}
window.addEventListener('takxready', ready);
ready();
