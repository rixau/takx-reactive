// The Test page's checks (#32), ported from atak-reactive's example/web/src/pages/IntegrationTest.tsx and
// preferenceTypes.ts for every 0.1.0 feature (#32). Check set `test-page`: the Test
// page runs it from a button, HeadlessChecks.java through run-checks (in `test-page` and `all`).
//
// How the port fixes atak-reactive's two problems:
// - #80 (phases keyed on a ref never ran): there are no phases in effects. The checks are one ordered async
//   sequence (runner.ts); hooks live in a probe component (hookProbe.tsx) whose inputs are state, and checks wait on
//   what it committed. A failed or skipped check never stops the next; a check that needs an earlier one's result
//   (requires) skips, naming it and its reason.
// - #13 (fixed waits; writes are "accepted", not "applied", BHV-TX-04): no sleeps.
//   Every effect is awaited with waitFor on the condition, with a deadline.
//
// Phase 2 rule (#25, rule 5): a check first establishes its bridge methods
// with isSupported (need) and skips with `bridge has no <method> (Phase 3)`; a plain call that throws
// BridgeMethodMissingError / BridgeNotReadyError skips the same way (check). Nothing is listed per phase: when a
// Phase 3 ticket adds a method to the bridge, the checks that need it run with no edit here.
//
// In a browser the SDK answers from its mock, which keeps no map, group, camera or event state: calls run and are
// checked, and checks that observe an effect skip with `the mock bridge doesn't model ...` (mockCant).
import {
  BridgeMethodMissingError,
  BridgeNotReadyError,
  BridgeUnavailableError,
  SDK_VERSION,
  addCircle,
  addEllipse,
  addMarker,
  addRectangle,
  addShape,
  createMapGroup,
  distanceTo,
  formatCoordinate,
  fromMGRS,
  fromUTM,
  getCoordinateFormat,
  getItemMeta,
  getManagedShapeUids,
  getManagedUids,
  getMapCenter,
  getMapGroups,
  getMapItem,
  getPluginMarkers,
  getPluginShapes,
  getPreference,
  getSelfLocation,
  getTheme,
  getVersionInfo,
  isNative,
  isSupported,
  off,
  on,
  panTo,
  publishHostEvent,
  removeMapGroup,
  removeMarker,
  removePreference,
  removeShape,
  sendCot,
  setGroupVisible,
  setItemMeta,
  setItemMetaBool,
  setItemMetaDouble,
  setMarkerIcon,
  setPreference,
  subscribeHostEvent,
  THEME_TOKENS,
  toMGRS,
  toUTM,
  updateMarker,
  updateShape,
  type GeoPoint,
  type HostEvent,
  type MapGroupData,
  type MapItemData,
} from '@takx-reactive/sdk';
import { checksBridge } from '../exampleBridge';
import { mountProbe, mountVisibilityProbe, probeNow, setProbeInput, unmountProbe, type ProbeSnapshot } from './hookProbe';
import { expect, registerCheck, skip, waitFor, type CheckContext } from './runner';

export const TEST_PAGE_SET = 'test-page';

/** The example's plugin id (ExamplePlugin.OWNER): its own host-event namespace. */
const NAMESPACE = 'takx-reactive-example';
const WAIT_MS = 8_000;
const DEADLINE_MS = 10_000;

type Method = Parameters<typeof isSupported>[0];

// --- helpers

/** Skips unless every method can be called: `bridge has no <method> (Phase 3)`, or not injected yet. */
function need(...methods: Method[]): void {
  for (const m of methods) {
    if (isSupported(m)) continue;
    // Outside any host isSupported is always true (the mock has every method), so false means TAKX.
    skip(isNative() ? `bridge has no ${m} (Phase 3)` : `bridge not ready: window._takx is not injected yet (${m})`);
  }
}

/** Skips on the SDK's mock (a browser): it answers calls but keeps no state, so the effect can't be observed. */
function mockCant(what: string): void {
  if (!isNative()) skip(`the mock bridge doesn't model ${what} (browser, outside TAKX); this runs in TAKX`);
}

/** Skips unless check `id` passed earlier in this run, naming why it didn't. */
function requires(ctx: CheckContext, ...ids: string[]): void {
  for (const id of ids) {
    const r = ctx.prior?.find((p) => p.id === id);
    if (!r) skip(`needs ${id}, which did not run`);
    if (r.status !== 'pass') skip(`needs ${id}, which ${r.status === 'skip' ? 'skipped' : 'failed'}: ${r.detail}`);
  }
}

/**
 * Java's ground truth for `key`, sent with run-checks (HeadlessChecks.testPageTruth), so a check compares the SDK
 * against TAKX's real state, never against whatever a stub or a hook's fallback returns. Outside TAKX there is no
 * Java: skip. Inside TAKX a missing value fails: a bridge method without Java ground truth can't pass.
 */
function truth(ctx: CheckContext, key: string): string {
  if (!isNative()) skip(`no Java ground truth for ${key} outside TAKX (the mock's values are fixed)`);
  // Run from the page's button inside TAKX: no Java. Only HeadlessChecks sends headless=true with its truth.
  if (ctx.expect.headless !== 'true') skip(`no Java ground truth for ${key} outside a headless session`);
  const v = ctx.expect[key];
  if (v === undefined) throw new Error(`Java sent no expected ${key} (HeadlessChecks.testPageTruth); this check needs it to pass`);
  return v;
}

/** Registers a Test page check. A bridge error from a plain call skips with its reason; other errors fail. */
function check(id: string, fn: (ctx: CheckContext) => string | Promise<string>, deadlineMs = DEADLINE_MS): void {
  registerCheck(
    TEST_PAGE_SET,
    id,
    async (ctx) => {
      try {
        return await fn(ctx);
      } catch (e) {
        if (e instanceof BridgeMethodMissingError) skip(`bridge has no ${e.method} (Phase 3)`);
        if (e instanceof BridgeNotReadyError) skip(e.message);
        throw e;
      }
    },
    deadlineMs,
  );
}

function hooks(): ProbeSnapshot {
  const p = probeNow();
  expect(p !== null, 'the hook probe is not mounted (hooks-mounted)');
  return p!;
}

const near = (a: number, b: number, eps: number) => Math.abs(a - b) <= eps;
const fmt = (p: GeoPoint | null) => (p ? `${p.lat.toFixed(5)}, ${p.lng.toFixed(5)}` : 'null');
const inItems = (uid: string) => hooks().items.find((i) => i.uid === uid) ?? null;
const nonce = () => `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;

function findGroup(groups: MapGroupData[], name: string): MapGroupData | null {
  for (const g of groups) {
    if (g.name === name) return g;
    const c = findGroup(g.childGroups ?? [], name);
    if (c) return c;
  }
  return null;
}

/**
 * Waits until every key's latest preferenceChanged event after `trigger` carries `want[key]`, or the deadline, and
 * returns each key's latest value. Events are asynchronous: an earlier write's event can still be on its way when
 * the next check starts (the checks don't yield to the JavaFX queue between them), so the first event for a key
 * isn't necessarily this write's (#50).
 */
function collect(keys: string[], trigger: () => void, want: Record<string, string | null>,
  ms = 5000): Promise<Map<string, string | null>> {
  return new Promise((resolve, reject) => {
    const seen = new Map<string, string | null>();
    const handler = (e: { key: string; value: string | null }) => {
      if (keys.includes(e.key)) seen.set(e.key, e.value);
      if (keys.every((k) => seen.has(k) && seen.get(k) === want[k])) finish();
    };
    const timer = setTimeout(finish, ms);
    function finish() {
      clearTimeout(timer);
      off('preferenceChanged', handler);
      resolve(seen);
    }
    on('preferenceChanged', handler);
    try {
      trigger();
    } catch (e) {
      clearTimeout(timer);
      off('preferenceChanged', handler);
      reject(e);
    }
  });
}

// What this run created, so cleanup removes whatever a failed check left behind and then checks it is gone.
// `gone` holds items a check removed (the call returned true); cleanup only verifies those.
const created = { markers: new Set<string>(), shapes: new Set<string>(), groups: new Set<string>() };
const gone = new Set<string>();
const goneGroups = new Set<string>();

function removed(uid: string): void {
  created.markers.delete(uid);
  created.shapes.delete(uid);
  gone.add(uid);
}
const vals: Record<string, string> = {};

const P = 38.8977;
const L = -77.0365;

// --- setup

check('bridge-connected', () => {
  for (const k of Object.keys(vals)) delete vals[k];
  created.markers.clear();
  created.shapes.clear();
  created.groups.clear();
  gone.clear();
  goneGroups.clear();
  if (!isNative()) skip('outside TAKX: the SDK answers from its mock bridge');
  return `window._takx injected, bridge ${getVersionInfo().bridge}`;
});

check('sdk-version', () => {
  const v = getVersionInfo();
  expect(v.sdk === SDK_VERSION, `getVersionInfo().sdk ${v.sdk} != SDK_VERSION ${SDK_VERSION}`);
  expect(v.mismatch === null, `version mismatch: ${v.mismatch}`);
  if (v.native) expect(v.bridge === v.sdk, `bridge ${v.bridge} != SDK ${v.sdk}`);
  return `SDK ${v.sdk}, bridge ${v.bridge}, runtime ${v.runtime}, TAKX ${v.takx}`;
});

check('hooks-mounted', async () => {
  mountProbe();
  const p = await waitFor('the hook probe to commit', () => probeNow());
  return `useMapItems, useMapItem, useMapGroups, usePluginMarkers, useSelfLocation, useCoordinateFormat, useDropdownVisible, useCotStream, usePreference and useHostEvent mounted (${p.commits} commit(s))`;
});

// --- events and panel

check('events-on-off', () => {
  const got: unknown[] = [];
  const fn = (d: unknown) => got.push(d);
  const n = nonce();
  on('test-page-echo', fn);
  window.__atakBridge!.emit('test-page-echo', { n });
  off('test-page-echo', fn);
  window.__atakBridge!.emit('test-page-echo', { n: 'after-off' });
  expect(got.length === 1 && (got[0] as { n: string }).n === n, `listener got ${JSON.stringify(got)}`);
  return 'on() listener received window.__atakBridge.emit once; nothing after off()';
});

// #185: events come on the runtime's channel (takx:<name> CustomEvents on window); the SDK's window.__atakBridge is
// only a marked shim that re-dispatches there, so the runtime skips it and nothing arrives twice.
check('event-channel-once', () => {
  const shim = window.__atakBridge;
  expect(shim?._takxShim === true, `window.__atakBridge is not the SDK's marked shim: ${JSON.stringify(shim)}`);
  const sdk: unknown[] = [];
  const raw: unknown[] = [];
  const n = nonce();
  const fn = (d: unknown) => sdk.push(d);
  const rawFn = (e: Event) => raw.push((e as CustomEvent).detail);
  on('test-page-channel', fn);
  window.addEventListener('takx:test-page-channel', rawFn);
  try {
    // Exactly what the runtime dispatches for ReactivePanel.emit("test-page-channel", ...).
    window.dispatchEvent(new CustomEvent('takx:test-page-channel', { detail: { n } }));
    shim!.emit('test-page-channel', { n });
  } finally {
    off('test-page-channel', fn);
    window.removeEventListener('takx:test-page-channel', rawFn);
  }
  expect(sdk.length === 2 && raw.length === 2, `on() got ${sdk.length}, a raw takx: listener got ${raw.length} (want 2 each)`);
  // Page-side only: that a real Java emit arrives exactly once is the Java check emit-round-trip.
  return 'a takx:<name> CustomEvent reached on() and a raw window listener once each; the marked shim re-dispatched once';
});

