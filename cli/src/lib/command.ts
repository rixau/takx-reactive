import { type FlagSpec, type FlagValues } from './args';
import { CliError } from './errors';
import { type Logger } from './log';

/** What a command's `run` receives after the dispatcher has parsed its arguments. */
export interface CommandContext<S extends FlagSpec> {
  flags: FlagValues<S>;
  positionals: string[];
  /** The working directory the CLI was started in. */
  cwd: string;
  env: NodeJS.ProcessEnv;
  log: Logger;
}

/**
 * One command. Each lives in `src/commands/<name>.ts` and is listed once in
 * `src/commands/registry.ts`; the dispatcher (`src/index.ts`) never changes per command.
 */
export interface Command<S extends FlagSpec = FlagSpec> {
  name: string;
  /** One line for the top-level help. */
  summary: string;
  /** Synopsis lines after the binary name, e.g. `['dev [--port <n>]', 'dev serve']`. */
  usage: string[];
  /** Extra help text shown under the flags by `<command> --help`. */
  details?: string[];
  /** Flags this command accepts (anything else is a usage error). `--help`/`-h` is always accepted. */
  flags: S;
  /** Maximum positional arguments (default 0). */
  maxPositionals?: number;
  /** Exit code; `void` means 0. Throw a CliError for an expected failure. */
  run(ctx: CommandContext<S>): Promise<number | void> | number | void;
}

/** Identity helper that keeps the flag spec's literal types for `run`'s `flags`. */
export function defineCommand<const S extends FlagSpec>(cmd: Command<S>): Command<S> {
  return cmd;
}

/** What a stub command throws until its ticket implements it. */
export function notImplemented(name: string): never {
  throw new CliError(`takx-reactive ${name} is not implemented yet.`);
}
