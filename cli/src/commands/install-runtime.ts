import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { refuseOnWindows } from '../lib/platform';
import { inspectTakxInstall, resolveTakxHome } from '../lib/takxHome';
import { JAVAFX_HOST_SHA256_PIN, JAVAFX_HOST_VERSION } from '../lib/version';
import {
  classifyPlugins,
  HOST_ID,
  listHostJars,
  listLegacyRuntimeJars,
  listMavenHostJars,
  listRuntimeLibraryJars,
  readHostJar,
} from '../preflight/host';
import { restoreHint } from '../takx/backup';
import { centralRepo, CENTRAL_URL_ENV, download, fetchSmallText, hostJarUrl, NotFoundError, parseSha256File } from '../takx/download';
import { checkPluginsWritable, countJarsOf, install, restartAfterInstall, type InstallFs } from '../takx/install';
import { askYesNo, checkSessionLock, start, stop } from '../takx/process';

/**
 * `takx-reactive install-runtime` (#182; since 0.3, #307): download the JavaFX host
 * (`dev.atakreactive:takx-javafx`), check its sha256, and install it into `<TAKX>/plugins` as
 * `plugin.takx-reactive-javafx-<host version>.jar`, the one shared jar takx-reactive 0.3 plugins need. Each plugin
 * bundles its own runtime, so there is no runtime to install any more; the command keeps its name.
 *
 * A 0.1/0.2 shared runtime (`plugin.takx-reactive-runtime-*.jar`) carries its own OpenJFX: beside the host, TAKX would
 * load two JavaFX. No compatibility (owner decision, #298): it is moved aside, after the plugins built for it are listed
 * ("rebuild these on 0.3") and the user agrees.
 */

/** A version as Maven Central publishes it: major.minor.patch with an optional pre-release. */
const VERSION = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z]+(?:\.[0-9A-Za-z-]+)*)?$/;
const SHA256 = /^[0-9a-fA-F]{64}$/;

const WINDOWS_HINT =
  'Download plugin.takx-reactive-javafx-<v>.jar from the GitHub release (or takx-javafx-<v>.jar from Maven Central, ' +
  'dev/atakreactive/takx-javafx/<v>/), check its sha256, close TAKX, move every other plugin.takx-reactive-javafx-*.jar ' +
  'and every plugin.takx-reactive-runtime-*.jar (takx-reactive 0.1/0.2) out of <TAKX>\\plugins, put the new one there ' +
  'named plugin.takx-reactive-javafx-<v>.jar, and start TAKX again.';

export type Sha256Source = 'pin' | 'flag' | 'central';

export interface InstallRuntimeOptions {
  /** Host version (default: the one this CLI pins). */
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
  /** The sha256 baked into this CLI for its host version (default {@link JAVAFX_HOST_SHA256_PIN}). */
  pin?: string | null;
  /** The host version this CLI pins (default {@link JAVAFX_HOST_VERSION}). */
  pinnedVersion?: string;
  /** The questions (moving a 0.1/0.2 runtime aside, an older host, stopping TAKX); default a terminal prompt, where no terminal means no. */
  confirm?: (question: string) => Promise<boolean>;
  platform?: NodeJS.Platform;
  /** Tests only: file operations for `install()` that fail on purpose (#201). */
  installFs?: InstallFs;
}

