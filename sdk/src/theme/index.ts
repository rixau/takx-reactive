// TAKX's look and feel as CSS custom properties (#52, docs/decisions/52-close-dropdown-and-theme.md). TAKX-only: the
// runtime sets these on the page's :root from Swing's UIManager (FlatLaf) when the page loads and again whenever
// TAKX's look and feel changes, then dispatches `takxthemechange` on window. Most pages only need the CSS:
//
//   body { background: var(--takx-color-background, #1e1e1e); color: var(--takx-color-foreground, #fff); }
//
// getTheme()/useTheme() are for code that needs the values in JavaScript (a canvas, a chart library).
import { useEffect, useState } from 'react';

/**
 * Every token the runtime sets, in order. Colours are `#rrggbb` (or `#rrggbbaa` when not opaque),
 * `--takx-font-family` is `"<family>", sans-serif` and `--takx-font-size` is `<n>px` in CSS px (TAKX's font size
 * over the page zoom when TAKX is scaled, so it can have up to two decimals). The runtime's
 * ThemeTokens.TOKENS lists the same names (a runtime test compares them).
 */
export const THEME_TOKENS = [
  '--takx-color-background',
  '--takx-color-foreground',
  '--takx-color-foreground-muted',
  '--takx-color-accent',
  '--takx-color-on-accent',
  '--takx-color-border',
  '--takx-color-separator',
  '--takx-color-input-background',
  '--takx-color-input-foreground',
  '--takx-color-button-background',
  '--takx-color-button-foreground',
  '--takx-color-selection-background',
  '--takx-color-selection-foreground',
  '--takx-font-family',
  '--takx-font-size',
] as const;

/** One of {@link THEME_TOKENS}. */
export type ThemeToken = (typeof THEME_TOKENS)[number];

/** TAKX's theme as the page currently has it. */
export interface TakxTheme {
  /**
   * TAKX's look and feel is dark (`true`) or light (`false`): the runtime puts class `takx-dark` or `takx-light`
   * (and `color-scheme`) on `<html>`. `null` when neither class is there: outside TAKX, or before the runtime set it.
   */
  dark: boolean | null;
  /** Each token's value on `:root`. Absent when not set (outside TAKX, or a key TAKX's look and feel lacks). */
  tokens: Partial<Record<ThemeToken, string>>;
}

/** The DOM event the runtime dispatches on `window` after it set the tokens. */
export const THEME_CHANGE_EVENT = 'takxthemechange';

/** Reads the theme from the document now. Never throws; `{ dark: null, tokens: {} }` without a document. */
export function getTheme(): TakxTheme {
  if (typeof document === 'undefined' || !document.documentElement) return { dark: null, tokens: {} };
  const root = document.documentElement;
  const tokens: Partial<Record<ThemeToken, string>> = {};
  try {
    const style = getComputedStyle(root);
    for (const name of THEME_TOKENS) {
      const v = style.getPropertyValue(name).trim();
      if (v !== '') tokens[name] = v;
    }
  } catch {
    // No computed style (a detached or unusual document): no tokens.
  }
  const dark = root.classList.contains('takx-dark') ? true : root.classList.contains('takx-light') ? false : null;
  return { dark, tokens };
}

function same(a: TakxTheme, b: TakxTheme): boolean {
  if (a.dark !== b.dark) return false;
  for (const name of THEME_TOKENS) if (a.tokens[name] !== b.tokens[name]) return false;
  return true;
}

/**
 * The theme, re-read when the runtime sets it (`takxthemechange`, on load and on every TAKX look and feel change)
 * and on `takxready`. The returned object only changes when a value does.
 */
export function useTheme(): TakxTheme {
  const [theme, setTheme] = useState<TakxTheme>(getTheme);
  useEffect(() => {
    const sync = () => {
      const now = getTheme();
      setTheme((was) => (same(was, now) ? was : now));
    };
    window.addEventListener(THEME_CHANGE_EVENT, sync);
    window.addEventListener('takxready', sync);
    // The first read ran during render; the runtime may have set the theme before this effect subscribed.
    sync();
    return () => {
      window.removeEventListener(THEME_CHANGE_EVENT, sync);
      window.removeEventListener('takxready', sync);
    };
  }, []);
  return theme;
}
