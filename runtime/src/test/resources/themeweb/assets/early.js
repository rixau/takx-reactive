// What the page sees while its <head> is parsed: has the runtime already set the theme?
window.__earlyTheme = getComputedStyle(document.documentElement).getPropertyValue('--takx-color-background').trim();
window.__themeChanges = 0;
window.addEventListener('takxthemechange', function () { window.__themeChanges++; });
