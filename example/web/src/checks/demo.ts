// The demo pages' checks (#137), check set `demo`: HeadlessChecks.java runs it through run-checks. Each check drives a
// page the way a person would (the nav buttons, inputs and buttons the page renders), then compares the result with
// TAKX's own state, read by Java (TakxTruth through window.exampleChecks), never with what the bridge reports.
// Outside a headless TAKX session there is no ground truth, so every check skips.
import { THEME_TOKENS, formatCoordinate, isNative } from '@takx-reactive/sdk';
import { checksBridge, type ChecksBridge } from '../exampleBridge';
import { INBOX } from '../pages/EventsPage';
import { SETTINGS } from '../pages/SettingsPage';
import { expect, registerCheck, skip, waitFor, type CheckContext } from './runner';

export const DEMO_SET = 'demo';
/** ExamplePlugin.OWNER: the owner tag on this plugin's items. */
const OWNER = 'takx-reactive-example';
const WAIT_MS = 8_000;

const vals: { marker?: string } = {};
const nonce = () => `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
const near = (a: number | undefined, b: number, eps = 1e-5) => a !== undefined && Math.abs(a - b) <= eps;
const $ = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector);

/** Java's channel, in a headless session inside TAKX only. */
function truth(ctx: CheckContext): Required<Pick<ChecksBridge, 'demoTruth' | 'cotTrack' | 'shapeTruth' | 'foreignShape'>> {
  if (!isNative()) skip('outside TAKX: no ground truth (the mock keeps no map)');
  if (ctx.expect.headless !== 'true') skip('no Java ground truth outside a headless session');
  const b = checksBridge();
  if (!b?.demoTruth || !b.cotTrack || !b.shapeTruth || !b.foreignShape) skip('window.exampleChecks has no demo truth');
  return {
    demoTruth: (w, a) => String(b!.demoTruth!(w, a)),
    cotTrack: (u) => String(b!.cotTrack!(u)),
    shapeTruth: (u) => String(b!.shapeTruth!(u)),
    foreignShape: (op, u) => String(b!.foreignShape!(op, u)),
  };
}

async function open(page: string, ready: string): Promise<void> {
  $(`#nav-${page}`)!.click();
  await waitFor(`the ${page} page`, () => $(ready));
}

/** Types into a React-controlled input as a person would. */
function fill(selector: string, value: string): void {
  const el = $<HTMLInputElement>(selector);
  expect(el !== null, `no ${selector}`);
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(el, value);
  el!.dispatchEvent(new Event('input', { bubbles: true }));
}

async function press(selector: string): Promise<void> {
  const b = await waitFor(`${selector} enabled`, () => {
    const el = $<HTMLButtonElement>(selector);
    return el && !el.disabled ? el : null;
  });
  b.click();
}

/** The uid of the Map page's row whose text includes `text` and that isn't in `except`. */
function rowUid(text: string, except: ReadonlySet<string> = new Set()): string | null {
  for (const el of document.querySelectorAll<HTMLElement>('[data-item]')) {
    if (el.textContent?.includes(text) && !except.has(el.dataset.item!)) return el.dataset.item!;
  }
  return null;
}
const rowUids = () => new Set([...document.querySelectorAll<HTMLElement>('[data-item]')].map((e) => e.dataset.item!));

/** Drops a marker from the Map page and returns its uid once the page lists it. */
async function dropMarker(name: string): Promise<string> {
  fill('#map-name', name);
  await press('#map-drop-self');
  return waitFor(`the row for ${name}`, () => rowUid(name), WAIT_MS);
}

function check(id: string, fn: (ctx: CheckContext) => Promise<string>, deadlineMs = 20_000): void {
  registerCheck(DEMO_SET, id, fn, deadlineMs);
}

// --- Home

check('home-self-location', async (ctx) => {
  truth(ctx);
  const want = JSON.parse(ctx.expect.selfLocation ?? 'null') as { lat: number; lng: number } | null;
  expect(want !== null, "Java sent no selfLocation (TakxTruth)");
  await open('home', '#home-status');
  const shown = await waitFor("Home's self location", () => {
    const t = $('[data-home="self"]')?.textContent;
    return t === formatCoordinate(want!.lat, want!.lng) ? t : null;
  }, WAIT_MS);
  return `Home shows ${shown}, TAKX's self position`;
});

// --- Map

