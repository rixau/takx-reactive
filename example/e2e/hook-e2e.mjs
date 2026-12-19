#!/usr/bin/env node
// End-to-end test of the example plugin driven ONLY from outside, through the dev runtime's panel test hook (#150):
// every step is a `takx-reactive hook ...` command (or, for the token check, a raw request on the hook's socket). The
// plugin runs none of its own checks (`--checks none`). Run by example/e2e/run-hook-e2e.sh as an isolated session's
// --cmd; writes its verdict to $TAKX_REACTIVE_RESULTS_DIR/hook-e2e.json (the session's results channel).
//
//   node example/e2e/hook-e2e.mjs                    the hook drives the panel (dev runtime)
//   node example/e2e/hook-e2e.mjs --expect-refused   a release runtime: no hook, and TAKX's log says it refused
//
// Env: TAKX_REACTIVE_TEST_HOOK (the session sets it), TAKX_REACTIVE_RESULTS_DIR, TAKX_SESSION_DIR, TAKX_HOME (the
// isolated copy, for its takx.log), HOOK_CLI (default: this checkout's cli/dist/index.cjs).
import { spawnSync } from 'node:child_process';
import { readFileSync, renameSync, statSync, writeFileSync } from 'node:fs';
import { connect } from 'node:net';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const CLI = process.env.HOOK_CLI ?? join(ROOT, 'cli', 'dist', 'index.cjs');
const RESULTS = process.env.TAKX_REACTIVE_RESULTS_DIR;
const HOOK = process.env.TAKX_REACTIVE_TEST_HOOK;
const OUT = process.env.TAKX_SESSION_DIR ?? '.';
const PLUGIN = 'takx-reactive-example';
const PANEL = `${PLUGIN}/web`;
/** The example's own hook (#306): each dev runtime copy opens one in <dir>/plugins/<plugin id>/. */
const MY_HOOK = HOOK && join(HOOK, 'plugins', PLUGIN);
const EXPECT_REFUSED = process.argv.includes('--expect-refused');
const RESULTS_ID = 'hook-e2e';

const checks = [];
const startedAt = new Date().toISOString();

/** One `takx-reactive hook` command; resolves to {status, stdout, stderr, ms}. Bounded by its own timeout. */
function hook(args, timeoutMs = 30_000) {
  const t0 = Date.now();
  const r = spawnSync(process.execPath, [CLI, 'hook', ...args, '--timeout', String(timeoutMs)], {
    encoding: 'utf-8',
    timeout: timeoutMs + 15_000,
    env: { ...process.env, TAKX_REACTIVE_NO_UPDATE_CHECK: '1' },
  });
  return { status: r.status, stdout: (r.stdout ?? '').trim(), stderr: (r.stderr ?? '').trim(), ms: Date.now() - t0 };
}
const value = (r) => (r.status === 0 && r.stdout !== '' ? JSON.parse(r.stdout) : undefined);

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
function expect(cond, what) {
  if (!cond) throw new Error(what);
}
function ok(r, what) {
  expect(r.status === 0, `${what}: exit ${r.status}: ${r.stderr.split('\n').slice(-2).join(' | ')}`);
  return value(r);
}

/** A raw request on the hook's socket, outside the CLI: proves the hook itself refuses a wrong token. */
function raw(socket, line) {
  return new Promise((resolve, reject) => {
    const s = connect(socket);
    let buf = '';
    const timer = setTimeout(() => (s.destroy(), reject(new Error('no answer in 10 s'))), 10_000);
    s.setEncoding('utf-8');
    s.on('connect', () => s.write(line + '\n'));
    s.on('data', (d) => {
      buf += d;
      if (buf.includes('\n')) (clearTimeout(timer), s.destroy(), resolve(JSON.parse(buf.slice(0, buf.indexOf('\n')))));
    });
    s.on('error', (e) => (clearTimeout(timer), reject(e)));
  });
}

