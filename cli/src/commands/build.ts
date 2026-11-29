import { pick } from '../lib/args';
import { defineCommand, notImplemented } from '../lib/command';

// Stub: #74 implements it (and `--install`).
export const build = defineCommand({
  name: 'build',
  summary: 'Build the plugin jar with its web assets',
  usage: ['build [--takx <path>] [--yes]'],
  flags: { ...pick('takx', 'yes') },
  run() {
    notImplemented('build');
  },
});
