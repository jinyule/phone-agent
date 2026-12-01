// Fake pages of the eval harness (design §3.2). A button with data-post posts its data-fields and
// the values of its data-inputs once, then the page reloads to show the new state. The twins page
// reloads when the harness changes its layout.
document.addEventListener('click', async (event) => {
  const button = event.target.closest('button[data-post]');
  if (!button) return;
  const body = new URLSearchParams(JSON.parse(button.dataset.fields || '{}'));
  for (const id of (button.dataset.inputs || '').split(' ').filter(Boolean)) {
    const input = document.getElementById(id);
    body.set(input.name, input.value);
  }
  button.disabled = true;
  await fetch(button.dataset.post, { method: 'POST', body });
  location.reload();
});

const twins = document.getElementById('twins');
if (twins) {
  setInterval(async () => {
    const layout = await (await fetch('/shop-twins/layout')).text();
    if (layout !== twins.dataset.layout) location.reload();
  }, 300);
}
