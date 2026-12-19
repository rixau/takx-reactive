#!/usr/bin/env node
// The Arsenal-shaped fixture (#184) driven ONLY from outside, through the dev runtime's panel test hook (#150): every
// step in the page is a `takx-reactive hook ...` command. The fixture's jar has no test code and runs no checks of its
// own. Run by fixtures/arsenal-shaped/e2e/run.sh as an isolated session's --cmd; prints one line per check and writes
// the verdict to $TAKX_REACTIVE_RESULTS_DIR/arsenal-shaped-e2e.json (the session's results channel).
//
// Each check has a stable id so later tickets can add checks or flip one when they replace a workaround (README.md,
// "Checks"). Env: TAKX_REACTIVE_TEST_HOOK and TAKX_REACTIVE_RESULTS_DIR (the session sets them), TAKX_HOME (the
// isolated copy, for its takx.log), FIXTURE_JAR (the jar under test), HOOK_CLI (default: this checkout's CLI).
import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const FIXTURE = join(HERE, '..');
const ROOT = join(FIXTURE, '..', '..');
const CLI = process.env.HOOK_CLI ?? join(ROOT, 'cli', 'dist', 'index.cjs');
const RESULTS = process.env.TAKX_REACTIVE_RESULTS_DIR;
const HOOK = process.env.TAKX_REACTIVE_TEST_HOOK;
const PANEL = 'arsenal-shaped/web';
/** The example plugin's panel, installed alongside (run.sh) for the cross-plugin responsiveness check (#189). */
const EXAMPLE = 'takx-reactive-example/web';
const RESULTS_ID = 'arsenal-shaped-e2e';
/** What the fixture's page and Java are expected to say (App.tsx, FakeApi.java). */
const USER = 'fixture-user';
const SIGNED_IN = `signed in as ${USER}`;

const checks = [];
const startedAt = new Date().toISOString();

/** One `takx-reactive hook` command: {status, stdout, stderr, ms}, bounded by its own timeout. */
function hook(args, timeoutMs = 30_000) {
  const t0 = Date.now();
  const r = spawnSync(process.execPath, [CLI, 'hook', ...args, '--timeout', String(timeoutMs)], {
    encoding: 'utf-8',
    timeout: timeoutMs + 15_000,
    env: { ...process.env, TAKX_REACTIVE_NO_UPDATE_CHECK: '1' },
  });
  return { status: r.status, stdout: (r.stdout ?? '').trim(), stderr: (r.stderr ?? '').trim(), ms: Date.now() - t0 };
}
function expect(cond, what) {
  if (!cond) throw new Error(what);
}
function ok(r, what) {
  expect(r.status === 0, `${what}: exit ${r.status}: ${r.stderr.split('\n').slice(-2).join(' | ')}`);
  return r.stdout === '' ? undefined : JSON.parse(r.stdout);
}
const evalJs = (js, what = 'eval', timeoutMs) => ok(hook(['eval', PANEL, js], timeoutMs), what);
const text = (sel) => evalJs(`const e = document.querySelector(${JSON.stringify(sel)}); return e ? e.textContent : null`, `text of ${sel}`);
/** Waits until the function body returns truthy; fails with what the page shows if it never does. */
function waitUntil(js, what, timeoutMs = 15_000) {
  const r = hook(['wait', PANEL, '--until', js], timeoutMs);
  expect(r.status === 0, `${what}: not within ${timeoutMs} ms (${r.stderr.split('\n').slice(-1)[0]})`);
}
const textIs = (sel, want) =>
  `const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.textContent === ${JSON.stringify(want)}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// The store (#231): StoreBridge installs catalog entries into the session copy's plugins/ through TakxPlugins; TAKX asks
// "start these plugins?" and the hook answers it, as a person would. Nothing in the fixture answers the dialog.
/** TAKX 5.8.0's dialog text (#228): "New App Plugin(s) added - Do you want to start these plugin(s):\n\n<names>". */
const STORE_DIALOG = 'Do you want to start these plugin(s)';
const storeFile = (key) => `plugin.arsenal-store-${key}.jar`;
const storeApp = (id) => `Arsenal store item ${id}`;
const resultSel = (key) => `[data-result="${key}"]`;
const laterSel = (key) => `[data-later="${key}"]`;
const takxHome = () => process.env.TAKX_HOME ?? '/nonexistent';
const inCopyPlugins = (file) => existsSync(join(takxHome(), 'plugins', file));
const takxLog = () => readFileSync(join(takxHome(), 'takx.log'), 'utf-8');
const startLine = (id, version) => `[arsenal-store] ${id} ${version} start()`;
const startsWith = (sel, prefix) =>
  `const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.textContent.startsWith(${JSON.stringify(prefix)})`;
/** The open modal dialogs (hook dialogs). */
const dialogsNow = () => ok(hook(['dialogs'], 10_000), 'hook dialogs');
/** Waits for TAKX's "start these plugins?" dialog naming the store item `id`; exactly one such dialog. */
function storeDialog(id) {
  const all = ok(hook(['dialogs', '--wait', '--text', STORE_DIALOG], 30_000), `TAKX's dialog for ${id}`);
  expect(all.length === 1, `${all.length} "start these plugins?" dialogs open: ${JSON.stringify(all)}`);
  const d = all[0];
  expect(d.text.includes(storeApp(id)), `the dialog names ${JSON.stringify(d.text)}, not ${storeApp(id)}`);
  const labels = d.buttons.map((b) => b.label);
  expect(labels.includes('Yes') && labels.includes('No'), `the dialog's buttons are ${labels.join(', ')}`);
  return d;
}
/** Presses `label` in dialog `d` through the hook; `answer` exits 1 unless the dialog closed. */
function answer(label, d) {
  const v = ok(hook(['answer', label, '--dialog', d.id], 20_000), `hook answer ${label}`);
  expect(v.closed === true, `the dialog is still open after ${label}: ${JSON.stringify(v)}`);
  return v;
}
/** Clicks "Installed plugins": the plugin's own jar, TAKX's deployed jars and the catalog's jars in plugins/. */
function storeList() {
  ok(hook(['click', PANEL, '#btn-store-refresh']), 'click Installed plugins');
  waitUntil(`return !!document.getElementById('store-own-jar') || (document.getElementById('store-list-status')?.textContent ?? '').startsWith('error')`, 'the installed list', 20_000);
  const err = text('#store-list-status');
  expect(err === '', `the installed list: ${err}`);
  const words = (sel) => (text(sel) ?? '').split(' ').filter(Boolean);
  return { own: text('#store-own-jar'), deployed: words('#store-deployed'), files: words('#store-files') };
}
/** Waits until TAKX's log has `line`, up to `ms`. */
async function logHas(line, ms = 10_000) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (takxLog().includes(line)) return true;
    await sleep(250);
  }
  return false;
}

