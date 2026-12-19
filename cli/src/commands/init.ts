import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { createInterface } from 'node:readline/promises';
import { basename, relative, resolve } from 'node:path';
import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { CliError, UsageError } from '../lib/errors';
import { type Logger } from '../lib/log';
import { parseProjectConfig, PROJECT_MARKER } from '../lib/project';
import { CLI_VERSION } from '../lib/version';
import {
  LOCAL_CHECKOUT_ENV,
  localMavenRepo,
  mavenLocalProblems,
  mavenRepoProperties,
  packSdk,
  readLocalCheckout,
  sdkTarballName,
  VENDOR_DIR,
} from '../init/local';
import {
  classNameFor,
  defaultId,
  defaultName,
  defaultPackage,
  devPortFor,
  type PluginNames,
  validateId,
  validateName,
  validatePackage,
} from '../init/names';
import { entryFor, MANIFEST_PATH, MANIFEST_SCHEMA_VERSION, type ManifestOptions, namesOf, serializeManifest } from '../init/manifest';
import { type PlannedFile, planScaffold, writeScaffold } from '../init/scaffold';
import { applyUpgrade, migrateMarker, NEW_SUFFIX, planUpgrade, readManifest } from '../init/upgrade';

/** Entries that don't make a directory "non-empty" for init. */
const IGNORED_ENTRIES = new Set(['.git']);