// The hook's fallback is `true`, so `true` proves nothing: a fresh mount must start from a _takxPanel reporting
// false, then follow dropDownVisible events both ways. Then the long-lived probe must agree with the real panel.
check('use-dropdown-visible', async () => {
  const w = window as unknown as { _takxPanel?: { isVisible(): boolean } };
  const real = w._takxPanel;
  const now = real ? Boolean(real.isVisible()) : null;
  if (real) {
    expect(now === true, 'the docked panel reports isVisible() false while running checks');
    await waitFor('the probe\'s useDropdownVisible() to equal _takxPanel.isVisible() (true)', () => hooks().visible === true);
  }
  const fake = { isVisible: () => false };
  let seen: boolean[] = [];
  let unmount = () => {};
  try {
    w._takxPanel = fake;
    if (w._takxPanel !== fake) Object.defineProperty(window, '_takxPanel', { value: fake, configurable: true, writable: true });
    expect(w._takxPanel === fake, 'could not stand in for window._takxPanel');
    unmount = mountVisibilityProbe((v) => seen.push(v));
    await waitFor('a fresh useDropdownVisible() to seed false from _takxPanel.isVisible()', () => seen.length > 0);
    expect(seen.every((v) => v === false), `with _takxPanel.isVisible() false the hook returned ${JSON.stringify(seen)}`);
    seen = [];
    window.__atakBridge!.emit('dropDownVisible', true);
    await waitFor('the hook to follow dropDownVisible true', () => seen.includes(true));
    window.__atakBridge!.emit('dropDownVisible', false);
    await waitFor('the hook to follow dropDownVisible false', () => seen[seen.length - 1] === false);
  } finally {
    unmount();
    if (real) w._takxPanel = real;
    else delete w._takxPanel;
    // Every listener (the long-lived probe too) saw the stand-in events: put back the real state, as the runtime would.
    window.__atakBridge!.emit('dropDownVisible', real ? Boolean(real.isVisible()) : true);
  }
  await waitFor('the probe back on the real visibility', () => hooks().visible === (now ?? true));
  return real
    ? 'the probe matched _takxPanel.isVisible() = true; a fresh mount seeded false from _takxPanel, then followed dropDownVisible true/false'
    : 'seeded false from a stand-in _takxPanel, then followed dropDownVisible true and false (browser: no real panel)';
});

check('close-dropdown-available', () => {
  need('closeDropdown');
  return 'bridge has closeDropdown (not called: it would close the panel mid-run; the Java lifecycle checks call it)';
});

// --- theme tokens (#52, TAKX-only): TAKX's look and feel as CSS custom properties on :root

/** `#rrggbb` as the `rgb(r, g, b)` WebKit computes for a colour property. */
function rgbOf(hex: string): string {
  const n = (i: number) => parseInt(hex.slice(i, i + 2), 16);
  return `rgb(${n(1)}, ${n(3)}, ${n(5)})`;
}

check('theme-tokens', (ctx) => {
  // Java reads UIManager itself (TakxTruth), never through the runtime or the bridge.
  const want = JSON.parse(truth(ctx, 'theme')) as { dark: boolean; tokens: Record<string, string> };
  const names = Object.keys(want.tokens);
  expect(names.length > 0, "TAKX's UIManager gave no tokens");
  const css = getComputedStyle(document.documentElement);
  const theme = getTheme();
  // The font size is in CSS px (#155): UIManager's Swing px over the page's CSS px : Swing px ratio, measured here.
  const panel = JSON.parse(truth(ctx, 'panelSwingSize')) as { width: number };
  const ratio = panel.width / window.innerWidth;
  const sameFontSize = (v: string | undefined, swing: string) =>
    v !== undefined && /^\d+(\.\d+)?px$/.test(v) && Math.abs(parseFloat(v) * ratio - parseFloat(swing)) <= Math.max(1, 0.05 * parseFloat(swing));
  for (const name of names) {
    const v = css.getPropertyValue(name).trim();
    const fromTheme = theme.tokens[name as keyof typeof theme.tokens];
    if (name === '--takx-font-size') {
      expect(sameFontSize(v, want.tokens[name]), `${name} is ${JSON.stringify(v)} in the page (x${ratio.toFixed(3)} Swing px per CSS px), UIManager says ${want.tokens[name]} in Swing px`);
      expect(fromTheme === v, `getTheme() has ${name} = ${JSON.stringify(fromTheme)}, the page ${JSON.stringify(v)}`);
      continue;
    }
    expect(v === want.tokens[name], `${name} is ${JSON.stringify(v)} in the page, UIManager says ${JSON.stringify(want.tokens[name])}`);
    expect(fromTheme === want.tokens[name], `getTheme() has ${name} = ${JSON.stringify(fromTheme)}`);
  }
  for (const name of THEME_TOKENS) {
    if (!(name in want.tokens)) expect(theme.tokens[name] === undefined, `${name} is set but UIManager has no value for it`);
  }
  expect(theme.dark === want.dark, `getTheme().dark is ${theme.dark}, TAKX's look and feel is ${want.dark ? 'dark' : 'light'}`);
  return `${names.length}/${THEME_TOKENS.length} tokens equal TAKX's UIManager values (${want.dark ? 'dark' : 'light'}); background ${want.tokens['--takx-color-background']}, accent ${want.tokens['--takx-color-accent']}, font ${want.tokens['--takx-font-family']} ${want.tokens['--takx-font-size']} Swing px = ${css.getPropertyValue('--takx-font-size').trim()} CSS px`;
});

check('theme-used-by-page', (ctx) => {
  const want = JSON.parse(truth(ctx, 'theme')) as { dark: boolean; tokens: Record<string, string> };
  const bg = want.tokens['--takx-color-background'];
  expect(bg !== undefined, "TAKX's UIManager has no Panel.background");
  const body = getComputedStyle(document.body).backgroundColor;
  expect(body === rgbOf(bg), `the page's body is ${body}, TAKX's panel background is ${bg} (${rgbOf(bg)})`);
  return `the example's body background is TAKX's ${bg}`;
});

// --- UI scale (#155, TAKX-only): one CSS px of the page is as many Swing px as TAKX's UI scale

/** Check set with the UI scale check alone, for quick 1x/2x sessions (#155). */
export const UI_SCALE_SET = 'ui-scale';

const uiScale = (ctx: CheckContext): string => {
  // TAKX's scale from Swing itself (TakxTruth), never from the runtime; the panel's size in Swing px from Java.
  const want = JSON.parse(truth(ctx, 'uiScale')) as { scale: number; fontPx: number; basis: string };
  const panel = JSON.parse(truth(ctx, 'panelSwingSize')) as { width: number; height: number };
  expect(want.scale > 0, `TAKX's UI scale is ${want.scale}`);
  expect(panel.width > 0 && window.innerWidth > 0, `the panel is ${panel.width} Swing px wide, the page ${window.innerWidth} CSS px`);
  const ratio = panel.width / window.innerWidth;
  const probe = document.createElement('div');
  probe.style.cssText = 'position:absolute;visibility:hidden;width:100px;height:1px';
  document.body.appendChild(probe);
  const probeCss = probe.getBoundingClientRect().width;
  probe.remove();
  const dpr = window.devicePixelRatio;
  const res = [1, 1.25, 1.5, 2, 2.5, 3, 4].filter((r) => matchMedia(`(min-resolution: ${r}dppx)`).matches).pop() ?? 0;
  const seen =
    `CSS px : Swing px = 1 : ${ratio.toFixed(3)} (panel ${panel.width}x${panel.height} Swing px, page ` +
    `${window.innerWidth}x${window.innerHeight} CSS px); TAKX's scale ${want.scale.toFixed(3)} (${want.basis}, ` +
    `defaultFont ${want.fontPx} Swing px); devicePixelRatio ${dpr}, min-resolution ${res}dppx; a 100px box is ` +
    `${probeCss} CSS px; body font ${getComputedStyle(document.body).fontSize}` +
    (ctx.expect.uiScaleDiag ? `; Java: ${ctx.expect.uiScaleDiag}` : '');
  expect(Math.abs(ratio - want.scale) <= 0.05 * want.scale, `the page is not at TAKX's scale: ${seen}`);
  return seen;
};
check('ui-scale', uiScale);
registerCheck(UI_SCALE_SET, 'ui-scale', uiScale);

