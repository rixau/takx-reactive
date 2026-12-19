// A local stand-in for the npm registry, the Central Portal API and repo1.maven.org, for scripts/test/publish.test.sh.
// Never used by a real publish.
//
//   node fake-registry.mjs <config.json> <port file> <log file>
//
// config.json:
//   npm:     { "<package>": { "<version>": "<dist.integrity>" | null } }   null = published and unpublished
//   portal:  { user, password, states: ["VALIDATING", "PUBLISHED", ...] }   one state per status call, the last repeats
//   central: { present: ["<artifactId>", ...] }                            POMs served under /maven2/ (any group)
//            status: <code>                                             every /maven2/ request answers <code> (a 5xx)
// Every request is logged as "<METHOD> <path>"; an uploaded bundle is saved as <log file>.bundle.zip.
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';

const [configFile, portFile, logFile] = process.argv.slice(2);
const config = JSON.parse(readFileSync(configFile, 'utf8'));
const log = (line) => appendFileSync(logFile, line + '\n');
let statusCalls = 0;

const json = (res, code, body) => { res.writeHead(code, { 'content-type': 'application/json' }); res.end(JSON.stringify(body)); };

createServer((req, res) => {
  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    const body = Buffer.concat(chunks);
    const url = new URL(req.url, 'http://x');
    log(`${req.method} ${url.pathname}`);

    if (url.pathname.startsWith('/api/v1/publisher/')) {
      const p = config.portal ?? {};
      const want = 'Bearer ' + Buffer.from(`${p.user}:${p.password}`).toString('base64');
      if (req.headers.authorization !== want) { res.writeHead(401); res.end('unauthorized'); return; }
      if (url.pathname === '/api/v1/publisher/upload' && req.method === 'POST') {
        // The multipart part named "bundle" is the zip: saved as <log>.bundle.zip for the test to list.
        const start = body.indexOf(Buffer.from('PK\x03\x04', 'latin1'));
        const end = body.lastIndexOf(Buffer.from('\r\n--', 'latin1'));
        const named = /name="bundle"/.test(body.subarray(0, Math.max(start, 0)).toString('latin1'));
        if (start < 0 || end < start || !named) { res.writeHead(400); res.end('no bundle part'); return; }
        writeFileSync(logFile + '.bundle.zip', body.subarray(start, end));
        log(`upload publishingType=${url.searchParams.get('publishingType')} name=${url.searchParams.get('name')}`);
        res.writeHead(201, { 'content-type': 'text/plain' }); res.end('dep-1');
        return;
      }
      if (url.pathname === '/api/v1/publisher/status' && req.method === 'POST') {
        const states = p.states ?? ['PUBLISHED'];
        const state = states[Math.min(statusCalls++, states.length - 1)];
        json(res, 200, { deploymentId: url.searchParams.get('id'), deploymentState: state,
          errors: state === 'FAILED' ? { 'pkg:maven/dev.atakreactive/takx-bridge': ['Invalid signature'] } : {} });
        return;
      }
    }

    if (url.pathname.startsWith('/maven2/')) {
      if (config.central?.status) { res.writeHead(config.central.status); res.end('unavailable'); return; }
      // /maven2/<group path>/<artifactId>/<version>/<artifactId>-<version>.pom, the group under dev.atakreactive.
      const m = url.pathname.match(/^\/maven2\/dev\/atakreactive\/(?:[^/]+\/)*?([^/]+)\/[^/]+\/\1-[^/]+\.pom$/);
      if (m && (config.central?.present ?? []).includes(m[1])) { res.writeHead(200); res.end('<project/>'); return; }
      res.writeHead(404); res.end(); return;
    }

    // npm: /@scope%2fname (GET packument, PUT publish).
    const name = decodeURIComponent(url.pathname.slice(1));
    if (req.method === 'PUT') { json(res, 200, { ok: true }); return; }
    const pkg = config.npm?.[name];
    if (!pkg) { json(res, 404, { error: 'Not found' }); return; }
    const versions = {}, time = { created: '2026-01-01T00:00:00.000Z', modified: '2026-01-01T00:00:00.000Z' };
    for (const [v, integrity] of Object.entries(pkg)) {
      time[v] = '2026-01-01T00:00:00.000Z';
      if (integrity) versions[v] = { name, version: v, dist: { integrity, tarball: `http://x/${v}.tgz` } };
    }
    const latest = Object.keys(versions).pop();
    json(res, 200, { name, versions, time, 'dist-tags': latest ? { latest } : {} });
  });
}).listen(0, '127.0.0.1', function () { writeFileSync(portFile, String(this.address().port)); });
