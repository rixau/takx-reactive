import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { refuseOnWindows } from '../lib/platform';
import { inspectTakxInstall, resolveTakxHome } from '../lib/takxHome';
import { CLI_VERSION, RUNTIME_SHA256_PIN } from '../lib/version';
import { hasRuntimeClasses, incompatiblePlugins, listMavenRuntimeJars, listRuntimeJars, readRuntimeJar, UNKNOWN, versionLine } from '../preflight/runtime';
import { restoreHint } from '../takx/backup';
import { centralRepo, CENTRAL_URL_ENV, download, fetchSmallText, NotFoundError, parseSha256File, runtimeJarUrl } from '../takx/download';
import { checkPluginsWritable, install, RUNTIME_ID } from '../takx/install';
import { askYesNo, checkSessionLock, start, stop } from '../takx/process';

/** A version as Maven Central and npm publish it: major.minor.patch with an optional pre-release. */
const VERSION = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z]+(?:\.[0-9A-Za-z-]+)*)?$/;
const SHA256 = /^[0-9a-fA-F]{64}$/;

const WINDOWS_HINT =
  'Download takx-runtime-<v>.jar from Maven Central (dev/atakreactive/takx-runtime/<v>/), or ' +
  'plugin.takx-reactive-runtime-<v>.jar from the GitHub release, check its sha256, close TAKX, move every other ' +
  'plugin.takx-reactive-runtime-*.jar and takx-runtime-*.jar out of <TAKX>\\plugins, put the new one there named ' +
  'plugin.takx-reactive-runtime-<v>.jar, and start TAKX again.';

export type Sha256Source = 'pin' | 'flag' | 'central';

export interface InstallRuntimeOptions {
  /** Runtime version (default: the CLI's own). */
  version?: string;
  /** `--sha256`. */
  sha256?: string;
  /** `--takx`. */
  takx?: string;
  yes?: boolean;
  force?: boolean;
  start?: boolean;
  env?: NodeJS.ProcessEnv;
  log: Logger;
  /** The sha256 baked into this CLI for its own version (default {@link RUNTIME_SHA256_PIN}). */
  pin?: string | null;
  /** Default {@link CLI_VERSION}. */
  cliVersion?: string;
  /** The questions (bridge mismatch, stopping TAKX); default a terminal prompt, where no terminal means no. */
  confirm?: (question: string) => Promise<boolean>;
  platform?: NodeJS.Platform;
}

export interface InstallRuntimeResult {
  version: string;
  /** Where the jar was downloaded from. */
  url: string;
  size: number;
  sha256: string;
  /** What the download was checked against: this CLI's pin, `--sha256`, or Maven Central's `.sha256`. */
  verifiedAgainst: Sha256Source;
  takxHome: string;
  pluginsDir: string;
  /** The runtime in `plugins/` now. */
  installed: string;
  /** The same runtime was already the only one installed: nothing was changed. */
  alreadyInstalled: boolean;
  /** Jars moved out of `plugins/` (older runtimes, Maven-named runtimes) and where they went. */
  moved: Array<{ name: string; to: string }>;
  backupDir: string | null;
  /** Shell lines that put the moved jars back (after the new runtime is moved out). */
  restore: string[];
  /** Installed plugins whose bridge this runtime refuses (the user agreed, or passed --yes). */
  incompatiblePlugins: Array<{ file: string; bridge: string; problem: string }>;
  /** TAKX JVMs stopped for the install, and the one started afterwards (null if none was). */
  takx: { stopped: number[]; started: number | null };
}

function sha256File(path: string): string {
  return createHash('sha256').update(readFileSync(path)).digest('hex');
}

/**
 * Download the runtime from Maven Central, check its sha256, and install it as the only runtime in
 * `<TAKX>/plugins` under the name TAKX resolves (`plugin.takx-reactive-runtime-<v>.jar`, #148). Nothing in
 * `plugins/` changes until the download is verified and the user has agreed (bridge mismatches, a running TAKX).
 */
