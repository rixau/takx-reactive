// The auto-start entry (src/dev/autostart.ts) and the dev jar fingerprint (src/dev/fingerprint.ts), in-process.
import { chmodSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { addAutostartEntry, autostartStatus, ensureAutostart, freshPrefsFile, parseXml } from '../src/dev/autostart';
import { devJarFingerprint, fingerprintFiles } from '../src/dev/fingerprint';
import { cleanupAll, tempDir, writeTree } from './testkit';

afterEach(cleanupAll);

const APP = 'com.acme.map/Acme Map';

/** The shape of a real TAKX 5.8 ProgramProperties.xml (values made up), without an apps node. */
const OWNER_PREFS = `<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<!DOCTYPE preferences SYSTEM "http://java.sun.com/dtd/preferences.dtd">
<preferences EXTERNAL_XML_VERSION="1.0">
  <root type="user">
    <map/>
    <node name="rx">
      <map/>
      <node name="program_user_changes">
        <map>
          <entry key="LastProjectsDir" value="/home/me/TAKX &amp; co"/>
          <entry key="callSign" value="ALPHA"/>
        </map>
        <node name="windowSettings">
          <map>
            <entry key="windowBoundsX" value="10"/>
          </map>
        </node>
      </node>
    </node>
  </root>
</preferences>
`;

/** Every line of `before` is still in `after`, in order, and only `added` lines are new. */
function onlyAdded(before: string, after: string): string[] {
  const a = before.split('\n');
  const b = after.split('\n');
  const added: string[] = [];
  let i = 0;
  for (const line of b) {
    if (i < a.length && line === a[i]) i++;
    else added.push(line);
  }
  expect(i, 'every original line kept, in order').toBe(a.length);
  return added;
}

/** The entries under rx/program_user_changes/apps/configuration, as a Java Preferences import would read them. */
function configuration(xml: string): Record<string, string> {
  const root = parseXml(xml);
  const user = root.children.find((c) => c.name === 'root')!;
  let cur = user;
  for (const seg of ['rx', 'program_user_changes', 'apps', 'configuration']) {
    const n = cur.children.find((c) => c.name === 'node' && c.attrs.name === seg);
    if (!n) return {};
    cur = n;
  }
  const map = cur.children.find((c) => c.name === 'map')!;
  return Object.fromEntries(map.children.map((e) => [e.attrs.key!, e.attrs.value!]));
}

describe('addAutostartEntry', () => {
  it('adds the missing apps/configuration nodes and the entry; every other line stays as it was', () => {
    const r = addAutostartEntry(OWNER_PREFS, APP);
    expect(r.changed).toBe(true);
    if (!r.changed) return;
    expect(onlyAdded(OWNER_PREFS, r.xml)).toEqual([
      '        <node name="apps">',
      '          <map/>',
      '          <node name="configuration">',
      '            <map>',
      '              <entry key="com.acme.map/Acme Map" value="start"/>',
      '            </map>',
      '          </node>',
      '        </node>',
    ]);
    expect(configuration(r.xml)).toEqual({ [APP]: 'start' });
    // The new nodes are the last children of program_user_changes, after windowSettings.
    expect(r.xml.indexOf('windowSettings')).toBeLessThan(r.xml.indexOf('name="apps"'));
    // Running it again changes nothing.
    expect(addAutostartEntry(r.xml, APP)).toEqual({ changed: false, reason: 'present', value: 'start' });
  });

  it("adds to an existing configuration map, keeping other apps' entries; escapes the key", () => {
    const withApps = freshPrefsFile('other.family/Other', 'background');
    const app = 'com.acme/A & "B" <c>';
    const r = addAutostartEntry(withApps, app);
    if (!r.changed) throw new Error('unchanged');
    expect(onlyAdded(withApps, r.xml)).toEqual(['              <entry key="com.acme/A &amp; &quot;B&quot; &lt;c&gt;" value="start"/>']);
    expect(configuration(r.xml)).toEqual({ 'other.family/Other': 'background', [app]: 'start' });
  });

  it('expands an empty <map/>; replaces only the value of an entry set to install; leaves start/background alone', () => {
    const empty = OWNER_PREFS.replace(
      '        <node name="windowSettings">',
      '        <node name="apps">\n          <map/>\n          <node name="configuration">\n            <map/>\n          </node>\n        </node>\n        <node name="windowSettings">',
    );
    const r = addAutostartEntry(empty, APP);
    if (!r.changed) throw new Error('unchanged');
    expect(configuration(r.xml)).toEqual({ [APP]: 'start' });
    expect(r.xml).toContain('            <map>\n              <entry key="com.acme.map/Acme Map" value="start"/>\n            </map>\n');

    const install = freshPrefsFile(APP, 'install');
    const r2 = addAutostartEntry(install, APP);
    expect(r2).toMatchObject({ changed: true, action: 'replaced', previous: 'install' });
    if (r2.changed) expect(r2.xml).toBe(install.replace('value="install"', 'value="start"'));
    expect(addAutostartEntry(freshPrefsFile(APP, 'background'), APP)).toMatchObject({ changed: false, value: 'background' });
  });

  it('keeps comments, CRLF line ends and odd spacing outside the splice', () => {
    const crlf = OWNER_PREFS.replace('<map/>\n    <node name="rx">', '<map/>\n    <!-- a comment with <node name="rx"> in it -->\n    <node name="rx">').replace(/\n/g, '\r\n');
    const r = addAutostartEntry(crlf, APP);
    if (!r.changed) throw new Error('unchanged');
    expect(r.xml.startsWith(crlf.slice(0, crlf.indexOf('<node name="windowSettings">')))).toBe(true);
    expect(r.xml).toContain('<!-- a comment with <node name="rx"> in it -->');
    expect(configuration(r.xml)).toEqual({ [APP]: 'start' });
  });

  it("refuses what isn't a preferences file", () => {
    expect(() => addAutostartEntry('<foo/>', APP)).toThrow(/not a preferences file/);
    expect(() => addAutostartEntry('<preferences><root type="user">', APP)).toThrow(/unclosed/);
    expect(() => addAutostartEntry('<preferences><root type="system"><map/></root></preferences>', APP)).toThrow(/root type="user"/);
  });

  it("freshPrefsFile is seed_data's format", () => {
    const f = freshPrefsFile('a.b/App One');
    expect(f).toContain('<node name="program_user_changes">');
    expect(configuration(f)).toEqual({ 'a.b/App One': 'start' });
  });
});

describe('ensureAutostart (the file)', () => {
  function projectData(prefs: string | null, local = true): string {
    const pd = join(tempDir(), 'ProjectData');
    mkdirSync(pd, { recursive: true });
    if (local) writeFileSync(join(pd, 'LocalProgramProperties.xml'), '<preferences/>');
    if (prefs !== null) writeFileSync(join(pd, 'ProgramProperties.xml'), prefs);
    return pd;
  }
  const env = () => ({ XDG_STATE_HOME: join(tempDir(), 'state') });

  it('backs the file up, then writes it (same mode); a second call changes nothing', () => {
    const pd = projectData(OWNER_PREFS);
    chmodSync(join(pd, 'ProgramProperties.xml'), 0o640);
    const e = env();
    const r = ensureAutostart({ projectDataDir: pd, app: APP, takxRunning: () => false, env: e });
    expect(r.status).toBe('added');
    if (r.status !== 'added') return;
    expect(readFileSync(join(r.backup!, 'ProgramProperties.xml'), 'utf-8')).toBe(OWNER_PREFS);
    expect(r.backup!.startsWith(join(e.XDG_STATE_HOME, 'takx-reactive', 'prefs-backup'))).toBe(true);
    expect(JSON.parse(readFileSync(join(r.backup!, 'backup.json'), 'utf-8'))).toMatchObject({ file: join(pd, 'ProgramProperties.xml') });
    expect(configuration(readFileSync(join(pd, 'ProgramProperties.xml'), 'utf-8'))).toEqual({ [APP]: 'start' });
    expect(statSync(join(pd, 'ProgramProperties.xml')).mode & 0o777).toBe(0o640);
    expect(readdirSync(pd).sort()).toEqual(['LocalProgramProperties.xml', 'ProgramProperties.xml']); // no temp file left
    expect(ensureAutostart({ projectDataDir: pd, app: APP, takxRunning: () => false, env: e })).toEqual({ status: 'present', file: join(pd, 'ProgramProperties.xml') });
    expect(autostartStatus(pd, APP)).toBe('present');
  });

  it('never writes while TAKX runs (the file is left byte for byte, no backup made)', () => {
    const pd = projectData(OWNER_PREFS);
    const e = env();
    expect(() => ensureAutostart({ projectDataDir: pd, app: APP, takxRunning: () => true, env: e })).toThrow(/TAKX is running/);
    expect(readFileSync(join(pd, 'ProgramProperties.xml'), 'utf-8')).toBe(OWNER_PREFS);
    expect(autostartStatus(pd, APP)).toBe('missing');
  });

  it('creates the file when only LocalProgramProperties.xml exists; does nothing without it or without ProjectData', () => {
    const pd = projectData(null);
    expect(ensureAutostart({ projectDataDir: pd, app: APP, takxRunning: () => false, env: env() })).toMatchObject({ status: 'created', backup: null });
    expect(readFileSync(join(pd, 'ProgramProperties.xml'), 'utf-8')).toBe(freshPrefsFile(APP));
    const bare = projectData(null, false);
    expect(ensureAutostart({ projectDataDir: bare, app: APP, takxRunning: () => false, env: env() }).status).toBe('no-local-prefs');
    expect(readdirSync(bare)).toEqual([]);
    expect(ensureAutostart({ projectDataDir: join(tempDir(), 'nope'), app: APP, takxRunning: () => false, env: env() }).status).toBe('no-projectdata');
  });

  it('an unparseable file is left alone, with an error', () => {
    const pd = projectData('<preferences><root type="user">');
    expect(() => ensureAutostart({ projectDataDir: pd, app: APP, takxRunning: () => false, env: env() })).toThrow(/left as it was/);
    expect(readFileSync(join(pd, 'ProgramProperties.xml'), 'utf-8')).toBe('<preferences><root type="user">');
  });
});

describe('devJarFingerprint', () => {
  function project(): string {
    const root = tempDir();
    writeTree(root, {
      'build.gradle': "apply from: 'takx-reactive.gradle'\n",
      'settings.gradle': '',
      'gradle.properties': 'takxReactive.version=0.1.0\n',
      'takx-reactive.gradle': '// cli\n',
      'takx-reactive.json': '{"schemaVersion":1,"pluginId":"a.b","devPort":5180}',
      'gradle/wrapper/gradle-wrapper.properties': 'x',
      'src/main/java/a/b/P.java': 'class P {}',
      'src/main/resources/icons/plugin.png': 'png',
      'src/test/java/a/b/PTest.java': 'class PTest {}',
      'web/src/App.tsx': 'export {}',
      'web/package.json': '{}',
      'build/libs/x.jar': 'jar',
      '.gradle/cache': 'x',
    });
    return root;
  }

  it('covers src/main, the Gradle files and the CLI-owned build file; not web/, tests, build output or the marker', () => {
    expect(fingerprintFiles(project())).toEqual([
      'build.gradle',
      'gradle.properties',
      'gradle/wrapper/gradle-wrapper.properties',
      'settings.gradle',
      'src/main/java/a/b/P.java',
      'src/main/resources/icons/plugin.png',
      'takx-reactive.gradle',
    ]);
  });

  it('changes with a Java, resource, Gradle or properties edit, and the plugin id; not with web/ or devPort', () => {
    const root = project();
    const base = devJarFingerprint(root, 'a.b');
    expect(base).toMatch(/^v1:[0-9a-f]{64}$/);
    const same = (edit: () => void) => {
      edit();
      return devJarFingerprint(root, 'a.b') === base;
    };
    expect(same(() => writeFileSync(join(root, 'web/src/App.tsx'), 'export const x = 1'))).toBe(true);
    expect(same(() => writeFileSync(join(root, 'takx-reactive.json'), '{"schemaVersion":1,"pluginId":"a.b","devPort":5999}'))).toBe(true);
    expect(same(() => writeFileSync(join(root, 'src/test/java/a/b/PTest.java'), '// changed'))).toBe(true);
    expect(devJarFingerprint(root, 'other')).not.toBe(base);
    for (const [f, c] of [
      ['src/main/java/a/b/P.java', 'class P { int x; }'],
      ['src/main/resources/icons/plugin.png', 'png2'],
      ['gradle.properties', 'takxReactive.version=0.1.1\n'],
      ['takx-reactive.gradle', '// cli v2\n'],
      ['build.gradle', "apply from: 'takx-reactive.gradle'\ndependencies {}\n"],
    ] as const) {
      const root2 = project();
      const before = devJarFingerprint(root2, 'a.b');
      writeFileSync(join(root2, f), c);
      expect(devJarFingerprint(root2, 'a.b'), f).not.toBe(before);
    }
    const root3 = project();
    const before = devJarFingerprint(root3, 'a.b');
    writeTree(root3, { 'src/main/java/a/b/New.java': 'class New {}' });
    expect(devJarFingerprint(root3, 'a.b')).not.toBe(before);
  });
});
