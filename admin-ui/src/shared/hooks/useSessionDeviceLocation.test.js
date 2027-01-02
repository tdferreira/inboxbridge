import { act, renderHook } from '@testing-library/react'
import { useSessionDeviceLocation } from './useSessionDeviceLocation'

function geolocationError(code, message) {
  const error = new Error(message)
  error.code = code
  return error
}

describe('useSessionDeviceLocation', () => {
  const t = (key, params = {}) => `${key}${params.detail || ''}`

  beforeEach(() => {
    window.localStorage.clear()
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  function renderLocation(storageScope, getCurrentPosition, state = 'prompt') {
    const captureLocation = vi.fn()
    const onCaptured = vi.fn()
    const status = { state, onchange: null }
    Object.assign(navigator, {
      geolocation: { getCurrentPosition },
      permissions: { query: vi.fn().mockResolvedValue(status) }
    })
    const hook = renderHook((session) => useSessionDeviceLocation({ captureLocation, onCaptured, session, storageScope, t }), {
      initialProps: { id: 5, currentSessionId: 12, deviceLocationCaptured: false }
    })
    return { ...hook, status, captureLocation, onCaptured }
  }

  it.each(['browser', 'remote'])('distinguishes a document policy block from user denial in %s', async (scope) => {
    const allowsFeature = vi.fn().mockReturnValue(false)
    const getCurrentPosition = vi.fn((_, reject) => reject(geolocationError(1, 'Blocked')))
    Object.defineProperty(document, 'featurePolicy', { configurable: true, value: { allowsFeature } })
    try {
      const { result, captureLocation } = renderLocation(scope, getCurrentPosition, 'denied')
      await act(async () => { await result.current.requestLocation() })
      expect(allowsFeature).toHaveBeenCalledWith('geolocation')
      expect(result.current.error).toBe('deviceLocation.errors.policy')
      expect(result.current.shouldPrompt).toBe(true)
      expect(captureLocation).not.toHaveBeenCalled()
    } finally {
      delete document.featurePolicy
    }
  })

  it('does not retry, save or dismiss when the user declines a location request', async () => {
    const getCurrentPosition = vi.fn((_, reject) => reject(geolocationError(1, 'Denied')))
    const { result, captureLocation } = renderLocation('browser', getCurrentPosition)
    await act(async () => { await result.current.requestLocation() })
    await act(async () => { await vi.runAllTimersAsync() })
    expect(result.current.error).toBe('deviceLocation.errors.denied Denied')
    expect(result.current.shouldPrompt).toBe(true)
    expect(getCurrentPosition).toHaveBeenCalledTimes(1)
    expect(captureLocation).not.toHaveBeenCalled()
  })

  it('clears a denial on reset and still waits for the next explicit remote request', async () => {
    const getCurrentPosition = vi.fn((_, reject) => reject(geolocationError(1, 'Denied')))
    const { result, status, captureLocation } = renderLocation('remote', getCurrentPosition, 'denied')
    await act(async () => { await result.current.requestLocation() })
    expect(result.current.error).toBe('deviceLocation.errors.denied Denied')
    act(() => {
      status.state = 'prompt'
      status.onchange()
    })
    expect(result.current.error).toBe('')
    expect(result.current.shouldPrompt).toBe(true)
    expect(getCurrentPosition).toHaveBeenCalledTimes(1)
    expect(captureLocation).not.toHaveBeenCalled()
    await act(async () => { await result.current.requestLocation() })
    expect(result.current.error).toBe('deviceLocation.errors.denied Denied')
    expect(getCurrentPosition).toHaveBeenCalledTimes(2)
    expect(captureLocation).not.toHaveBeenCalled()
  })

  it('does not capture twice when allowing the explicit request also fires a permission change', async () => {
    const getCurrentPosition = vi.fn()
    const { result, status, captureLocation, onCaptured } = renderLocation('remote', getCurrentPosition)
    await act(async () => {})
    expect(getCurrentPosition).not.toHaveBeenCalled()
    act(() => { void result.current.requestLocation() })
    act(() => {
      status.state = 'granted'
      status.onchange()
    })
    expect(getCurrentPosition).toHaveBeenCalledTimes(1)
    await act(async () => {
      getCurrentPosition.mock.calls[0][0]({ coords: { latitude: 1, longitude: 2, accuracy: 3 } })
    })
    expect(captureLocation).toHaveBeenCalledTimes(1)
    expect(onCaptured).toHaveBeenCalledTimes(1)
  })

  it('does not mark a new session as captured when the previous save completes', async () => {
    const getCurrentPosition = vi.fn((resolve) => resolve({ coords: { latitude: 1, longitude: 2 } }))
    const { result, rerender, captureLocation, onCaptured } = renderLocation('remote', getCurrentPosition)
    let finish
    captureLocation.mockImplementation(() => new Promise(resolve => { finish = resolve }))
    await act(async () => { void result.current.requestLocation() })
    expect(result.current.saving).toBe(true)
    rerender({ id: 5, currentSessionId: 13, deviceLocationCaptured: false })
    await act(async () => { finish() })
    expect(onCaptured).not.toHaveBeenCalled()
    expect(result.current.shouldPrompt).toBe(true)
    expect(result.current.success).toBe('')
  })

  it('keeps prompt dismissal specific to the current session of a user', async () => {
    const { result, rerender } = renderLocation('browser', vi.fn())
    act(() => result.current.dismissPrompt())
    expect(result.current.shouldPrompt).toBe(false)
    rerender({ id: 5, currentSessionId: 13, deviceLocationCaptured: false })
    await act(async () => {})
    expect(result.current.shouldPrompt).toBe(true)
  })

  it('discards a pending location when the same user starts a different session', async () => {
    const getCurrentPosition = vi.fn()
    const { result, rerender, captureLocation } = renderLocation('browser', getCurrentPosition)
    act(() => { void result.current.requestLocation() })
    rerender({ id: 5, currentSessionId: 13, deviceLocationCaptured: false })
    await act(async () => {
      getCurrentPosition.mock.calls[0][0]({ coords: { latitude: 1, longitude: 2, accuracy: 3 } })
    })
    expect(captureLocation).not.toHaveBeenCalled()
    expect(result.current.shouldPrompt).toBe(true)
    expect(result.current.saving).toBe(false)
  })

  it('cancels automatic retries when permission is revoked', async () => {
    const getCurrentPosition = vi.fn((_, reject) => reject(geolocationError(2, 'Unavailable')))
    const { status, captureLocation } = renderLocation('remote', getCurrentPosition, 'granted')
    await act(async () => {})
    expect(getCurrentPosition).toHaveBeenCalledTimes(2)
    act(() => {
      status.state = 'denied'
      status.onchange()
    })
    await act(async () => { await vi.advanceTimersByTimeAsync(5000) })
    expect(getCurrentPosition).toHaveBeenCalledTimes(2)
    expect(captureLocation).not.toHaveBeenCalled()
  })

  it('dismisses the prompt and persists dismissal per session key', async () => {
    const captureLocation = vi.fn()
    Object.assign(navigator, {
      geolocation: {
        getCurrentPosition: vi.fn()
      },
      permissions: {
        query: vi.fn().mockResolvedValue({ state: 'prompt', onchange: null })
      }
    })

    let result
    let unmount
    await act(async () => {
      const rendered = renderHook(() => useSessionDeviceLocation({
        captureLocation,
        session: { id: 'session-1', deviceLocationCaptured: false },
        storageScope: 'admin',
        t
      }))
      result = rendered.result
      unmount = rendered.unmount
      await Promise.resolve()
    })

    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })

    expect(result.current.permissionState).toBe('prompt')
    expect(result.current.shouldPrompt).toBe(true)

    act(() => {
      result.current.dismissPrompt()
    })

    expect(result.current.shouldPrompt).toBe(false)
    expect(window.localStorage.getItem('inboxbridge.device-location.dismissed:admin:session-1')).toBe('true')

    await act(async () => {
      unmount()
      await Promise.resolve()
    })
  })

  it('captures the location manually and reports success', async () => {
    const captureLocation = vi.fn().mockResolvedValue(undefined)
    Object.assign(navigator, {
      geolocation: {
        getCurrentPosition: vi.fn((success) => {
          success({
            coords: {
              latitude: 38.72,
              longitude: -9.13,
              accuracy: 12
            }
          })
        })
      },
      permissions: {
        query: vi.fn().mockResolvedValue({ state: 'prompt', onchange: null })
      }
    })

    const { result } = renderHook(() => useSessionDeviceLocation({
      captureLocation,
      session: { id: 'session-2', deviceLocationCaptured: false },
      storageScope: 'remote',
      t
    }))

    await act(async () => {
      await result.current.requestLocation()
    })

    expect(captureLocation).toHaveBeenCalledWith({
      latitude: 38.72,
      longitude: -9.13,
      accuracyMeters: 12
    })
    expect(result.current.success).toBe('deviceLocation.success')
    expect(window.localStorage.getItem('inboxbridge.device-location.dismissed:remote:session-2')).toBe('true')
  })

  it('auto-captures after geolocation permission is granted and retries transient failures', async () => {
    const captureLocation = vi.fn().mockResolvedValue(undefined)
    const getCurrentPosition = vi
      .fn()
      .mockImplementationOnce((success, error) => error(geolocationError(2, 'Unavailable')))
      .mockImplementationOnce((success, error) => error(geolocationError(2, 'Still unavailable')))
      .mockImplementationOnce((success) => success({
        coords: {
          latitude: 40.41,
          longitude: -3.7,
          accuracy: 24
        }
      }))

    Object.assign(navigator, {
      geolocation: {
        getCurrentPosition
      },
      permissions: {
        query: vi.fn().mockResolvedValue({ state: 'granted', onchange: null })
      }
    })

    renderHook(() => useSessionDeviceLocation({
      captureLocation,
      session: { id: 'session-3', deviceLocationCaptured: false },
      storageScope: 'remote',
      t
    }))

    await act(async () => {
      await Promise.resolve()
    })

    expect(getCurrentPosition).toHaveBeenCalledTimes(2)

    await act(async () => {
      vi.advanceTimersByTime(5000)
    })

    await act(async () => {
      await Promise.resolve()
    })

    expect(getCurrentPosition).toHaveBeenCalledTimes(3)
    expect(captureLocation).toHaveBeenCalledWith({
      latitude: 40.41,
      longitude: -3.7,
      accuracyMeters: 24
    })
  })
})
