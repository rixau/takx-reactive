#!/usr/bin/env node
// The multi-version fixture (#312) in one isolated TAKX session: plugin A (this checkout's takx-reactive line) and
// plugin B (a pinned earlier line) side by side on the JavaFX host, each with its own runtime copy, driven only from
// outside through each copy's own panel test hook (#306) and TAKX's log. Run by e2e/run.sh as the session's --cmd (or
// inside its --hand-over for the HiDPI scenario); prints one line per check and writes the verdict to
// $TAKX_REACTIVE_RESULTS_DIR/multi-version-e2e.json.
//
//   node mv-e2e.mjs <scenario>     a-first | b-first | both | hidpi
//
// The scenario picks the order the panels open in (the plugins wait for a file named after their plugin id in
// $TAKX_MV_GATE_DIR) and, for hidpi, the 2x checks. Env: TAKX_REACTIVE_TEST_HOOK, TAKX_REACTIVE_RESULTS_DIR (the
// session's), TAKX_HOME (the isolated copy, for its takx.log), TAKX_MV_GATE_DIR, MV_A_LINE and MV_B_LINE (the
// takx-reactive versions plugin A and plugin B were built on), HOOK_CLI (default: this checkout's CLI). DISPLAY is the
// session's private display (xwd reads it for the swatch check).
import { spawnSync } from 'node:child_process';
import { readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..', '..', '..');
const CLI = process.env.HOOK_CLI ?? join(ROOT, 'cli', 'dist', 'index.cjs');
const RESULTS = process.env.TAKX_REACTIVE_RESULTS_DIR;
const HOOK = process.env.TAKX_REACTIVE_TEST_HOOK;
const GATE = process.env.TAKX_MV_GATE_DIR;
const RESULTS_ID = 'multi-version-e2e';
const SCENARIOS = ['a-first', 'b-first', 'both', 'hidpi'];
const scenario = process.argv[2];

const A = 'multi-version-a';
const B = 'multi-version-b';
const LINE = { [A]: process.env.MV_A_LINE, [B]: process.env.MV_B_LINE };
const VARIANT = { [A]: 'a', [B]: 'b' };
/** web/mv.js paints each page's 40 CSS px swatch in its own colour once it knows which copy it is. */
const SWATCH = { [A]: [0xc9, 0x25, 0x71], [B]: [0x1f, 0x8f, 0xc9] };
const SWATCH_CSS_PX = 40;
const SCALE = scenario === 'hidpi' ? 2 : 1;
/** #353: how long nothing may move before the docks count as settled. */
const QUIET_MS = 2_000;

const checks = [];
const startedAt = new Date().toISOString();
const nonce = Math.random().toString(36).slice(2, 10);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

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
const evalIn = (plugin, js, what = `eval in ${plugin}`, timeoutMs) => ok(hook(['eval', plugin, js], timeoutMs), what);
const takxLog = () => {
  try {
    return readFileSync(join(process.env.TAKX_HOME ?? '/nonexistent', 'takx.log'), 'utf-8');
  } catch {
    return '';
  }
};
const lines = (re) => takxLog().split('\n').filter((l) => re.test(l));
const count = (re) => lines(re).length;
/** Waits until `fn()` is truthy (returns it), polling every `every` ms, up to `ms`. */
async function until(fn, ms, what, every = 250) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > ms) throw new Error(`${what}: not within ${ms} ms`);
    await sleep(every);
  }
}
const openGate = (plugin) => writeFileSync(join(GATE, plugin), `${new Date().toISOString()}\n`);
const panelsNow = () => ok(hook(['panels'], 10_000), 'hook panels');
const panelOf = (list, plugin) => list.find((p) => p.plugin === plugin);
const info = (plugin) => JSON.parse(evalIn(plugin, 'return window._mv.info()', `${plugin}'s _mv.info()`));
/**
 * Shows the panel as a click on its dock button does (#205); `hook show` answers once it has held, shown and resumed.
 * A docks right and B left, but TAKX doesn't always keep them apart: two docks in the same moment (`both`) can land in
 * one dock station, one tab over the other, and the covered panel is paused. So a check that needs a panel showing
 * shows it first.
 */
