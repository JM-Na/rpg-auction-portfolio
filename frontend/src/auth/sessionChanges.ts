type SessionChange = 'login' | 'logout';

function openSessionChannel() {
  if (typeof BroadcastChannel === 'undefined') return null;
  try {
    return new BroadcastChannel('rpg-auction-session');
  } catch {
    return null;
  }
}

export function publishSessionChange(change: SessionChange) {
  const channel = openSessionChannel();
  if (channel === null) return;
  channel.postMessage(change);
  channel.close();
}

export function subscribeToSessionChanges(onChange: (change: SessionChange) => void) {
  const channel = openSessionChannel();
  if (channel === null) return () => {};
  channel.addEventListener('message', ({ data }) => {
    if (data === 'login' || data === 'logout') onChange(data);
  });
  return () => channel.close();
}
