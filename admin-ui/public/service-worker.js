const CACHE_PREFIX = 'inboxbridge-app-'
const CACHE_NAME = CACHE_PREFIX + 'v4'
const STATIC_ASSETS = ['/remote.webmanifest', '/remote-icon.svg']

function canCache(response) {
  return response.status === 200 && !response.redirected &&
    !/\b(no-store|private)\b/i.test(response.headers.get('Cache-Control'))
}

async function installShell() {
  const cache = await caches.open(CACHE_NAME)
  await Promise.all(['/remote', ...STATIC_ASSETS].map(async (path) => {
    const response = await fetch(path, { redirect: 'error', credentials: 'omit' })
    if (canCache(response)) await cache.put(path, response)
  }))
  await self.skipWaiting()
}

self.addEventListener('install', (event) => event.waitUntil(installShell()))

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys().then((keys) => Promise.all(keys
      .filter((key) => key.startsWith(CACHE_PREFIX) && key !== CACHE_NAME)
      .map((key) => caches.delete(key))))
      .then(() => self.clients.claim())
  )
})

self.addEventListener('fetch', (event) => {
  const { request } = event
  if (request.method !== 'GET') return
  const url = new URL(request.url)
  // The worker has root scope. Never store handoffs, callbacks or other navigations as the Go shell.
  if (url.origin !== self.location.origin || url.search) return
  const shell = url.pathname === '/remote' || url.pathname === '/remote/'
  const asset = STATIC_ASSETS.includes(url.pathname) || /^\/assets\/[\w.-]+\.(js|css)$/.test(url.pathname)
  if (request.mode === 'navigate' ? !shell : !asset) return

  const key = shell ? '/remote' : request
  const network = fetch(request)
  event.waitUntil(network.then((response) => {
    if (!canCache(response)) return
    const copy = response.clone()
    return caches.open(CACHE_NAME).then((cache) => cache.put(key, copy))
  }).catch(() => {}))
  event.respondWith(network.catch(async (error) => {
    const cache = await caches.open(CACHE_NAME)
    const cached = await cache.match(key)
    if (!cached) throw error
    return cached
  }))
})
