import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import App from './App'
import ApplicationVersion from '@/shared/components/ApplicationVersion'
import { createWorkspaceRouteHandler, jsonResponse } from '@/test/appTestHelpers'

describe('release privacy', () => {
  const endpoint = '/api/admin/release-check'
  const poisoned = { latestVersion: '99.9.9', releaseUrl: 'https://example.test/unsafe', checkedAt: Date.now() }

  beforeEach(() => window.localStorage.setItem('inboxbridge.releaseUpdate', JSON.stringify(poisoned)))
  afterEach(() => window.localStorage.clear())

  it('renders the embedded version offline without using the legacy cache', () => {
    vi.stubGlobal('fetch', vi.fn())
    render(<ApplicationVersion t={(_, { version }) => version} />)
    const link = screen.getByRole('link', { name: /GitHub Releases/ })
    expect(link).toHaveAttribute('href', 'https://github.com/tdferreira/inboxbridge/releases')
    expect(link).toHaveAttribute('rel', 'noopener noreferrer')
    expect(screen.queryByText(/99.9.9/)).toBeNull()
    expect(fetch).not.toHaveBeenCalled()
  })

  async function preferences(role) {
    const session = {
      id: 21, username: 'sample', role, approved: true, passwordConfigured: true, deviceLocationCaptured: true
    }
    const api = createWorkspaceRouteHandler({ session })
    const requests = []
    const handler = vi.fn(async (url, init) => {
      if (url !== endpoint) return api(url, init)
      requests.push(init)
      if (init.method === 'PUT') return jsonResponse(JSON.parse(init.body))
      if (init.method === 'POST') return jsonResponse({
        automatic: false, latestVersion: '2.1.3', checkedAt: new Date().toISOString(), releaseUrl: poisoned.releaseUrl
      })
      return jsonResponse({ automatic: false })
    })
    vi.stubGlobal('fetch', handler)
    render(<App />)
    fireEvent.click(await screen.findByRole('button', { name: 'Preferences' }))
    return { requests, handler }
  }

  it('hides release notices and controls from ordinary users', async () => {
    const { requests } = await preferences('USER')
    expect(requests).toEqual([])
    expect(screen.queryByText('Check for updates')).toBeNull()
    expect(screen.queryByText(/99.9.9/)).toBeNull()
  })

  it('makes a local status read and requires admin actions before manual checks or opt-in', async () => {
    const { requests, handler } = await preferences('ADMIN')
    const check = await screen.findByRole('button', { name: 'Check for updates' })
    const toggle = screen.getByRole('checkbox', { name: /Check daily/ })
    await waitFor(() => expect(toggle).toBeEnabled())
    expect(toggle).not.toBeChecked()
    expect(check).toHaveAccessibleDescription(/GitHub sees the server’s IP/)
    expect(requests.map(r => r.method)).toEqual(['GET'])
    fireEvent.click(check)
    const latest = await screen.findByRole('link', { name: /Latest release 2.1.3/ })
    expect(latest).toHaveAttribute('href', 'https://github.com/tdferreira/inboxbridge/releases/tag/v2.1.3')
    expect(toggle).not.toBeChecked()
    expect(screen.queryByText(/99.9.9/)).toBeNull()
    fireEvent.click(toggle)
    await waitFor(() => expect(toggle).toBeChecked())
    expect(requests.map(r => r.method)).toEqual(['GET', 'POST', 'PUT'])
    expect(JSON.parse(requests[2].body)).toEqual({ automatic: true })
    expect(handler.mock.calls.every(([url]) => url.startsWith('/api/'))).toBe(true)
  })
})
