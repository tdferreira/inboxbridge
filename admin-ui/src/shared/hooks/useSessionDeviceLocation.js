import { useEffect, useRef, useState } from 'react'

const DISMISS_PREFIX = 'inboxbridge.device-location.dismissed'
const AUTO_CAPTURE_RETRY_DELAYS_MS = [5000, 15000, 30000]
const PERMISSION_UNSUPPORTED = 'unsupported'

function errorMessage(error, t) {
  const detail = typeof error?.message === 'string' && error.message.trim() ? ` ${error.message.trim()}` : ''
  if (!error || typeof error.code !== 'number') {
    return t('deviceLocation.errors.generic', { detail })
  }
  if (error.code === 1) {
    // Both a blocked document and a declined prompt report PERMISSION_DENIED.
    const policy = document.permissionsPolicy ?? document.featurePolicy
    if (policy?.allowsFeature?.('geolocation') === false) return t('deviceLocation.errors.policy')
    return t('deviceLocation.errors.denied', { detail })
  }
  if (error.code === 2) {
    if (typeof window !== 'undefined' && window.isSecureContext === false) {
      return t('deviceLocation.errors.insecureContext', { detail })
    }
    return t('deviceLocation.errors.unavailable', { detail })
  }
  if (error.code === 3) return t('deviceLocation.errors.timeout', { detail })
  return t('deviceLocation.errors.generic', { detail })
}

function browserPosition(options) {
  return new Promise((resolve, reject) => {
    navigator.geolocation.getCurrentPosition(resolve, reject, options)
  })
}

async function requestBrowserLocation(canContinue) {
  try {
    return await browserPosition({
      enableHighAccuracy: true,
      timeout: 10000,
      maximumAge: 300000
    })
  } catch (error) {
    if (error?.code === 1 || !canContinue()) {
      throw error
    }
    return browserPosition({
      enableHighAccuracy: false,
      timeout: 15000,
      maximumAge: 1800000
    })
  }
}

/**
 * Coordinates the optional browser-side device-location capture flow for the
 * current session, including prompt dismissal, permission tracking, automatic
 * retries after transient failures, and the explicit retry action.
 */
export function useSessionDeviceLocation({ captureLocation, onCaptured, session, storageScope, t }) {
  const [dismissed, setDismissed] = useState(false)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const [permissionState, setPermissionState] = useState('')
  const [success, setSuccess] = useState('')
  const captureRef = useRef(null)
  const supported = typeof navigator !== 'undefined' && !!navigator.geolocation
  const sessionKey = `${DISMISS_PREFIX}:${storageScope}:${session?.id || 'anonymous'}`
    + (session?.currentSessionId == null ? '' : `:${session.currentSessionId}`)

  useEffect(() => {
    if (typeof window === 'undefined') return
    // A browser position callback can outlive the session that requested it.
    const capture = { pending: false, saved: false, permission: '', retryCount: 0, timer: null }
    captureRef.current = capture
    setDismissed(window.localStorage.getItem(sessionKey) === 'true')
    setSaving(false)
    setError('')
    setPermissionState('')
    setSuccess('')
    return () => {
      window.clearTimeout(capture.timer)
      captureRef.current = null
    }
  }, [sessionKey])

  const shouldPrompt = Boolean(session) && supported && !session.deviceLocationCaptured && !dismissed

  function dismissPrompt() {
    setDismissed(true)
    if (typeof window !== 'undefined') {
      window.localStorage.setItem(sessionKey, 'true')
    }
  }

  async function requestLocation({ automatic = false } = {}) {
    const capture = captureRef.current
    // Granting a manual request can fire PermissionStatus.onchange before it resolves.
    if (!supported || !session || session.deviceLocationCaptured || !capture || capture.pending || capture.saved) return
    const canContinue = () => captureRef.current === capture && !capture.saved
      && (!automatic || capture.permission === 'granted')
    if (!canContinue()) return
    window.clearTimeout(capture.timer)
    capture.pending = true
    setSaving(true)
    setError('')
    if (!automatic) {
      setSuccess('')
    }
    try {
      const position = await requestBrowserLocation(canContinue)
      if (!canContinue()) return
      await captureLocation({
        latitude: position.coords.latitude,
        longitude: position.coords.longitude,
        accuracyMeters: typeof position.coords.accuracy === 'number' ? position.coords.accuracy : null
      })
      if (captureRef.current !== capture) return
      capture.saved = true
      onCaptured?.()
      if (!automatic) {
        setSuccess(t('deviceLocation.success'))
      }
      dismissPrompt()
    } catch (captureError) {
      if (!canContinue()) return
      setError(errorMessage(captureError, t))
      const delay = AUTO_CAPTURE_RETRY_DELAYS_MS[capture.retryCount]
      if (automatic && delay && (captureError?.code === 2 || captureError?.code === 3)) {
        capture.retryCount += 1
        capture.timer = window.setTimeout(() => {
          if (canContinue()) void requestLocation({ automatic: true })
        }, delay)
      }
    } finally {
      capture.pending = false
      if (captureRef.current === capture) setSaving(false)
    }
  }

  useEffect(() => {
    const capture = captureRef.current
    if (!supported || !session || !capture) return
    if (session.deviceLocationCaptured) {
      capture.saved = true
      window.clearTimeout(capture.timer)
      return
    }
    if (!navigator.permissions?.query) {
      setPermissionState(PERMISSION_UNSUPPORTED)
      return
    }

    let active = true
    let permissionStatus = null

    function updatePermission() {
      if (!active) return
      // Resetting a site permission makes the previous denial stale. Wait for
      // an explicit click before asking for a position again.
      if (capture.permission === 'denied' && permissionStatus.state === 'prompt') {
        setError('')
      }
      capture.permission = permissionStatus.state || ''
      setPermissionState(capture.permission)
      if (capture.permission === 'granted') {
        void requestLocation({ automatic: true })
      } else {
        window.clearTimeout(capture.timer)
      }
    }

    async function loadPermissionState() {
      try {
        permissionStatus = await navigator.permissions.query({ name: 'geolocation' })
        if (!active) return
        permissionStatus.onchange = updatePermission
        updatePermission()
      } catch {
        if (active) {
          setPermissionState(PERMISSION_UNSUPPORTED)
        }
      }
    }

    void loadPermissionState()

    return () => {
      active = false
      if (permissionStatus) {
        permissionStatus.onchange = null
      }
    }
  }, [sessionKey, session?.deviceLocationCaptured, supported])

  return {
    dismissPrompt,
    error,
    saving,
    shouldPrompt,
    success,
    supported,
    permissionState,
    requestLocation
  }
}
