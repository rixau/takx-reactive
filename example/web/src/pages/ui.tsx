// Small building blocks the example's pages share. Every colour is a TAKX theme token (#52) with a fallback for a
// browser outside TAKX, so the pages follow TAKX's light and dark look and feel.
import { useState, type CSSProperties, type ReactNode } from 'react';
import { BridgeUnavailableError, isNative, isSupported } from '@takx-reactive/sdk';
import { useConnection } from '../connection';

export const color = {
  fg: 'var(--takx-color-foreground, #edf2f4)',
  muted: 'var(--takx-color-foreground-muted, #8d99ae)',
  panel: 'var(--takx-color-input-background, #16213e)',
  border: 'var(--takx-color-border, #2b2d42)',
  accent: 'var(--takx-color-accent, #4ea8de)',
  onAccent: 'var(--takx-color-on-accent, #ffffff)',
  buttonBg: 'var(--takx-color-button-background, #0f3460)',
  buttonFg: 'var(--takx-color-button-foreground, #e0e0e0)',
} as const;

/**
 * Why the page can't use the bridge yet, or null when it can: inside TAKX the SDK throws `BridgeNotReadyError` until
 * the runtime injects `window._takx` (`takxready`), and a bridge older than the SDK may lack a method
 * (`BridgeMethodMissingError`). `isSupported` tells both apart without calling anything. Re-checked on `takxready`.
 */
export function useBridgeStatus(...methods: Parameters<typeof isSupported>[0][]): string | null {
  useConnection(); // re-renders on takxready
  const missing = methods.filter((m) => !isSupported(m));
  if (missing.length === 0) return null;
  return isNative()
    ? `This TAKX bridge has no ${missing.join(', ')}; install a takx-reactive runtime that matches the SDK.`
    : 'Waiting for TAKX to connect the bridge (takxready)...';
}

/** Runs a bridge call from a click and keeps its error to show: plain SDK functions throw, hooks never do. */
export function useAction(): { error: string | null; run: (fn: () => unknown) => void } {
  const [error, setError] = useState<string | null>(null);
  const run = (fn: () => unknown) => {
    try {
      const ok = fn();
      setError(ok === false || ok === null ? 'TAKX refused the request.' : null);
    } catch (e) {
      setError(e instanceof BridgeUnavailableError ? e.message : `Failed: ${e instanceof Error ? e.message : String(e)}`);
    }
  };
  return { error, run };
}

export function Notice({ id, children }: { id?: string; children: ReactNode }) {
  return (
    <div id={id} role="status" style={{ padding: 10, marginBottom: 12, borderRadius: 6, border: `1px solid ${color.border}`, color: color.muted, fontSize: 12 }}>
      {children}
    </div>
  );
}

export function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div style={{ padding: 12, marginBottom: 12, background: color.panel, borderRadius: 8 }}>
      <h2 style={{ fontSize: 12, fontWeight: 600, color: color.muted, textTransform: 'uppercase', letterSpacing: 1, margin: '0 0 8px' }}>
        {title}
      </h2>
      {children}
    </div>
  );
}

export function Row({ label, children, ...data }: { label: string; children: ReactNode; [data: `data-${string}`]: string }) {
  return (
    <div style={{ display: 'flex', justifyContent: 'space-between', gap: 8, padding: '3px 0', fontSize: 13 }}>
      <span style={{ color: color.muted }}>{label}</span>
      <span {...data} style={{ color: color.fg, fontFamily: 'monospace', textAlign: 'right', overflowWrap: 'anywhere' }}>
        {children}
      </span>
    </div>
  );
}

export const button: CSSProperties = {
  padding: '4px 10px',
  background: color.buttonBg,
  color: color.buttonFg,
  border: `1px solid ${color.border}`,
  borderRadius: 4,
  cursor: 'pointer',
  fontSize: 12,
};

export const input: CSSProperties = {
  padding: '4px 6px',
  background: 'var(--takx-color-input-background, #16213e)',
  color: 'var(--takx-color-input-foreground, #edf2f4)',
  border: `1px solid ${color.border}`,
  borderRadius: 4,
  fontSize: 12,
  minWidth: 0,
};