check('map-drop-marker', async (ctx) => {
  const t = truth(ctx);
  const self = JSON.parse(ctx.expect.selfLocation) as { lat: number; lng: number };
  await open('map', '#map-name');
  const name = `Demo-${nonce()}`;
  const uid = await dropMarker(name);
  vals.marker = uid;
  const item = await waitFor(`${uid} in TAKX`, () => {
    const x = JSON.parse(t.cotTrack(uid)) as { count: number; lat?: number; lng?: number; owner?: string };
    return x.count === 1 ? x : null;
  }, WAIT_MS);
  expect(item.owner === OWNER, `owner tag ${item.owner}, want ${OWNER}`);
  expect(near(item.lat, self.lat) && near(item.lng, self.lng), `at ${item.lat}, ${item.lng}; self is ${self.lat}, ${self.lng}`);
  return `"At self" made ${uid} (${name}): TAKX holds it once, owned by ${OWNER}, at ${item.lat}, ${item.lng}`;
});

check('map-add-circle', async (ctx) => {
  const t = truth(ctx);
  const before = rowUids();
  await press('#map-add-circle');
  const uid = await waitFor('the circle row', () => rowUid('Demo circle', before), WAIT_MS);
  const s = await waitFor(`${uid} in TAKX`, () => JSON.parse(t.shapeTruth(uid)) as { kind: string; owner: string; radius: number } | null, WAIT_MS);
  expect(s.kind === 'circle' && s.owner === OWNER && near(s.radius, 250, 0.5), `TAKX holds ${JSON.stringify(s)}`);
  return `"Circle around self" made ${uid}: a ${s.radius} m circle owned by ${s.owner}`;
});

check('map-hide-mine', async (ctx) => {
  const t = truth(ctx);
  if (!vals.marker) skip('needs map-drop-marker');
  const visible = () => t.demoTruth('visible', vals.marker!);
  const label = (want: string) => waitFor(`the button to say "${want}"`, () => $('#map-group-visible')?.textContent === want, WAIT_MS);
  await press('#map-group-visible');
  await waitFor('the marker hidden in TAKX', () => visible() === 'false', WAIT_MS);
  await label('Show mine in Friendly');
  // The button follows TAKX, not page state: it still says Show after leaving the page and coming back.
  await open('settings', '#settings-callsign');
  await open('map', '#map-name');
  await label('Show mine in Friendly');
  await press('#map-group-visible');
  await waitFor('the marker shown again in TAKX', () => visible() === 'true', WAIT_MS);
  await label('Hide mine in Friendly');
  return `Hide/Show mine hid ${vals.marker} in TAKX and showed it again; the button followed, across a page change`;
});

check('map-group-create-remove', async (ctx) => {
  const t = truth(ctx);
  const group = () => t.demoTruth('group', 'takx-reactive example');
  const label = (want: string) => waitFor(`the group button to say "${want}"`, () => $('#map-group-create')?.textContent?.startsWith(want), WAIT_MS);
  expect($('#map-group-note')?.textContent?.includes('stays empty') === true, 'the page does not say the group stays empty');
  await label('Create');
  await press('#map-group-create');
  await waitFor('the group in TAKX', () => group() === 'true', WAIT_MS);
  await label('Remove');
  await open('settings', '#settings-callsign');
  await open('map', '#map-name');
  await label('Remove');
  await press('#map-group-create');
  await waitFor('the group gone from TAKX', () => group() === 'false', WAIT_MS);
  await label('Create');
  expect($('#map-error') === null, `the page shows an error: ${$('#map-error')?.textContent}`);
  return 'Create made the group in TAKX and the button said Remove (also after a page change); Remove deleted it and the button said Create';
});

check('map-remove', async (ctx) => {
  const t = truth(ctx);
  if (!vals.marker) skip('needs map-drop-marker');
  const uid = vals.marker;
  await press(`[data-remove="${uid}"]`);
  await waitFor(`${uid} gone from TAKX`, () => (JSON.parse(t.cotTrack(uid)) as { count: number }).count === 0, WAIT_MS);
  await waitFor(`${uid} gone from the list`, () => !rowUids().has(uid), WAIT_MS);
  return `Remove deleted ${uid} from TAKX and the list`;
});

check('map-remove-all-mine-only', async (ctx) => {
  const t = truth(ctx);
  // A circle TAKX made for no plugin, and one tagged as another plugin's.
  const foreign = [`demo-foreign-${nonce()}`, `demo-other-${nonce()}`];
  try {
    expect(t.foreignShape('add', foreign[0]) === 'true' && t.foreignShape('add-other', foreign[1]) === 'true', 'foreignShape refused');
    await waitFor('both foreign circles in TAKX', () => foreign.every((u) => t.shapeTruth(u) !== 'null'), WAIT_MS);
    await dropMarker(`Demo-${nonce()}`);
    await press('#map-add-circle');
    await waitFor('this plugin owning items in TAKX', () => t.demoTruth('owned', '') !== '[]', WAIT_MS);
    await press('#map-remove-all');
    await waitFor("every item owned by this plugin gone from TAKX", () => t.demoTruth('owned', '') === '[]', WAIT_MS);
    await waitFor('the list empty', () => rowUids().size === 0, WAIT_MS);
    for (const u of foreign) expect(t.shapeTruth(u) !== 'null', `Remove all of mine removed ${u}, which isn't this plugin's`);
    return `Remove all of mine left TAKX with nothing owned by ${OWNER}; ${foreign.join(' and ')} (not this plugin's) stayed`;
  } finally {
    for (const u of foreign) t.foreignShape('delete', u);
  }
});

