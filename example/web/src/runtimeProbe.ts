// Minimal probe of the runtime's page contract (#6) until #9 adds the bridge core and the SDK:
// - window._takx is injected after every page load, then a `takxready` event is dispatched;
// - Java -> JS events arrive through window.__atakBridge.emit(event, data).
// The example plugin's headless checks read what this reports back.

interface ExampleBridge {
  pageReady(json: string): void;
  eventReceived(event: string, data: string): void;
}

declare global {
  interface Window {
    _takx?: ExampleBridge;
    _takxPanel?: { isVisible(): boolean };
    __atakBridge?: { emit(event: string, data: unknown): void };
  }
}

function storageWorks(): boolean {
  try {
    localStorage.setItem('takx-reactive-probe', 'ok');
    return localStorage.getItem('takx-reactive-probe') === 'ok';
  } catch {
    return false;
  }
}

let memo: string | null = null;

window.__atakBridge = {
  emit(event, data) {
    console.log(`[probe] event ${event}`);
    // memo-set {value} / memo-get: a value held only in page memory, so a reload would lose it (#8 lifecycle checks).
    if (event === 'memo-set' || event === 'memo-get') {
      if (event === 'memo-set') memo = (data as { value: string }).value;
      window._takx?.eventReceived('memo', JSON.stringify(memo));
      return;
    }
    // storage-set {key, value} / storage-get {key}: the headless checks' localStorage probe.
    if (event === 'storage-set' || event === 'storage-get') {
      const { key, value } = data as { key: string; value?: string };
      if (event === 'storage-set' && value !== undefined) localStorage.setItem(key, value);
      window._takx?.eventReceived('storage', JSON.stringify({ key, value: localStorage.getItem(key) }));
      return;
    }
    window._takx?.eventReceived(event, JSON.stringify(data));
  },
};

// JavaFX can report the page loaded (and the runtime inject the bridge and dispatch `takxready`) before a
// large module bundle has run, so check for an existing bridge at startup as well as listening for the event.
function onReady(how: string) {
  const info = {
    href: location.href,
    secureContext: window.isSecureContext === true,
    randomUUID: typeof crypto?.randomUUID === 'function',
    localStorage: storageWorks(),
    // The panel's state when this code runs (#8): events only report changes after this point.
    visible: window._takxPanel ? window._takxPanel.isVisible() : null,
  };
  console.log(`[probe] bridge ready (${how}) at ${info.href}`);
  window._takx?.pageReady(JSON.stringify(info));
}

window.addEventListener('takxready', () => onReady('takxready'));
if (window._takx) onReady('already injected');

export {};
