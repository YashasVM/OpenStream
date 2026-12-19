const form = document.querySelector('#create-form');
const message = document.querySelector('#message');
const createButton = document.querySelector('#create');
const pairing = document.querySelector('#pairing');
const receiver = document.querySelector('#receiver');
const delay = document.querySelector('#delay');
const dot = document.querySelector('#status-dot');
let connection = null;
let pollTimer = null;

function updateReceiver() {
  document.querySelector('#delay-value').textContent = `${delay.value}s`;
  if (!connection) return;
  const obsOrigin = location.hostname === '127.0.0.1' || location.hostname === 'localhost'
    ? location.origin
    : 'http://127.0.0.1:8790';
  const obsUrl = connection.shortCode
    ? `${obsOrigin}/obs/${connection.shortCode}?delay=${delay.value}`
    : `${location.origin}/watch.html#${new URLSearchParams({ session: connection.sessionId, token: connection.viewToken, delay: delay.value }).toString()}`;
  const previewUrl = connection.shortCode
    ? `${location.origin}/obs/${connection.shortCode}?delay=${delay.value}`
    : obsUrl;
  receiver.value = obsUrl;
  document.querySelector('#preview').href = previewUrl;
}

async function copy(input, button) {
  try {
    await navigator.clipboard.writeText(input.value);
    const label = button.textContent;
    button.textContent = 'Copied!';
    setTimeout(() => { button.textContent = label; }, 1400);
  } catch {
    input.focus();
    input.select();
  }
}

async function poll() {
  if (!connection) return;
  try {
    const url = new URL(`/api/sessions/${connection.sessionId}/status`, location.origin);
    url.searchParams.set('token', connection.viewToken);
    const response = await fetch(url, { cache: 'no-store' });
    if (!response.ok) throw new Error('Relay unavailable');
    const status = await response.json();
    const age = status.lastUploadAt ? Math.max(0, Math.round((Date.now() - status.lastUploadAt) / 1000)) : null;
    if (age !== null && age < 15) {
      dot.classList.add('live');
      document.querySelector('#feed-status').textContent = `Live · ${status.segmentCount} chunks buffered (${age}s ago)`;
    } else if (age !== null) {
      dot.classList.remove('live');
      document.querySelector('#feed-status').textContent = `${status.segmentCount} chunks · last upload ${age}s ago`;
    } else {
      dot.classList.remove('live');
      document.querySelector('#feed-status').textContent = 'Waiting for phone…';
    }
  } catch {
    dot.classList.remove('live');
    document.querySelector('#feed-status').textContent = 'Reconnecting to relay…';
  }
  pollTimer = setTimeout(poll, 3000);
}

form.addEventListener('submit', async event => {
  event.preventDefault();
  createButton.disabled = true;
  message.textContent = 'Creating short links…';
  try {
    const response = await fetch('/api/sessions', {
      method: 'POST',
      headers: { Authorization: `Bearer ${document.querySelector('#admin-token').value.trim()}` },
    });
    if (!response.ok) {
      throw new Error(response.status === 401 || response.status === 403 ? 'Wrong access key.' : 'Could not create connection.');
    }
    const result = await response.json();
    connection = result;
    pairing.value = result.shortCode
      ? `${location.origin}/p/${result.shortCode}`
      : `openstreamirl://pair?relay=${encodeURIComponent(location.origin)}&session=${result.sessionId}&token=${result.publishToken}`;
    const qr = document.querySelector('#qr-img');
    if (qr && result.shortCode) {
      qr.src = `/api/qr/${result.shortCode}`;
    }
    document.querySelector('#admin-token').value = '';
    document.querySelector('#connection').hidden = false;
    updateReceiver();
    message.textContent = 'Ready! Paste the short Phone URL into OpenStream Beta.';
    clearTimeout(pollTimer);
    poll();
  } catch (error) {
    message.textContent = error instanceof Error ? error.message : 'Could not connect.';
  } finally {
    createButton.disabled = false;
  }
});

delay.addEventListener('input', updateReceiver);
document.querySelector('#copy-pairing').addEventListener('click', e => copy(pairing, e.currentTarget));
document.querySelector('#copy-receiver').addEventListener('click', e => copy(receiver, e.currentTarget));
updateReceiver();
