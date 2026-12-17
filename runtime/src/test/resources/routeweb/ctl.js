// Run by a document that is allowed scripts (the control frame). In a route document it must never run (#227).
(function () {
  var beacon = document.currentScript && document.currentScript.getAttribute('data-beacon');
  try { window.parent.__ran += beacon + ';'; } catch (e) { /* another origin */ }
  try { window.top.__ran += 'top:' + beacon + ';'; } catch (e) { /* another origin */ }
  if (beacon) new Image().src = beacon;
})();