export interface InstallRuntimeResult {
  /** The host version installed. */
  version: string;
  /** Its API level and OpenJFX version, from its manifest. */
  apiLevel: number | null;
  openjfx: string | null;
  /** Where the jar was downloaded from. */
  url: string;
  size: number;
  sha256: string;
  /** What the download was checked against: this CLI's pin, `--sha256`, or Maven Central's `.sha256`. */
  verifiedAgainst: Sha256Source;
  takxHome: string;
  pluginsDir: string;
  /** The host in `plugins/` now. */
  installed: string;
  /** The same host was already the only one installed, with nothing to move aside: nothing was changed. */
  alreadyInstalled: boolean;
  /** Jars moved out of `plugins/` (older hosts, 0.1/0.2 runtimes, Maven-named jars) and where they went. */
  moved: Array<{ name: string; to: string }>;
  backupDir: string | null;
  /** Shell lines that put the moved jars back (after the new host is moved out). */
  restore: string[];
  /** 0.1/0.2 shared runtimes found in `plugins/` (moved aside unless the install stopped first). */
  legacyRuntimes: string[];
  /** Installed 0.1/0.2 plugins: they need the old runtime and must be rebuilt on 0.3. */
  legacyPlugins: Array<{ file: string; takxReactiveVersion: string | null }>;
  /** Installed 0.3 plugins that need a higher host API level than this host's (the user agreed, or passed --yes). */
  needNewerHost: Array<{ file: string; needs: number }>;
  /** TAKX JVMs stopped for the install, and the one started afterwards (null if none was). */
  takx: { stopped: number[]; started: number | null };
}

function sha256File(path: string): string {
  return createHash('sha256').update(readFileSync(path)).digest('hex');
}

const plural = (n: number, one: string, many: string) => (n === 1 ? one : many);

/**
 * Download the host from Maven Central, check its sha256, and install it as the only host in `<TAKX>/plugins` under the
 * name TAKX resolves. Nothing in `plugins/` changes until the download is verified and the user has agreed (a 0.1/0.2
 * runtime to move aside, plugins the host is too old for, a running TAKX).
 */
