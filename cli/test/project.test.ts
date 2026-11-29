import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { CliError } from '../src/lib/errors';
import { findProjectRoot, parseProjectConfig, PROJECT_MARKER, readProject, requireProject } from '../src/lib/project';
import { cleanupAll, makeProject, tempDir } from './testkit';

afterAll(cleanupAll);

describe('findProjectRoot', () => {
  it('finds the marker in the start dir and walks up from nested dirs', () => {
    const root = makeProject();
    const deep = join(root, 'web', 'src', 'pages');
    mkdirSync(deep, { recursive: true });
    expect(findProjectRoot(root)).toBe(root);
    expect(findProjectRoot(deep)).toBe(root);
  });

  it('returns the nearest marker when projects nest', () => {
    const outer = makeProject();
    const inner = join(outer, 'sub');
    mkdirSync(inner);
    writeFileSync(join(inner, PROJECT_MARKER), '{}');
    expect(findProjectRoot(join(inner))).toBe(inner);
  });

  it('is null outside a project, and ignores a directory named like the marker', () => {
    const d = tempDir();
    expect(findProjectRoot(d)).toBeNull();
    mkdirSync(join(d, PROJECT_MARKER));
    expect(findProjectRoot(d)).toBeNull();
  });

  it('does not treat settings.gradle as a project (unlike atak-reactive)', () => {
    const d = makeProject({ config: null, files: { 'settings.gradle': '' } });
    expect(findProjectRoot(d)).toBeNull();
  });
});

describe('project marker', () => {
  it('reads a valid marker and keeps unknown keys', () => {
    const root = makeProject({ config: { pluginId: 'com.acme.map', devPort: 5180, app: 'Acme/Map' } as never });
    const p = readProject(root);
    expect(p.config).toEqual({ schemaVersion: 1, pluginId: 'com.acme.map', devPort: 5180, app: 'Acme/Map' });
    expect(requireProject(join(root)).root).toBe(root);
  });

  it.each([
    ['not json', '{', 'not JSON'],
    ['an array', '[]', 'expected a JSON object'],
    ['no schemaVersion', '{"pluginId":"a","devPort":5180}', '"schemaVersion" must be 1'],
    ['bad id (uppercase)', '{"schemaVersion":1,"pluginId":"Acme","devPort":5180}', '"pluginId" must match'],
    ['bad id (too long)', JSON.stringify({ schemaVersion: 1, pluginId: 'a'.repeat(65), devPort: 5180 }), '"pluginId" must match'],
    ['bad port', '{"schemaVersion":1,"pluginId":"a","devPort":80}', '"devPort" must be an integer 1024-65535'],
    ['string port', '{"schemaVersion":1,"pluginId":"a","devPort":"5180"}', '"devPort" must be an integer'],
  ])('rejects %s', (_what, text, msg) => {
    expect(() => parseProjectConfig(text, '/p/takx-reactive.json')).toThrow(msg);
    expect(() => parseProjectConfig(text, '/p/takx-reactive.json')).toThrow('/p/takx-reactive.json is invalid');
  });

  it('says to update the CLI for a newer schemaVersion', () => {
    try {
      parseProjectConfig('{"schemaVersion":2,"pluginId":"a","devPort":5180}');
      expect.unreachable();
    } catch (e) {
      expect(e).toBeInstanceOf(CliError);
      expect((e as CliError).message).toContain('newer than this CLI understands');
      expect((e as CliError).hint).toContain('@takx-reactive/cli@latest');
    }
  });

  it('requireProject outside a project says how to make one', () => {
    expect(() => requireProject(tempDir())).toThrow(/Not in a takx-reactive project \(no takx-reactive\.json/);
  });
});