// --- coordinates and distance (pure TypeScript, #28)

const LRM = '‎';
const MGRS = `18S${LRM} UJ${LRM} 23394${LRM} 07395`;
const UTM = `18S${LRM} 323394${LRM} 4307395`;

check('to-mgrs', () => {
  const m = toMGRS(P, L);
  expect(m === MGRS, `toMGRS(${P}, ${L}) = ${JSON.stringify(m)}, want ${JSON.stringify(MGRS)}`);
  expect(toMGRS(89, 0) === '', 'toMGRS in the polar region is not empty');
  return m;
});

check('to-utm', () => {
  const u = toUTM(P, L);
  expect(u === UTM, `toUTM(${P}, ${L}) = ${JSON.stringify(u)}, want ${JSON.stringify(UTM)}`);
  return u;
});

check('from-mgrs-roundtrip', () => {
  const p = fromMGRS(toMGRS(P, L));
  expect(p !== null && near(p.lat, P, 2e-5) && near(p.lng, L, 2e-5), `fromMGRS(toMGRS(p)) = ${fmt(p)}`);
  expect(fromMGRS('not mgrs') === null, 'fromMGRS accepted "not mgrs"');
  return fmt(p);
});

check('from-utm-roundtrip', () => {
  const p = fromUTM(toUTM(P, L));
  expect(p !== null && near(p.lat, P, 2e-5) && near(p.lng, L, 2e-5), `fromUTM(toUTM(p)) = ${fmt(p)}`);
  return fmt(p);
});

check('format-coordinate', () => {
  const f = formatCoordinate(P, L);
  expect(f.length > 0, 'formatCoordinate returned an empty string');
  if (!isSupported('getCoordinateFormat')) {
    const dd = `N${LRM} 38.89770°${LRM} ${LRM} W${LRM} 77.03650°`;
    expect(f === dd, `${JSON.stringify(f)}, want the dd default ${JSON.stringify(dd)} (bridge has no getCoordinateFormat)`);
  }
  return f;
});

check('distance-to', () => {
  const d = distanceTo({ lat: 38, lng: -77 }, { lat: 39, lng: -77 });
  expect(d !== null && near(d.distance, 111_006, 2) && (d.bearing < 1e-6 || d.bearing > 360 - 1e-6), `got ${JSON.stringify(d)}`);
  expect(distanceTo({ lat: 91, lng: 0 }, { lat: 0, lng: 0 }) === null, 'distanceTo accepted lat 91');
  return `${Math.round(d!.distance)} m, bearing ${d!.bearing.toFixed(1)}°`;
});

/** TAKX's coordinate format as Java set it, which must not be the SDK's fallback 'dd' (else a stub passes). */
function formatTruth(ctx: CheckContext): string {
  const want = truth(ctx, 'coordinateFormat');
  expect(want !== 'dd', "Java's coordinateFormat is dd, the SDK's fallback: set TAKX to another format for this check");
  return want;
}

check('get-coordinate-format', (ctx) => {
  need('getCoordinateFormat');
  const want = formatTruth(ctx);
  const f = getCoordinateFormat();
  expect(f === want, `getCoordinateFormat() = ${f}, TAKX is set to ${want}`);
  return f;
});

check('use-coordinate-format', async (ctx) => {
  need('getCoordinateFormat');
  const want = formatTruth(ctx);
  await waitFor(`useCoordinateFormat() to be ${want}`, () => hooks().coordFormat === want);
  return want;
});

// --- host event bus (#30)

check('host-event-topic-rules', () => {
  const throws = (what: string, fn: () => unknown) => {
    try {
      fn();
    } catch (e) {
      expect(e instanceof TypeError, `${what} threw ${String(e)}, not a TypeError`);
      return;
    }
    throw new Error(`${what} did not throw`);
  };
  throws("publishHostEvent('takx/x')", () => publishHostEvent('takx/x', 1));
  throws("publishHostEvent('no-slash')", () => publishHostEvent('no-slash', 1));
  throws("subscribeHostEvent('Bad Topic/x')", () => subscribeHostEvent('Bad Topic/x', () => {}));
  return 'the takx/ namespace and malformed topics are refused before the bridge';
});

check('host-event-round-trip', async () => {
  need('publishHostEvent', 'subscribeHostEvent', 'unsubscribeHostEvent');
  const topic = `${NAMESPACE}/test-page/echo`;
  const n = nonce();
  let got: HostEvent | null = null;
  const stop = subscribeHostEvent(topic, (e) => {
    if ((e.payload as { n?: string })?.n === n) got = e;
  });
  try {
    publishHostEvent(topic, { n, nested: { from: 'forged' } });
    const e = await waitFor('the published event back', () => got, WAIT_MS);
    expect(e.self, `event.self is ${e.self}`);
    if (isNative()) expect(e.from === NAMESPACE, `event.from is ${e.from}, want ${NAMESPACE}`);
    return `published and received ${topic}: from ${e.from}, panel ${e.panel}, self ${e.self}`;
  } finally {
    stop();
  }
});

check('use-host-event', async () => {
  need('publishHostEvent', 'subscribeHostEvent');
  const topic = hooks().input.hostTopic;
  const n = nonce();
  publishHostEvent(topic, { n });
  const e = await waitFor('useHostEvent to show the event', () =>
    (hooks().hostEvent?.payload as { n?: string } | undefined)?.n === n ? hooks().hostEvent : null, WAIT_MS);
  return `useHostEvent('${topic}') = ${JSON.stringify(e.payload)} from ${e.from}`;
});

check('host-event-from-java', async () => {
  need('publishHostEvent', 'subscribeHostEvent', 'unsubscribeHostEvent');
  mockCant('plugin Java code on the host event bus');
  // ExamplePlugin.HOST_PING/HOST_PONG: the plugin's Java side answers a ping with a pong published from Java.
  const ping = `${NAMESPACE}/java/ping`;
  const pong = `${NAMESPACE}/java/pong`;
  const n = nonce();
  let got: HostEvent | null = null;
  const stop = subscribeHostEvent(pong, (e) => {
    if ((e.payload as { n?: string })?.n === n) got = e;
  });
  try {
    publishHostEvent(ping, { n });
    const e = await waitFor("the plugin's Java answer", () => got, WAIT_MS);
    expect(e.panel === null, `event.panel is ${JSON.stringify(e.panel)}, want null (published by Java)`);
    expect(e.from === NAMESPACE, `event.from is ${e.from}, want ${NAMESPACE}`);
    expect(e.self === false, `event.self is ${e.self}, want false`);
    return `Java answered ${ping} on ${pong}: from ${e.from}, panel null`;
  } finally {
    stop();
  }
});

// --- self location and map centre

/**
 * Java's self fix. A session's ProjectData has none, so TakxTruth.prepare must set a known one first: null (the
 * hook's fallback, and what a do-nothing bridge returns) fails, never skips.
 */
function selfTruth(ctx: CheckContext): GeoPoint {
  const t = JSON.parse(truth(ctx, 'selfLocation')) as GeoPoint | null;
  expect(t !== null, 'TAKX has no self location fix: TakxTruth.prepare must set a known self position before the run');
  return t!;
}

check('get-self-location', (ctx) => {
  need('getSelfLocation');
  const want = selfTruth(ctx);
  const s = getSelfLocation();
  expect(s !== null && near(s.lat, want.lat, 1e-5) && near(s.lng, want.lng, 1e-5), `getSelfLocation() = ${fmt(s)}, TAKX: ${fmt(want)}`);
  return fmt(s);
});

check('use-self-location', async (ctx) => {
  need('getSelfLocation');
  const want = selfTruth(ctx);
  await waitFor(`useSelfLocation to show ${fmt(want)}`, () => {
    const h = hooks().self;
    return h !== null && near(h.lat, want.lat, 1e-5) && near(h.lng, want.lng, 1e-5);
  });
  return fmt(hooks().self);
});

/**
 * Java's mover for TAKX's self position (ExampleChecksBridge.moveSelfLocation, #45): TakxTruth calls TAKX's
 * setFixedLocation, not the bridge under test.
 */
function selfMover(): ((lat: number, lng: number) => boolean) | null {
  const b = checksBridge() as unknown as { moveSelfLocation?: (lat: string, lng: string) => unknown } | undefined;
  return b && typeof b.moveSelfLocation === 'function'
    ? (lat, lng) => String(b.moveSelfLocation!(String(lat), String(lng))) === 'true'
    : null;
}