async function driveThroughTheHook() {
  await check('hook-panel-ready', () => {
    const r = ok(hook(['wait', PANEL], 120_000), 'wait for the panel');
    expect(r.loaded === true, `not loaded: ${JSON.stringify(r)}`);
    return `loaded ${r.location}`;
  });
  await check('hook-dir-private', () => {
    // #306: the example's runtime copy has its own hook, in <dir>/plugins/<plugin id>/; every level is private.
    const mode = (p) => (statSync(p).mode & 0o777).toString(8);
    const state = JSON.parse(readFileSync(join(MY_HOOK, 'hook.json'), 'utf-8'));
    for (const d of [HOOK, join(HOOK, 'plugins'), MY_HOOK]) expect(mode(d) === '700', `${d} mode ${mode(d)}`);
    expect(mode(join(MY_HOOK, 'hook.json')) === '600', `hook.json mode ${mode(join(MY_HOOK, 'hook.json'))}`);
    expect(mode(state.socket) === '600', `socket mode ${mode(state.socket)}`);
    expect(state.build === 'dev', `build ${state.build}`);
    expect(state.plugin === PLUGIN, `plugin ${state.plugin}`);
    return `${MY_HOOK} 700, hook.json and socket 600, runtime ${state.runtime} pid ${state.pid}`;
  });
  await check('hook-panels', () => {
    const list = ok(hook(['panels']), 'panels');
    const p = list.find((x) => x.plugin === 'takx-reactive-example' && x.panel === 'web');
    expect(p, `no takx-reactive-example/web in ${JSON.stringify(list)}`);
    expect(p.loaded && p.compatible, JSON.stringify(p));
    return `${list.length} panel(s); example/web bridges ${p.bridges.join(',')}, zoom ${p.zoom}`;
  });
  await check('hook-eval', () => {
    // The bridge is injected before React has rendered: wait for the heading like any test would.
    ok(hook(['wait', PANEL, '--selector', 'h1'], 15_000), 'wait for the heading');
    const t = ok(hook(['eval', PANEL, "return document.querySelector('h1').textContent"]), 'eval');
    expect(t === 'takx-reactive example', `h1 is ${JSON.stringify(t)}`);
    const o = ok(hook(['eval', PANEL, 'return {bridge: typeof window._takx, panel: typeof window._takxPanel, n: [1, 2]}']), 'eval object');
    expect(JSON.stringify(o) === '{"bridge":"object","panel":"object","n":[1,2]}', JSON.stringify(o));
    return 'h1 and an object came back as JSON';
  });
  await check('hook-eval-promise', () => {
    const v = ok(hook(['eval', PANEL, 'return new Promise(r => setTimeout(() => r(location.protocol), 50))']), 'promise');
    expect(v === 'http:', JSON.stringify(v));
    return 'awaited';
  });
  await check('hook-click-and-wait', () => {
    ok(hook(['click', PANEL, '#nav-settings']), 'click Settings');
    ok(hook(['wait', PANEL, '--selector', '#settings-callsign'], 15_000), 'wait for the Settings page');
    const cur = ok(hook(['eval', PANEL, "return document.getElementById('nav-settings').getAttribute('aria-current')"]), 'aria-current');
    expect(cur === 'page', `aria-current ${cur}`);
    return 'Settings page shown after a click';
  });
  await check('hook-text', () => {
    const r = hook(['text', PANEL, '#nav-settings', '--raw']);
    expect(r.status === 0 && r.stdout === 'Settings', `${r.status} ${JSON.stringify(r.stdout)} ${r.stderr}`);
    return r.stdout;
  });
  await check('hook-fill', () => {
    const v = ok(hook(['fill', PANEL, '#settings-callsign', 'HOOK-E2E']), 'fill');
    expect(v === 'HOOK-E2E', JSON.stringify(v));
    // React re-rendered with the new state: the controlled input keeps the value after a re-render tick.
    const after = ok(hook(['eval', PANEL, "return new Promise(r => setTimeout(() => r(document.getElementById('settings-callsign').value), 100))"]), 'read back');
    expect(after === 'HOOK-E2E', JSON.stringify(after));
    return 'controlled input took the value';
  });
  await check('hook-screenshot', () => {
    const file = join(OUT, 'hook-e2e-settings.png');
    const r = ok(hook(['screenshot', PANEL, file]), 'screenshot');
    const head = readFileSync(file).subarray(0, 4);
    expect(head.equals(Buffer.from([0x89, 0x50, 0x4e, 0x47])), `not a PNG: ${head.toString('hex')}`);
    return `${r.width}x${r.height} ${file}`;
  });
  await check('hook-js-error', () => {
    const r = hook(['eval', PANEL, "throw new Error('e2e boom')"]);
    expect(r.status === 1 && r.stderr.includes('js-error: Error: e2e boom'), `${r.status} ${r.stderr}`);
    return 'js-error with the message';
  });
  await check('hook-timeout-bounded', () => {
    const r = hook(['eval', PANEL, 'return new Promise(() => {})'], 1500);
    expect(r.status === 1 && r.stderr.includes('timeout'), `${r.status} ${r.stderr}`);
    expect(r.ms < 12_000, `took ${r.ms} ms`);
    return `timeout after ${r.ms} ms`;
  });
  await check('hook-no-panel', () => {
    const r = hook(['eval', 'nobody', 'return 1'], 3000);
    expect(r.status === 1 && r.stderr.includes('no-panel'), `${r.status} ${r.stderr}`);
    return 'named';
  });
  await check('hook-wrong-token-refused', async () => {
    const state = JSON.parse(readFileSync(join(MY_HOOK, 'hook.json'), 'utf-8'));
    const a = await raw(state.socket, JSON.stringify({ token: 'x'.repeat(43), op: 'panels' }));
    expect(a.ok === false && a.error === 'unauthorized', JSON.stringify(a));
    return 'unauthorized';
  });
  await check('hook-hide-show', () => {
    // #205: collapse the panel to its dock button and bring it back, as a click on TAKX's dock does. Same page after.
    const visible = "return window._takxPanel.isVisible()";
    const h = ok(hook(['hide', PANEL], 20_000), 'hide');
    expect(h.changed === true && h.showing === false && h.paused === true, `hide: ${JSON.stringify(h)}`);
    const listed = ok(hook(['panels']), 'panels').find((x) => x.plugin === 'takx-reactive-example' && x.panel === 'web');
    expect(listed?.paused === true, `panels while hidden: ${JSON.stringify(listed)}`);
    expect(ok(hook(['eval', PANEL, visible]), 'visibility while hidden') === false, 'the page was not told it is hidden');
    const again = ok(hook(['hide', PANEL], 20_000), 'hide again');
    expect(again.changed === false && again.pauses === h.pauses, `hide again: ${JSON.stringify(again)}`);
    const s = ok(hook(['show', PANEL], 20_000), 'show');
    expect(s.changed === true && s.showing === true && s.paused === false, `show: ${JSON.stringify(s)}`);
    expect(s.resumes > h.resumes, `resumes ${h.resumes} -> ${s.resumes}`);
    expect(ok(hook(['eval', PANEL, visible]), 'visibility after show') === true, 'the page was not told it is visible');
    const kept = ok(hook(['eval', PANEL, "return document.getElementById('settings-callsign').value"]), 'state kept');
    expect(kept === 'HOOK-E2E', `the page lost its state (reloaded?): ${JSON.stringify(kept)}`);
    return `hidden (pauses ${h.pauses}), shown (resumes ${h.resumes} -> ${s.resumes}); page kept its state`;
  });
  await check('hook-dialogs-none', () => {
    // #228: no modal dialog is open in a TAKX at rest; answering one that never opens fails in bounded time.
    const listed = ok(hook(['dialogs']), 'dialogs');
    expect(Array.isArray(listed) && listed.length === 0, `dialogs: ${JSON.stringify(listed)}`);
    const r = hook(['answer', 'Yes', '--text', 'Do you want to start these plugin(s)'], 1500);
    expect(r.status === 1 && r.stderr.includes('no-dialog'), `${r.status} ${r.stderr}`);
    expect(r.ms < 12_000, `took ${r.ms} ms`);
    return `[]; answer: no-dialog after ${r.ms} ms`;
  });
  await check('hook-back-home', () => {
    ok(hook(['click', PANEL, '#nav-home']), 'click Home');
    ok(hook(['wait', PANEL, '--selector', '#home-status'], 15_000), 'Home shown');
    return 'Home shown';
  });
}