export async function runInstallRuntime(opts: InstallRuntimeOptions): Promise<InstallRuntimeResult> {
  const env = opts.env ?? process.env;
  const { log } = opts;
  const platform = opts.platform ?? process.platform;
  const confirm = opts.confirm ?? askYesNo;
  refuseOnWindows('takx-reactive install-runtime', platform, WINDOWS_HINT);

  const pinnedVersion = opts.pinnedVersion ?? JAVAFX_HOST_VERSION;
  const pin = opts.pin === undefined ? JAVAFX_HOST_SHA256_PIN : opts.pin;
  const version = (opts.version ?? pinnedVersion).trim();
  if (!VERSION.test(version)) throw new UsageError(`Invalid --version "${version}": expected the JavaFX host's major.minor.patch (e.g. ${pinnedVersion}).`);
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
  const url = hostJarUrl(repo.url, version);
  const target = `plugin.${HOST_ID}-${version}.jar`;
  const mavenName = `takx-javafx-${version}.jar`;

  // What the download must match.
  let expected: string;
  let source: Sha256Source;
  const own = version === pinnedVersion;
  if (flagSum) {
    expected = flagSum.toLowerCase();
    source = 'flag';
    if (own && pin && pin !== expected) {
      throw new CliError(
        `--sha256 ${expected} isn't the sha256 this CLI pins for ${target} (${pin}). Nothing was downloaded or installed.`,
        1,
        'Leave out --sha256 to use the pin, or check where your sha256 came from.',
      );
    }
  } else if (own) {
    if (!pin) {
      throw new CliError(
        `This takx-reactive CLI was built without a pinned sha256 for the JavaFX host ${version} (a development build), so it can't verify the download. Nothing was downloaded or installed.`,
        1,
        `Pass --sha256 <hex> with the sha256 you trust (the release's SHA256SUMS line for ${target}, or ${url}.sha256), or use the published CLI (npx @takx-reactive/cli@latest install-runtime).`,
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
        `${text === null ? `${repo.overridden ? repo.url : 'Maven Central'} serves no ${basename(sumUrl)}` : `${sumUrl} holds no sha256`}, and this CLI pins only the JavaFX host ${pinnedVersion}, so host ${version} can't be verified. Nothing was downloaded or installed.`,
        1,
        `Pass --sha256 <hex> with a sha256 you trust (the release's SHA256SUMS line for ${target}).`,
      );
    }
    expected = sum;
    source = 'central';
    log.warn(
      `This CLI pins only the JavaFX host ${pinnedVersion}: verifying ${mavenName} against ${repo.overridden ? `${repo.url}'s` : "Maven Central's"} own ${basename(sumUrl)}, which proves the download is intact, not who published it. Pass --sha256 to pin it yourself.`,
    );
  }

  const tmp = mkdtempSync(join(tmpdir(), 'takx-reactive-host-'));
  try {
    log.step(`Downloading ${url}`);
    let dl;
    try {
      dl = await download(url, join(tmp, mavenName), env);
    } catch (e) {
      if (e instanceof NotFoundError) {
        throw new CliError(`${mavenName} is not on ${repo.url} (${url}: not found). Nothing was installed.`, 1, 'Is that host version published? See https://central.sonatype.com/artifact/dev.atakreactive/takx-javafx/versions.');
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
    log.done(`Downloaded ${mavenName} (${(dl.size / 1024 / 1024).toFixed(1)} MB), sha256 ${dl.sha256} matches ${source === 'pin' ? 'the pin in this CLI' : source === 'flag' ? '--sha256' : "the server's .sha256"}`);
    let info;
    try {
      info = readHostJar(dl.file);
    } catch (e) {
      throw new CliError(`${url} matches its sha256 but isn't a readable jar (${(e as Error).message}). Nothing was installed.`);
    }
    if (!info.hostClasses || info.apiLevel === null) {
      throw new CliError(`${url} matches its sha256 but isn't the takx-reactive JavaFX host (${!info.hostClasses ? 'no host classes' : 'no TAKX-Reactive-JavaFX-Api-Level in its manifest'}). Nothing was installed.`);
    }
    if (info.version !== null && info.version !== version) {
      throw new CliError(`${url} is JavaFX host ${info.version}, not ${version}. Nothing was installed.`);
    }
    const level = info.apiLevel;

    const result = (over: Partial<InstallRuntimeResult>): InstallRuntimeResult => ({
      version,
      apiLevel: level,
      openjfx: info.openjfx,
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
      legacyRuntimes: [],
      legacyPlugins: [],
      needNewerHost: [],
      takx: { stopped: [], started: null },
      ...over,
    });

    // What is in plugins/ now.
    const hosts = listHostJars(pd);
    const mavenHosts = listMavenHostJars(pd);
    const legacyRuntimes = listLegacyRuntimeJars(pd);
    const libraries = listRuntimeLibraryJars(pd);
    const { plugins } = classifyPlugins(pd);
    const legacyPlugins = plugins.filter((p) => p.model === 'legacy').map((p) => ({ file: p.file, takxReactiveVersion: p.takxReactiveVersion }));
    const needNewerHost = plugins.filter((p) => p.model === 'bundled' && (p.javafxApi ?? 1) > level).map((p) => ({ file: p.file, needs: p.javafxApi ?? 1 }));
    const aside = [...mavenHosts, ...legacyRuntimes, ...libraries];

    // Already the only host, byte for byte, and nothing to move aside: nothing to do.
    if (hosts.length === 1 && hosts[0] === target && aside.length === 0 && sha256File(join(pd, target)) === dl.sha256) {
      log.done(`${target} is already installed (same sha256) and is the only JavaFX host in ${pd}; nothing was changed.`);
      let started: number | null = null;
      if (opts.start) started = await start({ takx, log, env });
      return result({ alreadyInstalled: true, legacyPlugins, needNewerHost, takx: { stopped: [], started } });
    }

    // A 0.1/0.2 runtime: say which plugins were built for it, and ask before moving it aside.
    if (legacyRuntimes.length) {
      const n = legacyPlugins.length;
      log.warn(
        `${legacyRuntimes.join(', ')} ${plural(legacyRuntimes.length, 'is the takx-reactive 0.1/0.2 shared runtime', 'are takx-reactive 0.1/0.2 shared runtimes')}, with ${plural(legacyRuntimes.length, 'its', 'their')} own OpenJFX: beside the JavaFX host, TAKX would load two JavaFX. ${plural(legacyRuntimes.length, 'It', 'They')} will be moved out of plugins/ (kept, not deleted).`,
      );
      if (n) {
        log.warn(`Rebuild ${plural(n, 'this plugin', 'these plugins')} on takx-reactive 0.3; until then ${plural(n, 'it', 'they')} won't load:`);
        for (const p of legacyPlugins) log.detail(`${basename(p.file)}${p.takxReactiveVersion ? ` (takx-reactive ${p.takxReactiveVersion})` : ''}`);
      } else {
        log.detail('No installed plugin was built for it.');
      }
      const q = `${n ? `${plural(n, 'That plugin stops', 'Those plugins stop')} loading until rebuilt on 0.3. ` : ''}Move ${legacyRuntimes.join(', ')} aside and install the JavaFX host ${version}?`;
      if (!opts.yes && !(await confirm(q))) {
        throw new CliError(
          `Not installed: ${legacyRuntimes.join(', ')} would have to move aside${n ? `, and ${n} plugin${n > 1 ? 's' : ''} built for it would stop loading` : ''}. Nothing was changed.`,
          1,
          `Rebuild 0.1/0.2 plugins on takx-reactive 0.3 first, or pass --yes to go ahead.`,
        );
      }
    } else if (legacyPlugins.length) {
      // No old runtime, but plugins built for one: they don't load either way. Say so.
      log.warn(`${plural(legacyPlugins.length, 'This plugin was', 'These plugins were')} built on takx-reactive 0.1/0.2 and won't load on the JavaFX host; rebuild ${plural(legacyPlugins.length, 'it', 'them')} on 0.3:`);
      for (const p of legacyPlugins) log.detail(`${basename(p.file)}${p.takxReactiveVersion ? ` (takx-reactive ${p.takxReactiveVersion})` : ''}`);
    }

    // An older host than some plugin needs (a downgrade, or an old --version): ask.
    if (needNewerHost.length) {
      const n = needNewerHost.length;
      log.warn(`JavaFX host ${version} provides API level ${level}; ${plural(n, 'this plugin needs', 'these plugins need')} more:`);
      for (const p of needNewerHost) log.detail(`${basename(p.file)} (needs API level ${p.needs})`);
      if (!opts.yes && !(await confirm(`${plural(n, 'Its panel', 'Their panels')} will show the "host too old" page. Install host ${version} anyway?`))) {
        throw new CliError(`Not installed: host ${version} (API level ${level}) is too old for ${n} installed plugin${n > 1 ? 's' : ''}. Nothing was changed.`, 1, 'Install a newer host (leave out --version), or pass --yes to install anyway.');
      }
    }

    // As `build --install` does: stop a running TAKX (asking first), install, start it again.
    checkSessionLock(env, 'Nothing was installed.');
    const stopped = await stop({ takx, log, yes: opts.yes, force: opts.force, purpose: `to install ${target}`, env, confirm });
    const before = countJarsOf(pd, HOST_ID);
    let failure: unknown;
    let r: ReturnType<typeof install> | undefined;
    try {
      log.step(`Installing ${target} into ${pd}`);
      r = install(dl.file, { takx, id: HOST_ID, as: target, alsoMove: aside, env, fs: opts.installFs });
      log.done(`Installed ${r.installed} (JavaFX host ${version}, API level ${level}${info.openjfx ? `, OpenJFX ${info.openjfx}` : ''})`);
      if (r.moved.length) {
        log.info(`Moved ${r.moved.length} jar${r.moved.length > 1 ? 's' : ''} out of plugins/ (kept, not deleted) to ${r.backupDir}:`);
        for (const m of r.moved) log.detail(`${m.name} -> ${m.to}`);
        log.info('To go back, move the new host out of plugins/ and run:');
        for (const l of restoreHint({ dir: r.backupDir!, pluginsDir: r.pluginsDir, jars: r.moved.map((m) => m.name) })) log.detail(l);
      } else {
        log.detail('No other JavaFX host or runtime was installed; nothing was moved.');
      }
    } catch (e) {
      failure = e;
    }

    const started = await restartAfterInstall({ failure, stopped: stopped.stopped.length > 0, start: !!opts.start, takx, id: HOST_ID, before, what: 'JavaFX host', log, env });
    const restore = r!.moved.length ? restoreHint({ dir: r!.backupDir!, pluginsDir: r!.pluginsDir, jars: r!.moved.map((m) => m.name) }) : [];
    return result({
      installed: r!.installed,
      moved: r!.moved,
      backupDir: r!.backupDir,
      restore,
      legacyRuntimes,
      legacyPlugins,
      needNewerHost,
      takx: { stopped: stopped.stopped, started },
    });
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

/** The pin line `install-runtime --help` prints; scripts/check-release.sh's cli-pin reads it. */
export function pinLine(version: string = JAVAFX_HOST_VERSION, pin: string | null = JAVAFX_HOST_SHA256_PIN): string {
  return pin
    ? `This CLI pins plugin.${HOST_ID}-${version}.jar to sha256 ${pin}.`
    : `This CLI pins no sha256 (a development build): pass --sha256 for the JavaFX host ${version}.`;
}

export const installRuntime = defineCommand({
  name: 'install-runtime',
  summary: 'Download the takx-reactive JavaFX host from Maven Central and install it into TAKX',
  usage: ['install-runtime [--version <v>] [--sha256 <hex>] [--takx <path>] [--yes] [--force] [--start] [--json]'],
  flags: {
    version: { type: 'string', value: '<v>', description: `JavaFX host version (default: the one this CLI pins, ${JAVAFX_HOST_VERSION})` },
    sha256: { type: 'string', value: '<hex>', description: 'The sha256 the download must have (needed without a pin; see below)' },
    ...pick('takx', 'yes'),
    force: { type: 'boolean', description: 'Kill a TAKX that ignores SIGTERM for 30 s (it will not save)' },
    start: { type: 'boolean', description: "Start TAKX afterwards even if it wasn't running" },
    json: { type: 'boolean', description: 'Print what was downloaded, verified, installed and moved as JSON on stdout' },
  },
  details: [
    'Since takx-reactive 0.3 every plugin bundles its own runtime, and TAKX needs one shared jar: the JavaFX host',
    '(OpenJFX and its once-per-process setup). This downloads dev/atakreactive/takx-javafx/<v>/takx-javafx-<v>.jar from',
    'Maven Central (https://repo1.maven.org/maven2), checks its sha256, and installs it into <TAKX>/plugins as',
    'plugin.takx-reactive-javafx-<v>.jar, the name TAKX resolves for plugins that depend on it. Nothing in plugins/',
    'changes unless the sha256 matches.',
    '',
    "Which sha256: for the host version this CLI pins, the one pinned in the CLI when it was released (--sha256, if given,",
    "must equal it). For another --version, --sha256, or else Maven Central's own takx-javafx-<v>.jar.sha256, which it",
    'says it used. ' + pinLine(),
    '',
    'Exactly one host afterwards: every other plugin.takx-reactive-javafx-*.jar, the host under its Maven name',
    '(takx-javafx-*.jar), and the runtime as a library (takx-runtime-*.jar) are moved (never deleted) to',
    '${XDG_STATE_HOME:-~/.local/state}/takx-reactive/replaced/<UTC time>/; the output names it and how to move them back.',
    '',
    'A takx-reactive 0.1/0.2 runtime (plugin.takx-reactive-runtime-*.jar) has its own OpenJFX and cannot stay beside the',
    'host. It lists the plugins built for it (rebuild these on 0.3), asks, and moves it aside the same way. It also asks',
    'when an installed plugin needs a higher host API level than this host has. A running TAKX is stopped with SIGTERM',
    'after asking, and started again afterwards. --yes answers every question; without a terminal, the answer is no.',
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
