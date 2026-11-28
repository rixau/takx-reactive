// A classic script, so it runs before the load event (#10): the page owns window.trap with a setter that throws.
// The runtime's attempt to set a custom bridge named "trap" must fail on its own and break nothing else.
window.trapSawTakx = null;
Object.defineProperty(window, 'trap', {
  configurable: false,
  get() {
    return undefined;
  },
  set() {
    window.trapSawTakx = !!window._takx;
    throw new Error('trap setter');
  },
});
