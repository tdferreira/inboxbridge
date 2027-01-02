import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import SessionsPanel from './SessionsPanel'
import { DATE_FORMAT_YMD_24, resetCurrentFormattingDateFormat, setCurrentFormattingDateFormat } from '@/lib/formatters'
import { resetCurrentFormattingTimeZone, setCurrentFormattingTimeZone } from '@/lib/timeZonePreferences'

describe('SessionsPanel', () => {
  afterEach(() => {
    resetCurrentFormattingDateFormat()
    resetCurrentFormattingTimeZone()
    vi.unstubAllGlobals()
  })

  it('renders active and recent sessions and exposes revoke actions', async () => {
    const onRevokeOtherSessions = vi.fn()
    const onRevokeSession = vi.fn()
    vi.stubGlobal('fetch', vi.fn())

    render(
      <SessionsPanel
        activeSessions={[
          { id: 1, sessionType: 'BROWSER', current: true, browserLabel: 'Microsoft Edge', deviceLabel: 'Desktop (Windows)', ipAddress: '203.0.113.10', locationLabel: null, deviceLocationLabel: '38.7223, -9.1393 (±25 m)', deviceLatitude: 38.7223, deviceLongitude: -9.1393, deviceLocationCapturedAt: '2026-03-30T12:03:00Z', loginMethod: 'PASSWORD', lastSeenAt: '2026-03-30T12:05:00Z', expiresAt: '2026-03-30T13:00:00Z' },
          { id: 2, sessionType: 'REMOTE', current: false, browserLabel: 'Safari', deviceLabel: 'Mobile phone (iOS)', ipAddress: '203.0.113.11', locationLabel: null, deviceLocationLabel: null, deviceLocationCapturedAt: null, loginMethod: 'PASSKEY', lastSeenAt: '2026-03-30T11:05:00Z', expiresAt: '2026-03-30T13:00:00Z' }
        ]}
        currentSessionCanRequestDeviceLocation={false}
        currentSessionDeviceLocationError=""
        geoIpConfigured={false}
        locale="en"
        onRequestCurrentDeviceLocation={vi.fn()}
        onRevokeOtherSessions={onRevokeOtherSessions}
        onRevokeSession={onRevokeSession}
        recentLogins={[
          { id: 1, sessionType: 'BROWSER', current: true, active: true, browserLabel: 'Microsoft Edge', deviceLabel: 'Desktop (Windows)', ipAddress: '203.0.113.10', locationLabel: null, deviceLocationLabel: '38.7223, -9.1393 (±25 m)', deviceLatitude: 38.7223, deviceLongitude: -9.1393, deviceLocationCapturedAt: '2026-03-30T12:03:00Z', loginMethod: 'PASSWORD', createdAt: '2026-03-30T12:00:00Z', lastSeenAt: '2026-03-30T12:05:00Z' }
        ]}
        revokeLoadingId={null}
        revokeOthersLoading={false}
        requestCurrentDeviceLocationLoading={false}
        t={(key, params = {}) => params.value ? `${key}:${params.value}` : key}
      />
    )

    expect(screen.getByText('sessions.activeTitle')).toBeInTheDocument()
    expect(screen.getByText('sessions.recentTitle')).toBeInTheDocument()
    expect(screen.getByText('sessions.locationNotice')).toBeInTheDocument()
    expect(screen.getByText((value) => value.includes('sessions.sessionKind:sessions.kindRemote'))).toBeInTheDocument()
    expect(screen.getAllByText((value) => value.includes('sessions.browser:Microsoft Edge')).length).toBeGreaterThan(0)
    expect(screen.getByText((value) => value.includes('sessions.deviceType:Mobile phone (iOS)'))).toBeInTheDocument()
    await waitFor(() => expect(screen.getAllByText('38.7223, -9.1393 (±25 m)')).toHaveLength(2))
    expect(screen.getAllByRole('button', { name: 'sessions.openInMaps' })).toHaveLength(2)

    expect(fetch).not.toHaveBeenCalled()
    expect(document.querySelector('a[href*="maps"]')).toBeNull()

    fireEvent.click(screen.getByText('sessions.revokeOthers'))
    fireEvent.click(screen.getByText('sessions.revoke'))

    expect(onRevokeOtherSessions).toHaveBeenCalledTimes(1)
    expect(onRevokeSession).toHaveBeenCalledWith(expect.objectContaining({ id: 2, sessionType: 'REMOTE' }))

    fireEvent.click(screen.getByRole('button', { name: 'common.collapseSection' }))
    expect(screen.queryByText('sessions.activeTitle')).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'common.expandSection' }))
    expect(screen.getByText('sessions.activeTitle')).toBeInTheDocument()
    expect(await screen.findAllByText('38.7223, -9.1393 (±25 m)')).toHaveLength(2)
  })

  it('hides the setup notice when geo-ip lookups are configured', () => {
    render(
      <SessionsPanel
        activeSessions={[]}
        currentSessionCanRequestDeviceLocation={false}
        currentSessionDeviceLocationError=""
        geoIpConfigured
        locale="en"
        onRequestCurrentDeviceLocation={vi.fn()}
        onRevokeOtherSessions={vi.fn()}
        onRevokeSession={vi.fn()}
        recentLogins={[]}
        revokeLoadingId={null}
        revokeOthersLoading={false}
        requestCurrentDeviceLocationLoading={false}
        t={(key, params = {}) => params.value ? `${key}:${params.value}` : key}
      />
    )

    expect(screen.queryByText('sessions.locationNotice')).not.toBeInTheDocument()
  })

  it.each(['deviceLocation.errors.timeout', 'deviceLocation.errors.policy'])('shows %s beside the current session retry action', (error) => {
    const onRequestCurrentDeviceLocation = vi.fn()

    render(
      <SessionsPanel
        activeSessions={[
          { id: 7, sessionType: 'BROWSER', current: true, browserLabel: 'Chrome', deviceLabel: 'Desktop (Linux)', ipAddress: '203.0.113.12', locationLabel: null, deviceLocationLabel: null, deviceLatitude: null, deviceLongitude: null, deviceLocationCapturedAt: null, loginMethod: 'PASSWORD', lastSeenAt: '2026-03-30T12:05:00Z', expiresAt: '2026-03-30T13:00:00Z' }
        ]}
        currentSessionCanRequestDeviceLocation
        currentSessionDeviceLocationError={error}
        geoIpConfigured
        locale="en"
        onRequestCurrentDeviceLocation={onRequestCurrentDeviceLocation}
        onRevokeOtherSessions={vi.fn()}
        onRevokeSession={vi.fn()}
        recentLogins={[]}
        revokeLoadingId={null}
        revokeOthersLoading={false}
        requestCurrentDeviceLocationLoading={false}
        t={(key, params = {}) => params.value ? `${key}:${params.value}` : key}
      />
    )

    expect(screen.getAllByText((value) => value.includes('sessions.deviceLocationPending'))).toHaveLength(2)
    fireEvent.click(screen.getByRole('button', { name: 'sessions.captureDeviceLocation' }))
    expect(onRequestCurrentDeviceLocation).toHaveBeenCalledTimes(1)
    expect(screen.getByText(error)).toBeInTheDocument()
  })

  it('renders session timestamps with the active manual date format', async () => {
    setCurrentFormattingDateFormat(DATE_FORMAT_YMD_24)
    setCurrentFormattingTimeZone('UTC')

    vi.stubGlobal('fetch', vi.fn())

    render(
      <SessionsPanel
        activeSessions={[
          { id: 1, sessionType: 'BROWSER', current: true, browserLabel: 'Microsoft Edge', deviceLabel: 'Desktop (Windows)', ipAddress: '203.0.113.10', locationLabel: null, deviceLocationLabel: '38.7223, -9.1393 (±25 m)', deviceLatitude: 38.7223, deviceLongitude: -9.1393, deviceLocationCapturedAt: '2026-03-30T12:03:00Z', loginMethod: 'PASSWORD', lastSeenAt: '2026-03-30T12:05:00Z', expiresAt: '2026-03-30T13:00:00Z' }
        ]}
        currentSessionCanRequestDeviceLocation={false}
        currentSessionDeviceLocationError=""
        geoIpConfigured
        locale="en"
        onRequestCurrentDeviceLocation={vi.fn()}
        onRevokeOtherSessions={vi.fn()}
        onRevokeSession={vi.fn()}
        recentLogins={[
          { id: 1, sessionType: 'BROWSER', current: true, active: true, browserLabel: 'Microsoft Edge', deviceLabel: 'Desktop (Windows)', ipAddress: '203.0.113.10', locationLabel: null, deviceLocationLabel: '38.7223, -9.1393 (±25 m)', deviceLatitude: 38.7223, deviceLongitude: -9.1393, deviceLocationCapturedAt: '2026-03-30T12:03:00Z', loginMethod: 'PASSWORD', createdAt: '2026-03-30T12:00:00Z', lastSeenAt: '2026-03-30T12:05:00Z' }
        ]}
        revokeLoadingId={null}
        revokeOthersLoading={false}
        requestCurrentDeviceLocationLoading={false}
        t={(key, params = {}) => params.value ? `${key}:${params.value}` : key}
      />
    )

    await waitFor(() => expect(screen.getByText((value) => value.includes('2026-03-30 12:00:00'))).toBeInTheDocument())
    expect(screen.getAllByText((value) => value.includes('2026-03-30 12:03:00')).length).toBeGreaterThan(0)
    expect(screen.getAllByText((value) => value.includes('2026-03-30 12:05:00')).length).toBeGreaterThan(0)
    expect(screen.getByText((value) => value.includes('2026-03-30 13:00:00'))).toBeInTheDocument()
  })
})

