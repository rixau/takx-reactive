/**
 * Output helpers. Human-facing progress (banner, step/done/warn/error) goes to stderr;
 * stdout carries only what a command is asked for (help text, `--version`, `--json`
 * results, a jar path), so it stays pipeable. See docs/decisions/70-cli-conventions.md.
 */
export interface Writer {
  write(chunk: string): unknown;
}

export interface Logger {
  /** Something is starting: "▸ Building the jar". */
  step(msg: string): void;
  /** Something finished: "✓ Built build/libs/x.jar". */
  done(msg: string): void;
  /** Not fatal, but the author should know. */
  warn(msg: string): void;
  /** Fatal or failed. */
  error(msg: string): void;
  /** An indented detail line under the previous message. */
  detail(msg: string): void;
  /** Plain human text (stderr), no prefix. */
  info(msg: string): void;
  /** Data the command was asked for (stdout). */
  out(msg: string): void;
}

function useColor(stream: Writer, env: NodeJS.ProcessEnv): boolean {
  if (env.NO_COLOR !== undefined && env.NO_COLOR !== '') return false;
  if (env.FORCE_COLOR !== undefined && env.FORCE_COLOR !== '0') return true;
  return Boolean((stream as { isTTY?: boolean }).isTTY);
}

export function createLogger(
  out: Writer = process.stdout,
  err: Writer = process.stderr,
  env: NodeJS.ProcessEnv = process.env,
): Logger {
  const color = useColor(err, env);
  const paint = (code: string, s: string) => (color ? `\x1b[${code}m${s}\x1b[0m` : s);
  const line = (w: Writer, s: string) => void w.write(`${s}\n`);
  return {
    step: (m) => line(err, `${paint('36', '▸')} ${m}`),
    done: (m) => line(err, `${paint('32', '✓')} ${m}`),
    warn: (m) => line(err, `${paint('33', '⚠')} ${m}`),
    error: (m) => line(err, `${paint('31', '✗')} ${m}`),
    detail: (m) => line(err, `  ${m}`),
    info: (m) => line(err, m),
    out: (m) => line(out, m),
  };
}

/** The process-wide logger. Commands get it through their context; prefer that in new code. */
export const log: Logger = createLogger();
