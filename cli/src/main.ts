import { COMMANDS } from './commands/registry';
import { formatFlags, parseArgs } from './lib/args';
import { type Command } from './lib/command';
import { CliError, UsageError } from './lib/errors';
import { createLogger, type Logger } from './lib/log';
import { checkForUpdate, NO_UPDATE_CHECK_ENV, updateWarning } from './lib/updateCheck';
import { BIN_NAME, bannerLine, CLI_VERSION, PACKAGE_NAME } from './lib/version';

export interface MainOptions {
  env?: NodeJS.ProcessEnv;
  cwd?: string;
  log?: Logger;
  commands?: readonly Command[];
  /** Whether stdout is a terminal (default: process.stdout.isTTY). The update check only runs on one. */
  stdoutIsTTY?: boolean;
}

const HELP_FLAGS = new Set(['--help', '-h']);

function commandUsage(cmd: Command): string[] {
  return cmd.usage.map((u, i) => `${i === 0 ? 'Usage: ' : '       '}${BIN_NAME} ${u}`);
}

export function commandHelp(cmd: Command): string {
  const flags = formatFlags({ ...cmd.flags, help: { type: 'boolean', short: 'h', description: 'Show this help' } });
  return [cmd.summary, '', ...commandUsage(cmd), '', 'Options:', ...flags, ...(cmd.details ? ['', ...cmd.details] : [])].join('\n');
}

export function topHelp(commands: readonly Command[]): string {
  const width = Math.max(...commands.map((c) => c.name.length));
  return [
    'React UIs for TAKX plugins.',
    '',
    `Usage: ${BIN_NAME} <command> [options]`,
    '',
    'Commands:',
    ...commands.map((c) => `  ${c.name.padEnd(width)}  ${c.summary}`),
    '',
    'Options:',
    '  -h, --help     Show help (also "<command> --help")',
    '  -v, --version  Print the version and nothing else',
    '',
    'Every command first prints the running version. npx can reuse an older cached',
    'copy, so run the newest one with:',
    `  npx ${PACKAGE_NAME}@latest <command>`,
    `Set ${NO_UPDATE_CHECK_ENV}=1 to skip the check for a newer version.`,
  ].join('\n');
}

/** Run the CLI with `argv` (without node and the script path). Resolves to the exit code. */
export async function main(argv: readonly string[], opts: MainOptions = {}): Promise<number> {
  const env = opts.env ?? process.env;
  const cwd = opts.cwd ?? process.cwd();
  const log = opts.log ?? createLogger(process.stdout, process.stderr, env);
  const commands = opts.commands ?? COMMANDS;
  const [first, ...rest] = argv;

  // The one output without the banner: scripts compare it.
  if (first === '--version' || first === '-v') {
    log.out(CLI_VERSION);
    return 0;
  }

  // Printed first by everything else, errors and help included, so a stale npx copy is obvious.
  log.info(bannerLine());

  if (first === undefined || HELP_FLAGS.has(first)) {
    log.out(topHelp(commands));
    return 0;
  }
  if (first === 'help') {
    const target = rest[0];
    const cmd = target === undefined ? undefined : commands.find((c) => c.name === target);
    if (target !== undefined && !cmd) {
      log.error(`Unknown command "${target}".`);
      log.detail(`Commands: ${commands.map((c) => c.name).join(', ')}`);
      return 1;
    }
    log.out(cmd ? commandHelp(cmd) : topHelp(commands));
    return 0;
  }

  const cmd = commands.find((c) => c.name === first);
  if (!cmd) {
    log.error(first.startsWith('-') ? `Unknown option ${first}.` : `Unknown command "${first}".`);
    log.detail(`Commands: ${commands.map((c) => c.name).join(', ')}. Run "${BIN_NAME} --help" for usage.`);
    return 1;
  }

  const dashDash = rest.indexOf('--');
  if (rest.slice(0, dashDash < 0 ? undefined : dashDash).some((a) => HELP_FLAGS.has(a))) {
    log.out(commandHelp(cmd));
    return 0;
  }

  let parsed;
  try {
    parsed = parseArgs(rest, cmd.flags, { cwd, maxPositionals: cmd.maxPositionals ?? 0 });
  } catch (e) {
    if (!(e instanceof UsageError)) throw e;
    log.error(e.message);
    for (const l of commandUsage(cmd)) log.info(l);
    log.info(`Run "${BIN_NAME} ${cmd.name} --help" for the options.`);
    return e.exitCode;
  }

  const latest = await checkForUpdate({ current: CLI_VERSION, env, isTTY: opts.stdoutIsTTY ?? Boolean(process.stdout.isTTY) });
  if (latest) {
    const [headline, hint] = updateWarning(latest, CLI_VERSION, cmd.name);
    log.warn(headline!);
    log.info(hint!);
  }

  try {
    const code = await cmd.run({ flags: parsed.flags, positionals: parsed.positionals, cwd, env, log });
    return typeof code === 'number' ? code : 0;
  } catch (e) {
    if (e instanceof CliError) {
      log.error(e.message);
      if (e.hint) log.detail(e.hint);
      return e.exitCode;
    }
    const err = e as Error;
    log.error(`Unexpected error in "${cmd.name}": ${err?.message ?? String(e)}`);
    if (env.TAKX_REACTIVE_DEBUG && err?.stack) log.info(err.stack);
    else log.detail('Set TAKX_REACTIVE_DEBUG=1 for a stack trace.');
    return 1;
  }
}