function show(plugin) {
  const r = ok(hook(['show', plugin], 20_000), `hook show ${plugin}`);
  expect(r.showing === true && r.paused === false, `hook show ${plugin}: ${JSON.stringify(r)}`);
  return r;
}

async function check(id, fn) {
  const t0 = Date.now();
  try {
    const detail = await fn();
    checks.push({ id, status: 'pass', detail: String(detail ?? ''), ms: Date.now() - t0 });
  } catch (e) {
    checks.push({ id, status: 'fail', detail: String(e?.message ?? e), ms: Date.now() - t0 });
  }
  console.log(`${checks.at(-1).status.toUpperCase()} ${scenario}/${id}: ${checks.at(-1).detail}`);
  return checks.at(-1).status === 'pass';
}

/**
 * #353: a show or a measurement right after startup waits until no panel's startup guard can still re-dock it
 * (`dockGuarded` false in `hook panels`; plugin B's runtime predates the guard and reports no such field: it never
 * re-docks, and its "panel docked" line in takx.log stands in) and every panel's pause and resume counts, and takx.log's
 * re-dock lines, have held for QUIET_MS.
 */
async function docksSettled(timeoutMs = 30_000) {
  const t0 = Date.now();
  await until(() => count(new RegExp(`${B}: panel docked`)) > 0, timeoutMs, `no "${B}: panel docked" line in takx.log`);
  let last = null;
  let since = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const list = panelsNow();
    const redocks = count(/: panel re-docked: /);
    const state = JSON.stringify([redocks, list.map((p) => [p.plugin, p.panel, p.dockGuarded, p.pauses, p.resumes])]);
    if (state !== last) {
      last = state;
      since = Date.now();
    }
    if (!list.some((p) => p.dockGuarded === true) && Date.now() - since >= QUIET_MS) {
      return { list, detail: `docks settled after ${Date.now() - t0} ms (${redocks} re-dock(s) in takx.log)` };
    }
    await sleep(250);
  }
  throw new Error(`the docks did not settle within ${timeoutMs} ms: ${last}`);
}

/**
 * The swatches on the session's display, in device pixels: `xwd -root` of the private display (TAKX's window is the
 * only one on it), then each page's swatch colour's bounding box. A solid box of SWATCH_CSS_PX x scale device px per
 * side is what a page rendered at that scale paints, whatever the hook's screenshot (the WebView node at its own,
 * unscaled, size) says.
 */
function swatchesOnScreen() {
  const r = spawnSync('xwd', ['-root', '-silent'], { maxBuffer: 256 * 1024 * 1024, timeout: 30_000 });
  if (r.error?.code === 'ENOENT') throw new Error('xwd is not installed (Debian/Ubuntu: x11-apps)');
  expect(r.status === 0 && r.stdout?.length > 100, `xwd -root failed (exit ${r.status}): ${String(r.stderr ?? r.error ?? '').trim()}`);
  const img = parseXwd(r.stdout);
  const boxes = {};
  for (const [plugin, [R, G, Bl]] of Object.entries(SWATCH)) {
    boxes[plugin] = box(img, (r2, g2, b2) => r2 === R && g2 === G && b2 === Bl);
    // What is near the colour, for the failure message (a page painted at another colour depth or blended).
    if (!boxes[plugin]) boxes[`${plugin}~`] = box(img, (r2, g2, b2) => Math.abs(r2 - R) + Math.abs(g2 - G) + Math.abs(b2 - Bl) < 48);
  }
  return { screen: `${img.width}x${img.height}`, boxes, dump: r.stdout };
}

