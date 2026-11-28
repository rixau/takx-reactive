// Loaded as an ES module: proves module scripts load from the loopback origin (they don't from jar: URLs).
console.log('test page module ran');
window.__atakBridge = {
  emit(event, data) {
    console.log('event ' + event);
    // storage-set {key, value} / storage-get {key}: reply with the stored value.
    if (event === 'storage-set') localStorage.setItem(data.key, data.value);
    if (event === 'storage-set' || event === 'storage-get') {
      window._takx.eventReceived('storage', JSON.stringify({ key: data.key, value: localStorage.getItem(data.key) }));
      return;
    }
    window._takx.eventReceived(event, JSON.stringify(data));
  },
};
window.addEventListener('takxready', () => {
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
  }));
});
