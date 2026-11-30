import { pick } from '../lib/args';
import { defineCommand, notImplemented } from '../lib/command';

// Stub: #75 implements it.
export const preflight = defineCommand({
  name: 'preflight',
  summary: 'Check that this machine can build and run a takx-reactive plugin',
  usage: ['preflight [--takx <path>]'],
  flags: { ...pick('takx') },
  run() {
    notImplemented('preflight');
  },
});