/** The bounding box of the pixels `match` accepts, and how many there are; null for none. */
function box(img, match) {
  let x0 = Infinity, y0 = Infinity, x1 = -1, y1 = -1, n = 0;
  for (let y = 0; y < img.height; y++) {
    for (let x = 0; x < img.width; x++) {
      const [r2, g2, b2] = img.rgb(x, y);
      if (match(r2, g2, b2)) {
        n++;
        if (x < x0) x0 = x;
        if (x > x1) x1 = x;
        if (y < y0) y0 = y;
        if (y > y1) y1 = y;
      }
    }
  }
  return n === 0 ? null : { x: x0, y: y0, w: x1 - x0 + 1, h: y1 - y0 + 1, pixels: n };
}

/** An XWD dump (X11 window dump, ZPixmap, 24 or 32 bits per pixel, TrueColor), as xwd writes it. */
export function parseXwd(buf) {
  const u32 = (i) => buf.readUInt32BE(i * 4);
  const headerSize = u32(0);
  const [format, width, height, byteOrder, bpp, bytesPerLine] = [u32(2), u32(4), u32(5), u32(7), u32(11), u32(12)];
  const masks = [u32(14), u32(15), u32(16)];
  const ncolors = u32(19);
  expect(format === 2, `xwd: pixmap format ${format}, not ZPixmap`);
  expect(bpp === 32 || bpp === 24, `xwd: ${bpp} bits per pixel`);
  const data = headerSize + ncolors * 12;
  const bytes = bpp / 8;
  const shift = (m) => (m === 0 ? 0 : 31 - Math.clz32(m & -m));
  const shifts = masks.map(shift);
  return {
    width,
    height,
    rgb(x, y) {
      const o = data + y * bytesPerLine + x * bytes;
      let p = 0;
      if (byteOrder === 0) for (let i = bytes - 1; i >= 0; i--) p = p * 256 + buf[o + i];
      else for (let i = 0; i < bytes; i++) p = p * 256 + buf[o + i];
      return masks.map((m, i) => ((p & m) >>> 0) >>> shifts[i]);
    },
  };
}

