import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { reportPreflight, runPreflight } from '../preflight';

export const preflight = defineCommand({
  name: 'preflight',
  summary: 'Check that this machine can build and run a takx-reactive plugin',
  usage: ['preflight [--takx <path>] [--dev] [--port <n>] [--json]'],
  flags: {
    ...pick('takx', 'port'),
    dev: { type: 'boolean', description: 'Check for `dev` (dev runtime, free dev port)' },
    json: { type: 'boolean', description: 'Print the results as JSON on stdout' },
  },
  details: [
    'Checks the TAKX install (5.8.x), JDK 17+, Node 22+, the runtime plugin and its',
    "compatibility with the project's bridge, other plugins bundling JavaFX, and, in a",
    "project, its marker, Vite base './', web/dist and dev port. Read-only.",
    'Exit 0 when nothing fails (warnings allowed), 1 otherwise.',
  ],
  async run({ flags, cwd, env, log }) {
    const r = await runPreflight({ cwd, env, takx: flags.takx, dev: flags.dev, port: flags.port });
    reportPreflight(r, log);
    if (flags.json) log.out(JSON.stringify(r, null, 2));
    return r.ok ? 0 : 1;
  },
});
