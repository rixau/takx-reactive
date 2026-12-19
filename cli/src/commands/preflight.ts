import { pick } from '../lib/args';
import { defineCommand } from '../lib/command';
import { reportPreflight, runPreflight } from '../preflight';

export const preflight = defineCommand({
  name: 'preflight',
  summary: 'Check that this machine can build and run a takx-reactive plugin',
  usage: ['preflight [--takx <path>] [--dev] [--port <n>] [--json]'],
  flags: {
    ...pick('takx', 'port'),
    dev: { type: 'boolean', description: "Check for `dev` (free dev port; the project's own dev jar is expected)" },
    json: { type: 'boolean', description: 'Print the results as JSON on stdout' },
  },
  details: [
    'Checks the TAKX install (5.8.x), JDK 17+, Node 22+, the JavaFX host and the plugins on it, and, in a',
    "project, its marker, Vite base './', web/dist and dev port. Read-only.",
    'Since takx-reactive 0.3 each plugin bundles its own runtime and TAKX needs one shared jar, the JavaFX host',
    '(plugin.takx-reactive-javafx-<v>.jar; `takx-reactive install-runtime` installs it). Plugins are told apart by their',
    'manifest (TAKX-Reactive-Model: bundled) and class strings. Fails on: no host, more than one host, a 0.1/0.2',
    'runtime (plugin.takx-reactive-runtime-*.jar) beside the host (two JavaFX in one TAKX), a host API level below what',
    'an installed plugin needs. Warns on: 0.1/0.2 plugins (rebuild them on 0.3), dev-built plugins (they carry the',
    "runtime's test hook), the runtime library (takx-runtime-*.jar) in plugins/, plugins bundling JavaFX.",
    'Exit 0 when nothing fails (warnings allowed), 1 otherwise.',
  ],
  async run({ flags, cwd, env, log }) {
    const r = await runPreflight({ cwd, env, takx: flags.takx, dev: flags.dev, port: flags.port });
    reportPreflight(r, log);
    if (flags.json) log.out(JSON.stringify(r, null, 2));
    return r.ok ? 0 : 1;
  },
});