export const init = defineCommand({
  name: 'init',
  summary: 'Scaffold a TAKX plugin with a React UI',
  usage: [
    'init [dir] [--name <name>] [--package <pkg>] [--id <id>] [--port <n>] [--local <checkout>] [--force] [--dry-run] [--yes]',
    'init [dir] [--replace <files>] [--dry-run]   (in an existing project: upgrade it in place)',
  ],
  flags: {
    name: { type: 'string', value: '<name>', description: "Display name: the panel title and TAKX's app type (default: from dir)" },
    package: { type: 'string', value: '<pkg>', description: "Java package: TAKX's app family (e.g. com.acme.map)" },
    id: { type: 'string', value: '<id>', description: 'Plugin id, [a-z0-9._-]{1,64} (default: the package)' },
    ...pick('port'),
    local: {
      type: 'path',
      value: '<checkout>',
      description: `Build against a takx-reactive checkout (jars from the local Maven repo Gradle reads: systemProp/-Dmaven.repo.local, $MAVEN_REPO_LOCAL, else ~/.m2; packed SDK); or $${LOCAL_CHECKOUT_ENV}`,
    },
    'self-check': {
      type: 'boolean',
      description: "Add the headless self-check (takx-reactive's own CI and TAKX sessions; don't ship it)",
    },
    force: { type: 'boolean', description: 'Scaffold into a non-empty directory (existing files are never replaced)' },
    replace: {
      type: 'string',
      value: '<files>',
      description: 'Re-run only: replace these CLI-owned files (comma-separated) even though you edited them',
    },
    ...pick('dry-run', 'yes'),
  },
  details: [
    'Creates a Gradle project for a TAKX app plugin: a plugin class docking a ReactivePanel,',
    'a React + Vite app in web/ using @takx-reactive/sdk, and a build.gradle that applies the takx-reactive',
    'Gradle plugin (dev.atakreactive.takx-reactive, the build logic). Then: cd <dir> && ./gradlew jar.',
    '',
    "Without --name/--package/--id, init asks (on a terminal) or derives them from the directory's",
    'name (--yes, or no terminal). --port sets the dev port (default: derived from the id).',
    '',
    'In an existing project, init upgrades it in place: the CLI-owned files (the Gradle wrapper) are',
    'replaced with the current template if you have not edited them. An edited one is kept, with the',
    `template written next to it as <file>${NEW_SUFFIX}. Your own files are never rewritten, with one`,
    "exception: a 0.1 project's settings.gradle, while it is still the one init wrote, gets the lines that",
    "resolve the Gradle plugin. 0.1's takx-reactive.gradle is removed if unedited; init prints the change",
    'to make in build.gradle. For a project on an older takx-reactive line (0.2, say), init prints the',
    "exact lines to change in your files: takxReactive.version, web/package.json's SDK and, for 0.3's",
    'JavaFX host, each @PluginDependency("plugin.takx-reactive-runtime").',
    `What init wrote is recorded in ${MANIFEST_PATH}; commit it.`,
  ],
  maxPositionals: 1,
  async run({ flags, positionals, cwd, env, log }) {
    const dir = resolve(cwd, positionals[0] ?? '.');
    if (existsSync(dir) && !statSync(dir).isDirectory()) throw new CliError(`${dir} exists and is not a directory.`);
    if (existsSync(resolve(dir, PROJECT_MARKER))) {
      return upgradeProject(dir, flags, cwd, log);
    }
    if (flags.replace !== undefined) throw new UsageError('--replace applies only when re-running init in an existing project.');
    const entries = existsSync(dir) ? readdirSync(dir).filter((e) => !IGNORED_ENTRIES.has(e)) : [];
    if (entries.length > 0 && !flags.force) {
      throw new CliError(
        `${dir} is not empty (${entries.slice(0, 5).join(', ')}${entries.length > 5 ? ', …' : ''}).`,
        1,
        'Pick an empty or new directory, or pass --force to add the scaffold next to what is there (no file is replaced).',
      );
    }

    const names = await resolveNames(flags, basename(dir), !flags.yes && Boolean(process.stdin.isTTY));
    const devPort = flags.port ?? devPortFor(names.id);
    if (names.package.startsWith('com.example.')) {
      log.warn(`Using the placeholder package ${names.package}: TAKX tells apps apart by it, so pass --package with your own.`);
    }

    const localRoot = flags.local ?? (env[LOCAL_CHECKOUT_ENV] ? resolve(cwd, env[LOCAL_CHECKOUT_ENV]!) : undefined);
    const checkout = localRoot ? readLocalCheckout(localRoot) : undefined;
    const takxReactiveVersion = checkout?.version ?? CLI_VERSION;
    if (checkout && checkout.version !== CLI_VERSION) {
      log.warn(`The checkout is ${checkout.version}, this CLI ${CLI_VERSION}: the scaffold builds against ${checkout.version}.`);
    }
    const tarball = sdkTarballName(takxReactiveVersion);
    const sdkDependency = checkout ? `file:${VENDOR_DIR}/${tarball}` : takxReactiveVersion;

    const files = planScaffold({
      names,
      takxReactiveVersion,
      devPort,
      sdkDependency,
      local: Boolean(checkout),
      selfCheck: flags['self-check'],
    });

    const options: ManifestOptions = {
      name: names.name,
      package: names.package,
      id: names.id,
      local: Boolean(checkout),
      selfCheck: flags['self-check'],
    };
    files.push(manifestFile(files, options));

    // --local: the Maven repository the build reads, in Gradle's order (#348). One named only in this environment
    // ($MAVEN_REPO_LOCAL, say) goes into gradle.properties, so ./gradlew and the CLI's own builds read the repository
    // checked here (#308). The manifest keeps the template's hash: the line is this machine's, not the template's.
    const repo = checkout ? localMavenRepo(env, cwd, dir) : undefined;
    const repoLines = repo ? mavenRepoProperties(repo) : '';
    if (repoLines) {
      const i = files.findIndex((f) => f.path === 'gradle.properties');
      if (i >= 0) files[i] = { ...files[i]!, content: Buffer.concat([files[i]!.content, Buffer.from(repoLines)]) };
    }

    const shown = relative(cwd, dir) || '.';
    if (flags['dry-run']) {
      log.step(`Would scaffold ${names.name} in ${shown} (nothing written):`);
      for (const f of files) log.detail(`${existsSync(resolve(dir, f.path)) ? 'keep  ' : 'create'} ${f.path}`);
      if (checkout) log.detail(`create web/${VENDOR_DIR}/${tarball} (npm pack in ${checkout.root}/sdk)`);
      printNames(log, names, devPort);
      return;
    }

    if (checkout) {
      log.step(`Packing the SDK from ${checkout.root}/sdk`);
      const content = await packSdk(checkout, env);
      files.push({ path: `web/${VENDOR_DIR}/${tarball}`, content, executable: false, template: '', owner: 'author' });
    }

    log.step(`Scaffolding ${names.name} in ${shown}`);
    const { written, kept } = writeScaffold(dir, files);
    log.done(`Wrote ${written.length} files`);
    if (kept.length) {
      log.warn(`Kept ${kept.length} existing file${kept.length > 1 ? 's' : ''} as they were (not replaced):`);
      for (const k of kept) log.detail(k);
    }
    printNames(log, names, devPort);
    if (checkout && repo) {
      // --force keeps an existing gradle.properties: then the line is recorded only if the file already has it.
      const propLine = repoLines.split('\n').find((l) => l.startsWith('systemProp.maven.repo.local=')) ?? '';
      const recorded =
        Boolean(propLine) &&
        (!kept.includes('gradle.properties') ||
          readFileSync(resolve(dir, 'gradle.properties'), 'utf-8').split(/\r?\n/).some((l) => l.trim() === propLine));
      const note = !propLine ? '' : recorded ? ', recorded in gradle.properties' : ', not recorded: gradle.properties was kept';
      const where = repo.source === '~/.m2' ? '~/.m2' : `${repo.path} (${repo.source}${note})`;
      log.info(`Local mode: dev.atakreactive:*:${takxReactiveVersion} from ${where}, the SDK from web/${VENDOR_DIR}/${tarball}.`);
      if (propLine && !recorded) {
        log.warn(`gradle.properties existed and was kept, so builds read ~/.m2 unless you add this line to it:\n    ${propLine}`);
      }
      for (const o of repo.overridden ?? []) log.warn(`${o}; init checked ${repo.path}.`);
      const publish = repo.source === '~/.m2' ? './gradlew publishToMavenLocal' : `./gradlew -Dmaven.repo.local=${repo.path} publishToMavenLocal`;
      for (const p of mavenLocalProblems(takxReactiveVersion, repo)) {
        log.warn(`${p}: run ${publish} in ${checkout.root} before building.`);
      }
    }
    if (flags['self-check']) {
      log.warn("Added the headless self-check (TakxReactiveSelfCheck*, web/src/selfCheck.ts): for takx-reactive's own tests, don't ship it.");
    }
    log.info('');
    log.info('Next:');
    log.info(`  cd ${shown} && ./gradlew jar`);
    log.info(`  -> build/libs/plugin.${names.id}-0.1.0.jar, with the takx-reactive runtime bundled in.`);
    log.info("  In TAKX it runs on the JavaFX host (plugin.takx-reactive-javafx): install that once per TAKX with");
    log.info('  takx-reactive install-runtime, then the plugin with takx-reactive build --install.');
  },
});

