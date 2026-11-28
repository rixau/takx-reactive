// Placeholder. Phase 4 adds init, dev, build and preflight.
declare const __CLI_VERSION__: string;

const COMMANDS = ['init', 'dev', 'build', 'preflight'] as const;

function usage(): string {
  return [
    `takx-reactive ${__CLI_VERSION__}`,
    '',
    'Usage: takx-reactive <command>',
    '',
    `Commands (not implemented yet): ${COMMANDS.join(', ')}`,
  ].join('\n');
}

const [arg] = process.argv.slice(2);
if (arg === '--version' || arg === '-v') {
  console.log(__CLI_VERSION__);
} else if (arg === undefined || arg === '--help' || arg === '-h') {
  console.log(usage());
} else {
  console.error(`takx-reactive ${__CLI_VERSION__}: unknown or unimplemented command "${arg}"`);
  process.exitCode = 1;
}