check('self-location-changed', async (ctx) => {
  need('getSelfLocation');
  const from = selfTruth(ctx);
  const move = selfMover();
  if (!move) skip('example bridge has no moveSelfLocation (#45)');
  // A fix the stub's constants can't match: TAKX moves the self marker, Java must report it as an event.
  const to = { lat: from.lat + 0.0123, lng: from.lng - 0.0123 };
  let got: GeoPoint | null = null;
  const listener = (p: GeoPoint) => {
    if (near(p.lat, to.lat, 1e-6) && near(p.lng, to.lng, 1e-6)) got = p;
  };
  on('selfLocationChanged', listener);
  try {
    expect(move!(to.lat, to.lng), 'exampleChecks.moveSelfLocation refused the move');
    const e = await waitFor(`selfLocationChanged at ${fmt(to)}`, () => got, WAIT_MS);
    return `TAKX moved the self position to ${fmt(to)}; selfLocationChanged reported ${fmt(e)}`;
  } finally {
    off('selfLocationChanged', listener);
    move!(from.lat, from.lng);
  }
});

check('get-map-center', (ctx) => {
  need('getMapCenter');
  const want = JSON.parse(truth(ctx, 'mapCenter')) as GeoPoint;
  const c = getMapCenter();
  expect(c !== null && near(c.lat, want.lat, 1e-4) && near(c.lng, want.lng, 1e-4), `getMapCenter() = ${fmt(c)}, TAKX: ${fmt(want)}`);
  vals.center = JSON.stringify(c);
  return fmt(c);
});

check('pan-to', async (ctx) => {
  need('panTo', 'getMapCenter');
  requires(ctx, 'get-map-center');
  mockCant('camera');
  const from = JSON.parse(vals.center) as GeoPoint;
  const to = { lat: from.lat + 0.01, lng: from.lng + 0.01 };
  panTo(to.lat, to.lng);
  try {
    await waitFor(`the map centre to reach ${fmt(to)}`, () => {
      const c = getMapCenter();
      return c !== null && near(c.lat, to.lat, 1e-4) && near(c.lng, to.lng, 1e-4);
    }, WAIT_MS);
  } finally {
    panTo(from.lat, from.lng);
  }
  return `centre moved ${fmt(from)} -> ${fmt(to)}, panned back`;
});

/** TAKX's own map scale in metres per pixel (ExampleChecksBridge.metresPerPixel: TakxTruth, not the bridge), or null. */
function takxScale(): number | null {
  const b = checksBridge() as unknown as { metresPerPixel?: () => unknown } | undefined;
  if (!b || typeof b.metresPerPixel !== 'function') return null;
  const v = Number(String(b.metresPerPixel()));
  return Number.isFinite(v) && v > 0 ? v : null;
}

/** A web map (Web Mercator, 256 px tiles) zoom level's metres per pixel at `lat`. */
const webScale = (zoom: number, lat: number) => (40_075_016.686 * Math.cos((lat * Math.PI) / 180)) / (256 * 2 ** zoom);

check('pan-to-zoom', async (ctx) => {
  need('panTo', 'getMapCenter');
  requires(ctx, 'pan-to');
  mockCant('camera');
  truth(ctx, 'mapCenter'); // Java's ground truth only exists in a headless TAKX run
  const b = checksBridge() as unknown as { metresPerPixel?: () => unknown } | undefined;
  if (!b || typeof b.metresPerPixel !== 'function') skip('example bridge has no metresPerPixel (#45)');
  const from = JSON.parse(vals.center) as GeoPoint;
  const before = takxScale();
  expect(before !== null, "TAKX's map scale could not be read");
  // A level well away from the current one, so a panTo that ignores zoom can't match by chance.
  const current = Math.log2(webScale(0, from.lat) / before!);
  const zoom = current > 10 ? 6 : 14;
  const want = webScale(zoom, from.lat);
  panTo(from.lat, from.lng, zoom);
  try {
    const got = await waitFor(`TAKX's scale to reach web map zoom ${zoom} (${want.toFixed(2)} m/px)`, () => {
      const s = takxScale();
      return s !== null && Math.abs(s / want - 1) <= 0.05 ? s : null;
    }, WAIT_MS);
    return `panTo(…, ${zoom}): TAKX ${got.toFixed(3)} m/px, web map ${want.toFixed(3)} m/px at ${from.lat.toFixed(4)}°`;
  } finally {
    panTo(from.lat, from.lng, current);
  }
});

// --- markers, map item stream, metadata, icons (#26)

check('add-marker', () => {
  vals.markerTitle = `TEST_MARKER-${nonce()}`;
  vals.markerUpdated = `UPDATED_MARKER-${nonce()}`;
  const uid = addMarker({ lat: P, lng: L, title: vals.markerTitle });
  expect(!!uid, `addMarker returned ${uid}`);
  created.markers.add(uid!);
  vals.marker = uid!;
  return uid!;
});

check('get-managed-uids', (ctx) => {
  requires(ctx, 'add-marker');
  expect(getManagedUids().has(vals.marker), `getManagedUids() lacks ${vals.marker}`);
  return `${getManagedUids().size} managed uid(s), including ${vals.marker}`;
});

check('use-map-items-sees-marker', async (ctx) => {
  requires(ctx, 'add-marker');
  need('startMapItemStream', 'getMapItemsSnapshot');
  mockCant('map state');
  setProbeInput({ trackUid: vals.marker });
  const item = await waitFor('the marker in useMapItems', () => inItems(vals.marker), WAIT_MS);
  return `${item.uid}: ${item.title} (${item.type})`;
});

check('get-map-item', async (ctx) => {
  requires(ctx, 'add-marker');
  need('getMapItem');
  mockCant('map state');
  const item = await waitFor('getMapItem to return the marker', () => getMapItem(vals.marker), WAIT_MS);
  expect(item.title === vals.markerTitle, `title ${item.title}, want ${vals.markerTitle}`);
  expect(near(item.lat ?? NaN, P, 1e-5) && near(item.lng ?? NaN, L, 1e-5), `at ${item.lat}, ${item.lng}`);
  return `${item.title} at ${item.lat}, ${item.lng}`;
});

check('update-marker', (ctx) => {
  requires(ctx, 'add-marker');
  const ok = updateMarker(vals.marker, { title: vals.markerUpdated });
  expect(ok, 'updateMarker returned false');
  return 'updateMarker returned true';
});

check('use-map-item-sees-update', async (ctx) => {
  requires(ctx, 'update-marker');
  need('startMapItemStream', 'getMapItemsSnapshot');
  mockCant('map state');
  setProbeInput({ trackUid: vals.marker });
  const item = await waitFor(`useMapItem to show ${vals.markerUpdated}`, () =>
    hooks().item?.title === vals.markerUpdated ? hooks().item : null, WAIT_MS);
  return `useMapItem(${item.uid}).title = ${item.title}`;
});

check('set-marker-icon', async (ctx) => {
  requires(ctx, 'add-marker');
  need('setMarkerIcon');
  const before = isSupported('getMapItem') && isNative() ? getMapItem(vals.marker)?.iconUri ?? null : null;
  const iconUri = 'asset://icons/reference_point.png';
  expect(setMarkerIcon(vals.marker, { iconUri, iconColor: 0xffff0000 }), 'setMarkerIcon returned false');
  need('getMapItem');
  mockCant('icons');
  const after = await waitFor('the marker icon to change', () => {
    const u = getMapItem(vals.marker)?.iconUri ?? null;
    return u !== null && u !== before ? u : null;
  }, WAIT_MS);
  return `icon ${before} -> ${after}`;
});

check('item-meta', async (ctx) => {
  requires(ctx, 'add-marker');
  const v = `meta-${nonce()}`;
  expect(setItemMeta(vals.marker, 'test-key', v), 'setItemMeta returned false');
  need('getItemMeta');
  mockCant('metadata');
  await waitFor(`getItemMeta to read ${v}`, () => getItemMeta(vals.marker, 'test-key') === v, WAIT_MS);
  return `setItemMeta accepted, getItemMeta reads ${v}`;
});

check('item-meta-typed', async (ctx) => {
  requires(ctx, 'add-marker');
  expect(setItemMetaDouble(vals.marker, 'test-double', 1.5), 'setItemMetaDouble returned false');
  expect(setItemMetaBool(vals.marker, 'test-bool', true), 'setItemMetaBool returned false');
  need('getItemMeta');
  mockCant('metadata');
  await waitFor('getItemMeta to read the double and the bool', () =>
    Number(getItemMeta(vals.marker, 'test-double')) === 1.5 && getItemMeta(vals.marker, 'test-bool') === 'true', WAIT_MS);
  return 'double 1.5 and bool true read back as strings';
});

check('plugin-markers', async (ctx) => {
  requires(ctx, 'add-marker');
  need('getPluginMarkers', 'startMapItemStream', 'getMapItemsSnapshot');
  mockCant('map state');
  await waitFor('getPluginMarkers and usePluginMarkers to list the marker', () =>
    getPluginMarkers().some((i) => i.uid === vals.marker) && hooks().pluginMarkers.some((i) => i.uid === vals.marker), WAIT_MS);
  return `${getPluginMarkers().length} plugin marker(s), including ${vals.marker}`;
});