// --- Settings

check('settings-write', async (ctx) => {
  const t = truth(ctx);
  await open('settings', '#settings-callsign');
  const callsign = `cs-${nonce()}`;
  const grid = t.demoTruth('preference', SETTINGS.grid) === 'true' ? 'false' : 'true';
  fill('#settings-callsign', callsign);
  fill('#settings-radius', '123.5');
  await press('#settings-save');
  await press('#settings-grid');
  const want: Record<string, string> = { [SETTINGS.callsign]: callsign, [SETTINGS.radius]: '123.5', [SETTINGS.grid]: grid };
  await waitFor(`TAKX to store ${JSON.stringify(want)}`, () => Object.entries(want).every(([k, v]) => t.demoTruth('preference', k) === v), WAIT_MS);
  const shown = () => ['callsign', 'radius', 'grid'].map((k) => $(`[data-stored="${k}"]`)?.textContent).join(' ');
  await waitFor('the Stored rows', () => shown() === `"${callsign}" 123.5 ${grid}`, WAIT_MS);
  return `Save and the checkbox stored ${JSON.stringify(want)} in TAKX; the page shows ${shown()}`;
});

// --- Events

check('events-round-trip', async (ctx) => {
  const t = truth(ctx);
  await open('events', '#events-text');
  const text = `msg-${nonce()}`;
  fill('#events-text', text);
  await press('#events-publish');
  const row = await waitFor('the message back on the page', () => $(`[data-received="${text}"]`), WAIT_MS);
  expect(row.textContent!.includes(`from ${OWNER} (this page)`), `the page shows "${row.textContent}"`);
  type Seen = { from: string; panel: string | null; payload: { text?: string } };
  const java = await waitFor("the plugin's Java side to receive it", () =>
    (JSON.parse(t.demoTruth('inbox', '')) as Seen[]).find((e) => e.payload?.text === text), WAIT_MS);
  expect(java.from === OWNER && java.panel !== null, `Java got it from ${java.from}, panel ${java.panel}`);
  return `Publish sent ${text} on ${INBOX}: the page shows it from ${OWNER} (this page), and Java received it from panel ${java.panel}`;
});

check('theme-swatches', async (ctx) => {
  truth(ctx);
  const want = JSON.parse(ctx.expect.theme ?? 'null') as { dark: boolean; tokens: Record<string, string> } | null;
  expect(want !== null && Object.keys(want.tokens).length > 0, "Java sent no theme (TakxTruth reads UIManager)");
  await open('events', '[data-token]');
  for (const token of THEME_TOKENS) {
    const shown = $(`[data-token="${token}"]`)?.dataset.value;
    expect(shown === (want!.tokens[token] ?? ''), `${token} swatch shows ${JSON.stringify(shown)}, TAKX's UIManager has ${JSON.stringify(want!.tokens[token])}`);
  }
  return `${THEME_TOKENS.length} swatches show TAKX's ${want!.dark ? 'dark' : 'light'} values (accent ${want!.tokens['--takx-color-accent']})`;
});

// --- what a TAKX restart must not bring back (HeadlessChecks: demo-nothing-persisted in run 2)

check('leave-for-restart', async (ctx) => {
  const t = truth(ctx);
  if (Number(ctx.expect.runs ?? '1') < 2) skip('one-run session: nothing to leave for a TAKX restart');
  await open('map', '#map-name');
  await dropMarker('Left for the restart');
  await press('#map-add-circle');
  await press('#map-group-create');
  await waitFor('the button to say Remove', () => $('#map-group-create')?.textContent?.startsWith('Remove'), WAIT_MS);
  await waitFor('the group in TAKX', () => t.demoTruth('group', 'takx-reactive example') === 'true', WAIT_MS);
  await open('settings', '#settings-callsign');
  const value = `demo-${ctx.expect.sessionTag}`;
  fill('#settings-callsign', value);
  await press('#settings-save');
  await waitFor(`TAKX to store ${value}`, () => t.demoTruth('preference', SETTINGS.callsign) === value, WAIT_MS);
  // End on the Map page listing what was left (the README's screenshot is taken here).
  await open('map', '#map-name');
  await waitFor('the Map page to list both items', () => rowUids().size === 2, WAIT_MS);
  return `run ${ctx.expect.run} left ${t.demoTruth('owned', '')}, the group and ${SETTINGS.callsign}=${value} for the TAKX restart`;
});