async function drive() {
  // The plugins start with TAKX (--app); each waits for its gate before it creates and docks its panel.
  await check('plugins-started', async () => {
    const started = await until(() => {
      const a = lines(new RegExp(`\\[${A}\\] start\\(\\) #1: `));
      const b = lines(new RegExp(`\\[${B}\\] start\\(\\) #1: `));
      return a.length > 0 && b.length > 0 ? [a[0], b[0]] : null;
    }, 180_000, "both plugins' start() lines in takx.log");
    const out = [];
    for (const [plugin, l] of [[A, started[0]], [B, started[1]]]) {
      const m = /start\(\) #1: takx-reactive runtime (\S+) as (\S+)/.exec(l);
      expect(m, `can't read ${plugin}'s start() line`);
      expect(m[1] === LINE[plugin], `${plugin} runs takx-reactive runtime ${m[1]}, not ${LINE[plugin]}`);
      const pkg = `takxr.multi_version_${VARIANT[plugin]}.runtime.ReactiveRuntime`;
      expect(m[2] === pkg, `${plugin}'s runtime is ${m[2]}, not ${pkg}`);
      out.push(`${plugin}: runtime ${m[1]} as ${m[2]}`);
    }
    expect(LINE[A] !== LINE[B], `both plugins are on ${LINE[A]}`);
    expect(count(/\[multi-version-[ab]\] panel opened/) === 0, 'a panel opened before its gate');
    return out.join('; ');
  });

  await check('open-order', async () => {
    // Past TAKX's startup layout load (#333) before any panel docks: B's runtime predates the re-dock guard.
    await sleep(2_000);
    const opened = (p) => new RegExp(`\\[${p}\\] panel opened`);
    const loaded = (p) => ok(hook(['wait', p], 120_000), `wait for ${p}'s page`);
    let detail;
    if (scenario === 'a-first' || scenario === 'b-first') {
      const [first, second] = scenario === 'a-first' ? [A, B] : [B, A];
      openGate(first);
      loaded(first);
      const list = panelsNow();
      expect(!panelOf(list, second), `${second} has a panel before its gate opened`);
      expect(count(opened(second)) === 0, `${second} opened its panel before its gate`);
      // The first copy has started JavaFX's use and its page runs; then the second copy comes in.
      await sleep(3_000);
      openGate(second);
      loaded(second);
      detail = `${first} opened, its page loaded with ${second} still closed; then ${second} opened and loaded`;
    } else {
      openGate(A);
      openGate(B);
      loaded(A);
      loaded(B);
      detail = 'both gates opened together; both pages loaded';
    }
    const at = (p) => {
      const l = lines(opened(p))[0] ?? '';
      return /(\d\d:\d\d:\d\d[.,]\d{3})/.exec(l)?.[1] ?? '?';
    };
    return `${detail} (panel opened: ${A} ${at(A)}, ${B} ${at(B)})`;
  });

  await check('each-copy-its-own-version', () => {
    const out = [];
    for (const p of [A, B]) {
      const i = info(p);
      expect(i.plugin === p, `${p}'s page reached the bridge of ${i.plugin}`);
      expect(i.runtime === LINE[p] && i.bridge === LINE[p], `${p}: runtime ${i.runtime}, bridge ${i.bridge}, not ${LINE[p]}`);
      expect(i.runtimeClass === `takxr.multi_version_${VARIANT[p]}.runtime.ReactiveRuntime`, `${p}: runtime class ${i.runtimeClass}`);
      const echo = evalIn(p, `return window._mv.echo('${nonce}')`);
      expect(echo === `${p}:${nonce}`, `${p}'s echo: ${echo}`);
      out.push(`${p}: runtime ${i.runtime}, bridge ${i.bridge}, ${i.runtimeClass}`);
    }
    return out.join('; ');
  });

  await check('hook-lists-both', () => {
    const pings = ok(hook(['ping'], 30_000), 'hook ping');
    expect(Array.isArray(pings) && pings.length === 2, `hook ping: ${pings?.length} hooks, not 2`);
    const out = [];
    for (const p of [A, B]) {
      const h = pings.find((x) => x.plugin === p);
      expect(h, `no hook for ${p}: ${JSON.stringify(pings.map((x) => x.plugin))}`);
      expect(h.runtime === LINE[p], `${p}'s hook reports runtime ${h.runtime}, not ${LINE[p]}`);
      expect(JSON.stringify(h.plugins) === JSON.stringify([p]), `${p}'s hook serves ${JSON.stringify(h.plugins)}`);
      out.push(`${p} (runtime ${h.runtime}, ${h.build}, pid ${h.pid})`);
    }
    expect(pings[0].pid === pings[1].pid, 'the two hooks are in different processes');
    const list = panelsNow();
    for (const p of [A, B]) {
      const e = panelOf(list, p);
      expect(e && e.loaded === true && e.compatible !== false, `${p} in hook panels: ${JSON.stringify(e)}`);
    }
    return `two hooks in one TAKX: ${out.join(', ')}; hook panels lists both, loaded`;
  });

  await check('docks-settled-each-shows', async () => {
    const settled = await docksSettled();
    const was = [A, B].map((p) => `${p} ${panelOf(settled.list, p)?.paused === false ? 'showing' : 'paused'}`).join(', ');
    show(A);
    show(B);
    const list = panelsNow();
    for (const p of [A, B]) expect(panelOf(list, p)?.loaded === true, `${p}: ${JSON.stringify(panelOf(list, p))}`);
    const layout = panelOf(list, A)?.paused === false
      ? 'side by side, both showing'
      : `in one dock station (showing ${B} paused ${A}: TAKX put both docks together)`;
    const guarded = settled.list.map((p) => `${p.plugin} dockGuarded=${p.dockGuarded ?? 'n/a'}`).join(', ');
    return `${settled.detail}; then ${was}; each shows on request; ${layout}; ${guarded}`;
  });

  await check('console-attribution', async () => {
    const list = panelsNow();
    const out = [];
    for (const p of [A, B]) {
      evalIn(p, `console.log('mv-console-${nonce}-from-${p}'); return true`);
      const panel = panelOf(list, p).panel;
      const tag = `[console:${p}/${panel}]`;
      const l = await until(() => lines(new RegExp(`mv-console-${nonce}-from-${p}`))[0], 10_000, `${p}'s console line in takx.log`);
      expect(l.includes(`${tag} mv-console-${nonce}-from-${p}`), `${p}'s console line is not tagged ${tag}: ${l.slice(0, 200)}`);
      const ready = lines(new RegExp(`mv-page ${p} ready`));
      expect(ready.length > 0 && ready.every((x) => x.includes(tag)), `${p}'s page-load console line is not tagged ${tag}`);
      out.push(`${tag} for its eval and page-load lines`);
    }
    const unknown = count(/console:unknown/);
    expect(unknown === 0, `${unknown} console:unknown line(s) in takx.log`);
    return `${out.join('; ')}; no console:unknown in takx.log`;
  });

  // A to B (and back) through the host event bus, across the two runtime copies (#305).
  const inboxCheck = async (from, to, tag) => {
    // Showing: an event for a paused panel is queued for its show (#186), which is not what this checks.
    show(to);
    const topic = `${to}/inbox/mv`;
    const payload = { n: `${nonce}-${tag}`, from };
    const r = evalIn(from, `return window._takx.publishHostEvent(${JSON.stringify(topic)}, ${JSON.stringify(JSON.stringify(payload))})`);
    expect(r === 'true', `${from} publishing on ${topic}: ${r}`);
    const got = await until(
      () => evalIn(to, `return (window.__mv.inbox || []).find((e) => JSON.stringify(e).includes(${JSON.stringify(payload.n)})) || null`),
      10_000, `${to} to receive ${from}'s event`);
    expect(got.from === from && got.self === false && got.topic === topic, `${to} received ${JSON.stringify(got)}`);
    return got;
  };
  await check('a-to-b-inbox', async () => {
    const ab = await inboxCheck(A, B, 'ab');
    const ba = await inboxCheck(B, A, 'ba');
    const refused = evalIn(A, `return window._takx.publishHostEvent('${B}/other', '{}')`);
    expect(String(refused).startsWith('refused:namespace'), `A publishing on ${B}/other: ${refused}`);
    return `A -> ${ab.topic} arrived in B with from: ${ab.from}, panel: ${ab.panel}, self: ${ab.self}; B -> A likewise (from: ${ba.from}); A on ${B}/other: ${refused}`;
  });

  await check('swatches-render-at-scale', async () => {
    const want = SWATCH_CSS_PX * SCALE;
    const out = [];
    for (const p of [A, B]) {
      show(p);
      await until(() => evalIn(p, `return !!(window.__mv && window.__mv.info) && getComputedStyle(document.getElementById('swatch')).backgroundColor !== 'rgba(0, 0, 0, 0)'`), 10_000, `${p}'s swatch`);
      // The page painting its swatch and those pixels reaching the display are not one step (WebKit renders on the next
      // pulse, then the JFXPanel copies the frame into Swing, which repaints on the EDT): look again for up to 10 s.
      let s;
      await until(() => {
        s = swatchesOnScreen(); // throws (fails the check) when the display can't be read at all
        return s.boxes[p]?.w === want && s.boxes[p]?.h === want;
      }, 10_000, `${p}'s swatch at full size on the display`, 500).catch((e) => {
        if (!s) throw e;
      });
      // The dump stays with the session's results (never printed or uploaded: it is TAKX's screen) when the check fails.
      const keep = (why) => {
        writeFileSync(join(RESULTS, `${scenario}-${p}-screen.xwd`), s.dump);
        return `${why} (near colours: ${JSON.stringify(s.boxes)}; dump: ${scenario}-${p}-screen.xwd in the results)`;
      };
      const b = s.boxes[p];
      if (!b) throw new Error(keep(`${p}'s swatch is not on the ${s.screen} screen`));
      if (!(b.w === want && b.h === want && b.pixels === want * want)) {
        throw new Error(keep(`${p}'s swatch is ${b.w}x${b.h} device px (${b.pixels} px), not a solid ${want}x${want}`));
      }
      const dpr = evalIn(p, `return [window.devicePixelRatio, matchMedia('(resolution: ${SCALE}dppx)').matches, window.innerWidth]`);
      expect(dpr[0] === SCALE && dpr[1] === true, `${p}: devicePixelRatio ${dpr[0]}, resolution ${SCALE}dppx ${dpr[1]}`);
      const shot = ok(hook(['screenshot', p, join(RESULTS, `${scenario}-${p}.png`)], 30_000), `hook screenshot ${p}`);
      out.push(`${p}: ${b.w}x${b.h} device px at (${b.x},${b.y}) on the ${s.screen} display, devicePixelRatio ${dpr[0]}, hook screenshot ${shot?.width ?? '?'}x${shot?.height ?? '?'} (CSS px, innerWidth ${dpr[2]})`);
    }
    return `${SWATCH_CSS_PX} CSS px swatches at ${SCALE}x: ${out.join('; ')}`;
  });

  if (scenario === 'hidpi') {
    await check('glass-scale-set-once', () => {
      // The JavaFX host's once-per-process setup (#301, #155): Java2D at 2 (-Dsun.java2d.uiScale=2) and no GTK scale, so
      // it sets glass.gtk.uiScale before the toolkit starts, once for the process, whichever copy opened first.
      const set = lines(/glass\.gtk\.uiScale/);
      const host = set.filter((l) => l.includes('[takx-reactive-javafx]') && /set -Dglass\.gtk\.uiScale=2(\.0)?\b/.test(l));
      expect(host.length === 1, `${host.length} host line(s) setting glass.gtk.uiScale`);
      expect(set.length === 1, `${set.length} takx.log line(s) name glass.gtk.uiScale: ${set.map((l) => l.slice(-160)).join(' | ')}`);
      return `one line in takx.log: ${host[0].slice(host[0].indexOf('[takx-reactive-javafx]'), host[0].indexOf('[takx-reactive-javafx]') + 120)}`;
    });
  }

  await check('restart-a-while-b-stays', async () => {
    show(B);
    const before = evalIn(B, 'return {loadedAt: window.__mv.loadedAt, ready: window.__mv.ready}');
    const bPanel = panelOf(panelsNow(), B);
    const r = evalIn(A, 'return window._mv.restartPlugin()');
    expect(r === 'scheduled', `A's restartPlugin: ${r}`);
    const destroyed = new RegExp(`\\[${A}\\] panel destroyed`);
    const reopened = () => count(new RegExp(`\\[${A}\\] panel opened`)) >= 2;
    const t0 = Date.now();
    let down = 0, absent = false, worst = 0, i = 0;
    const failures = [];
    while (!reopened()) {
      expect(Date.now() - t0 < 60_000, `A did not come back within 60 s (destroyed: ${count(destroyed)})`);
      const isDown = count(destroyed) > 0;
      const e = hook(['eval', B, `return window._mv.echo('during-${i}')`], 5_000);
      if (e.status !== 0 || JSON.parse(e.stdout || 'null') !== `${B}:during-${i}`) failures.push(`#${i}: exit ${e.status} ${e.stderr.slice(-120)}`);
      worst = Math.max(worst, e.ms);
      if (isDown && !reopened()) {
        down++;
        if (!absent && !panelOf(panelsNow(), A)) absent = true;
      }
      i++;
      if (!isDown) await sleep(250);
    }
    expect(failures.length === 0, `B's bridge failed during A's restart: ${failures.join('; ')}`);
    expect(down >= 2, `only ${down} call(s) to B while A was down`);
    expect(absent, "hook panels never showed A's panel gone");
    await until(() => count(new RegExp(`\\[${A}\\] restart: started`)) === 1, 20_000, "A's 'restart: started' line");
    ok(hook(['wait', A, '--until', 'return !!(window.__mv && window.__mv.info && window.__mv.info.starts === 2)'], 60_000), "A's new page");
    const after = evalIn(B, 'return {loadedAt: window.__mv.loadedAt, ready: window.__mv.ready}');
    expect(after.loadedAt === before.loadedAt && after.ready === before.ready, `B's page reloaded or was re-injected: ${JSON.stringify(before)} -> ${JSON.stringify(after)}`);
    const bAfter = panelOf(panelsNow(), B);
    // Open the whole time: the same page and panel (no reload, no re-injection). Whether A's new dock went over it is
    // TAKX's layout (reported, not required).
    expect(bAfter && bAfter.loaded === true && bAfter.injections === bPanel.injections, `B's panel: ${JSON.stringify(bPanel)} -> ${JSON.stringify(bAfter)}`);
    const echo = evalIn(B, `return window._mv.echo('after-${nonce}')`);
    expect(echo === `${B}:after-${nonce}`, `B's echo after: ${echo}`);
    return `A stopped and started through TAKX's app instance (same plugin instance and runtime copy: its only panel destroyed, a new one set up); ${i} calls to B's bridge, ${down} of them while A was down (A absent from hook panels), all answered (slowest ${worst} ms); B's page neither reloaded nor re-injected (${bAfter.paused ? 'now behind A\'s new dock' : 'still showing'}); B answers after`;
  });

  await check('after-restart', async () => {
    await docksSettled();
    const i = info(A);
    expect(i.starts === 2 && i.runtime === LINE[A], `A's new page: ${JSON.stringify(i)}`);
    const ab = await inboxCheck(A, B, 'after-ab');
    const ba = await inboxCheck(B, A, 'after-ba');
    const pings = ok(hook(['ping'], 30_000), 'hook ping');
    expect(pings.length === 2 && [A, B].every((p) => pings.some((h) => h.plugin === p)), `hook ping after: ${JSON.stringify(pings.map((h) => h.plugin))}`);
    const unknown = count(/console:unknown/);
    expect(unknown === 0, `${unknown} console:unknown line(s)`);
    const readyA = lines(new RegExp(`mv-page ${A} ready`));
    expect(readyA.length >= 2 && readyA.every((l) => l.includes(`[console:${A}/`)), `A's page-load lines after the restart: ${readyA.length}`);
    return `A's new panel (start() #2) answers; A -> B (from: ${ab.from}) and B -> A (from: ${ba.from}) events again; hook ping lists both; A's new page's console lines tagged ${A}, no console:unknown`;
  });

  await check('takx-log-no-error', () => {
    const t = takxLog();
    const bad = t.split('\n').filter((l) => / (ERROR|SEVERE|FATAL) /.test(l) && /multi-version|takx-reactive|dev\.atakreactive|takxr\./.test(l));
    expect(/\(takx-reactive-runtime:\d+\)/.test(t), 'no takx-reactive-runtime line in takx.log (the check would see nothing)');
    expect(bad.length === 0, `${bad.length} ERROR line(s): ${bad.slice(0, 3).map((l) => l.slice(0, 200)).join(' | ')}`);
    return 'no ERROR line from the runtimes, the JavaFX host or the plugins';
  });
}

if (!HOOK || !RESULTS || !GATE || !LINE[A] || !LINE[B] || !SCENARIOS.includes(scenario)) {
  console.error(`usage: run inside takx-session.sh (TAKX_REACTIVE_TEST_HOOK, TAKX_REACTIVE_RESULTS_DIR) with TAKX_MV_GATE_DIR, MV_A_LINE, MV_B_LINE: mv-e2e.mjs ${SCENARIOS.join('|')}`);
  process.exit(64);
}
await drive();
const failed = checks.filter((c) => c.status !== 'pass').length;
console.log(`${RESULTS_ID} ${scenario}: ${failed === 0 ? 'PASS' : 'FAIL'} ${checks.length - failed}/${checks.length}`);
const doc = { plugin: RESULTS_ID, version: '1', scenario, startedAt, finishedAt: new Date().toISOString(), checks };
const file = join(RESULTS, `${RESULTS_ID}.json`);
writeFileSync(`${file}.tmp`, JSON.stringify(doc, null, 2));
renameSync(`${file}.tmp`, file);
process.exit(failed === 0 ? 0 : 1);
