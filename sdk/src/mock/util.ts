/** A uid like the mock's atak-reactive counterpart makes: the caller's `uid` option, or a fresh one. */
export function mockUid(optionsJson: string, prefix: string): string {
  const opts = JSON.parse(optionsJson) as Record<string, unknown>;
  return (opts['uid'] as string | undefined) ?? `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
}

export function log(...args: unknown[]): void {
  console.log('[takx mock]', ...args);
}