check('item-selected', async (ctx) => {
  requires(ctx, 'add-marker');
  need('getMapItem');
  mockCant('selection');
  const select = checksBridge()?.selectMapItem?.bind(checksBridge());
  if (!select) skip('example bridge has no selectMapItem (Phase 3)');
  const item = await waitFor('the marker on the map', () => getMapItem(vals.marker), WAIT_MS);
  // Selected through TAKX itself (IMapObjectManager.setSelected), not the bridge; the expectation is our own uid.
  const got = await new Promise<{ uid: string; type: string; title: string; lat?: number; lng?: number } | null>((resolve) => {
    const handler = (e: { uid: string; type: string; title: string; lat?: number; lng?: number }) => {
      if (e.uid !== vals.marker) return;
      finish(e);
    };
    const timer = setTimeout(() => finish(null), WAIT_MS);
    function finish(e: { uid: string; type: string; title: string; lat?: number; lng?: number } | null) {
      clearTimeout(timer);
      off('itemSelected', handler);
      resolve(e);
    }
    on('itemSelected', handler);
    select!(vals.marker);
  });
  select!('');
  expect(got !== null, `no itemSelected for ${vals.marker} within ${WAIT_MS} ms`);
  expect(got!.title === item.title && got!.type === item.type, `itemSelected ${JSON.stringify(got)}, item ${item.title} (${item.type})`);
  expect(near(got!.lat ?? NaN, P, 1e-5) && near(got!.lng ?? NaN, L, 1e-5), `at ${got!.lat}, ${got!.lng}`);
  return `itemSelected ${got!.uid}: ${got!.title} at ${got!.lat}, ${got!.lng}`;
});

check('remove-marker', (ctx) => {
  requires(ctx, 'add-marker');
  expect(removeMarker(vals.marker), 'removeMarker returned false');
  removed(vals.marker);
  return 'removeMarker returned true';
});

check('use-map-items-sees-removal', async (ctx) => {
  // Only meaningful once the stream has shown the marker: "not there" is also what a dead stream shows.
  requires(ctx, 'remove-marker', 'use-map-items-sees-marker');
  await waitFor('the marker to leave useMapItems and getMapItem', () =>
    inItems(vals.marker) === null && (!isSupported('getMapItem') || getMapItem(vals.marker) === null), WAIT_MS);
  return `${vals.marker} gone from the stream`;
});

// --- map groups

const groupNames = (g: MapGroupData[]) => g.map((x) => x.name).join('|');

/** TAKX's root group names as Java read them ('|'-joined); empty is the hooks' fallback, so it can't pass. */
function groupsTruth(ctx: CheckContext): string {
  const want = truth(ctx, 'mapGroups');
  expect(want !== '', "Java's root map groups are empty, the same as the fallback");
  return want;
}

check('get-map-groups', (ctx) => {
  need('getMapGroups');
  const want = groupsTruth(ctx);
  const got = groupNames(getMapGroups());
  expect(got === want, `getMapGroups() roots ${got}, TAKX: ${want}`);
  return got;
});

check('use-map-groups', async (ctx) => {
  need('getMapGroups');
  const want = groupsTruth(ctx);
  await waitFor(`useMapGroups to show ${want}`, () => groupNames(hooks().groups) === want);
  return want;
});

check('map-group-create-remove', async () => {
  need('createMapGroup', 'removeMapGroup', 'setGroupVisible', 'getMapGroups');
  const name = `takx-reactive-test-${nonce()}`;
  expect(createMapGroup(name), 'createMapGroup returned false');
  created.groups.add(name);
  mockCant('map groups');
  await waitFor(`group ${name} in getMapGroups`, () => findGroup(getMapGroups(), name), WAIT_MS);
  expect(setGroupVisible(name, false), 'setGroupVisible returned false');
  expect(removeMapGroup(name), 'removeMapGroup returned false');
  created.groups.delete(name);
  goneGroups.add(name);
  await waitFor(`group ${name} gone`, () => findGroup(getMapGroups(), name) === null, WAIT_MS);
  return `created, hid and removed ${name}`;
});

// --- shapes (#27, #48)

const TRIANGLE = [
  { lat: 38.897, lng: -77.036 },
  { lat: 38.898, lng: -77.035 },
  { lat: 38.897, lng: -77.034 },
];

/** A shape as TAKX itself holds it (ExampleChecksBridge.shapeTruth: TakxTruth, never the bridge under test). */
interface TakxShape {
  kind: string;
  owner: string;
  title: string;
  lineColor: string;
  fillColor: string;
  lineWidth: number;
  radius?: number;
  rings?: number;
  semiMajor?: number;
  semiMinor?: number;
  orientation?: number;
  vertices?: number;
}

/** TAKX's own view of shape `uid`, or null if TAKX has no shape with it. Skips without Java ground truth. */
function takxShape(ctx: CheckContext, uid: string): TakxShape | null {
  if (!isNative()) skip('no Java ground truth for shapes outside TAKX');
  if (ctx.expect.headless !== 'true') skip('no Java ground truth for shapes outside a headless session');
  const b = checksBridge();
  if (!b?.shapeTruth) skip('example bridge has no shapeTruth (#48)');
  const raw = String(b!.shapeTruth!(uid));
  return raw === 'null' ? null : (JSON.parse(raw) as TakxShape);
}

/** Waits until TAKX holds `uid` as this plugin's shape of `kind`, and returns it. */
async function ownedInTakx(ctx: CheckContext, uid: string, kind: string): Promise<TakxShape> {
  const t = await waitFor(`TAKX to hold ${uid}`, () => takxShape(ctx, uid), WAIT_MS);
  expect(t.kind === kind, `TAKX holds a ${t.kind}, want ${kind}`);
  expect(t.owner === NAMESPACE, `TAKX's owner tag is '${t.owner}', want ${NAMESPACE}`);
  return t;
}

check('add-shape', () => {
  vals.shapeUpdated = `UPDATED_SHAPE-${nonce()}`;
  const uid = addShape({ points: TRIANGLE, closed: true, title: `TEST_SHAPE-${nonce()}`, strokeColor: '#FFFF0000', fillColor: '#3300FF00' });
  expect(!!uid, `addShape returned ${uid}`);
  created.shapes.add(uid!);
  vals.shape = uid!;
  expect(getManagedShapeUids().has(uid!), 'getManagedShapeUids() lacks it');
  return uid!;
});

check('use-map-items-sees-shape', async (ctx) => {
  requires(ctx, 'add-shape');
  need('startMapItemStream', 'getMapItemsSnapshot');
  mockCant('map state');
  const s = await waitFor('the shape in useMapItems', () => inItems(vals.shape), WAIT_MS);
  const t = await ownedInTakx(ctx, vals.shape, 'polygon');
  expect(s.points?.length === 3 && t.vertices === 3, `points ${JSON.stringify(s.points)}, TAKX ${t.vertices} vertices`);
  expect(s.closed === true, `closed ${s.closed}`);
  expect(s.strokeColor === '#FFFF0000' && t.lineColor === '#FFFF0000', `stroke ${s.strokeColor}, TAKX ${t.lineColor}`);
  expect(s.fillColor === '#3300FF00' && t.fillColor === '#3300FF00', `fill ${s.fillColor}, TAKX ${t.fillColor}`);
  expect(s.title === t.title, `title ${s.title}, TAKX ${t.title}`);
  return `${s.type}, ${s.points!.length} points, closed ${s.closed}; TAKX: this plugin's ${t.kind}`;
});

check('update-shape', (ctx) => {
  requires(ctx, 'add-shape');
  expect(updateShape(vals.shape, { strokeColor: '#FF00FF00', title: vals.shapeUpdated }), 'updateShape returned false');
  return 'updateShape returned true';
});

check('shape-update-in-stream', async (ctx) => {
  requires(ctx, 'update-shape', 'use-map-items-sees-shape');
  const s = await waitFor(`${vals.shapeUpdated} in useMapItems`, () =>
    inItems(vals.shape)?.title === vals.shapeUpdated ? inItems(vals.shape) : null, WAIT_MS);
  expect(s.strokeColor === '#FF00FF00', `stroke ${s.strokeColor}`);
  const t = takxShape(ctx, vals.shape);
  expect(t?.title === vals.shapeUpdated && t?.lineColor === '#FF00FF00', `TAKX: ${JSON.stringify(t)}`);
  return `title ${s.title}, stroke ${s.strokeColor}; TAKX agrees`;
});

// BHV-GE-12: one invalid key fails the whole call and applies nothing. A read after the call queues behind it.
check('update-shape-all-or-nothing', (ctx) => {
  requires(ctx, 'shape-update-in-stream');
  expect(updateShape(vals.shape, { title: `NOT_APPLIED-${nonce()}`, strokeColor: 'red' }) === false,
    'updateShape with an invalid colour returned true');
  const t = takxShape(ctx, vals.shape);
  expect(t?.title === vals.shapeUpdated, `TAKX title ${t?.title}, want ${vals.shapeUpdated}`);
  return "an invalid strokeColor fails the call; TAKX's title is unchanged";
});

check('plugin-shapes', async (ctx) => {
  requires(ctx, 'add-shape');
  need('getPluginShapes');
  mockCant('shapes');
  await waitFor('getPluginShapes to list the shape', () => getPluginShapes().some((i) => i.uid === vals.shape), WAIT_MS);
  await ownedInTakx(ctx, vals.shape, 'polygon');
  return `${getPluginShapes().length} plugin shape(s)`;
});

check('remove-shape', (ctx) => {
  requires(ctx, 'add-shape');
  expect(removeShape(vals.shape), 'removeShape returned false');
  removed(vals.shape);
  return 'removeShape returned true';
});

check('shape-removed-from-stream', async (ctx) => {
  requires(ctx, 'remove-shape', 'use-map-items-sees-shape');
  await waitFor('the shape to leave useMapItems', () => inItems(vals.shape) === null, WAIT_MS);
  await waitFor('the shape to leave TAKX', () => takxShape(ctx, vals.shape) === null, WAIT_MS);
  return `${vals.shape} gone from the stream and from TAKX`;
});

