// Phase 1 page checks (#11): what the Home page shows, and a timed JS -> Java call. Run by HeadlessChecks.java
// through the run-checks channel (runner.ts); the Java side adds the docking, loopback, handshake and event checks.
import { getVersionInfo, isNative } from '@takx-reactive/sdk';
import { exampleBridge } from '../exampleBridge';
import { expect, registerCheck, waitFor, type CheckContext } from './runner';

/** Whether window._takx was already there when this module ran. */
const probeStartedNative = isNative();

const VERSION_KEYS = ['sdk', 'bridge', 'bridgeTakx', 'runtime', 'takx'] as const;

function shown(selector: string): HTMLElement | null {
  return document.querySelector<HTMLElement>(selector);
}

/** An element's text as laid out, one line per block, joined with " | ". */
function text(el: HTMLElement): string {
  return (el.innerText || el.textContent || '').split('\n').filter(Boolean).join(' | ');
}

// The runtime dispatches takxready after every injection. Counted from the page's start by a classic script
// (public/takxready-counter.js), because the bundle itself can start after the first one.
registerCheck('phase1', 'takxready-received', async () => {
  const n = await waitFor('a takxready event', () => {
    const c = window.__exampleTakxreadyCount;
    expect(c !== undefined, 'takxready-counter.js did not run');
    return c! >= 1 ? c : null;
  });
  return `${n} takxready event(s) since the page started; the bundle started ${
    probeStartedNative ? 'after the bridge was injected' : 'before the bridge was injected'
  }`;
});

// The runtime's host marker (PR #33): the SDK only refuses its mock inside TAKX if it can tell it's there.
registerCheck('phase1', 'user-agent-token', () => {
  const ua = navigator.userAgent;
  const runtime = getVersionInfo().runtime;
  expect(/\bTakxReactive\//.test(ua), `no TakxReactive/ token in the user agent: ${ua}`);
  expect(ua.includes(`TakxReactive/${runtime}`), `token doesn't name runtime ${runtime}: ${ua}`);
  return ua;
});

registerCheck('phase1', 'js-to-java-call', () => {
  const bridge = exampleBridge();
  expect(bridge !== undefined, 'window._takx is not there');
  // performance.now() only has ~1 ms resolution in this WebKit, so time many calls (at least 100 ms) and divide.
  let v = '';
  let calls = 0;
  const t0 = performance.now();
  let elapsed = 0;
  while (calls < 1000 || elapsed < 100) {
    for (let i = 0; i < 100; i++) v = bridge!.getBridgeVersion();
    calls += 100;
    elapsed = performance.now() - t0;
  }
  expect(typeof v === 'string' && v.length > 0, `getBridgeVersion() returned ${String(v)}`);
  return (
    `${calls} synchronous window._takx.getBridgeVersion() calls -> "${v}" in ${elapsed.toFixed(0)} ms: ` +
    `${((elapsed * 1000) / calls).toFixed(1)} us per JS -> Java call`
  );
});

registerCheck('phase1', 'home-connected', async () => {
  const el = await waitFor('Home to show Connected', () => {
    const s = shown('#home-status');
    return s?.dataset.connected === 'true' ? s : null;
  });
  return `Home shows "${el.textContent}" (${shown('#home-status')?.nextElementSibling?.textContent ?? ''})`;
});

// Compares each row Home shows with the value Java sent for that field (run-checks `expect`), not with the SDK's
// own getVersionInfo(): a row bound to the wrong field shows up as soon as the two values differ. In phase1 they
// mostly don't (SDK = bridge = runtime), which is why the home-mismatch set (bridge 0.1.999) runs it too.
async function homeVersions({ expect: expected }: CheckContext): Promise<string> {
  for (const k of VERSION_KEYS) expect(typeof expected[k] === 'string', `Java sent no expected ${k}`);
  let rows: Record<string, string | null> = {};
  try {
    await waitFor('every row to show the value Java expects', () => {
      rows = {};
      for (const k of VERSION_KEYS) rows[k] = shown(`[data-version="${k}"]`)?.textContent ?? null;
      return VERSION_KEYS.every((k) => rows[k] === expected[k]);
    });
  } catch {
    const wrong = VERSION_KEYS.filter((k) => rows[k] !== expected[k]).map((k) => `${k} shows "${rows[k]}", expected "${expected[k]}"`);
    throw new Error(`Home shows the wrong versions: ${wrong.join('; ')}`);
  }
  return `every row matches what Java expects: ${JSON.stringify(rows)}`;
}
registerCheck('phase1', 'home-versions', homeVersions);
registerCheck('home-mismatch', 'home-versions', homeVersions);

// Fails, with the error text the page shows, when the versions don't match: the deliberate wrong-bridge run.
registerCheck('phase1', 'home-versions-compatible', async () => {
  await waitFor('Home to render', () => shown('#home-status'));
  const info = getVersionInfo();
  const err = shown('#home-version-error');
  expect(err === null, `Home shows the version error: "${err ? text(err) : ''}"`);
  expect(info.mismatch === null, `getVersionInfo().mismatch is set but Home shows no error: ${info.mismatch}`);
  return `no version error shown; SDK ${info.sdk} = bridge ${info.bridge}, runtime ${info.runtime}`;
});

// A panel whose bridge doesn't match the SDK (HeadlessChecks: version-mismatch-shown) must show the error.
registerCheck('home-mismatch', 'home-shows-version-error', async () => {
  const err = await waitFor('Home to show the version error', () => shown('#home-version-error'));
  const info = getVersionInfo();
  expect(info.mismatch !== null, 'getVersionInfo().mismatch is null');
  expect(text(err).includes(info.mismatch!), `shown "${text(err)}", expected ${info.mismatch}`);
  return `Home shows: ${text(err)}`;
});

// The runner's own deadlines (HeadlessChecks: page-runner-deadlines): a check that never settles must fail alone,
// with the checks before and after it still reported.
registerCheck('runner-selftest', 'before-hang', () => 'ran');
registerCheck('runner-selftest', 'hangs', () => new Promise<string>(() => {}), 1000);
registerCheck('runner-selftest', 'after-hang', () => 'ran');
