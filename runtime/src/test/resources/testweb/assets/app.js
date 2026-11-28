// Loaded as an ES module: proves module scripts load from the loopback origin (they don't from jar: URLs).
console.log('test page module ran');
// The user agent as the page's own script first sees it, before any bridge is injected (the SDK's host marker).
const userAgentAtStart = navigator.userAgent;
window.__atakBridge = {
  emit(event, data) {
    console.log('event ' + event);
    // storage-set {key, value} / storage-get {key}: reply with the stored value.
    if (event === 'storage-set') localStorage.setItem(data.key, data.value);
    // memo-set {value} / memo-get: a value kept only in page memory, to show the page wasn't reloaded.
    if (event === 'memo-set') window.__memo = data.value;
    if (event === 'memo-set' || event === 'memo-get') {
      window._takx.eventReceived('memo', JSON.stringify(window.__memo === undefined ? null : window.__memo));
      return;
    }
    if (event === 'reload') {
      location.reload();
      return;
    }
    // call-bridge {name}: call this page's custom bridge window[name].who() (#10) and log the answer.
    if (event === 'call-bridge') {
      const b = window[data.name];
      const who = b && typeof b.who === 'function' ? String(b.who()) : 'missing';
      console.log('bridge ' + data.name + ' says ' + who);
      window._takx.eventReceived('bridge', who);
      return;
    }
    if (event === 'storage-set' || event === 'storage-get') {
      window._takx.eventReceived('storage', JSON.stringify({ key: data.key, value: localStorage.getItem(data.key) }));
      return;
    }
    window._takx.eventReceived(event, JSON.stringify(data));
    // What the page would read now from window._takxPanel: must match the event just received.
    if (event === 'dropDownVisible') window._takx.eventReceived('visible-read', String(window._takxPanel.isVisible()));
  },
};
function onReady() {
  let storage = false;
  try {
    localStorage.setItem('takx-reactive-test', 'ok');
    storage = localStorage.getItem('takx-reactive-test') === 'ok';
  } catch (e) {
    storage = false;
  }
  console.log('takxready received');
  window._takx.ready(JSON.stringify({
    href: location.href,
    secureContext: window.isSecureContext === true,
    randomUUID: typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function',
    localStorage: storage,
    userAgentAtStart,
    visible: window._takxPanel ? window._takxPanel.isVisible() : null,
    // A custom bridge named "shared" (#10), if the panel has one: must already be there at takxready.
    // trapweb only (#10): whether window._takx was already set when the runtime tried the page's trapped name.
    trapSawTakx: window.trapSawTakx === undefined ? null : window.trapSawTakx,
    sharedAtReady: window.shared && typeof window.shared.who === 'function' ? String(window.shared.who()) : null,
  }));
}
// JavaFX can report the load (and the runtime inject and dispatch takxready) before this module has run.
window.addEventListener('takxready', onReady);
if (window._takx) onReady();