/** add / in stream / remove / gone, for the circle, ellipse and rectangle; `between` registers checks before the removal. */
function shapeLifecycle(kind: string, add: () => string | null,
  verify: (s: MapItemData, t: TakxShape) => string, between?: () => void): void {
  const key = kind;
  check(`add-${kind}`, () => {
    const uid = add();
    expect(!!uid, `returned ${uid}`);
    created.shapes.add(uid!);
    vals[key] = uid!;
    return uid!;
  });
  check(`${kind}-in-stream`, async (ctx) => {
    requires(ctx, `add-${kind}`);
    need('startMapItemStream', 'getMapItemsSnapshot');
    mockCant('map state');
    const s = await waitFor(`the ${kind} in useMapItems`, () => inItems(vals[key]), WAIT_MS);
    const t = await ownedInTakx(ctx, vals[key], kind);
    expect(s.title === t.title, `title ${s.title}, TAKX ${t.title}`);
    return verify(s, t);
  });
  between?.();
  check(`remove-${kind}`, async (ctx) => {
    requires(ctx, `add-${kind}`);
    expect(removeShape(vals[key]), 'removeShape returned false');
    removed(vals[key]);
    if (ctx.prior?.find((p) => p.id === `${kind}-in-stream`)?.status !== 'pass') return 'removeShape returned true';
    await waitFor(`the ${kind} to leave useMapItems`, () => inItems(vals[key]) === null, WAIT_MS);
    await waitFor(`the ${kind} to leave TAKX`, () => takxShape(ctx, vals[key]) === null, WAIT_MS);
    return 'removed, gone from the stream and from TAKX';
  });
}

shapeLifecycle('circle', () => addCircle({ center: { lat: P, lng: L }, radius: 500, rings: 2, title: 'TEST_CIRCLE' }), (s, t) => {
  expect(near(s.radius ?? NaN, 500, 1) && near(t.radius ?? NaN, 500, 1e-6), `radius ${s.radius}, TAKX ${t.radius}`);
  expect(s.rings === 2 && t.rings === 2, `rings ${s.rings}, TAKX ${t.rings}`);
  expect(near(s.lat ?? NaN, P, 1e-6) && near(s.lng ?? NaN, L, 1e-6), `centre ${s.lat}, ${s.lng}`);
  return `radius ${s.radius} m, ${s.rings} rings; TAKX agrees`;
}, () => {
  // BHV-GE-05: a uid already on the map makes the create fail; nothing is created or adopted.
  check('shape-duplicate-uid', async (ctx) => {
    requires(ctx, 'circle-in-stream');
    const again = addCircle({ uid: vals.circle, center: { lat: P + 0.01, lng: L }, radius: 50, title: 'DUPLICATE' });
    expect(again === null, `a second addCircle with uid ${vals.circle} returned ${again}`);
    const t = takxShape(ctx, vals.circle);
    expect(t?.title === 'TEST_CIRCLE' && near(t?.radius ?? NaN, 500, 1e-6), `TAKX: ${JSON.stringify(t)}`);
    return `addCircle({uid: ${vals.circle}}) returned null; TAKX's circle unchanged`;
  });
});
shapeLifecycle('ellipse', () => addEllipse({ center: { lat: P, lng: L }, width: 400, length: 200, angle: 30, title: 'TEST_ELLIPSE' }), (s, t) => {
  expect(near(s.width ?? NaN, 400, 1) && near(s.length ?? NaN, 200, 1) && near(s.angle ?? NaN, 30, 1e-6),
    `width ${s.width}, length ${s.length}, angle ${s.angle}`);
  // #48: width = 2 x TAKX's semi-major axis, length = 2 x semi-minor, angle = orientation.
  expect(near((t.semiMajor ?? NaN) * 2, 400, 1e-6) && near((t.semiMinor ?? NaN) * 2, 200, 1e-6) && near(t.orientation ?? NaN, 30, 1e-6),
    `TAKX: ${JSON.stringify(t)}`);
  return `width ${s.width}, length ${s.length}, angle ${s.angle}; TAKX agrees`;
});
shapeLifecycle('rectangle', () => addRectangle({
  points: [
    { lat: 38.896, lng: -77.037 },
    { lat: 38.896, lng: -77.035 },
    { lat: 38.895, lng: -77.035 },
    { lat: 38.895, lng: -77.037 },
  ],
  title: 'TEST_RECTANGLE',
}), (s, t) => {
  expect(s.points?.length === 4 && s.closed === true && t.vertices === 4, `points ${JSON.stringify(s.points)}, closed ${s.closed}, TAKX ${t.vertices}`);
  return `${s.type}, ${s.points!.length} corners; TAKX agrees`;
});

// BHV-GE-03/04/09: invalid options return null and create nothing.
check('shape-invalid-refused', () => {
  mockCant('validation');
  const bad: Array<[string, () => string | null]> = [
    ['addCircle radius 0', () => addCircle({ center: { lat: P, lng: L }, radius: 0 })],
    ["addShape strokeColor 'red'", () => addShape({ points: TRIANGLE, strokeColor: 'red' })],
    ['addShape lat NaN', () => addShape({ points: [{ lat: NaN, lng: L }, ...TRIANGLE] })],
    ['addRectangle with 3 corners', () => addRectangle({ points: TRIANGLE as [GeoPoint, GeoPoint, GeoPoint, GeoPoint] })],
    ['addEllipse length 0', () => addEllipse({ center: { lat: P, lng: L }, width: 10, length: 0 })],
  ];
  const wrong: string[] = [];
  for (const [what, call] of bad) {
    const uid = call();
    if (uid !== null) {
      created.shapes.add(uid);
      wrong.push(`${what} returned ${uid}`);
    }
  }
  expect(wrong.length === 0, wrong.join('; '));
  return `${bad.length} invalid creates returned null`;
});

// BHV-GE-13: removeShape removes shapes only; a marker (even this plugin's) is left alone.
check('remove-shape-refuses-marker', async () => {
  need('getMapItem');
  mockCant('map state');
  const m = addMarker({ lat: P, lng: L, title: `SHAPE_TEST_MARKER-${nonce()}` });
  expect(!!m, `addMarker returned ${m}`);
  created.markers.add(m!);
  await waitFor('the marker on the map', () => getMapItem(m!), WAIT_MS);
  const r = removeShape(m!);
  const still = getMapItem(m!);
  expect(removeMarker(m!), 'removeMarker returned false');
  removed(m!);
  expect(r === false, 'removeShape(<marker uid>) returned true');
  expect(still !== null, 'the marker was removed by removeShape');
  return 'removeShape(marker) returned false and the marker stayed';
});

// BHV-TX-11 / BHV-GE-05, -11, -13, -14: a shape TAKX made without the bridge, or one another takx-reactive plugin owns,
// is not this plugin's: a create with its uid returns null, and nothing adopts, retags, changes or removes it.
for (const [variant, op, owner] of [['', 'add', ''], ['-other-plugin', 'add-other', 'takx-reactive-other-plugin']] as const) {
  check(`shape-foreign-refused${variant}`, async (ctx) => {
    mockCant('map state');
    const b = checksBridge();
    takxShape(ctx, 'probe'); // skips without Java ground truth
    if (!b?.foreignShape) skip('example bridge has no foreignShape (#48)');
    const uid = `takx-reactive-test-foreign-${nonce()}`;
    expect(b!.foreignShape!(op, uid) === 'true', `foreignShape(${op}) was not queued`);
    try {
      const t = await waitFor(`TAKX's circle ${uid}`, () => takxShape(ctx, uid), WAIT_MS);
      expect(t.owner === owner, `TAKX's circle carries owner '${t.owner}', want '${owner}'`);
      const again = addCircle({ uid, center: { lat: P + 0.01, lng: L }, radius: 50, title: 'ADOPTED' });
      expect(again === null, `addCircle({uid: ${uid}}) returned ${again}`);
      expect(updateShape(uid, { title: 'TAKEN' }) === false, 'updateShape on it returned true');
      expect(removeShape(uid) === false, 'removeShape on it returned true');
      expect(!getPluginShapes().some((i) => i.uid === uid), 'getPluginShapes lists it');
      // Reads queue behind the calls above on the EDT, so this sees whatever they did.
      const after = takxShape(ctx, uid);
      expect(after !== null && after.owner === owner && after.title === t.title && after.radius === t.radius,
        `TAKX's circle changed: ${JSON.stringify(after)}, was ${JSON.stringify(t)}`);
      return `${owner || "TAKX's own"} circle ${uid}: addCircle null; updateShape, removeShape false; not listed; unchanged, owner '${owner}'`;
    } finally {
      b!.foreignShape!('delete', uid);
    }
  });
}

// --- CoT (#27, #49)
//
// - Internal sends stay on this machine: TAKX processes them locally, as if received. Nothing here sends 'external'
//   or 'both' (a TAKX session may have network outputs).
// - TAKX doesn't loop internally sent CoT back to its CoT listeners, so the stream is tested with CoT arriving as if
//   from the network (window.exampleChecks.receiveCot: TAKX's commo receive entry, no network), and
//   cot-internal-not-on-stream records that TAKX behaviour.
// - Internal CoT must be an atom ('a-…'). For a new uid it is the plugin's track: on the map with its owner tag, moved
//   in place by a re-send (no duplicate, checked against TAKX's own map), and removed by cleanup's removeMarker. The
//   bridge applies it itself, at once; TAKX's own (later) import is never used.

