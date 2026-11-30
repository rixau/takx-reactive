import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { COMMON_FLAGS, formatFlags, parseArgs, pick } from '../src/lib/args';
import { UsageError } from '../src/lib/errors';

const spec = { ...pick('port', 'takx', 'yes', 'dry-run'), name: { type: 'string', value: '<name>', description: 'Name' } } as const;

describe('parseArgs', () => {
  it('parses every flag type, both --x v and --x=v, and short aliases', () => {
    const r = parseArgs(['--port', '5180', '--takx=rel/takx', '-y', '--name', 'foo', 'pos'], spec, { cwd: '/work', maxPositionals: 1 });
    // resolve: on Windows '/work' is on the current drive (cli-windows, #107).
    expect(r.flags).toEqual({ port: 5180, takx: resolve('/work', 'rel/takx'), yes: true, 'dry-run': false, name: 'foo' });
    expect(r.positionals).toEqual(['pos']);
  });

  it('booleans default to false; absent values are undefined', () => {
    const r = parseArgs([], spec);
    expect(r.flags.yes).toBe(false);
    expect(r.flags['dry-run']).toBe(false);
    expect(r.flags.port).toBeUndefined();
  });

  it('keeps absolute paths', () => {
    expect(parseArgs(['--takx', '/opt/x'], spec, { cwd: '/work' }).flags.takx).toBe('/opt/x');
  });

  it.each([
    [['--nope'], 'Unknown option --nope.'],
    [['-q'], 'Unknown option -q.'],
    [['--port'], '--port needs a value <n>.'],
    [['--port', '--yes'], '--port needs a value <n>.'],
    [['--port', '1023'], 'Invalid --port "1023"'],
    [['--port', '65536'], 'Invalid --port "65536"'],
    [['--port', '0x1f90'], 'Invalid --port "0x1f90"'],
    [['--port='], 'Invalid --port ""'],
    [['--yes=true'], "--yes doesn't take a value."],
    [['--yes', '-y'], '-y given more than once.'],
    [['--takx='], '--takx needs a non-empty path.'],
    [['a', 'b'], 'Unexpected arguments: a b.'],
  ])('%j → %s', (argv, msg) => {
    expect(() => parseArgs(argv, spec, { maxPositionals: 0 })).toThrow(UsageError);
    expect(() => parseArgs(argv, spec, { maxPositionals: 0 })).toThrow(msg);
  });

  it('a lone "-" is a positional and a value; "--" ends flags', () => {
    expect(parseArgs(['-'], spec).positionals).toEqual(['-']);
    expect(parseArgs(['--name', '-'], spec).flags.name).toBe('-');
    expect(parseArgs(['--', '--nope', '-y'], spec).positionals).toEqual(['--nope', '-y']);
  });

  it('does not treat inherited object keys as flags', () => {
    expect(() => parseArgs(['--toString'], spec)).toThrow('Unknown option --toString.');
  });
});

describe('formatFlags', () => {
  it('aligns names and shows aliases and placeholders', () => {
    const lines = formatFlags(pick('port', 'yes'));
    expect(lines).toEqual(['      --port <n>  Dev server port (1024-65535)', `  -y, --yes       ${COMMON_FLAGS.yes.description}`]);
  });
});
