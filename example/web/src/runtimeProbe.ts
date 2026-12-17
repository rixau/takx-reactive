// Probe of the runtime's page contract and the SDK core (#6, #9), for the headless checks (the Home page is what
// people see; checks/ holds the page-side checks):
// - window._takx is injected after every page load, then a `takxready` event is dispatched;
// - the SDK's on() subscribes through window._takx (replayed on takxready if the bridge wasn't there yet), and
//   Java -> JS events arrive on the runtime's channel, takx:<name> CustomEvents on window (#185).
// The example plugin's headless checks read what this reports back through its own bridge methods.
import { closeDropdown, getVersionInfo, isNative, on } from '@takx-reactive/sdk';
import { exampleBridge as bridge } from './exampleBridge';

function storageWorks(): boolean {
  try {
    localStorage.setItem('takx-reactive-probe', 'ok');
    return localStorage.getItem('takx-reactive-probe') === 'ok';
  } catch {
    return false;
  }
}

// Subscribed when the module runs. In a small bundle that is before the bridge exists, so the subscriptions
// reach Java only through the SDK's takxready replay.
const subscribedBeforeBridge = !isNative();

on<unknown>('echo', (data) => {
  console.log('[probe] event echo');
  bridge()?.eventReceived('echo', JSON.stringify(data));
});

// storage-set {key, value} / storage-get {key}: the headless checks' localStorage probe.
function storage(event: string, data: { key: string; value?: string }) {
  console.log(`[probe] event ${event}`);
  if (event === 'storage-set' && data.value !== undefined) localStorage.setItem(data.key, data.value);
  bridge()?.eventReceived('storage', JSON.stringify({ key: data.key, value: localStorage.getItem(data.key) }));
}
on<{ key: string; value?: string }>('storage-set', (d) => storage('storage-set', d));
on<{ key: string; value?: string }>('storage-get', (d) => storage('storage-get', d));

let memo: string | null = null;

// memo-set {value} / memo-get: a value held only in page memory, so a reload would lose it (#8 lifecycle checks).
function memoEvent(event: string, data: { value?: string }) {
  console.log(`[probe] event ${event}`);
  if (event === 'memo-set') memo = data.value ?? null;
  bridge()?.eventReceived('memo', JSON.stringify(memo));
}
on<{ value?: string }>('memo-set', (d) => memoEvent('memo-set', d));
on<{ value?: string }>('memo-get', (d) => memoEvent('memo-get', d));

// Events the #8 lifecycle checks look for, reported back as received: dropDownVisible (pause/resume) and
// while-paused (queued while the panel is paused, delivered once on show after dropDownVisible true, #186).
for (const event of ['dropDownVisible', 'while-paused']) {
  on<unknown>(event, (data) => {
    console.log(`[probe] event ${event}`);
    bridge()?.eventReceived(event, JSON.stringify(data));
  });
}

// close-dropdown {times}: the #52 lifecycle checks ask the page to call the SDK's closeDropdown() `times` times in one
// task (a double click), then report that it did.
on<{ times?: number }>('close-dropdown', ({ times }) => {
  const n = times ?? 1;
  for (let i = 0; i < n; i++) closeDropdown();
  bridge()?.eventReceived('close-dropdown', String(n));
});

// Hardening probe (#7): the headless checks ask the page to try to leave its origin one way at a time; the runtime
// must block each one. Attempts the page can observe report back as an 'attempt' event.
function reportAttempt(how: string, result: string) {
  bridge()?.eventReceived('attempt', JSON.stringify({ how, result }));
}

// The CSP refuses some attempts (a form post, fetch, script) before the navigation lock is asked; report those too.
document.addEventListener('securitypolicyviolation', (e) => {
  reportAttempt('csp', `${e.violatedDirective} ${e.blockedURI}`);
});

const attempts: Record<string, (url: string) => void> = {
  location: (url) => { location.href = url; },
  link: (url) => {
    const a = document.createElement('a');
    a.href = url;
    document.body.appendChild(a);
    a.click();
  },
  blank: (url) => {
    const a = document.createElement('a');
    a.href = url;
    a.target = '_blank';
    document.body.appendChild(a);
    a.click();
  },
  open: (url) => reportAttempt('open', window.open(url) === null ? 'null' : 'window'),
  form: (url) => {
    const f = document.createElement('form');
    f.method = 'post';
    f.action = url;
    document.body.appendChild(f);
    f.submit();
  },
  fetch: (url) => {
    fetch(url).then((r) => reportAttempt('fetch', `status ${r.status}`), () => reportAttempt('fetch', 'rejected'));
  },
  xhr: (url) => {
    const x = new XMLHttpRequest();
    x.onload = () => reportAttempt('xhr', `status ${x.status}`);
    x.onerror = () => reportAttempt('xhr', 'error');
    try {
      x.open('GET', url);
      x.send();
    } catch {
      reportAttempt('xhr', 'threw');
    }
  },
  script: (url) => {
    const s = document.createElement('script');
    s.src = url;
    s.onload = () => reportAttempt('script', 'loaded');
    s.onerror = () => reportAttempt('script', 'error');
    document.head.appendChild(s);
  },
  // Single-page routing: same document, new location. The bridge and events must survive it.
  hash: () => {
    location.hash = '#/route';
    reportAttempt('hash', location.href);
  },
  // Same origin without the session token: the asset server must answer 403.
  tokenless: () => {
    fetch(`${location.origin}/index.html`).then(
      (r) => reportAttempt('tokenless', `status ${r.status}`),
      () => reportAttempt('tokenless', 'rejected'),
    );
  },
};

// call-bridge {name}: call this page's custom bridge window[name].who() (#10) and report what it said. The
// headless checks give several panels a bridge with the same name; each page must reach its own.
on<{ name: string }>('call-bridge', ({ name }) => {
  const custom = (window as unknown as Record<string, { who?: () => string } | undefined>)[name];
  const who = typeof custom?.who === 'function' ? String(custom.who()) : 'missing';
  console.log(`[probe] bridge ${name} says ${who}`);
  bridge()?.eventReceived('bridge', who);
});

// attempt {how, url}: the #7 hardening checks.
on<{ how: string; url: string }>('attempt', ({ how, url }) => attempts[how]?.(url));

// JavaFX can report the page loaded (and the runtime inject the bridge and dispatch `takxready`) before a
// large module bundle has run, so check for an existing bridge at startup as well as listening for the event.
function onReady(how: 'takxready' | 'already injected') {
  const info = {
    how,
    takxreadyCount: window.__exampleTakxreadyCount ?? null,
    href: location.href,
    secureContext: window.isSecureContext === true,
    randomUUID: typeof crypto?.randomUUID === 'function',
    localStorage: storageWorks(),
    // The panel's state when this code runs (#8): events only report changes after this point.
    visible: window._takxPanel ? window._takxPanel.isVisible() : null,
    subscribedBeforeBridge,
    versions: getVersionInfo(),
  };
  console.log(`[probe] bridge ready (${how}) at ${info.href}: ${JSON.stringify(info.versions)}`);
  bridge()?.pageReady(JSON.stringify(info));
}

window.addEventListener('takxready', () => onReady('takxready'));
if (isNative()) onReady('already injected');

export {};
