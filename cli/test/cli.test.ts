import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { cleanupAll, CLI_DIR, REPO_VERSION, runCli } from './testkit';

// Runs the built CLI (npm test builds first), the same file npm publishes.
afterAll(cleanupAll);

const BANNER = `takx-reactive v${REPO_VERSION}`;
const COMMANDS = ['init', 'dev', 'build', 'preflight', 'hook'];
/** The CLI's line in license.txt (`cli=<SPDX id>`, docs/decisions/109-licenses.md). */
const componentLicense = () =>
  /^cli=(\S+)\s*$/m.exec(readFileSync(join(CLI_DIR, '..', 'license.txt'), 'utf-8'))?.[1] ?? '<no cli= line>';

describe('takx-reactive CLI', () => {
  it('reports the version from version.txt', () => {
    const r = runCli(['--version']);
    expect(r.status).toBe(0);
    expect(r.stdout.trim()).toBe(REPO_VERSION);
  });

  it('package.json matches version.txt', () => {
    const pkg = JSON.parse(readFileSync(join(CLI_DIR, 'package.json'), 'utf-8'));
    expect(pkg.version, 'update cli/package.json to match version.txt').toBe(REPO_VERSION);
  });

  // license.txt holds each component's licence (docs/decisions/109-licenses.md); npm needs cli's in package.json.
  it('package.json license matches license.txt (cli=)', () => {
    const license = componentLicense();
    const pkg = JSON.parse(readFileSync(join(CLI_DIR, 'package.json'), 'utf-8'));
    const lock = JSON.parse(readFileSync(join(CLI_DIR, 'package-lock.json'), 'utf-8'));
    expect(pkg.license, 'run scripts/set-license.sh cli <id>: cli/package.json must match license.txt').toBe(license);
    expect(lock.packages[''].license, 'run scripts/set-license.sh: cli/package-lock.json must match').toBe(license);
  });

  // npm and pnpm refuse to publish a private package whatever the flags, so it stays private until a license is set.
  it('package.json is private exactly while license.txt says cli=PENDING', () => {
    const license = componentLicense();
    const pkg = JSON.parse(readFileSync(join(CLI_DIR, 'package.json'), 'utf-8'));
    if (license === 'PENDING') expect(pkg.private, 'run scripts/set-license.sh cli PENDING').toBe(true);
    else expect(pkg, 'run scripts/set-license.sh cli <id>: no "private" once a license is set').not.toHaveProperty('private');
  });

  it('fails on an unknown command', () => {
    const r = runCli(['nope']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('nope');
  });
});

describe('version banner', () => {
  it('-v and --version print the bare version and no banner', () => {
    for (const flag of ['-v', '--version']) {
      const r = runCli([flag]);
      expect(r.status).toBe(0);
      expect(r.stdout).toBe(`${REPO_VERSION}\n`);
      expect(r.stderr).toBe('');
    }
  });

  it.each([[[]], [['--help']], [['-h']], [['help']]])('top-level help %j: banner first, help on stdout, exit 0', (args) => {
    const r = runCli(args);
    expect(r.status).toBe(0);
    expect(r.stderrLines).toEqual([BANNER]);
    for (const cmd of COMMANDS) expect(r.stdout).toMatch(new RegExp(`^  ${cmd} +\\S`, 'm'));
    expect(r.stdout).toContain('npx @takx-reactive/cli@latest <command>');
  });

  it.each(COMMANDS)('%s --help: banner first, the command usage, exit 0, command not run', (cmd) => {
    for (const args of [[cmd, '--help'], [cmd, '-h'], ['help', cmd]]) {
      const r = runCli(args);
      expect(r.status).toBe(0);
      expect(r.stderrLines).toEqual([BANNER]);
      expect(r.stdout).toContain(`Usage: takx-reactive ${cmd}`);
      expect(r.stdout).toContain('--help');
    }
  });

  it('errors carry the banner too: unknown command, unknown option, help for an unknown command', () => {
    for (const args of [['nope'], ['--nope'], ['help', 'nope']]) {
      const r = runCli(args);
      expect(r.status, args.join(' ')).toBe(1);
      expect(r.stderrLines[0]).toBe(BANNER);
      expect(r.stderr).toContain('nope');
      expect(r.stderr).toContain('init, dev, build, preflight');
    }
  });
});

describe('flags', () => {
  it('rejects an unknown flag with the command usage, before running the command', () => {
    const r = runCli(['build', '--nope']);
    expect(r.status).toBe(1);
    expect(r.stderrLines[0]).toBe(BANNER);
    expect(r.stderr).toContain('Unknown option --nope.');
    expect(r.stderr).toContain('Usage: takx-reactive build');
    expect(r.stderr).not.toContain('not implemented');
  });

  it('rejects a flag another command takes (preflight has no --yes)', () => {
    const r = runCli(['preflight', '--yes']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Unknown option --yes.');
    expect(r.stderr).toContain('Usage: takx-reactive preflight');
  });

  it('rejects a bad --port', () => {
    for (const bad of ['80', 'abc', '70000', '5180.5']) {
      const r = runCli(['dev', '--port', bad]);
      expect(r.status).toBe(1);
      expect(r.stderr).toContain(`Invalid --port "${bad}"`);
    }
    expect(runCli(['dev', '--port']).stderr).toContain('--port needs a value <n>.');
  });

  // On Windows, dev refuses before anything else (docs/decisions/107-windows-cli-scope.md).
  const WIN = process.platform === 'win32';
  const WINDOWS_REFUSAL = "takx-reactive dev isn't supported on Windows in takx-reactive 0.1.0";

  it('accepts valid flags (dev then needs a project)', () => {
    const r = runCli(['dev', '--port=5180', '--takx', '/tmp/x', '-y']);
    expect(r.status).toBe(1);
    expect(r.stderrLines[0]).toBe(BANNER);
    expect(r.stderr).toContain(WIN ? WINDOWS_REFUSAL : 'Not in a takx-reactive project');
    expect(r.stdout).toBe('');
  });

  it('rejects extra positionals', () => {
    const r = runCli(['init', 'a', 'b']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain('Unexpected argument: b.');
  });

  it('--help after -- is a positional, not help', () => {
    const r = runCli(['dev', '--', '--help']);
    expect(r.status).toBe(1);
    expect(r.stderr).toContain(WIN ? WINDOWS_REFUSAL : 'Unknown dev subcommand "--help"');
  });
});
