import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { readManifest, withJar } from '../preflight/jar';
import { rootAbsoluteUrls } from '../preflight/project';

/**
 * Checks a built plugin jar, after Gradle (whose `checkWebBundle` and jar checks run
 * first): a second line of defence that also catches a build.gradle that changed or
 * skipped those tasks. What it checks:
 * - `web/index.html` is there, and loads no root-absolute URL (`/assets/…` gets 403
 *   behind the runtime's session token), except in a dev jar, whose page comes from Vite;
 * - an `@AppPlugin` class is there (outside the merged bridge);
 * - no JavaFX, no takx-reactive runtime, and no jar TAKX ships, nested, by name (the compile jars, the install's
 *   jars, and the TAKX jar list's when `TAKX_JAR_LIST` is set).
 */

/** The `@AppPlugin` annotation's descriptor, as it appears in an annotated class's constant pool. */
const APP_PLUGIN = Buffer.from('Lgov/takx/api/plugin/annotations/AppPlugin;');

/** Same patterns as the takx-reactive Gradle plugin's jar check (gradle-plugin/, JarChecks). */
const JAVAFX_OR_RUNTIME =
  /^(?:javafx|com\/sun\/javafx|com\/sun\/(?:glass|prism|webkit|scenario|marlin|pisces|openpisces|media)|dev\/atakreactive\/takx\/runtime)\/|(?:^|\/)javafx-[^/]*\.jar$/;
/**
 * The three TAKX jars plugins compile against: their names are public (build.gradle names them). Every other TAKX jar
 * is recognised from the install or the private TAKX jar list, never from names written here
 * (#112).
 */
const TAKX_JAR_NAME = /(?:^|\/)(?:platform-[0-9.]+|takkernel-(?:engine|shared)-[0-9.]+)\.jar$/;

export interface JarReport {
  jar: string;
  size: number;
  entries: number;
  webFiles: number;
  pluginClasses: string[];
  manifest: Record<string, string>;
  problems: string[];
}

/**
 * Names of every jar under `<takxHome>/load` and `<takxHome>/modules`, plus every jar on the TAKX jar list
 * `$TAKX_JAR_LIST` names, if set. Empty with neither.
 */
export function takxShippedJarNames(takxHome: string | undefined, jarList: string | undefined = process.env.TAKX_JAR_LIST): Set<string> {
  const out = new Set<string>();
  if (jarList) {
    try {
      for (const m of readFileSync(jarList, 'utf-8').matchAll(/^jar (\S+\.jar)\r?$/gm)) out.add(m[1]!);
    } catch {
      /* unreadable: the Gradle guard reports it */
    }
  }
  if (!takxHome) return out;
  const walk = (d: string, depth: number) => {
    let names: string[];
    try {
      names = readdirSync(d);
    } catch {
      return;
    }
    for (const n of names) {
      const p = join(d, n);
      if (n.endsWith('.jar')) out.add(n);
      else if (depth < 12) {
        try {
          if (statSync(p).isDirectory()) walk(p, depth + 1);
        } catch {
          /* gone */
        }
      }
    }
  };
  walk(join(takxHome, 'load'), 0);
  walk(join(takxHome, 'modules'), 0);
  return out;
}

export function checkPluginJar(jar: string, opts: { takxJarNames?: Set<string>; devJar?: boolean } = {}): JarReport {
  const shipped = opts.takxJarNames ?? new Set<string>();
  return withJar(jar, (z) => {
    const names = z.entries.map((e) => e.name).filter((n) => !n.endsWith('/'));
    const problems: string[] = [];

    // A dev jar (-PtakxReactiveDevJar=true) has no bundle to check: its page comes from Vite.
    const index = opts.devJar ? null : z.read('web/index.html');
    if (opts.devJar) {
      /* no web check */
    } else if (!index) {
      problems.push('web/index.html is missing: the panel would be blank. Build web/ (takxReactive.buildWeb) or commit web/dist.');
    } else {
      const bad = rootAbsoluteUrls(index.toString('utf-8'));
      if (bad.length) {
        problems.push(`web/index.html loads root-absolute URLs (${bad.slice(0, 5).join(', ')}), which get 403 behind the session token. Set base: './' in web/vite.config.ts.`);
      }
    }

    const pluginClasses = names.filter(
      (n) => n.endsWith('.class') && !n.startsWith('dev/atakreactive/') && z.read(n)!.includes(APP_PLUGIN),
    );
    if (pluginClasses.length === 0) problems.push('no @AppPlugin class: TAKX would find no plugin in the jar.');

    const bundled = names.filter((n) => {
      const base = n.split('/').pop()!;
      return JAVAFX_OR_RUNTIME.test(n) || TAKX_JAR_NAME.test(n) || (n.endsWith('.jar') && shipped.has(base));
    });
    if (bundled.length) {
      problems.push(
        `it bundles JavaFX, the takx-reactive runtime or TAKX jars (${bundled.length} entries, e.g. ${bundled.slice(0, 5).join(', ')}): TAKX and the runtime provide them.`,
      );
    }

    return {
      jar,
      size: statSync(jar).size,
      entries: names.length,
      webFiles: names.filter((n) => n.startsWith('web/')).length,
      pluginClasses: pluginClasses.map((n) => n.replace(/\.class$/, '').replace(/\//g, '.')),
      manifest: readManifest(z) ?? {},
      problems,
    };
  });
}
