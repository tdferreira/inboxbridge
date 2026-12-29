// Track only the latest observed API connection in this page. In particular,
// a cached PWA document or a missing proxy header says nothing about TLS.
let classical = false
const listeners = new Set()

export function subscribeTlsStatus(listener) {
  listeners.add(listener)
  return () => listeners.delete(listener)
}

export function usesClassicalTls() {
  return classical
}

export function observeApiTls(response) {
  if (response?.redirected || !response?.url?.startsWith(window.location.origin + '/api/')) return
  const exchange = response.headers?.get?.('X-InboxBridge-Key-Exchange')
  if (exchange !== 'classical' && exchange !== 'hybrid') return
  const next = exchange === 'classical'
  if (next === classical) return
  classical = next
  listeners.forEach((listener) => listener())
}
