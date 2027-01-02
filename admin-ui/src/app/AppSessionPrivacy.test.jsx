import { fireEvent, render, screen, within } from '@testing-library/react'
import App from './App'
import { createWorkspaceRouteFetch } from '@/test/appTestHelpers'

describe('Security → Sessions location privacy', () => {
  afterEach(() => window.localStorage.clear())

  it('keeps active and historical readings local and shares only the confirmed pair', async () => {
    const session = {
      id: 21, username: 'sample', role: 'USER', approved: true, mustChangePassword: false,
      passwordConfigured: true, deviceLocationCaptured: true
    }
    const sample = {
      sessionType: 'BROWSER', loginMethod: 'PASSWORD', ipAddress: '192.0.2.1',
      deviceLocationCapturedAt: '2026-03-30T12:03:00Z'
    }
    const fetchMock = createWorkspaceRouteFetch({
      session,
      sessionActivityResponses: [{
        activeSessions: [{ ...sample, id: 1, current: true, deviceLatitude: 1.25, deviceLongitude: -2.5 }],
        recentLogins: [{ ...sample, id: 2, sessionType: 'REMOTE', deviceLatitude: 3.75, deviceLongitude: 4.5 }]
      }]
    })
    vi.stubGlobal('fetch', fetchMock)
    vi.stubGlobal('open', vi.fn())
    render(<App />)
    fireEvent.click(await screen.findByRole('button', { name: 'Security' }))
    fireEvent.click(await screen.findByRole('tab', { name: 'Sessions' }))
    const action = { name: 'Open in Google Maps' }
    const buttons = await screen.findAllByRole('button', action)
    expect(buttons).toHaveLength(2)
    fireEvent.click(buttons[0])
    const first = screen.getByRole('dialog', action)
    expect(first).toHaveTextContent('1.25, -2.5')
    fireEvent.click(within(first).getByRole('button', { name: 'Cancel' }))
    fireEvent.click(buttons[1])
    const second = screen.getByRole('dialog', action)
    expect(second).toHaveTextContent('3.75, 4.5')
    expect(second).not.toHaveTextContent('1.25')
    expect(window.open).not.toHaveBeenCalled()
    expect(document.querySelector('[href*="google.com"]')).toBeNull()
    fireEvent.click(within(second).getByRole('button', action))
    expect(window.open).toHaveBeenCalledExactlyOnceWith(
      'https://www.google.com/maps/search/?api=1&query=3.75%2C4.5', '_blank', 'noopener,noreferrer'
    )
    for (const [url, init] of fetchMock.mock.calls) {
      expect(new URL(url, location.origin).origin).toBe(location.origin)
      expect(String(url) + (init?.body || '')).not.toMatch(/1\.25|-2\.5|3\.75|4\.5/)
    }
  })
})
