import { writeFileSync } from 'node:fs';
import { isAbsolute, resolve } from 'node:path';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { findHook, findHookFor, findHooks, HOOK_ENV, HookRouting, HookUnreachable, parseTarget, request, type HookAnswer } from '../hook/client';

/**
 * `takx-reactive hook`: drives a takx-reactive panel from outside TAKX through the dev runtime's panel test hook
 * (#150), for end-to-end tests: no test code in the plugin. Prints the answer's value as JSON on stdout.
 */
const OPS = ['ping', 'panels', 'wait', 'eval', 'click', 'text', 'fill', 'screenshot', 'hide', 'show', 'dialogs', 'answer'] as const;
type Op = (typeof OPS)[number];
/** Positionals after the op: the target (if any; `optional` may be left out), then the op's own. */
const ARITY: Record<Op, { target: boolean | 'optional'; args: string[] }> = {
  ping: { target: 'optional', args: [] },
  panels: { target: false, args: [] },
  wait: { target: true, args: [] },
  eval: { target: true, args: ['script'] },
  click: { target: true, args: ['selector'] },
  text: { target: true, args: ['selector'] },
  fill: { target: true, args: ['selector', 'value'] },
  screenshot: { target: true, args: ['file'] },
  hide: { target: true, args: [] },
  show: { target: true, args: [] },
  dialogs: { target: false, args: [] },
  answer: { target: false, args: ['button'] },
};
/** #228: the flags that pick a dialog, as the request's fields. */
const DIALOG_FLAGS = { dialog: 'dialog', title: 'title', text: 'text' } as const;
const DEFAULT_TIMEOUT_MS = 30_000;
/** Exit code when no hook answers (as opposed to 1, an operation that failed). */
export const EXIT_NO_HOOK = 2;