/**
 * The manifest of a fresh scaffold: every template file with the hash of its template content (also for a file
 * `--force` kept, so an existing CLI-owned file counts as the author's until it matches the template).
 */
function manifestFile(files: readonly PlannedFile[], options: ManifestOptions): PlannedFile {
  const text = serializeManifest({
    schemaVersion: MANIFEST_SCHEMA_VERSION,
    cliVersion: CLI_VERSION,
    options,
    files: Object.fromEntries(files.filter((f) => f.template !== '').map((f) => [f.path, entryFor(f)])),
  });
  return { path: MANIFEST_PATH, content: Buffer.from(text), executable: false, template: '', owner: 'author' };
}

const NEW_PROJECT_ONLY = ['name', 'package', 'id', 'port', 'local', 'self-check'] as const;

/** Re-run in an existing project: #73. */
function upgradeProject(
  dir: string,
  flags: Partial<Record<(typeof NEW_PROJECT_ONLY)[number], unknown>> & { 'dry-run': boolean; force: boolean; replace?: string },
  cwd: string,
  log: Logger,
): void {
  const given = NEW_PROJECT_ONLY.filter((k) => flags[k] !== undefined && flags[k] !== false);
  if (given.length) {
    throw new UsageError(
      `${given.map((k) => `--${k}`).join(', ')} only apply to a new project; ${dir} already is one (it has ${PROJECT_MARKER}). ` +
        `Change the settings in ${PROJECT_MARKER}, gradle.properties or web/package.json instead.`,
    );
  }
  const shown = relative(cwd, dir) || '.';
  const markerText = readFileSync(resolve(dir, PROJECT_MARKER), 'utf-8');
  const migratedMarker = migrateMarker(markerText) ?? undefined;
  const marker = parseProjectConfig(migratedMarker?.text ?? markerText, PROJECT_MARKER);
  const manifest = readManifest(dir, CLI_VERSION);
  const options = manifest?.options ?? deriveOptions(dir, marker.pluginId);
  if (!manifest) {
    // The manifest checks its options with init's name rules (stricter than the marker's id pattern): refuse here,
    // before writing anything, rather than write a manifest that every later run rejects.
    const problem = validateId(options.id) ?? validateName(options.name) ?? validatePackage(options.package);
    if (problem) {
      throw new CliError(
        `Can't upgrade ${shown}: ${problem} (read from ${PROJECT_MARKER} and the directory name); nothing was changed.`,
        1,
        `Fix it in ${PROJECT_MARKER} (pluginId) or rename the directory, then re-run init.`,
      );
    }
  }

  const files = planScaffold({
    names: namesOf(options),
    takxReactiveVersion: CLI_VERSION,
    devPort: marker.devPort,
    sdkDependency: options.local ? `file:${VENDOR_DIR}/${sdkTarballName(CLI_VERSION)}` : CLI_VERSION,
    local: options.local,
    selfCheck: options.selfCheck,
  });
  const replace = new Set((flags.replace ?? '').split(',').map((s) => s.trim()).filter(Boolean));
  const plan = planUpgrade({ root: dir, files, options, manifest, cliVersion: CLI_VERSION, replace, migratedMarker });

  const dry = flags['dry-run'];
  log.step(dry ? `Would upgrade ${shown} to the ${CLI_VERSION} template (nothing written):` : `Upgrading ${shown} to the ${CLI_VERSION} template`);
  if (flags.force) log.warn('--force has no effect on a re-run: edited CLI-owned files are kept unless named with --replace.');
  if (plan.noManifest) {
    log.warn(`No ${MANIFEST_PATH}: every existing file that differs from the template is treated as yours.`);
  }
  for (const l of plan.report) (l.level === 'warn' ? log.warn : log.detail)(l.text);
  if (!dry) applyUpgrade(dir, plan);

  if (plan.customised.length) {
    log.warn(
      `Kept ${plan.customised.length} CLI-owned file${plan.customised.length > 1 ? 's' : ''} you edited. ` +
        `Merge your changes into the ${NEW_SUFFIX} file${plan.customised.length > 1 ? 's' : ''} and move ${plan.customised.length > 1 ? 'them' : 'it'} over the original ` +
        `(then later upgrades apply again), or re-run with --replace <file> to take the template as is.`,
    );
  }
  for (const a of plan.advice) log.warn(a);
  if (plan.ops.length === 0) {
    log.done(
      plan.customised.length
        ? `Nothing written: up to date with the ${CLI_VERSION} template apart from the edited files above.`
        : `Already up to date with the ${CLI_VERSION} template.`,
    );
  } else if (dry) {
    log.info(`Would make ${plan.ops.length} change${plan.ops.length > 1 ? 's' : ''}.`);
  } else {
    log.done(`Upgraded ${shown} to the ${CLI_VERSION} template (${plan.ops.length} change${plan.ops.length > 1 ? 's' : ''}).`);
  }
}