// #353: ReactiveDocking's startup guard re-docks a pinned panel TAKX's startup layout load dropped, and a re-dock (with
// TAKX's moves of the panels on that side right after it) brings it to the front of its dock side, over a panel shown
// just before. So a show right after startup waits until no panel's guard can still re-dock it (`dockGuarded` false in
// `hook panels`) and every panel's pause and resume counts, and takx.log's re-dock lines, have held for QUIET_MS. The
// example's release jar (ARSENAL_E2E_EXAMPLE_DEV=0) has no hook: its "panel docked" line in takx.log, and no new
// re-dock line in the quiet time, stand in for its guard.
const QUIET_MS = 2_000;
const EXAMPLE_ID = EXAMPLE.split('/')[0];
async function docksSettled(timeoutMs = 30_000) {
  const t0 = Date.now();
  if (process.env.EXAMPLE_HOOK !== '1') {
    expect(await logHas(`${EXAMPLE_ID}: panel docked`, timeoutMs), `no "${EXAMPLE_ID}: panel docked" line in takx.log`);
  }
  let last = null;
  let since = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const list = ok(hook(['panels'], 10_000), 'hook panels');
    const redocks = (takxLog().match(/: panel re-docked: /g) ?? []).length;
    const state = JSON.stringify([redocks, list.map((p) => [p.plugin, p.panel, p.dockGuarded, p.pauses, p.resumes])]);
    if (state !== last) {
      last = state;
      since = Date.now();
    }
    if (!list.some((p) => p.dockGuarded === true) && Date.now() - since >= QUIET_MS) {
      return `docks settled after ${Date.now() - t0} ms (${redocks} re-dock(s) in takx.log)`;
    }
    await sleep(250);
  }
  throw new Error(`the docks did not settle within ${timeoutMs} ms: ${last}`);
}

async function check(id, fn) {
  const t0 = Date.now();
  try {
    const detail = await fn();
    checks.push({ id, status: 'pass', detail: String(detail ?? ''), ms: Date.now() - t0 });
  } catch (e) {
    checks.push({ id, status: 'fail', detail: String(e?.message ?? e), ms: Date.now() - t0 });
  }
  console.log(`${checks.at(-1).status.toUpperCase()} ${id}: ${checks.at(-1).detail}`);
}

/**
 * The runtime's and the fixture's own lines in a TAKX log at ERROR (or SEVERE/FATAL). TAKX's log names each line's
 * logger in parentheses: the runtime logs as `takx-reactive-runtime`, the fixture as `arsenal-shaped`. A line from
 * another logger counts when it names them (a stack trace's first line, TAKX failing to start the plugin). TAKX's own
 * errors (its GL and multicast noise in a headless session) are not ours to fail on.
 */
export function ourErrors(logText) {
  const level = / (ERROR|SEVERE|FATAL) /;
  const ours = /\((takx-reactive[\w.-]*|arsenal-shaped)[:)]|\[takx-reactive\]|\[arsenal-shaped\]|dev\.atakreactive|arsenal-shaped|takx-reactive/;
  return logText.split('\n').filter((line) => level.test(line) && ours.test(line));
}

/**
 * What a log must hold before "no ERROR" means anything: the fixture's start() line and at least one line from the
 * runtime's logger. Without them the filter above would pass on a log our loggers never reached (a renamed logger,
 * different log routing). Returns what is missing, empty when both are there.
 */
export function missingOurLines(logText) {
  const missing = [];
  if (!/\(arsenal-shaped:\d+\) - \[arsenal-shaped\] \S+ start\(\)/.test(logText)) missing.push("the fixture's start() line");
  if (!/\(takx-reactive-runtime:\d+\)/.test(logText)) missing.push('a takx-reactive-runtime line');
  return missing;
}