async function expectRefused() {
  await check('release-runtime-refuses-hook', async () => {
    const log = join(process.env.TAKX_HOME ?? '/nonexistent', 'takx.log');
    const line = 'TAKX_REACTIVE_TEST_HOOK is set but this runtime is a release build';
    let text = '';
    for (let i = 0; i < 240 && !text.includes(line); i++) {
      try {
        text = readFileSync(log, 'utf-8');
      } catch {
        /* not yet */
      }
      if (!text.includes(line)) await new Promise((r) => setTimeout(r, 500));
    }
    expect(text.includes(line), `no refusal line in ${log}`);
    const r = hook(['panels'], 3000);
    expect(r.status === 2, `hook answered: ${r.status} ${r.stdout} ${r.stderr}`);
    let entries = [];
    try {
      entries = (await import('node:fs')).readdirSync(HOOK);
    } catch {
      /* gone is fine too */
    }
    expect(entries.length === 0, `the hook dir holds ${entries.join(', ')}`);
    return 'refused in the log; no socket, no hook.json; the client exits 2';
  });
}

if (!HOOK || !RESULTS) {
  console.error('run inside takx-session.sh (TAKX_REACTIVE_TEST_HOOK and TAKX_REACTIVE_RESULTS_DIR)');
  process.exit(64);
}
await (EXPECT_REFUSED ? expectRefused() : driveThroughTheHook());
const doc = { plugin: RESULTS_ID, version: '1', startedAt, finishedAt: new Date().toISOString(), checks };
const file = join(RESULTS, `${RESULTS_ID}.json`);
writeFileSync(`${file}.tmp`, JSON.stringify(doc, null, 2));
renameSync(`${file}.tmp`, file);
process.exit(checks.every((c) => c.status === 'pass') ? 0 : 1);