type CotTrack = { count: number; lat?: number; lng?: number; latestTime?: number; latestStale?: number; latestLat?: number; owner?: string; team?: string };

/** TAKX's own view of `uid` (TakxTruth.cotTrack). Skips without it (a browser, or not a headless run). */
function cotTrack(uid: string): CotTrack | null {
  const read = checksBridge()?.cotTrack?.bind(checksBridge());
  if (!read) skip('example bridge has no cotTrack (#49)');
  const v = read!(uid);
  if (v === 'null') skip('no Java ground truth for CoT outside a headless session');
  return JSON.parse(v) as CotTrack;
}

function sendTrack(uid: string, lat: number, group?: Record<string, string>): boolean {
  const detail: Record<string, unknown> = { contact: { callsign: 'TEST' } };
  if (group) detail.__group = group;
  return sendCot(
    { uid, type: 'a-f-G-U-C', lat, lng: L, alt: null, how: 'h-g-i-g-o', time: 0, stale: 60, callsign: 'TEST', team: 'Cyan', detail },
    'internal',
  );
}

check('send-cot-internal', () => {
  const uid = `takx-reactive-test-cot-${nonce()}`;
  // stale is whole seconds from now (BHV-CO-07); an epoch time is refused.
  const ok = sendTrack(uid, P);
  expect(ok === true, `sendCot returned ${ok}`);
  vals.cot = uid;
  created.markers.add(uid); // the plugin's own track: cleanup removes it with removeMarker
  return `sent ${uid} internally`;
});

check('cot-stream-receives', async () => {
  need('startCotStream');
  mockCant('CoT traffic');
  const receive = checksBridge()?.receiveCot?.bind(checksBridge());
  if (!receive) skip('example bridge has no receiveCot (#49)');
  const uid = `takx-reactive-test-cot-in-${nonce()}`;
  // a-u-X: a type TAKX's importer filters, so the received event reaches the stream but leaves nothing on the map.
  const queued = receive!(uid, 'a-u-X', String(P), String(L));
  if (queued !== 'true') skip('no CoT receive entry outside a headless session');
  vals.cotIn = uid;
  const e = await waitFor('the received CoT event in useCotStream', () => hooks().cot.find((c) => c.uid === uid), WAIT_MS);
  expect(near(e.lat, P, 1e-6) && near(e.lng, L, 1e-6), `at ${e.lat}, ${e.lng}`);
  expect(e.callsign === uid && typeof e.stale === 'number' && e.stale > Date.now(), `callsign ${e.callsign}, stale ${e.stale}`);
  return `useCotStream has ${e.uid} (${e.type}) at ${e.lat}, ${e.lng}`;
});

check('cot-internal-not-on-stream', (ctx) => {
  // TAKX 5.8 processes internal CoT without passing it to its CoT listeners. The received event (sent after it)
  // arrived, so the stream was live; the internal one must not have.
  requires(ctx, 'send-cot-internal', 'cot-stream-receives');
  const seen = hooks().cot.some((c) => c.uid === vals.cot);
  expect(!seen, `${vals.cot} came back through the CoT stream: TAKX now loops internal CoT back (revisit #49)`);
  return `${vals.cot} (internal) not on the stream; ${vals.cotIn} (received) is`;
});

check('cot-internal-on-map', async (ctx) => {
  requires(ctx, 'send-cot-internal');
  need('startMapItemStream', 'getMapItemsSnapshot');
  mockCant('map state');
  const i = await waitFor('the CoT event as a map item', () => inItems(vals.cot), WAIT_MS);
  return `${i.uid} on the map as ${i.type}`;
});

check('cot-resend-moves', async (ctx) => {
  requires(ctx, 'cot-internal-on-map');
  need('getPluginMarkers');
  const uid = vals.cot;
  const before = await waitFor(`TAKX's map to hold ${uid} at the first position`, () => {
    const t = cotTrack(uid);
    return t && t.count === 1 && near(t.lat ?? NaN, P, 1e-6) ? t : null;
  }, WAIT_MS);
  expect(before.owner === NAMESPACE, `owner tag ${JSON.stringify(before.owner)}, want ${NAMESPACE}`);
  expect(getPluginMarkers().some((i) => i.uid === uid), 'getPluginMarkers lacks the track');
  const lat2 = P + 0.01;
  const sentAt = Date.now();
  // A lower-case team: TAKX's import stores it as 'Cyan' (GroupDetailHandler), and so must the bridge.
  expect(sendTrack(uid, lat2, { name: 'cyan', role: 'Team Lead' }), 'the re-send returned false');
  const after = await waitFor(`TAKX to move ${uid}`, () => {
    const t = cotTrack(uid);
    return t && near(t.lat ?? NaN, lat2, 1e-6) ? t : null;
  }, WAIT_MS);
  expect(after.count === 1, `${after.count} objects with uid ${uid} after the re-send`);
  expect(after.team === 'Cyan', `team ${JSON.stringify(after.team)}, want "Cyan" as TAKX's import stores it`);
  // TAKX's "Last Report" reads the latest CoT event: it must be the re-send (current time, stale ~60 s ahead).
  expect(near(after.latestLat ?? NaN, lat2, 1e-6) && (after.latestTime ?? 0) >= sentAt - 5_000
    && (after.latestStale ?? 0) > Date.now() + 30_000, `latest CoT event ${JSON.stringify(after)} is not the re-send`);
  await waitFor('useMapItems to show the move', () => near(inItems(uid)?.lat ?? NaN, lat2, 1e-6), WAIT_MS);
  return `one track, moved ${before.lat} -> ${after.lat}, owned by ${after.owner}, team ${after.team}, latest report stale in ${Math.round(((after.latestStale ?? 0) - Date.now()) / 1000)} s`;
});

// #67 review round 1: TAKX's own import of CoT runs later, on its CoT thread, and updates whatever holds the uid then.
// The bridge applies internal CoT itself, in one EDT task, so nothing it accepted can land on an item created after
// the send. Checked with a backlog on TAKX's CoT thread (as a busy feed leaves), against TAKX's own map.
check('cot-no-late-write', async (ctx) => {
  requires(ctx, 'cot-resend-moves', 'cot-stream-receives');
  need('addMarker', 'removeMarker', 'getMapItem');
  const receive = checksBridge()!.receiveCot!.bind(checksBridge());
  const n = nonce();
  const backlog = (tag: string) => {
    for (let i = 0; i < 400; i++) receive(`takx-reactive-test-cot-flood-${n}-${tag}-${i}`, 'a-u-X', String(P), String(L));
    // Not filtered by TAKX's importer: when it shows on the map, TAKX's CoT thread has worked through the backlog.
    const sentinel = `takx-reactive-test-cot-sentinel-${n}-${tag}`;
    receive(sentinel, 'a-f-G', String(P - 0.05), String(L));
    return sentinel;
  };
  const u = `takx-reactive-test-cot-race-${n}`;
  const first = backlog('1');
  expect(sendTrack(u, P + 0.05), 'sendCot returned false');
  created.markers.add(u);
  // The page's own addMarker right after: the track already holds the uid, so the create is refused.
  const m = addMarker({ uid: u, lat: P, lng: L, title: 'race' });
  expect(m === null, `addMarker returned ${m}; the CoT track should already hold ${u}`);
  const w = sendCot({ uid: `${u}-w`, type: 'b-m-p-w', lat: P, lng: L, alt: null, how: 'h-g-i-g-o', time: 0, stale: 60, callsign: '', team: '', detail: {} }, 'internal');
  expect(w === false, 'internal CoT of a non-atom type was accepted');
  await waitFor('TAKX to work through the backlog', () => getMapItem(first), 3 * WAIT_MS);
  const t = cotTrack(u)!;
  expect(t.count === 1 && near(t.lat ?? NaN, P + 0.05, 1e-6) && t.owner === NAMESPACE, `after the backlog: ${JSON.stringify(t)}`);
  // removeMarker right after a re-send leaves nothing behind, even with a backlog.
  const second = backlog('2');
  expect(sendTrack(u, P + 0.06), 'the re-send returned false');
  expect(removeMarker(u), 'removeMarker right after the re-send returned false');
  removed(u);
  await waitFor('TAKX to work through the second backlog', () => getMapItem(second), 3 * WAIT_MS);
  const gone = cotTrack(u)!;
  expect(gone.count === 0, `after removeMarker and the backlog: ${JSON.stringify(gone)}`);
  return `one owned track at ${t.lat} through a backlog; addMarker and a non-atom internal send refused; removed with nothing left`;
}, 4 * DEADLINE_MS);

// --- preferences (#26), including atak-reactive's preference type cases (preferenceTypes.ts)

const PREF_KEY = 'takx-reactive.test-page.integration';
const HOSTILE_KEY = 'takx-reactive.test-page.hostile';
const HOSTILE_VALUE = 'a\\b"c\nd\re f g\'h`i</script>';
const INJECTION_KEY = 'takx-reactive.test-page.injection';
const INJECTION_VALUE = 'a\\"+(window.__prefInjected=1)})//';
const TYPED_PREFIX = 'test.reactive.typed.';
const TYPED: Record<string, string> = { bool: 'true', int: '42', long: '9000000000', float: '1.5', set: '["a"]' };
const TYPED_KEYS = Object.keys(TYPED).map((k) => TYPED_PREFIX + k);
const PAGE_KEYS = [PREF_KEY, HOSTILE_KEY, INJECTION_KEY, 'takx-reactive.test-page.hook'];