async function drive() {
  await check('page-loaded', () => {
    const r = ok(hook(['wait', PANEL], 120_000), 'wait for the panel');
    expect(r.loaded === true, `not loaded: ${JSON.stringify(r)}`);
    waitUntil(`return document.getElementById('diag-ready')?.textContent !== 'waiting'`, 'the page to find its bridges', 20_000);
    const h1 = text('h1');
    expect(h1 === 'Arsenal-shaped fixture', `h1 is ${JSON.stringify(h1)}`);
    return `loaded ${r.location}`;
  });

  await check('panel-shown', async () => {
    // The example plugin is installed alongside (#189's responsiveness check) and docks in the same place, so the
    // fixture's panel may start hidden behind it, paused, with its events and async results queued for its show (#186).
    // Show it, as a person's click on its dock button does; the checks below run with it showing. First wait for the
    // example's panel (with its dev jar, EXAMPLE_HOOK=1, through its own hook), so it can't dock over the fixture's after
    // the show, and for both panels' docks to settle (#353), so a startup re-dock can't cover it either.
    if (process.env.EXAMPLE_HOOK === '1') ok(hook(['wait', EXAMPLE], 120_000), "wait for the example's panel before the show");
    const settled = await docksSettled();
    // The page's own view of its visibility must match the runtime's before the show (#361): a show of a panel that is
    // already showing changes nothing and sends no event, so a page that missed the last dropDownVisible at startup
    // would never hear true. window._takxPanel.isVisible() is the value of the last event the runtime sent the page.
    const agreeJs = `const e = document.querySelector('#diag-visible'); return !!e && !!window._takxPanel && e.textContent === String(window._takxPanel.isVisible())`;
    const r = hook(['wait', PANEL, '--until', agreeJs], 5_000);
    const agreed = evalJs(`return document.querySelector('#diag-visible')?.textContent + ' / _takxPanel.isVisible() ' + window._takxPanel?.isVisible()`, 'the page\'s visibility');
    expect(r.status === 0, `the page's visibility disagrees with the runtime's before the show (page ${agreed}): it missed a dropDownVisible event`);
    const shown = ok(hook(['show', PANEL], 20_000), 'hook show');
    expect(shown.paused === false && shown.showing === true, `hook show: ${JSON.stringify(shown)}`);
    waitUntil(textIs('#diag-visible', 'true'), 'the page to hear dropDownVisible: true', 10_000);
    return `showing, not paused (settled ${shown.settled}${shown.changed === false ? ', already showing' : ''}); page agreed before the show (${agreed}); ${settled}`;
  });

  await check('custom-bridges-present', () => {
    const list = ok(hook(['panels']), 'panels');
    const p = list.find((x) => x.plugin === 'arsenal-shaped');
    expect(p, `no arsenal-shaped panel in ${JSON.stringify(list)}`);
    expect(p.loaded && p.compatible, JSON.stringify(p));
    for (const b of ['_authBridge', '_apiBridge']) expect(p.bridges.includes(b), `${b} not in ${p.bridges.join(',')}`);
    const missing = text('#diag-bridges');
    expect(missing === 'all', `the page checked its contract: ${missing}`);
    return `bridges ${p.bridges.join(',')}; every contract method present`;
  });

  await check('core-bridge-absent', () => {
    // #188: the panel registers only its custom bridges, so the page has no window._takx, and no global anywhere on
    // window offers the core bridge's map, marker, CoT or preference write API. The version handshake still ran,
    // against the takx-reactive bridge jar the plugin carries.
    const r = evalJs(`
      const writeApi = ['addMarker', 'updateMarker', 'removeMarker', 'setMarkerIcon', 'addShape', 'sendCot',
        'sendCotToContacts', 'setPreference', 'removePreference', 'createMapGroup', 'removeMapGroup', 'setGroupVisible',
        'setItemMeta', 'panTo', 'publishHostEvent', 'getBridgeVersion'];
      const offering = [];
      for (const name of Object.getOwnPropertyNames(window)) {
        let v;
        try { v = window[name]; } catch (e) { continue; }
        if (!v || (typeof v !== 'object' && typeof v !== 'function') || v === window) continue;
        for (const m of writeApi) {
          let f;
          try { f = v[m]; } catch (e) { continue; }
          if (typeof f === 'function') offering.push(name + '.' + m);
        }
      }
      return { takx: typeof window._takx, own: Object.prototype.hasOwnProperty.call(window, '_takx'),
        inWindow: '_takx' in window, panel: typeof window._takxPanel, offering };`, 'what the page can reach of the core API');
    expect(r.takx === 'undefined' && !r.own && !r.inWindow, `window._takx is there: ${JSON.stringify(r)}`);
    expect(r.panel === 'object', `window._takxPanel is ${r.panel}`);
    expect(r.offering.length === 0, `the page can reach ${r.offering.join(', ')}`);
    const list = ok(hook(['panels']), 'panels');
    const p = list.find((x) => x.plugin === 'arsenal-shaped');
    expect(p && p.compatible === true, `the panel is not compatible: ${JSON.stringify(p)}`);
    const log = readFileSync(join(process.env.TAKX_HOME ?? '/nonexistent', 'takx.log'), 'utf-8');
    const checked = log.split('\n').find((l) => l.includes("arsenal-shaped: no core bridge; checking the plugin's takx-reactive bridge jar"));
    expect(checked, "takx.log has no line saying the version was checked against the plugin's bridge jar");
    return `no window._takx; no global offers the core write API; version checked: ${checked.replace(/^.*\[takx-reactive\] /, '').slice(0, 160)}`;
  });

  await check('unmarked-method-unreachable', () => {
    // #187: the page gets a JS object of the @BridgeMethod methods only, never the Java object. AuthBridge has a public
    // Java-facing method on purpose (sessionToken); under 0.1 it was page API. Nothing of Object either.
    const contract = JSON.parse(readFileSync(join(FIXTURE, 'web', 'src', 'bridge-contract.json'), 'utf-8'));
    const r = evalJs(`
      const seen = {};
      for (const name of ['_authBridge', '_apiBridge', '_storeBridge', '_takxPanel']) {
        const b = window[name];
        seen[name] = {
          names: b ? Object.getOwnPropertyNames(b).sort() : null,
          reachable: ['sessionToken', 'getClass', 'hashCode', 'wait', 'notify', 'equals', 'emit', 'isSubscribed',
            'subscriptions', 'panelAttached', 'pageLoading', 'state', 'client', 'workers', 'panel']
            .filter((k) => b && b[k] !== undefined),
          toStringIsJs: !!b && b.toString === Object.prototype.toString,
        };
      }
      return seen;`, 'what the page can reach');
    for (const [name, methods] of Object.entries(contract)) {
      expect(JSON.stringify(r[name].names) === JSON.stringify([...methods].sort()),
        `${name} has ${JSON.stringify(r[name].names)}, the contract ${JSON.stringify(methods)}`);
    }
    for (const [name, v] of Object.entries(r)) {
      expect(v.names !== null, `${name} is missing`);
      expect(v.reachable.length === 0, `${name} lets the page reach ${v.reachable.join(', ')}`);
      expect(v.toStringIsJs, `${name}.toString is not JS's own: a Java object?`);
    }
    expect(r._takxPanel.names.join() === 'isVisible', `_takxPanel has ${r._takxPanel.names}`);
    return `typeof _authBridge.sessionToken is undefined; each bridge has only its @BridgeMethod methods, no getClass (#187)`;
  });

  await check('no-sdk-in-bundle', () => {
    const jar = process.env.FIXTURE_JAR;
    expect(jar, 'FIXTURE_JAR is not set');
    const r = spawnSync('bash', [join(FIXTURE, 'check-no-sdk.sh'), jar], { encoding: 'utf-8', timeout: 60_000 });
    expect(r.status === 0, `${(r.stdout + r.stderr).trim()}`);
    // In the page: nothing defined the SDK's 0.1 event global either (next check).
    return r.stdout.trim().replace(/^check-no-sdk: /, '');
  });

  await check('runtime-event-channel', () => {
    // #185: the page defines no event global, and events still arrive (the sign-in checks below get the session state
    // as an event), on the runtime's takx:<name> channel.
    const ch = text('#diag-channel');
    expect(ch === 'none', `window.__atakBridge is ${ch}: something defined the 0.1 event global`);
    const raw = evalJs(`return typeof window.__atakBridge`);
    expect(raw === 'undefined', `typeof window.__atakBridge is ${raw}`);
    return 'no window.__atakBridge; events come on the runtime\'s takx:<name> channel (#185)';
  });

  await check('in-takx-from-first-script', () => {
    // #185: the synchronous host check, from the user agent, read before any bridge was injected.
    const sync = text('#diag-in-takx');
    expect(sync === 'true', `the page's first script read in-TAKX = ${sync}`);
    return 'navigator.userAgent had TakxReactive/ at startup (#185)';
  });

  await check('waited-for-takxready', () => {
    // The documented pattern (README "Pages without the SDK"): no bridge call before the bridges are announced.
    const how = text('#diag-ready');
    expect(how === 'takxready' || how === 'already-injected', `host: ${how}`);
    return `first bridge call after ${how}`;
  });

  await check('sync-call-returns', () => {
    ok(hook(['click', PANEL, '#btn-ping']), 'click Ping');
    waitUntil(`return (document.getElementById('ping-result')?.textContent ?? '') !== ''`, 'a ping result', 10_000);
    const shown = text('#ping-result');
    expect(shown === '200 {"ok":true}', `the page shows ${JSON.stringify(shown)}`);
    const t0 = Date.now();
    const direct = evalJs(`return JSON.parse(window._apiBridge.get('/ping'))`, 'a direct sync call');
    expect(direct?.status === 200, JSON.stringify(direct));
    return `page shows ${shown}; a direct call round trip ${Date.now() - t0} ms`;
  });

  await check('slow-sync-call-logged', async () => {
    // #190: a deliberately slow synchronous method (400 ms on the JavaFX thread). The runtime's slow-call watchdog
    // logs a warning naming the plugin, the bridge, the method and the duration, and never the argument.
    const note = `fixture-note-${process.pid}-${Date.now()}`;
    const r = evalJs(`return JSON.parse(window._apiBridge.slowSync(${JSON.stringify(note)}))`, 'a slow sync call');
    expect(r?.slept === 400, JSON.stringify(r));
    const logFile = join(process.env.TAKX_HOME ?? '/nonexistent', 'takx.log');
    const want = /\[takx-reactive\] arsenal-shaped: slow synchronous bridge call _apiBridge\.slowSync took (\d+) ms on /;
    let line;
    let log = '';
    for (let i = 0; i < 50 && !line; i++) {
      if (i > 0) await sleep(200);
      log = readFileSync(logFile, 'utf-8');
      line = log.split('\n').find((l) => want.test(l));
    }
    expect(line, "takx.log has no slow-call warning naming arsenal-shaped's _apiBridge.slowSync");
    const ms = Number(want.exec(line)[1]);
    expect(ms >= 400 && ms < 10_000, `the warning says ${ms} ms: ${line}`);
    expect(/\bWARN(ING)?\b/.test(line), `not at WARN: ${line}`);
    expect(!log.includes(note), 'the argument is in takx.log');
    return `takx.log: ${line.replace(/^.*\[takx-reactive\] /, '').slice(0, 160)}`;
  });

  await check('long-call-async', () => {
    ok(hook(['click', PANEL, '#btn-slow']), 'click Slow request');
    // #189: the 1.5 s request is an async bridge method: the page got a promise at once, the request runs on the
    // plugin's bridge threads, and the JavaFX thread (every panel's) answers meanwhile.
    const r = hook(['eval', PANEL, `return document.getElementById('slow-result').textContent`], 10_000);
    const during = ok(r, 'read while the request runs');
    expect(during === 'pending', `while the request runs the page shows ${JSON.stringify(during)}`);
    expect(r.ms < 1_200, `the page took ${r.ms} ms to answer while the request ran: the JavaFX thread was blocked`);
    waitUntil(`return (document.getElementById('slow-result')?.textContent ?? '').startsWith('200 ')`, 'the slow answer', 15_000);
    const shown = text('#slow-result');
    expect(/^200 \{"slow":1500\} via takx-reactive-arsenal-shaped-bridge-\d+$/.test(shown), `the page shows ${JSON.stringify(shown)}`);
    const kind = evalJs(`const p = window._apiBridge.request('/ping'); const isPromise = p instanceof Promise; p.catch(() => {}); return isPromise`);
    expect(kind === true, `_apiBridge.request returned ${kind}, not a Promise`);
    return `page answered in ${r.ms} ms during the request; the promise resolved "${shown}" (#189, no worker or emit)`;
  });

  await check('async-call-keeps-panels-responsive', async () => {
    // #189: a 5 s async call in this plugin leaves its own page, its own synchronous bridge call and another plugin's
    // panel (the example, installed alongside) answering at once, sampled for the first 3.5 s of the call. The example's
    // panel is reached through its own runtime copy's test hook (#306), so only when run.sh installed the example's dev
    // jar (EXAMPLE_HOOK=1, the default); with its release jar only the fixture's page and calls are sampled.
    const withExample = process.env.EXAMPLE_HOOK === '1';
    if (withExample) {
      ok(hook(['wait', EXAMPLE], 120_000), "wait for the example's panel");
      ok(hook(['wait', EXAMPLE, '--selector', 'h1'], 30_000), "wait for the example's heading");
    }
    evalJs(`document.getElementById('btn-slow').dataset.ms = '5000'; return true`, 'set the 5 s delay');
    ok(hook(['click', PANEL, '#btn-slow']), 'click Slow request (5 s)');
    const t0 = Date.now();
    const worst = withExample ? { own: 0, sync: 0, example: 0 } : { own: 0, sync: 0 };
    let samples = 0;
    while (Date.now() - t0 < 3_500) {
      const own = hook(['eval', PANEL, `return document.getElementById('slow-result').textContent`], 10_000);
      expect(ok(own, 'own page during the call') === 'pending', `the call ended early: ${own.stdout}`);
      const sync = hook(['eval', PANEL, `return JSON.parse(window._apiBridge.get('/ping')).status`], 10_000);
      expect(ok(sync, 'sync call during the call') === 200, `the sync call answered ${sync.stdout}`);
      if (withExample) {
        const ex = hook(['eval', EXAMPLE, `return document.querySelector('h1')?.textContent ?? null`], 10_000);
        expect(typeof ok(ex, "the example's page during the call") === 'string', `the example's page answered ${ex.stdout}`);
        worst.example = Math.max(worst.example, ex.ms);
      }
      worst.own = Math.max(worst.own, own.ms);
      worst.sync = Math.max(worst.sync, sync.ms);
      samples++;
    }
    for (const [what, ms] of Object.entries(worst)) {
      expect(ms < 1_200, `${what} took ${ms} ms during the 5 s call: a JavaFX thread was blocked`);
    }
    waitUntil(`return (document.getElementById('slow-result')?.textContent ?? '').startsWith('200 ')`, 'the 5 s answer', 15_000);
    const shown = text('#slow-result');
    expect(/^200 \{"slow":5000\} via takx-reactive-arsenal-shaped-bridge-\d+$/.test(shown), `the page shows ${JSON.stringify(shown)}`);
    evalJs(`delete document.getElementById('btn-slow').dataset.ms; return true`);
    const example = withExample ? `example's panel <= ${worst.example} ms` : "example's panel not sampled (its release jar has no test hook: ARSENAL_E2E_EXAMPLE_DEV=0)";
    return `${samples} samples in 3.5 s of a 5 s async call: own page <= ${worst.own} ms, sync call <= ${worst.sync} ms, ${example} (hook round trips); then "${shown}"`;
  });

  await check('sign-in-via-emit', () => {
    ok(hook(['click', PANEL, '#btn-signin']), 'click Sign in');
    waitUntil(textIs('#auth-status', SIGNED_IN), 'signed in', 15_000);
    const src = evalJs(`return document.getElementById('auth-status').dataset.source`);
    expect(src === 'event', `the state came from ${src}, not the fixture-auth event`);
    return `${SIGNED_IN} (from the fixture-auth event)`;
  });

  await check('image-route', () => {
    // #230 (was image-data-uri, #149's workaround): the icon needs the session, so the plugin serves it from a route
    // (#227) that fetches it in Java with the session; the page only sets <img src="x/icon/fixture">.
    ok(hook(['click', PANEL, '#btn-icon']), 'click Load the icon');
    waitUntil(`const i = document.getElementById('icon'); return !!i && i.complete && (i.naturalWidth > 0 || document.getElementById('icon-status').textContent === 'error')`, 'the icon to load', 15_000);
    const img = evalJs(`const i = document.getElementById('icon'); const u = new URL(i.src);
      return {w: i.naturalWidth, h: i.naturalHeight, status: document.getElementById('icon-status').textContent,
        attr: i.getAttribute('src'), protocol: u.protocol, sameOrigin: u.origin === location.origin,
        underPage: i.src.startsWith(new URL('.', location.href).href), routePath: u.pathname.endsWith('/x/icon/fixture')}`);
    expect(img.status === 'loaded' && img.w === 4 && img.h === 4, `icon is ${img.w}x${img.h} (${img.status})`);
    expect(img.protocol === 'http:' && img.sameOrigin && img.underPage && img.routePath,
      `src is not the panel's own route: ${JSON.stringify({ attr: img.attr, protocol: img.protocol, sameOrigin: img.sameOrigin, underPage: img.underPage })}`);
    expect(!img.attr.startsWith('data:'), `src is a data: URI`);
    // The credential stays in Java: nothing the page holds contains it (FakeApi.TOKEN).
    const held = evalJs(`const T = 'fixture-session-token';
      const store = (s) => { const out = []; try { for (let i = 0; i < s.length; i++) { const k = s.key(i); out.push(k + '=' + s.getItem(k)); } } catch (e) {} return out.join(';'); };
      const props = (b) => { if (!b) return ''; const out = []; for (const k of Object.getOwnPropertyNames(b)) { try { const v = b[k]; out.push(k + ':' + (typeof v === 'function' ? '' : String(v))); } catch (e) {} } return out.join(','); };
      return { doc: document.documentElement.outerHTML.includes(T), cookie: document.cookie.includes(T),
        local: store(window.localStorage).includes(T), session: store(window.sessionStorage).includes(T),
        bridges: (props(window._authBridge) + props(window._apiBridge)).includes(T),
        state: window._authBridge.getAuthState().includes(T), signedIn: JSON.parse(window._authBridge.getAuthState()).signedIn }`,
      'what the page holds');
    expect(held.signedIn === true, 'not signed in');
    const leaks = Object.entries(held).filter(([k, v]) => k !== 'signedIn' && v).map(([k]) => k);
    expect(leaks.length === 0, `the session token is in the page's ${leaks.join(', ')}`);
    return `4x4 PNG from ${img.attr} on the panel's own origin, under the page's base (not data:); no session token in the page's document, cookies, storage or bridges (#230, #149)`;
  });

  await check('image-route-signed-out', () => {
    // Signed out, the route answers what the registry does (401) and the image fails.
    ok(hook(['click', PANEL, '#btn-signout']), 'click Sign out');
    waitUntil(textIs('#auth-status', 'signed out'), 'signed out');
    ok(hook(['click', PANEL, '#btn-icon']), 'click Load the icon');
    waitUntil(textIs('#icon-status', 'error'), 'the icon to fail', 15_000);
    const img = evalJs(`const i = document.getElementById('icon'); return {w: i.naturalWidth, attr: i.getAttribute('src')}`);
    expect(img.w === 0, `the icon still shows (${img.w} px wide)`);
    ok(hook(['eval', PANEL, `window.__routeStatus = null; fetch('x/icon/fixture?probe=1', {cache: 'no-store'}).then((r) => { window.__routeStatus = r.status; }, (e) => { window.__routeStatus = String(e); }); return true`]), 'fetch the route');
    waitUntil(`return window.__routeStatus !== null && window.__routeStatus !== undefined`, 'the route to answer', 15_000);
    const status = evalJs(`return window.__routeStatus`);
    expect(status === 401 || status === 403, `the route answered ${status} signed out`);
    return `signed out: ${img.attr} failed to load (icon-status error), the route answered ${status}`;
  });

  await check('route-needs-session-token', async () => {
    // From outside the page (Node, as another local process): the panel's origin without its token is 403, as is a
    // wrong token. Only location.origin is read, never the token.
    const origin = evalJs(`return location.origin`);
    expect(/^http:\/\/127\.0\.0\.1:\d+$/.test(origin), `the page's origin is ${origin}`);
    const statusOf = async (path) => {
      const r = await fetch(origin + path, { redirect: 'manual', signal: AbortSignal.timeout(10_000) });
      await r.arrayBuffer();
      return r.status;
    };
    const plain = await statusOf('/x/icon/fixture');
    const wrong = await statusOf(`/${'A'.repeat(43)}/x/icon/fixture`);
    expect(plain === 403, `without the token the route answered ${plain}`);
    expect(wrong === 403, `with a wrong token the route answered ${wrong}`);
    return `${origin}/x/icon/fixture -> ${plain}, with a wrong token -> ${wrong}`;
  });

  await check('hidden-event-delivered-on-show', async () => {
    ok(hook(['click', PANEL, '#btn-signout']), 'click Sign out');
    waitUntil(textIs('#auth-status', 'signed out'), 'signed out');
    // A person collapsing the panel in TAKX's dock: the hook's hide answers once the panel reports paused (#205).
    const hidden = ok(hook(['hide', PANEL], 20_000), 'hook hide');
    expect(hidden.paused === true && hidden.showing === false, `hook hide: ${JSON.stringify(hidden)}`);
    waitUntil(textIs('#diag-visible', 'false'), 'the page to hear dropDownVisible: false', 10_000);
    const authEvents0 = Number(text('#diag-auth-events'));
    ok(hook(['click', PANEL, '#btn-signin']), 'click Sign in while hidden');
    // Java's side finishes while the panel is hidden; its fixture-auth event is emitted then, and queued (#186).
    waitUntil(`return JSON.parse(window._authBridge.getAuthState()).signedIn === true`, 'Java to finish signing in', 10_000);
    await sleep(700);
    const whileHidden = text('#auth-status');
    expect(whileHidden === 'signed out', `while hidden the page showed ${JSON.stringify(whileHidden)}: the fixture-auth event reached the hidden page`);
    expect(Number(text('#diag-auth-events')) === authEvents0, 'a fixture-auth event reached the hidden page');
    // show answers once the panel has stayed resumed for its settle window, after TAKX's double attach (#205, #213).
    const shown = ok(hook(['show', PANEL], 20_000), 'hook show');
    expect(shown.paused === false && shown.showing === true && shown.settled === true, `hook show: ${JSON.stringify(shown)}`);
    waitUntil(textIs('#auth-status', SIGNED_IN), 'the page to show the sign-in after it is shown again', 15_000);
    await sleep(700); // a second delivery (the double attach) would arrive in this window
    const src = evalJs(`return document.getElementById('auth-status').dataset.source`);
    expect(src === 'event', `the state came from ${src}, not the queued fixture-auth event`);
    const delivered = Number(text('#diag-auth-events')) - authEvents0;
    expect(delivered === 1, `the queued fixture-auth event arrived ${delivered} times, not once`);
    expect(text('#diag-auth-visible') === 'true', 'the queued event arrived before dropDownVisible: true');
    expect(text('#diag-visible') === 'true', 'the page did not hear dropDownVisible: true');
    return `while hidden the page showed "${whileHidden}"; on show the queued fixture-auth event arrived once, after dropDownVisible: true, and the page showed "${SIGNED_IN}" without a re-read (resumes ${hidden.resumes ?? '?'} -> ${shown.resumes ?? '?'})`;
  });

  await check('own-jar', () => {
    // #229's ownJar and deployedJars, from an async bridge method (TakxPlugins refuses the JavaFX thread). The fixture
    // runs on the JavaFX host (#309): the host's jar is deployed, and no shared runtime jar is.
    const jar = basename(process.env.FIXTURE_JAR ?? '');
    const host = `plugin.takx-reactive-javafx-${readFileSync(join(ROOT, 'javafx-host', 'version.txt'), 'utf-8').trim()}.jar`;
    const l = storeList();
    expect(l.own === jar, `ownJar is ${JSON.stringify(l.own)}, not ${jar}`);
    expect(l.deployed.includes(jar), `deployedJars lacks ${jar}: ${l.deployed.join(' ')}`);
    expect(l.deployed.includes(host), `deployedJars lacks ${host}: ${l.deployed.join(' ')}`);
    const shared = l.deployed.filter((j) => j.startsWith('plugin.takx-reactive-runtime'));
    expect(shared.length === 0, `a shared runtime jar is deployed: ${shared.join(' ')}`);
    expect(l.files.length === 0, `store jars already in plugins/: ${l.files.join(' ')}`);
    return `ownJar ${l.own}; deployedJars has it and ${host}, no shared runtime (${l.deployed.length} jars); no store jar in plugins/ yet`;
  });

  await check('install-plugin-yes', async () => {
    expect(dialogsNow().length === 0, 'a modal dialog is already open');
    ok(hook(['click', PANEL, '[data-install="alpha-1.0.0"]']), 'click Install alpha 1.0.0');
    const d = storeDialog('alpha');
    // TAKX's load waits for the answer, so the install's promise hasn't settled; the jar is in the copy's plugins/.
    expect(text(resultSel('alpha-1.0.0')) === 'pending', `before the answer the page shows ${JSON.stringify(text(resultSel('alpha-1.0.0')))}`);
    expect(inCopyPlugins(storeFile('alpha-1.0.0')), `${storeFile('alpha-1.0.0')} is not in the session copy's plugins/`);
    answer('Yes', d);
    waitUntil(startsWith(resultSel('alpha-1.0.0'), 'LOADED_STARTED'), 'LOADED_STARTED', 30_000);
    const l = storeList();
    expect(l.deployed.includes(storeFile('alpha-1.0.0')), `deployedJars lacks ${storeFile('alpha-1.0.0')}`);
    expect(await logHas(startLine('alpha', '1.0.0')), `takx.log has no "${startLine('alpha', '1.0.0')}"`);
    return `dialog ${d.id} "${d.title}" naming ${storeApp('alpha')}, answered Yes: "${text(resultSel('alpha-1.0.0'))}"; deployed; the app logged start()`;
  });

  await check('install-plugin-no', async () => {
    ok(hook(['click', PANEL, '[data-install="bravo-1.0.0"]']), 'click Install bravo 1.0.0');
    const d = storeDialog('bravo');
    answer('No', d);
    waitUntil(startsWith(resultSel('bravo-1.0.0'), 'LOADED_NOT_STARTED'), 'LOADED_NOT_STARTED', 30_000);
    const l = storeList();
    expect(l.deployed.includes(storeFile('bravo-1.0.0')), `deployedJars lacks ${storeFile('bravo-1.0.0')}: a "no" leaves it deployed`);
    expect(inCopyPlugins(storeFile('bravo-1.0.0')), `${storeFile('bravo-1.0.0')} is not in plugins/`);
    expect(!(await logHas(startLine('bravo', '1.0.0'), 1_500)), 'bravo logged start() after a "no"');
    return `answered No: "${text(resultSel('bravo-1.0.0'))}"; deployed, not started`;
  });

  await check('install-pending-timeout', async () => {
    // A 2 s wait: TakxPlugins.load returns PENDING with the dialog still open, the page stays responsive, and once the
    // dialog is answered later() completes (on the EDT; the store hands it to its own thread) and arrives as an event.
    evalJs(`document.getElementById('store').dataset.waitMs = '2000'; return true`, 'set a 2 s wait');
    try {
      const t0 = Date.now();
      ok(hook(['click', PANEL, '[data-install="charlie-1.0.0"]']), 'click Install charlie 1.0.0');
      const d = storeDialog('charlie');
      waitUntil(startsWith(resultSel('charlie-1.0.0'), 'PENDING'), 'PENDING', 15_000);
      const pendingMs = Date.now() - t0;
      const open = dialogsNow();
      expect(open.some((x) => x.id === d.id), `the dialog closed by itself on PENDING: ${JSON.stringify(open)}`);
      expect(text(laterSel('charlie-1.0.0')) === '', 'a final result arrived before the dialog was answered');
      const own = hook(['eval', PANEL, `return document.getElementById('store-list-status') !== undefined`], 10_000);
      ok(own, 'the page while the dialog is open');
      const sync = hook(['eval', PANEL, `return JSON.parse(window._apiBridge.get('/ping')).status`], 10_000);
      expect(ok(sync, 'a sync bridge call while the dialog is open') === 200, `the sync call answered ${sync.stdout}`);
      expect(own.ms < 1_200 && sync.ms < 1_200, `the page took ${own.ms} ms / ${sync.ms} ms while TAKX's dialog was open`);
      answer('Yes', d);
      waitUntil(startsWith(laterSel('charlie-1.0.0'), 'LOADED_STARTED'), "later()'s LOADED_STARTED as a fixture-store event", 30_000);
      expect(await logHas(startLine('charlie', '1.0.0')), `takx.log has no "${startLine('charlie', '1.0.0')}"`);
      return `PENDING after ${pendingMs} ms with the dialog open; page ${own.ms} ms, sync call ${sync.ms} ms meanwhile; answered Yes, later(): "${text(laterSel('charlie-1.0.0'))}"`;
    } finally {
      evalJs(`delete document.getElementById('store').dataset.waitMs; return true`, 'reset the wait');
    }
  });

  await check('replace-loaded-refused', async () => {
    // alpha 1.0.0 is loaded: TAKX can't replace a loaded module, so 1.1.0 is RESTART_REQUIRED without calling TAKX (no
    // dialog, nothing loaded). The store moves the old jar it installed out of plugins/, so the next start finds one.
    ok(hook(['click', PANEL, '[data-install="alpha-1.1.0"]']), 'click Install alpha 1.1.0');
    waitUntil(`const e = document.querySelector('[data-result="alpha-1.1.0"]'); return !!e && e.textContent !== 'pending' && e.textContent !== ''`, 'the update result', 20_000);
    const shown = text(resultSel('alpha-1.1.0'));
    expect(shown.startsWith(`RESTART_REQUIRED (replaced ${storeFile('alpha-1.0.0')})`), `the page shows ${JSON.stringify(shown)}`);
    expect(dialogsNow().length === 0, 'TAKX showed a dialog for a module that is already loaded');
    const l = storeList();
    expect(l.deployed.includes(storeFile('alpha-1.0.0')), 'the loaded alpha 1.0.0 is no longer deployed');
    expect(!l.deployed.includes(storeFile('alpha-1.1.0')), 'alpha 1.1.0 was loaded');
    expect(inCopyPlugins(storeFile('alpha-1.1.0')) && !inCopyPlugins(storeFile('alpha-1.0.0')),
      `plugins/ should hold alpha 1.1.0 only: ${l.files.join(' ')}`);
    expect(!takxLog().includes(startLine('alpha', '1.1.0')), 'alpha 1.1.0 logged start()');
    return `"${shown.slice(0, 220)}"; no dialog; 1.0.0 still deployed, 1.1.0 not; plugins/ has ${l.files.join(' ')}`;
  });

  await check('takx-log-no-error', () => {
    const log = join(process.env.TAKX_HOME ?? '/nonexistent', 'takx.log');
    const t = readFileSync(log, 'utf-8');
    const missing = missingOurLines(t);
    expect(missing.length === 0, `takx.log lacks ${missing.join(' and ')}: the check would see nothing`);
    const lines = ourErrors(t);
    expect(lines.length === 0, `${lines.length} ERROR line(s): ${lines.slice(0, 3).map((l) => l.slice(0, 300)).join(' | ')}`);
    return "the fixture's start() and the runtime's lines are there, none at ERROR in takx.log so far (exit: run.sh checks the session copy)";
  });
}