export const hook = defineCommand({
  name: 'hook',
  summary: 'Drive a panel from a test through the dev runtime panel test hook',
  usage: [
    'hook ping [<plugin>]',
    'hook panels',
    'hook wait <plugin>[/<panel>] [--selector <css> | --until <js>]',
    'hook eval <plugin>[/<panel>] <js function body>',
    'hook click | text <plugin>[/<panel>] <css selector>',
    'hook fill <plugin>[/<panel>] <css selector> <value>',
    'hook screenshot <plugin>[/<panel>] <file.png>',
    'hook hide | show <plugin>[/<panel>]',
    'hook dialogs [--wait] [--dialog <id>] [--title <text>] [--text <text>]',
    'hook answer <button label> [--dialog <id>] [--title <text>] [--text <text>]',
  ],
  flags: {
    hook: { type: 'path', value: '<dir>', description: `The session's hook directory, or one plugin's hook directory in it (default: $${HOOK_ENV})` },
    timeout: { type: 'string', value: '<ms>', description: `Give up after this long (default ${DEFAULT_TIMEOUT_MS}), waiting for the hook included` },
    selector: { type: 'string', value: '<css>', description: 'wait: until an element matches' },
    until: { type: 'string', value: '<js>', description: 'wait: until this function body returns a truthy value' },
    raw: { type: 'boolean', description: 'Print a string value as is, not as JSON' },
    json: { type: 'boolean', description: 'Print the whole answer ({ok, value} or {ok, error, message})' },
    'allow-unsettled': { type: 'boolean', description: 'hide/show: exit 0 on an answer that had not settled by the deadline' },
    'allow-open': { type: 'boolean', description: 'answer: exit 0 when the dialog was still open after the press (closed: false)' },
    dialog: { type: 'string', value: '<id>', description: 'dialogs/answer: the dialog with this id (from `hook dialogs`)' },
    title: { type: 'string', value: '<text>', description: "dialogs/answer: dialogs whose title contains this" },
    text: { type: 'string', value: '<text>', description: "dialogs/answer: dialogs whose message contains this" },
    wait: { type: 'boolean', description: 'dialogs: wait until at least one (matching) dialog is open' },
  },
  maxPositionals: 4,
  details: [
    'Needs a TAKX running the dev runtime (takx-runtime-dev) started with',
    `${HOOK_ENV}=<dir> (or -Dtakx.reactive.testHook=<dir>); scripts/takx-session.sh sets it for its TAKX`,
    'and passes it to --cmd and --hand-over commands. A release runtime refuses it.',
    'Each plugin bundles its own runtime, and each dev runtime opens its own hook, in',
    '<dir>/plugins/<plugin id>/ (#306). A request for a panel goes to the hook of its plugin, waiting',
    'for it (the hook opens with the plugin\'s first panel); a plugin no hook has is no-panel at the',
    'deadline, one that two hooks have is ambiguous-hook (pass --hook <dir>/plugins/<id>). panels lists',
    'the panels of every hook; ping prints every hook\'s answer, or with a plugin that plugin\'s hook\'s.',
    'dialogs and answer go through any one hook: the dialogs are TAKX\'s, not a plugin\'s.',
    'Panels are named by plugin id and panel name, as `hook panels` lists them; the panel may be left',
    'out when the plugin has one. eval runs a function body in the page (`return document.title`), awaits',
    'a promise, and prints the value as JSON. click, text and fill wait for the element first.',
    'panels lists each panel with its state: paused (off screen, or paused by its plugin), how many',
    'times it has paused and resumed, and dockGuarded (ReactiveDocking may still re-dock it after',
    "TAKX's startup layout load, which brings it to the front of its side: wait for false before a show).",
    "hide collapses the panel to its dock button and show brings it back, as a click on TAKX's dock",
    'does (the panel must have been docked with ReactiveDocking). Each answers once the panel reports',
    'paused or resumed and has settled, printing the panel with showing, paused, changed (false',
    'when it already was) and settled. settled is false when the deadline came before the state had',
    'held long enough (it may still be in TAKX\'s transient first attach): the panel is printed, but',
    'the exit is 1 unless --allow-unsettled.',
    "dialogs lists the open modal Swing dialogs (TAKX's own, such as its \"start these plugins?\" dialog,",
    'or a plugin\'s): id, title, text, buttons. answer waits until exactly one open modal dialog matches',
    '--dialog/--title/--text and has an enabled button with exactly that label, presses it, waits for',
    'the dialog to close, and prints the dialog with button and closed. closed false (still open at the',
    'end) is printed but exits 1 unless --allow-open. A password field reads as masked.',
    'Both run on the EDT; JavaFX dialogs are not seen. The hook never answers a dialog by itself.',
    `Exit 0 on success; 1 when the operation fails (its error code on stderr, no-panel and ambiguous-hook`,
    `included); ${EXIT_NO_HOOK} when no hook answers, or the plugin's own hook (or a shared one) could not open, even`,
    'while other plugins\' hooks answer.',
  ],
  async run({ flags, positionals, cwd, env, log }) {
    const [opName, ...rest] = positionals;
    if (!opName) throw new UsageError(`Name an operation: ${OPS.join(', ')}.`);
    if (!(OPS as readonly string[]).includes(opName)) throw new UsageError(`Unknown operation "${opName}" (${OPS.join(', ')}).`);
    const op = opName as Op;
    const spec = ARITY[op];
    const want = (spec.target === true ? 1 : 0) + spec.args.length;
    if (rest.length !== want && !(spec.target === 'optional' && rest.length === want + 1)) {
      const t = spec.target === true ? '<plugin>[/<panel>]' : spec.target === 'optional' ? '[<plugin>]' : '';
      throw new UsageError(`hook ${op} takes ${t}${spec.args.map((a) => ` <${a}>`).join('')}`.trimEnd() + '.');
    }
    const hasTarget = spec.target === true || (spec.target === 'optional' && rest.length > want);
    if ((flags.selector !== undefined || flags.until !== undefined) && op !== 'wait') {
      throw new UsageError('--selector and --until are for wait.');
    }
    if (flags['allow-unsettled'] && op !== 'hide' && op !== 'show') throw new UsageError('--allow-unsettled is for hide and show.');
    const dialogOp = op === 'dialogs' || op === 'answer';
    for (const f of Object.keys(DIALOG_FLAGS) as (keyof typeof DIALOG_FLAGS)[]) {
      if (flags[f] !== undefined && !dialogOp) throw new UsageError(`--${f} is for dialogs and answer.`);
    }
    if (flags['allow-open'] && op !== 'answer') throw new UsageError('--allow-open is for answer.');
    if (flags.wait && op !== 'dialogs') throw new UsageError('--wait is for dialogs (answer always waits).');
    if (op === 'answer' && rest[0] === '') throw new UsageError('hook answer takes a button label.');
    if (flags.selector !== undefined && flags.until !== undefined) throw new UsageError('Give --selector or --until, not both.');
    let timeout = DEFAULT_TIMEOUT_MS;
    if (flags.timeout !== undefined) {
      if (!/^\d+$/.test(flags.timeout) || Number(flags.timeout) < 1) throw new UsageError(`--timeout must be a number of milliseconds, not "${flags.timeout}".`);
      timeout = Number(flags.timeout);
    }
    const dir = flags.hook ?? (env[HOOK_ENV] ? (isAbsolute(env[HOOK_ENV]!) ? env[HOOK_ENV]! : resolve(cwd, env[HOOK_ENV]!)) : undefined);
    if (!dir) throw new UsageError(`No hook directory: pass --hook <dir> or set ${HOOK_ENV}.`);

    const req: Record<string, unknown> = { op };
    let i = 0;
    if (hasTarget) {
      try {
        const t = parseTarget(rest[i++]!);
        if (op === 'ping' && t.panel !== undefined) throw new Error('hook ping takes a plugin, not a panel');
        Object.assign(req, t);
      } catch (e) {
        throw new UsageError((e as Error).message);
      }
    }
    const file = op === 'screenshot' ? resolve(cwd, rest[i]!) : undefined;
    if (op !== 'screenshot') for (const a of spec.args) req[a] = rest[i++];
    if (flags.selector !== undefined) req.selector = flags.selector;
    if (flags.until !== undefined) req.until = flags.until;
    for (const [f, field] of Object.entries(DIALOG_FLAGS)) {
      const v = flags[f as keyof typeof DIALOG_FLAGS];
      if (v !== undefined) req[field] = v;
    }
    if (flags.wait) req.wait = true;

    const deadline = Date.now() + timeout;
    let answer: HookAnswer;
    try {
      answer = await send(dir, op, req, deadline);
    } catch (e) {
      if (e instanceof HookUnreachable) throw new CliError(e.message, EXIT_NO_HOOK);
      if (e instanceof HookRouting) {
        if (flags.json) {
          log.out(JSON.stringify({ ok: false, error: e.code, message: e.message }));
          return 1;
        }
        throw new CliError(`hook ${op}: ${e.code}: ${e.message}`);
      }
      throw e;
    }
    if (answer.ok && file !== undefined) {
      const v = answer.value as { png: string; width: number; height: number };
      writeFileSync(file, Buffer.from(v.png, 'base64'));
      answer = { ...answer, value: { file, width: v.width, height: v.height } };
    }
    // #213: a hide/show answer that doesn't say settled: true (answered at the deadline before its state had settled,
    // or from a runtime that doesn't say) is not a pass unless asked.
    const unsettled =
      answer.ok && (op === 'hide' || op === 'show') && (answer.value as { settled?: unknown } | undefined)?.settled !== true && !flags['allow-unsettled'];
    // #243 review: an answer whose dialog did not close (closed false, or a runtime that doesn't say) is not a pass
    // unless asked, like #213's settled.
    const stillOpen = answer.ok && op === 'answer' && (answer.value as { closed?: unknown } | undefined)?.closed !== true && !flags['allow-open'];
    if (flags.json) {
      log.out(JSON.stringify(answer));
      return answer.ok && !unsettled && !stillOpen ? 0 : 1;
    }
    if (!answer.ok) throw new CliError(`hook ${op}: ${answer.error}: ${answer.message}`);
    if (answer.value === undefined) return 0;
    log.out(flags.raw && typeof answer.value === 'string' ? answer.value : JSON.stringify(answer.value));
    if (stillOpen) {
      throw new CliError('hook answer: still-open: the button was pressed but the dialog had not closed by the deadline (give a longer --timeout, or pass --allow-open)');
    }
    if (unsettled) {
      throw new CliError(`hook ${op}: unsettled: the panel reported ${op === 'show' ? 'shown' : 'hidden'} but the runtime did not say it had settled by the deadline (give a longer --timeout, or pass --allow-unsettled)`);
    }
    return 0;
  },
});

/**
 * Sends `req` to the right hook under `dir` (#306): a panel's request to its plugin's hook; `panels` to every hook
 * (the lists joined); `ping` to every hook (their answers as a list) or to one plugin's; `dialogs` and `answer` to any
 * one hook, since the dialogs are TAKX's.
 */
async function send(dir: string, op: Op, req: Record<string, unknown>, deadline: number): Promise<HookAnswer> {
  const left = () => Math.max(1, deadline - Date.now());
  if (typeof req.plugin === 'string') {
    const ep = await findHookFor(dir, req.plugin, deadline);
    const r = op === 'ping' ? { op } : req;
    return request(ep, r, left());
  }
  if (op === 'dialogs' || op === 'answer') return request(await findHook(dir, deadline), req, left());
  const hooks = await findHooks(dir, deadline);
  if (op === 'ping') return { ok: true, value: hooks.map((h) => h.ping) };
  const all: unknown[] = [];
  for (const h of hooks) {
    const a = await request(h.ep, req, left());
    if (!a.ok) return a;
    if (Array.isArray(a.value)) all.push(...a.value);
  }
  return { ok: true, value: all };
}
