// The panel test hook's page (#150): nothing in it knows about the hook. A counter button, a React-style controlled
// input (its value is only taken from the input event), and an element that appears late.
let count = 0;
document.getElementById('inc').addEventListener('click', () => {
  count += 1;
  document.getElementById('count').textContent = String(count);
});
document.getElementById('name').addEventListener('input', (e) => {
  document.getElementById('echo').textContent = 'hello ' + e.target.value;
});
// The late element is added 300 ms after the module runs, independent of the bridge.
setTimeout(() => {
  const late = document.createElement('p');
  late.id = 'late';
  late.textContent = 'arrived';
  document.body.appendChild(late);
}, 300);
// The bridge may already be there when the module runs (takxready already sent), or come later.
if (window._takx) window._takx.ready('{}');
else addEventListener('takxready', () => window._takx.ready('{}'));