if (process.argv[2] === '--our-errors') {
  // run.sh, after the session: the same filter over the session's copies of TAKX's logs. Exit 2 when the logs don't
  // hold the fixture's start() line and a runtime line (nothing to judge), 1 on an ERROR line of ours, else 0.
  let n = 0;
  let all = '';
  for (const f of process.argv.slice(3)) {
    let t = '';
    try {
      t = readFileSync(f, 'utf-8');
    } catch {
      continue;
    }
    all += t + '\n';
    for (const l of ourErrors(t)) (n++, console.log(`${basename(f)}: ${l.slice(0, 300)}`));
  }
  const missing = missingOurLines(all);
  if (missing.length > 0) {
    console.log(`the logs lack ${missing.join(' and ')}`);
    process.exit(2);
  }
  process.exit(n === 0 ? 0 : 1);
}

if (!HOOK || !RESULTS) {
  console.error('run inside takx-session.sh (TAKX_REACTIVE_TEST_HOOK and TAKX_REACTIVE_RESULTS_DIR)');
  process.exit(64);
}
await drive();
const failed = checks.filter((c) => c.status !== 'pass').length;
console.log(`${RESULTS_ID}: ${failed === 0 ? 'PASS' : 'FAIL'} ${checks.length - failed}/${checks.length}`);
const doc = { plugin: RESULTS_ID, version: '1', startedAt, finishedAt: new Date().toISOString(), checks };
const file = join(RESULTS, `${RESULTS_ID}.json`);
writeFileSync(`${file}.tmp`, JSON.stringify(doc, null, 2));
renameSync(`${file}.tmp`, file);
process.exit(failed === 0 ? 0 : 1);
