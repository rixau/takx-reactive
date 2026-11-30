import { spawn as nodeSpawn, type ChildProcess, type SpawnOptions } from 'node:child_process';
import { CliError } from './errors';

/** Quote a command line for display (copy-pasteable into a POSIX shell). */
export function formatCommand(cmd: string, args: readonly string[] = []): string {
  return [cmd, ...args]
    .map((a) => (/^[\w@%+=:,./-]+$/.test(a) ? a : `'${a.replace(/'/g, `'\\''`)}'`))
    .join(' ');
}

/** A child process that couldn't start or exited badly. The message names the command. */
export class ExecError extends CliError {
  constructor(
    readonly command: string,
    readonly code: number | null,
    readonly signal: NodeJS.Signals | null,
    readonly stdout: string,
    readonly stderr: string,
    reason: string,
  ) {
    super(`${reason}: ${command}${tail(stderr || stdout)}`);
    this.name = 'ExecError';
  }
}

function tail(output: string, lines = 15): string {
  const t = output.trimEnd();
  if (!t) return '';
  const all = t.split('\n');
  const shown = all.slice(-lines).map((l) => `    ${l}`);
  return `\n${all.length > lines ? '    …\n' : ''}${shown.join('\n')}`;
}

export interface ExecOptions {
  cwd?: string;
  env?: NodeJS.ProcessEnv;
  /** Text written to the child's stdin. */
  input?: string;
  /** Kill the child (SIGTERM) after this many ms and fail. */
  timeoutMs?: number;
  /** Reject on a non-zero exit (default true). */
  check?: boolean;
  /**
   * Run through the system shell. Only for a `.cmd` on Windows (npm is `npm.cmd` there, which Node runs only through
   * cmd.exe); `args` are then joined unquoted, so the caller quotes them.
   */
  shell?: boolean;
}

export interface ExecResult {
  code: number | null;
  signal: NodeJS.Signals | null;
  stdout: string;
  stderr: string;
}

function reasonFor(code: number | null, signal: NodeJS.Signals | null, timedOut: boolean): string {
  if (timedOut) return 'Command timed out';
  if (signal) return `Command killed by ${signal}`;
  return `Command failed (exit ${code})`;
}

function startError(cmd: string, command: string, e: NodeJS.ErrnoException): ExecError {
  const reason = e.code === 'ENOENT' ? `Command not found (${cmd} is not on PATH or doesn't exist)` : `Could not start command (${e.message})`;
  return new ExecError(command, null, null, '', '', reason);
}

/**
 * Run a command and capture its output. No shell: `args` are passed as is. With
 * `check` (the default) a non-zero exit, a signal, a timeout or a missing binary
 * rejects with an {@link ExecError} that names the command and shows its last output.
 */
export function exec(cmd: string, args: readonly string[] = [], opts: ExecOptions = {}): Promise<ExecResult> {
  const command = formatCommand(cmd, args);
  const check = opts.check ?? true;
  return new Promise((resolve, reject) => {
    let child: ChildProcess;
    try {
      child = nodeSpawn(cmd, args, { cwd: opts.cwd, env: opts.env, stdio: ['pipe', 'pipe', 'pipe'], shell: opts.shell });
    } catch (e) {
      reject(startError(cmd, command, e as NodeJS.ErrnoException));
      return;
    }
    let stdout = '';
    let stderr = '';
    let timedOut = false;
    child.stdout!.setEncoding('utf-8').on('data', (d: string) => (stdout += d));
    child.stderr!.setEncoding('utf-8').on('data', (d: string) => (stderr += d));
    const timer =
      opts.timeoutMs === undefined
        ? undefined
        : setTimeout(() => {
            timedOut = true;
            child.kill('SIGTERM');
          }, opts.timeoutMs);
    child.on('error', (e) => {
      clearTimeout(timer);
      reject(startError(cmd, command, e as NodeJS.ErrnoException));
    });
    child.on('close', (code, signal) => {
      clearTimeout(timer);
      if (timedOut || (check && (code !== 0 || signal))) {
        reject(new ExecError(command, code, signal, stdout, stderr, reasonFor(code, signal, timedOut)));
      } else {
        resolve({ code, signal, stdout, stderr });
      }
    });
    child.stdin!.on('error', () => {
      /* the child may exit without reading stdin */
    });
    child.stdin!.end(opts.input ?? '');
  });
}

export interface SpawnResult {
  code: number | null;
  signal: NodeJS.Signals | null;
}

export interface RunOptions extends Omit<SpawnOptions, 'stdio'> {
  /** Reject on a non-zero exit (default true). */
  check?: boolean;
}

/**
 * Run a command with the terminal attached (inherited stdio), e.g. Gradle, and wait for
 * it. Rejects with an {@link ExecError} naming the command on failure (with `check`).
 */
export function run(cmd: string, args: readonly string[] = [], opts: RunOptions = {}): Promise<SpawnResult> {
  const { check = true, ...spawnOpts } = opts;
  const command = formatCommand(cmd, args);
  return new Promise((resolve, reject) => {
    let child: ChildProcess;
    try {
      child = nodeSpawn(cmd, args, { ...spawnOpts, stdio: 'inherit' });
    } catch (e) {
      reject(startError(cmd, command, e as NodeJS.ErrnoException));
      return;
    }
    child.on('error', (e) => reject(startError(cmd, command, e as NodeJS.ErrnoException)));
    child.on('close', (code, signal) => {
      if (check && (code !== 0 || signal)) {
        reject(new ExecError(command, code, signal, '', '', reasonFor(code, signal, false)));
      } else {
        resolve({ code, signal });
      }
    });
  });
}

/**
 * Start a long-running child (Vite, TAKX) and return it without waiting. A failure to
 * start is reported through `onError` with the command named, rather than as an
 * unhandled 'error' event.
 */
export function spawnProcess(
  cmd: string,
  args: readonly string[],
  opts: SpawnOptions,
  onError: (e: ExecError) => void,
): ChildProcess {
  const child = nodeSpawn(cmd, args, opts);
  child.on('error', (e) => onError(startError(cmd, formatCommand(cmd, args), e as NodeJS.ErrnoException)));
  return child;
}
