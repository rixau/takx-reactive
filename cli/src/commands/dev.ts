import { pick } from '../lib/args';
import { defineCommand, notImplemented } from '../lib/command';

// Stub: #76 implements it (subcommands `dev install` and `dev serve` take the positional).
export const dev = defineCommand({
  name: 'dev',
  summary: 'Run the plugin in TAKX with the UI served by Vite and hot reload',
  usage: ['dev [--port <n>] [--takx <path>] [--yes]'],
  flags: { ...pick('port', 'takx', 'yes') },
  maxPositionals: 1,
  run() {
    notImplemented('dev');
  },
});