describe('optional place resolution', () => {
  const props = {
    activeSessions: [{ id: 1, deviceLatitude: 1.23456, deviceLongitude: -2.55678 }],
    recentLogins: [
      { id: 2, deviceLatitude: 1.201, deviceLongitude: -2.57 },
      { id: 3, deviceLatitude: 5.678, deviceLongitude: -0.02 },
      { id: 4, deviceLatitude: 91, deviceLongitude: 1 }
    ],
    placeLookupConfigured: true,
    t: (key, params) => params?.count ? String(params.count) : key
  }
  const action = { name: 'sessions.resolvePlaces' }
  const start = () => fireEvent.click(screen.getByRole('button', action))
  const confirm = () => fireEvent.click(screen.getAllByRole('button', action).at(-1))
  const label = { ok: true, json: async () => ({ place: 'Example' }) }

  afterEach(() => vi.unstubAllGlobals())

  it('only queues distinct uncached areas after consent and reuses resolved labels', async () => {
    const first = Promise.withResolvers()
    vi.stubGlobal('fetch', vi.fn().mockReturnValueOnce(first.promise).mockResolvedValue(label))
    render(<SessionsPanel {...props} />)
    start()
    expect(screen.getByRole('dialog')).toHaveTextContent('2')
    fireEvent.click(screen.getByText('common.cancel'))
    start()
    expect(fetch).not.toHaveBeenCalled()
    confirm()
    expect(fetch).toHaveBeenCalledTimes(1)
    first.resolve(label)
    await waitFor(() => expect(screen.getAllByText('≈ Example')).toHaveLength(3))
    expect(fetch.mock.calls.map(([url, init]) => [url, init.method, JSON.parse(init.body)])).toEqual([
      ['/api/account/sessions/place', 'POST', { consent: true, latitudeTenths: 12, longitudeTenths: -26 }],
      ['/api/account/sessions/place', 'POST', { consent: true, latitudeTenths: 57, longitudeTenths: 0 }]
    ])
    expect(screen.queryByRole('button', action)).toBeNull()
    expect(fetch).toHaveBeenCalledTimes(2)
  })

  it('displays saved labels on reopening and asks only for the remaining area', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(label))
    const cachedPlaces = [{ latitudeTenths: 12, longitudeTenths: -26, place: 'Local' }]
    const { rerender } = render(<SessionsPanel {...props} cachedPlaces={cachedPlaces} />)
    expect(screen.getAllByText('≈ Local')).toHaveLength(2)
    start()
    expect(screen.getByRole('dialog')).toHaveTextContent('1')
    expect(screen.getByRole('dialog')).toHaveTextContent('sessions.placeRetention')
    expect(fetch).not.toHaveBeenCalled()
    // A cached area expiring while the dialog is open is outside this confirmation.
    rerender(<SessionsPanel {...props} cachedPlaces={[]} />)
    confirm()
    expect(await screen.findByText('≈ Example')).toBeInTheDocument()
    expect(fetch).toHaveBeenCalledOnce()
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ consent: true, latitudeTenths: 57, longitudeTenths: 0 })
    start()
    expect(screen.getByRole('dialog')).toHaveTextContent('1')
    expect(fetch).toHaveBeenCalledOnce()
  })

  it('stops on provider errors without retrying or exposing the response', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 429 }))
    render(<SessionsPanel {...props} />)
    start()
    confirm()
    expect(await screen.findByRole('alert')).toHaveTextContent('sessions.placesFailed')
    expect(fetch).toHaveBeenCalledOnce()
  })

  it('invalidates pending approval and aborts unfinished work on a changed list', async () => {
    const first = Promise.withResolvers()
    vi.stubGlobal('fetch', vi.fn().mockReturnValue(first.promise))
    const { rerender } = render(<SessionsPanel {...props} />)
    start()
    rerender(<SessionsPanel {...props} recentLogins={[]} />)
    expect(screen.queryByRole('dialog')).toBeNull()
    rerender(<SessionsPanel {...props} />)
    start()
    confirm()
    rerender(<SessionsPanel {...props} placeLookupConfigured={false} />)
    expect(fetch.mock.calls[0][1].signal.aborted).toBe(true)
    first.resolve(label)
    await first.promise
    expect(screen.queryByRole('button', action)).toBeNull()
    expect(fetch).toHaveBeenCalledOnce()
  })
})
