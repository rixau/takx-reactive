// The store (#231): installs plugins from the catalog through the plugin's _storeBridge, which writes each jar to TAKX's
// plugins/ and hot-loads it with TakxPlugins. The page names a catalog entry, never a path or a URL. TAKX may ask the
// person whether to start the new plugin; the install's promise settles when they answer, or with PENDING when the
// wait passes first, and then the final result arrives as a `fixture-store` event.
import { useEffect, useState } from 'react';
import { STORE_EVENT, on, parse, storeBridge } from './host';

interface CatalogItem {
  key: string;
  id: string;
  version: string;
  file: string;
}
interface InstallResult {
  key: string;
  status: string;
  reason: string | null;
  replaced: string | null;
  /** RESTART_REQUIRED without a replaceable old jar: the new jar was taken back out of plugins/. */
  removed: string | null;
  note: string | null;
}
const message = (e: unknown): string => (e instanceof Error ? e.message : String(e));
/** How long an install waits for TAKX: `data-wait-ms` on #store, else the store's maximum. */
const DEFAULT_WAIT_MS = '60000';
const waitMs = (): string => document.getElementById('store')?.dataset.waitMs ?? DEFAULT_WAIT_MS;
const summary = (r: InstallResult): string =>
  `${r.status}${r.replaced ? ` (replaced ${r.replaced})` : ''}${r.removed ? ` (not updated: removed ${r.removed})` : ''}` +
  `${r.reason ? `: ${r.reason}` : ''}${r.note ? ` [${r.note}]` : ''}`;

export function Store({ ready }: { ready: boolean }) {
  const [catalog, setCatalog] = useState<CatalogItem[]>([]);
  const [results, setResults] = useState<Record<string, string>>({});
  const [later, setLater] = useState<Record<string, string>>({});
  const [installed, setInstalled] = useState<{ ownJar: string | null; deployed: string[]; storeFiles: string[] } | null>(null);
  const [listError, setListError] = useState('');

  useEffect(() => {
    if (!ready) return;
    const b = storeBridge();
    if (b) setCatalog(parse<CatalogItem[]>(b.catalog()));
    return on(STORE_EVENT, (data) => {
      const r = data as InstallResult;
      if (r && typeof r.key === 'string') setLater((m) => ({ ...m, [r.key]: summary(r) }));
    });
  }, [ready]);

  const install = (key: string) => {
    setResults((m) => ({ ...m, [key]: 'pending' }));
    storeBridge()!
      .install(key, waitMs())
      .then(
        (json) => setResults((m) => ({ ...m, [key]: summary(parse<InstallResult>(json)) })),
        (e) => setResults((m) => ({ ...m, [key]: `error ${message(e)}` })),
      );
  };
  const refresh = () => {
    setListError('pending');
    setInstalled(null);
    storeBridge()!
      .installed()
      .then(
        (json) => {
          setInstalled(parse(json));
          setListError('');
        },
        (e) => setListError(`error ${message(e)}`),
      );
  };

  return (
    <section id="store">
      <h2>Store</h2>
      <ul>
        {catalog.map((i) => (
          <li key={i.key}>
            <button data-install={i.key} disabled={!ready} onClick={() => install(i.key)}>
              Install {i.id} {i.version}
            </button>{' '}
            <span data-result={i.key}>{results[i.key] ?? ''}</span>{' '}
            <span data-later={i.key}>{later[i.key] ?? ''}</span>
          </li>
        ))}
      </ul>
      <button id="btn-store-refresh" disabled={!ready} onClick={refresh}>
        Installed plugins
      </button>{' '}
      <span id="store-list-status">{listError}</span>
      {installed && (
        <div>
          <div>own jar: <span id="store-own-jar">{installed.ownJar ?? 'unknown'}</span></div>
          <div>deployed: <span id="store-deployed">{installed.deployed.join(' ')}</span></div>
          <div>in plugins/: <span id="store-files">{installed.storeFiles.join(' ')}</span></div>
        </div>
      )}
    </section>
  );
}
