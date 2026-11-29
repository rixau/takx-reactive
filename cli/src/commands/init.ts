import { pick } from '../lib/args';
import { defineCommand, notImplemented } from '../lib/command';

// Stub: #72 (scaffold) and #73 (in-place upgrade) implement it.
export const init = defineCommand({
  name: 'init',
  summary: 'Scaffold a TAKX plugin with a React UI, or upgrade one in place',
  usage: ['init [dir] [--dry-run] [--yes]'],
  flags: { ...pick('dry-run', 'yes') },
  maxPositionals: 1,
  run() {
    notImplemented('init');
  },
});