export async function runInstallRuntime(opts: InstallRuntimeOptions): Promise<InstallRuntimeResult> {
  const env = opts.env ?? process.env;
  const { log } = opts;
  const platform = opts.platform ?? process.platform;
  const confirm = opts.confirm ?? askYesNo;
  refuseOnWindows('takx-reactive install-runtime', platform, WINDOWS_HINT);

  const cliVersion = opts.cliVersion ?? CLI_VERSION;
  const pin = opts.pin === undefined ? RUNTIME_SHA256_PIN : opts.pin;
  const version = (opts.version ?? cliVersion).trim();
  if (!VERSION.test(version)) throw new UsageError(`Invalid --version "${version}": expected major.minor.patch (e.g. 0.2.0).`);
  const flagSum = opts.sha256?.trim();
  if (flagSum !== undefined && !SHA256.test(flagSum)) throw new UsageError(`Invalid --sha256 "${flagSum}": expected 64 hex digits.`);

  // The TAKX install, before any download: a wrong --takx or a session fails fast.
  const takx = resolveTakxHome({ flag: opts.takx, env });
  const inst = inspectTakxInstall(takx, platform, env);
  const pd = inst.pluginsDir;
  checkPluginsWritable(pd);
  checkSessionLock(env, 'Nothing was downloaded or installed.');

  const repo = centralRepo(env);
  if (repo.overridden) log.warn(`Downloading from ${repo.url} (${CENTRAL_URL_ENV}), not Maven Central.`);
  const url = runtimeJarUrl(repo.url, version);
  const target = `plugin.${RUNTIME_ID}-${version}.jar`;

  // What the download must match.
  let expected: string;
  let source: Sha256Source;
  const own = version === cliVersion;
  if (flagSum) {
    expected = flagSum.toLowerCase();
    source = 'flag';
    if (own && pin && pin !== expected) {
      throw new CliError(
        `--sha256 ${expected} isn't the sha256 this CLI pins for takx-runtime-${version}.jar (${pin}). Nothing was downloaded or installed.`,
        1,
        'Leave out --sha256 to use the pin, or check where your sha256 came from.',
      );
    }
  } else if (own) {
    if (!pin) {
      throw new CliError(
        `This takx-reactive ${cliVersion} was built without a pinned sha256 for takx-runtime-${version}.jar (a development build), so it can't verify the download. Nothing was downloaded or installed.`,
        1,
        `Pass --sha256 <hex> with the sha256 you trust (the release's SHA256SUMS line for ${target}, or ${url}.sha256), or use the published CLI (npx @takx-reactive/cli@${cliVersion}).`,
      );
    }
    expected = pin;
    source = 'pin';
  } else {
    const sumUrl = `${url}.sha256`;
    const text = await fetchSmallText(sumUrl);
    const sum = text === null ? null : parseSha256File(text);
    if (!sum) {
      throw new CliError(
        `${text === null ? `${repo.overridden ? repo.url : 'Maven Central'} serves no ${sumUrl.split('/').pop()}` : `${sumUrl} holds no sha256`}, and this CLI (${cliVersion}) pins only takx-runtime-${cliVersion}.jar, so takx-runtime-${version}.jar can't be verified. Nothing was downloaded or installed.`,
        1,
        `Pass --sha256 <hex> with a sha256 you trust (versions before 0.2.0 have no .sha256 on Central), or install with takx-reactive ${version} (npx @takx-reactive/cli@${version} install-runtime).`,
      );
    }
    expected = sum;
    source = 'central';
    log.warn(
      `takx-reactive ${cliVersion} pins only runtime ${cliVersion}: verifying takx-runtime-${version}.jar against ${repo.overridden ? `${repo.url}'s` : "Maven Central's"} own ${sumUrl.split('/').pop()}, which proves the download is intact, not who published it. Pass --sha256 to pin it yourself.`,
    );
  }

  const tmp = mkdtempSync(join(tmpdir(), 'takx-reactive-runtime-'));
  try {
    log.step(`Downloading ${url}`);
    let dl;
    try {
      dl = await download(url, join(tmp, `takx-runtime-${version}.jar`), env);
    } catch (e) {
      if (e instanceof NotFoundError) {
        throw new CliError(`takx-runtime-${version}.jar is not on ${repo.url} (${url}: not found). Nothing was installed.`, 1, 'Is that version published? See https://central.sonatype.com/artifact/dev.atakreactive/takx-runtime/versions.');
      }
      throw e;
    }
    if (dl.sha256 !== expected) {
      const from = source === 'pin' ? 'the sha256 pinned in this CLI' : source === 'flag' ? '--sha256' : `${url}.sha256`;
      throw new CliError(
        `The download's sha256 is ${dl.sha256}, but ${from} is ${expected}. Refusing to install it; nothing in ${pd} was changed.`,
        1,
        source === 'flag' ? 'Check the sha256 you passed.' : 'The file on the server is not the one this CLI expects: report it (https://github.com/rixau/takx-reactive/issues).',
      );
    }
    log.done(`Downloaded takx-runtime-${version}.jar (${(dl.size / 1024 / 1024).toFixed(1)} MB), sha256 ${dl.sha256} matches ${source === 'pin' ? 'the pin in this CLI' : source === 'flag' ? '--sha256' : "the server's .sha256"}`);
    if (!hasRuntimeClasses(dl.file)) {
      throw new CliError(`${url} matches its sha256 but holds no takx-reactive runtime classes. Nothing was installed.`);
    }
    const info = readRuntimeJar(dl.file);
    if (info.version !== UNKNOWN && info.version !== version) {
      throw new CliError(`${url} is runtime ${info.version}, not ${version}. Nothing was installed.`);
    }

    const result = (over: Partial<InstallRuntimeResult>): InstallRuntimeResult => ({
      version,
      url,
      size: dl.size,
      sha256: dl.sha256,
      verifiedAgainst: source,
      takxHome: inst.home,
      pluginsDir: pd,
      installed: join(pd, target),
      alreadyInstalled: false,
      moved: [],
      backupDir: null,
      restore: [],
      incompatiblePlugins: [],
      takx: { stopped: [], started: null },
      ...over,
    });

    // Already the only runtime, byte for byte: nothing to do.
    const runtimes = listRuntimeJars(pd);
    const maven = listMavenRuntimeJars(pd);
    if (runtimes.length === 1 && runtimes[0] === target && maven.length === 0 && sha256File(join(pd, target)) === dl.sha256) {
      log.done(`${target} is already installed (same sha256) and is the only runtime in ${pd}; nothing was changed.`);
      let started: number | null = null;
      if (opts.start) started = await start({ takx, log, env });
      return result({ alreadyInstalled: true, takx: { stopped: [], started } });
    }

    // Plugins this runtime will refuse: ask before going on.
    const line = versionLine(version) ?? version;
    const inc = incompatiblePlugins(pd, version);
    const mismatched = inc.mismatched.map((m) => ({ file: m.plugin.file, bridge: m.plugin.version, problem: m.problem }));
    if (mismatched.length) {
      const n = mismatched.length;
      log.warn(`${n} installed plugin${n > 1 ? 's bundle a bridge' : ' bundles a bridge'} that runtime ${version} refuses (it needs ${line}.x):`);
      for (const m of mismatched) log.detail(`${m.file.slice(pd.length + 1)} (bridge ${m.bridge})`);
      const q = `After this install, ${n > 1 ? 'these plugins' : 'this plugin'} will show the takx-reactive version error page instead of ${n > 1 ? 'their' : 'its'} panel until rebuilt against takx-reactive ${line}.x. Install runtime ${version} anyway?`;
      if (!opts.yes && !(await confirm(q))) {
        throw new CliError(
          `Not installed: ${n} plugin${n > 1 ? 's' : ''} would stop working with runtime ${version}. Nothing was changed.`,
          1,
          `Rebuild ${n > 1 ? 'them' : 'it'} against takx-reactive ${line}.x first, or pass --yes to install anyway.`,
        );
      }
    }
    if (inc.skipped.length) {
      log.detail(`Not checked (bridge version unknown): ${inc.skipped.map((p) => p.file.slice(pd.length + 1)).join(', ')}`);
    }

    // As `build --install` does: stop a running TAKX (asking first), install, start it again.
    checkSessionLock(env, 'Nothing was installed.');
    const stopped = await stop({ takx, log, yes: opts.yes, force: opts.force, purpose: `to install ${target}`, env, confirm });
    let failure: unknown;
    let r: ReturnType<typeof install> | undefined;
    try {
      log.step(`Installing ${target} into ${pd}`);
      r = install(dl.file, { takx, id: RUNTIME_ID, as: target, alsoMove: maven, env });
      log.done(`Installed ${r.installed}`);
      if (r.moved.length) {
        log.info(`Moved ${r.moved.length} runtime jar${r.moved.length > 1 ? 's' : ''} out of plugins/ (kept, not deleted) to ${r.backupDir}:`);
        for (const m of r.moved) log.detail(`${m.name} -> ${m.to}`);
        log.info('To go back, move the new runtime out of plugins/ and run:');
        for (const l of restoreHint({ dir: r.backupDir!, pluginsDir: r.pluginsDir, jars: r.moved.map((m) => m.name) })) log.detail(l);
      } else {
        log.detail('No other runtime was installed; nothing was moved.');
      }
    } catch (e) {
      failure = e;
    }

    let started: number | null = null;
    if (stopped.stopped.length || opts.start) {
      try {
        started = await start({ takx, log, env });
      } catch (e) {
        if (failure) log.error(`Couldn't restart TAKX either: ${(e as Error).message}`);
        else throw new CliError(`The runtime was installed, but TAKX didn't start again: ${(e as Error).message}`, 1, (e as CliError).hint);
      }
    } else {
      log.detail('TAKX was not running; start it to load the runtime (or pass --start).');
    }
    if (failure) throw failure;
    const restore = r!.moved.length ? restoreHint({ dir: r!.backupDir!, pluginsDir: r!.pluginsDir, jars: r!.moved.map((m) => m.name) }) : [];
    return result({ installed: r!.installed, moved: r!.moved, backupDir: r!.backupDir, restore, incompatiblePlugins: mismatched, takx: { stopped: stopped.stopped, started } });
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

function pinLine(): string {
  return RUNTIME_SHA256_PIN
    ? `This CLI pins takx-runtime-${CLI_VERSION}.jar to sha256 ${RUNTIME_SHA256_PIN}.`
    : `This CLI pins no sha256 (a development build): pass --sha256 for runtime ${CLI_VERSION}.`;
}

export const installRuntime = defineCommand({
  name: 'install-runtime',
  summary: 'Download the takx-reactive runtime from Maven Central and install it into TAKX',
  usage: ['install-runtime [--version <v>] [--sha256 <hex>] [--takx <path>] [--yes] [--force] [--start] [--json]'],
  flags: {
    version: { type: 'string', value: '<v>', description: `Runtime version (default: this CLI's, ${CLI_VERSION})` },
    sha256: { type: 'string', value: '<hex>', description: 'The sha256 the download must have (needed without a pin; see below)' },
    ...pick('takx', 'yes'),
    force: { type: 'boolean', description: 'Kill a TAKX that ignores SIGTERM for 30 s (it will not save)' },
    start: { type: 'boolean', description: "Start TAKX afterwards even if it wasn't running" },
    json: { type: 'boolean', description: 'Print what was downloaded, verified, installed and moved as JSON on stdout' },
  },
  details: [
    'Downloads dev/atakreactive/takx-runtime/<v>/takx-runtime-<v>.jar from Maven Central (https://repo1.maven.org/maven2),',
    'checks its sha256, and installs it into <TAKX>/plugins as plugin.takx-reactive-runtime-<v>.jar, the only name TAKX',
    'resolves for plugins that depend on the runtime. Nothing in plugins/ changes unless the sha256 matches.',
    '',
    'Which sha256: for this CLI\'s own version, the one pinned in the CLI when it was released (--sha256, if given, must',
    'equal it). For another --version, --sha256, or else Maven Central\'s own takx-runtime-<v>.jar.sha256 (published from',
    '0.2.0 on), which it says it used. ' + pinLine(),
    '',
    'Exactly one runtime afterwards: every other plugin.takx-reactive-runtime-*.jar, and runtimes under their Maven name',
    '(takx-runtime-*.jar, takx-runtime-dev-*.jar), are moved (never deleted) to',
    '${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/; the output names it and how to move them back.',
    'Two runtimes would make every plugin that depends on the runtime fail to load.',
    '',
    "Before changing anything, it lists installed plugins whose bundled bridge's major.minor differs from the new runtime's",
    '(they show the version error page until rebuilt) and asks to continue; a running TAKX is stopped with SIGTERM after',
    'asking, and started again afterwards. --yes answers both; without a terminal, the answer is no.',
    'Linux only: on Windows it refuses and prints the manual steps.',
  ],
  async run({ flags, env, log }) {
    const r = await runInstallRuntime({
      version: flags.version,
      sha256: flags.sha256,
      takx: flags.takx,
      yes: flags.yes,
      force: flags.force,
      start: flags.start,
      env,
      log,
    });
    if (flags.json) log.out(JSON.stringify(r, null, 2));
  },
});
