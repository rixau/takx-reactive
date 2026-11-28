import { useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { act } from '@testing-library/react';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { callBridgeOr, onBridgeReady } from '../bridge/native';
import { createCoreBridge, createMockBridge } from './setup';

/**
 * The rule for hooks and stores (docs/decisions/25-missing-bridge-methods.md): never throw a bridge error from
 * render, an effect or a subscription; use callBridgeOr with the empty value and re-read on takxready. A throw
 * there unmounts the whole React root (React 19), blanking the panel.
 */

// A hook written the way #26's usePreference / useMapItems are: a read during render, a stream start in an effect.
function usePref(key: string): string | null {
  const read = () => {
    const raw = callBridgeOr('null', 'getPreference', key);
    return raw === 'null' ? null : raw;
  };
  const [value, setValue] = useState(read);
  useEffect(() => {
    callBridgeOr(undefined, 'startMapItemStream');
    return onBridgeReady(() => setValue(read()));
  }, [key]);
  return value;
}

function Panel() {
  const v = usePref('k');
  return (
    <div>
      <span id="sibling">still here</span>
      <span id="value">{v ?? 'none'}</span>
    </div>
  );
}

let host: HTMLDivElement;
let warn: { mock: { calls: unknown[][] } };

beforeEach(() => {
  host = document.createElement('div');
  document.body.appendChild(host);
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.spyOn(console, 'log').mockImplementation(() => {});
});
afterEach(() => {
  host.remove();
  vi.restoreAllMocks();
});

describe('hooks against a bridge without the method', () => {
  it('render their empty value and keep the root mounted, warning once per method', async () => {
    window._takx = createCoreBridge(); // what TAKX injects before Phase 3
    const root = createRoot(host);
    await act(async () => root.render(<><Panel /><Panel /></>));

    expect(host.querySelectorAll('#sibling')).toHaveLength(2);
    expect(host.querySelector('#value')!.textContent).toBe('none');
    const messages = warn.mock.calls.map((c) => String(c[0]));
    expect(messages.filter((m) => m.includes('bridge has no getPreference'))).toHaveLength(1);
    expect(messages.filter((m) => m.includes('bridge has no startMapItemStream'))).toHaveLength(1);
    await act(async () => root.unmount());
  });

  it('inside TAKX before injection: render empty, then re-read on takxready', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21');
    const root = createRoot(host);
    await act(async () => root.render(<Panel />));
    expect(host.querySelector('#value')!.textContent).toBe('none');

    window._takx = createMockBridge({ getPreference: () => 'real' });
    await act(async () => window.dispatchEvent(new Event('takxready')));
    expect(host.querySelector('#value')!.textContent).toBe('real');
    await act(async () => root.unmount());
  });

  it('still throws errors that are not bridge errors', () => {
    window._takx = createMockBridge({
      getPreference: () => {
        throw new Error('java blew up');
      },
    });
    expect(() => callBridgeOr('null', 'getPreference', 'k')).toThrow('java blew up');
  });
});