/**
 * The example's native typed-preference writer (ExampleChecksBridge, Phase 3 preferences ticket): writes TYPED as
 * TAKX stores booleans, numbers and string sets (op 'write'), or removes them (op 'clear'). It plays the part of
 * atak-reactive's PrefTestReceiver; the bridge itself only writes strings.
 */
function typedWriter(): ((op: string) => void) | null {
  const b = checksBridge() as unknown as { writeTypedPreferences?: (op: string) => unknown } | undefined;
  return b && typeof b.writeTypedPreferences === 'function' ? (op) => void b.writeTypedPreferences!(op) : null;
}

check('preferences-start-clean', async () => {
  need('getPreference', 'removePreference');
  for (const k of PAGE_KEYS) removePreference(k);
  typedWriter()?.('clear');
  const keys = typedWriter() ? [...PAGE_KEYS, ...TYPED_KEYS] : PAGE_KEYS;
  await waitFor('every test key to read null', () => keys.every((k) => getPreference(k) === null), WAIT_MS);
  return `${keys.length} test keys clear`;
});

check('set-preference', () => {
  vals.pref = `test_value-${nonce()}`;
  expect(setPreference(PREF_KEY, vals.pref), 'setPreference returned false');
  return 'setPreference returned true';
});

check('get-preference-reads-back', async (ctx) => {
  requires(ctx, 'set-preference');
  await waitFor(`getPreference to read ${vals.pref}`, () => getPreference(PREF_KEY) === vals.pref, WAIT_MS);
  return vals.pref;
});

check('remove-preference', (ctx) => {
  requires(ctx, 'set-preference');
  expect(removePreference(PREF_KEY), 'removePreference returned false');
  return 'removePreference returned true';
});

check('get-preference-null-after-remove', async (ctx) => {
  // null is also what a do-nothing bridge reads: only meaningful once the unique value really read back.
  requires(ctx, 'remove-preference', 'get-preference-reads-back');
  await waitFor('getPreference to read null', () => getPreference(PREF_KEY) === null, WAIT_MS);
  return 'null';
});

check('get-preference-absent-key', (ctx) => {
  // null is also what a do-nothing getPreference returns: only meaningful once a real write read back.
  requires(ctx, 'get-preference-reads-back');
  const v = getPreference('takx-reactive.test-page.never-written');
  expect(v === null, `read ${JSON.stringify(v)}`);
  return 'null';
});

check('preference-changed-event', async () => {
  need('getPreference', 'setPreference', 'removePreference');
  mockCant('preferenceChanged events');
  const v = `v-${nonce()}`;
  const got = await collect([PREF_KEY], () => setPreference(PREF_KEY, v), { [PREF_KEY]: v });
  removePreference(PREF_KEY);
  expect(got.get(PREF_KEY) === v, `preferenceChanged: ${got.has(PREF_KEY) ? JSON.stringify(got.get(PREF_KEY)) : 'no event'}`);
  return `preferenceChanged ${PREF_KEY} = ${v}`;
});

check('use-preference', async () => {
  need('getPreference', 'setPreference');
  const h = hooks();
  const v = `hook-${nonce()}`;
  h.setPref(v);
  await waitFor('usePreference and getPreference to read the value', () =>
    hooks().pref === v && getPreference(h.input.prefKey) === v, WAIT_MS);
  removePreference(h.input.prefKey);
  return `usePreference('${h.input.prefKey}') set and read ${v}`;
});

check('preference-hostile-read', async () => {
  need('getPreference', 'setPreference');
  const v = `${HOSTILE_VALUE}-${nonce()}`;
  expect(setPreference(HOSTILE_KEY, v), 'setPreference returned false');
  await waitFor('getPreference to read the hostile string intact', () => getPreference(HOSTILE_KEY) === v, WAIT_MS);
  return `read back ${JSON.stringify(v)} intact`;
});

check('preference-hostile-event', async () => {
  need('getPreference', 'setPreference', 'removePreference');
  mockCant('preferenceChanged events');
  removePreference(HOSTILE_KEY);
  await waitFor('the hostile key to clear', () => getPreference(HOSTILE_KEY) === null, WAIT_MS);
  const got = await collect([HOSTILE_KEY], () => setPreference(HOSTILE_KEY, HOSTILE_VALUE), { [HOSTILE_KEY]: HOSTILE_VALUE });
  expect(got.get(HOSTILE_KEY) === HOSTILE_VALUE, `preferenceChanged: ${got.has(HOSTILE_KEY) ? JSON.stringify(got.get(HOSTILE_KEY)) : 'no event'}`);
  return 'preferenceChanged delivered the hostile string intact';
});

check('preference-crafted-no-injection', async () => {
  need('getPreference', 'setPreference');
  mockCant('preferenceChanged events');
  const w = window as unknown as { __prefInjected?: number };
  delete w.__prefInjected;
  const got = await collect([INJECTION_KEY], () => setPreference(INJECTION_KEY, INJECTION_VALUE), { [INJECTION_KEY]: INJECTION_VALUE });
  const v = got.get(INJECTION_KEY);
  // "Not injected" alone also holds when no event arrived, which proves nothing: the value must have arrived too.
  expect(v === INJECTION_VALUE && w.__prefInjected === undefined,
    `${w.__prefInjected !== undefined ? 'INJECTED' : 'not injected'}, value ${got.has(INJECTION_KEY) ? JSON.stringify(v) : 'no event'}`);
  return 'arrived intact, did not run';
});

check('preference-typed-write', async () => {
  need('getPreference', 'setPreference');
  mockCant('natively typed preferences');
  const w = typedWriter();
  if (!w) skip('example bridge has no writeTypedPreferences (Phase 3)');
  const got = await collect(TYPED_KEYS, () => w('write'), Object.fromEntries(TYPED_KEYS.map((k) => [k, TYPED[k.slice(TYPED_PREFIX.length)]!])));
  vals.typedEvents = JSON.stringify(Object.fromEntries(got));
  const missing = TYPED_KEYS.filter((k) => !got.has(k));
  expect(missing.length === 0, `no preferenceChanged within 5 s for ${missing.join(' ')}`);
  return `preferenceChanged for all ${TYPED_KEYS.length} typed keys`;
});

for (const [suffix, want] of Object.entries(TYPED)) {
  check(`preference-typed-${suffix}`, (ctx) => {
    requires(ctx, 'preference-typed-write');
    const key = TYPED_PREFIX + suffix;
    const events = JSON.parse(vals.typedEvents) as Record<string, string | null>;
    const ev = key in events ? JSON.stringify(events[key]) : 'no event';
    const read = getPreference(key);
    expect(events[key] === want && read === want, `preferenceChanged ${ev}, getPreference ${JSON.stringify(read)}, want ${JSON.stringify(want)}`);
    return `${suffix}: event and read both ${JSON.stringify(want)}`;
  });
}

check('preference-typed-null-on-remove', async (ctx) => {
  requires(ctx, 'preference-typed-write');
  const got = await collect(TYPED_KEYS, () => typedWriter()!('clear'), Object.fromEntries(TYPED_KEYS.map((k) => [k, null])));
  const bad = TYPED_KEYS.filter((k) => !(got.has(k) && got.get(k) === null));
  expect(bad.length === 0, `no null event for ${bad.join(' ')}`);
  return 'preferenceChanged reported null for every typed key';
});

// --- cleanup: always last

// Fails if a removal throws anything but a bridge error, returns false, or leaves the item readable.
check('cleanup', async () => {
  const done: string[] = [];
  const problems: string[] = [];
  const attempt = (what: string, fn: () => boolean | void) => {
    try {
      const ok = fn();
      if (ok === false) problems.push(`${what}: removal returned false`);
      else done.push(what);
    } catch (e) {
      if (e instanceof BridgeUnavailableError) return; // the bridge lacks it: nothing was created through it
      problems.push(`${what}: ${e instanceof Error ? e.message : String(e)}`);
    }
  };
  const leftovers = [...created.markers, ...created.shapes];
  for (const uid of created.markers) attempt(`marker ${uid}`, () => removeMarker(uid));
  for (const uid of created.shapes) attempt(`shape ${uid}`, () => removeShape(uid));
  for (const g of created.groups) attempt(`group ${g}`, () => removeMapGroup(g));
  const prefs = isSupported('removePreference');
  if (prefs) for (const k of PAGE_KEYS) attempt(`pref ${k}`, () => removePreference(k));
  const typed = prefs ? typedWriter() : null;
  if (typed) attempt('typed prefs', () => typed('clear'));
  setProbeInput({ trackUid: '' });
  unmountProbe();
  expect(problems.length === 0, problems.join('; '));
  // Read back: nothing this run made may still be there (writes are accepted, not applied, so wait).
  if (isNative()) {
    const uids = [...leftovers, ...gone];
    const groups = [...created.groups, ...goneGroups];
    const keys = prefs ? (typed ? [...PAGE_KEYS, ...TYPED_KEYS] : PAGE_KEYS) : [];
    const still = () => [
      ...(isSupported('getMapItem') ? uids.filter((u) => getMapItem(u) !== null) : []),
      ...(isSupported('getMapGroups') ? groups.filter((g) => findGroup(getMapGroups(), g) !== null) : []),
      ...(isSupported('getPreference') ? keys.filter((k) => getPreference(k) !== null) : []),
    ];
    try {
      await waitFor('everything this run made to be gone', () => still().length === 0, WAIT_MS);
    } catch {
      throw new Error(`still there after cleanup: ${still().join(', ')}`);
    }
  }
  return `hook probe unmounted; removed ${done.length ? done.join(', ') : 'nothing'}; nothing this run made is left`;
});