/** A project without a manifest (hand-made, or older than #73): the scaffold options as far as they can be read. */
function deriveOptions(dir: string, id: string): ManifestOptions {
  const props = existsSync(resolve(dir, 'gradle.properties')) ? readFileSync(resolve(dir, 'gradle.properties'), 'utf-8') : '';
  const name = defaultName(basename(dir));
  const pkg = /^\s*takxReactive\.javaPackage\s*=\s*(\S+)\s*$/m.exec(props)?.[1];
  return {
    name,
    package: pkg && validatePackage(pkg) === null ? pkg : defaultPackage(name),
    id,
    local: /^\s*takxReactive\.mavenLocal\s*=\s*true\s*$/m.test(props),
    selfCheck: existsSync(resolve(dir, 'web/src/selfCheck.ts')),
  };
}

function printNames(log: { detail(m: string): void; info(m: string): void }, n: PluginNames, devPort: number): void {
  log.info(`  App (family/type): ${n.package}/${n.name}`);
  log.info(`  Plugin id:         ${n.id}`);
  log.info(`  Plugin class:      ${n.package}.${n.className}`);
  log.info(`  Dev port:          ${devPort}`);
}

interface NameFlags {
  name?: string;
  package?: string;
  id?: string;
}

/** Flags first; then a prompt (on a terminal) or the derived default. Every value is validated. */
async function resolveNames(flags: NameFlags, dirName: string, interactive: boolean): Promise<PluginNames> {
  const rl = interactive ? createInterface({ input: process.stdin, output: process.stderr }) : undefined;
  try {
    const ask = async (label: string, given: string | undefined, fallback: string, validate: (v: string) => string | null) => {
      if (given !== undefined) {
        const problem = validate(given);
        if (problem) throw new UsageError(problem);
        return given;
      }
      if (!rl) {
        const problem = validate(fallback);
        if (problem) throw new UsageError(`${problem} (derived; pass it explicitly)`);
        return fallback;
      }
      for (;;) {
        const answer = (await rl.question(`${label} (${fallback}): `)).trim() || fallback;
        const problem = validate(answer);
        if (!problem) return answer;
        process.stderr.write(`${problem}\n`);
      }
    };
    const name = await ask('Name', flags.name, defaultName(dirName), validateName);
    const pkg = await ask('Java package (TAKX app family)', flags.package, defaultPackage(name), validatePackage);
    const id = await ask('Plugin id', flags.id, defaultId(pkg), validateId);
    return { name, package: pkg, id, className: classNameFor(name) };
  } finally {
    rl?.close();
  }
}
