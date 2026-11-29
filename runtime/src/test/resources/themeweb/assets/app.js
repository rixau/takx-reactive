// JavaFX may report the load (and the runtime inject and dispatch takxready) before a module runs: check both.
let reported = false;
function report() {
  if (reported || !window._takx) return;
  reported = true;
  const s = getComputedStyle(document.documentElement);
  window._takx.ready(JSON.stringify({
    background: s.getPropertyValue('--takx-color-background').trim(),
    bodyBackground: getComputedStyle(document.body).backgroundColor,
    dark: document.documentElement.classList.contains('takx-dark'),
    light: document.documentElement.classList.contains('takx-light'),
    early: window.__earlyTheme,
  }));
}
window.addEventListener('takxready', report);
report();
