import { existsSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { CliError } from './errors';

/**
 * The project marker: `takx-reactive.json` at the plugin project's root, written by
 * `init` and committed. Every command finds the project by walking up to it.
 * Shape and rules: docs/decisions/70-project-marker.md.
 */
export const PROJECT_MARKER = 'takx-reactive.json';

/** The marker format version this CLI reads and writes. */
export const PROJECT_SCHEMA_VERSION = 1;

/** Plugin id rule from 6-asset-server-per-plugin.md (the asset server's owner id). */
export const PLUGIN_ID_PATTERN = /^[a-z0-9._-]{1,64}$/;

export interface ProjectConfig {
  schemaVersion: 1;
  /** The plugin's asset-server owner id (`ReactivePanel.builder` owner). */
  pluginId: string;
  /** Vite's dev port for this plugin; `--port` overrides it for one run. */
  devPort: number;
  /** Keys added by later CLI versions, kept as is. */
  [key: string]: unknown;
}

export interface Project {
  root: string;
  markerPath: string;
  config: ProjectConfig;
}

/** Walk up from `startDir` to the nearest directory holding the marker. Null if none. */
export function findProjectRoot(startDir: string = process.cwd()): string | null {
  let dir = resolve(startDir);
  for (;;) {
    const marker = join(dir, PROJECT_MARKER);
    if (existsSync(marker) && statSync(marker).isFile()) return dir;
    const parent = dirname(dir);
    if (parent === dir) return null;
    dir = parent;
  }
}

/** Parse and validate a marker's contents. Throws a {@link CliError} naming the file and the problem. */
export function parseProjectConfig(text: string, path = PROJECT_MARKER): ProjectConfig {
  const bad = (why: string) =>
    new CliError(`${path} is invalid: ${why}.`, 1, `It is written by "takx-reactive init"; fix it by hand or re-run init.`);
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch (e) {
    throw bad(`not JSON (${(e as Error).message})`);
  }
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) throw bad('expected a JSON object');
  const o = raw as Record<string, unknown>;
  if (o.schemaVersion !== PROJECT_SCHEMA_VERSION) {
    if (typeof o.schemaVersion === 'number' && o.schemaVersion > PROJECT_SCHEMA_VERSION) {
      throw new CliError(
        `${path} has schemaVersion ${o.schemaVersion}, newer than this CLI understands (${PROJECT_SCHEMA_VERSION}).`,
        1,
        'Run the newest CLI: npx @takx-reactive/cli@latest <command>',
      );
    }
    throw bad(`"schemaVersion" must be ${PROJECT_SCHEMA_VERSION}`);
  }
  if (typeof o.pluginId !== 'string' || !PLUGIN_ID_PATTERN.test(o.pluginId)) {
    throw bad(`"pluginId" must match ${PLUGIN_ID_PATTERN.source}`);
  }
  if (typeof o.devPort !== 'number' || !Number.isInteger(o.devPort) || o.devPort < 1024 || o.devPort > 65535) {
    throw bad('"devPort" must be an integer 1024-65535');
  }
  return o as ProjectConfig;
}

export function readProject(root: string): Project {
  const markerPath = join(root, PROJECT_MARKER);
  let text: string;
  try {
    text = readFileSync(markerPath, 'utf-8');
  } catch (e) {
    throw new CliError(`Can't read ${markerPath}: ${(e as Error).message}`);
  }
  return { root, markerPath, config: parseProjectConfig(text, markerPath) };
}

/** The project containing `startDir`, or a {@link CliError} saying how to make one. */
export function requireProject(startDir: string = process.cwd()): Project {
  const root = findProjectRoot(startDir);
  if (!root) {
    throw new CliError(
      `Not in a takx-reactive project (no ${PROJECT_MARKER} in ${resolve(startDir)} or any parent).`,
      1,
      'Create one with "takx-reactive init", or cd into an existing project.',
    );
  }
  return readProject(root);
}
