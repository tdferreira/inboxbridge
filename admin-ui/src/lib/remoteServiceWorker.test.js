const listeners = {}

beforeAll(async () => {
  // Capture the real worker's registrations without installing it on the test window.
  vi.stubGlobal('self', {
    addEventListener: (key, listener) => { listeners[key] = listener }
  })
  await import('../../public/service-worker.js')
})

function worker() {
  const cache = { put: vi.fn(), match: vi.fn() }
  const caches = {
    open: vi.fn().mockResolvedValue(cache),
    keys: vi.fn().mockResolvedValue(['inboxbridge-app-v3', 'other-app']),
    delete: vi.fn()
  }
  const fetch = vi.fn()
  vi.stubGlobal('self', {
    skipWaiting: vi.fn(),
    clients: { claim: vi.fn() },
    location: window.location
  })
  vi.stubGlobal('caches', caches)
  vi.stubGlobal('fetch', fetch)
  function visit(path, mode = 'navigate') {
    const request = { method: 'GET', url: new URL(path, window.location.origin).href, mode }
    const event = { request, respondWith: vi.fn(), waitUntil: vi.fn() }
    listeners.fetch(event)
    return event
  }
  return { listeners, visit, cache, caches, fetch }
}

describe('Go service worker', () => {
  it('installs only public shell resources without cookies or redirects', async () => {
    const { listeners, fetch, cache } = worker()
    fetch.mockResolvedValueOnce(new Response('', { headers: { 'cache-control': 'no-store' } }))
      .mockResolvedValue(new Response('asset'))
    const waitUntil = vi.fn()
    listeners.install({ waitUntil })
    await waitUntil.mock.calls[0][0]
    expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/remote', '/remote.webmanifest', '/remote-icon.svg'])
    expect(fetch).toHaveBeenCalledWith('/remote', { redirect: 'error', credentials: 'omit' })
    expect(cache.put.mock.calls.map(([path]) => path)).toEqual(['/remote.webmanifest', '/remote-icon.svg'])
  })

  it('only removes obsolete InboxBridge caches on upgrade', async () => {
    const { listeners, caches } = worker()
    const waitUntil = vi.fn()
    listeners.activate({ waitUntil })
    await waitUntil.mock.calls[0][0]
    expect(caches.delete.mock.calls).toEqual([['inboxbridge-app-v3']])
  })

  it('leaves other routes, queries, cross-origin resources and API responses alone', () => {
    const { visit, fetch } = worker()
    for (const path of ['/', '/admin', '/管理', '/remote-ish', '/remote?code=example', '/oauth/google/callback', '/?extensionAuthRequest=x',
      '/api/auth/me', '/assets/other.json', '/assets/main.js?token=x', 'https://other.example/assets/main.js']) {
      expect(visit(path).respondWith).not.toHaveBeenCalled()
      expect(visit(path, 'cors').respondWith).not.toHaveBeenCalled()
    }
    expect(fetch).not.toHaveBeenCalled()
  })

  it('caches successful Go shell and static responses and falls back only to its own cache', async () => {
    const { visit, fetch, cache } = worker()
    fetch.mockResolvedValue(new Response('fresh'))
    const page = visit('/remote/')
    await page.waitUntil.mock.calls[0][0]
    expect(cache.put).toHaveBeenCalledWith('/remote', expect.any(Response))
    const asset = visit('/assets/main.js', 'cors')
    await asset.waitUntil.mock.calls[0][0]
    expect(cache.put).toHaveBeenCalledWith(asset.request, expect.any(Response))
    cache.match.mockResolvedValue('offline')
    fetch.mockRejectedValue(new Error('offline'))
    expect(await visit('/remote').respondWith.mock.calls[0][0]).toBe('offline')
    expect(cache.match).toHaveBeenCalledWith('/remote')
  })

  it('never replaces the offline shell with an error, redirect or private response', async () => {
    const { visit, fetch, cache } = worker()
    for (const response of [new Response('', { status: 500 }), { status: 200, redirected: true },
      new Response('', { headers: { 'cache-control': 'private, no-store' } })]) {
      fetch.mockResolvedValue(response)
      await visit('/remote').waitUntil.mock.calls[0][0]
    }
    expect(cache.put).not.toHaveBeenCalled()
  })
})
