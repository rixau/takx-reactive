// Runs before every test file (vitest setupFiles). In-process code that falls back to
// process.env gets the same protection as the spawned CLI (testkit cleanEnv): TAKX_HOME
// points at a missing temp path, and the guard makes any TAKX home or ProjectData
// outside the temp dir (and /opt/TAKX, /usr/local/TAKX in any case) an error.
import { realpathSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { TEST_ROOT_ENV } from '../src/lib/takxHome';
import { FORCE_UPDATE_CHECK_ENV, NO_UPDATE_CHECK_ENV } from '../src/lib/updateCheck';

const root = realpathSync(tmpdir());
process.env[TEST_ROOT_ENV] = root;
process.env.TAKX_HOME = join(root, 'takx-reactive-tests-no-takx-here');
process.env[NO_UPDATE_CHECK_ENV] = '1';
delete process.env[FORCE_UPDATE_CHECK_ENV];
