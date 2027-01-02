import { useCallback, useEffect, useRef, useState } from 'react'
import { secureFetch } from '@/lib/api'
import { isNewerRelease, parseReleaseStatus } from '@/lib/releaseUpdate'

export function useReleaseChecks(session, currentVersion) {
  const scope = session?.role === 'ADMIN' && session.id && !session.mustChangePassword
    ? `${session.id}:${session.currentSessionId}` : null
  const [state, setState] = useState(null)
  const request = useRef(null)
  const status = scope && state?.scope === scope ? state.status : null

  const load = useCallback(async (method = 'GET', automatic) => {
    if (!scope || request.current) return
    const controller = new AbortController()
    request.current = controller
    setState(previous => ({ scope, busy: true, status: previous?.scope === scope ? previous.status : null }))
    try {
      const response = await secureFetch('/api/admin/release-check', {
        method, signal: controller.signal, redirect: 'error',
        ...(method === 'PUT' && {
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ automatic })
        })
      })
      const status = parseReleaseStatus(response.ok && await response.json())
      if (!controller.signal.aborted) setState({ scope, status })
    } catch {
      if (!controller.signal.aborted) setState({ scope, status: { unavailable: true } })
    } finally {
      if (request.current === controller) request.current = null
    }
  }, [scope])

  useEffect(() => {
    if (scope) void load()
    else setState(null)
    return () => {
      request.current?.abort()
      request.current = null
    }
  }, [scope, load])

  useEffect(() => {
    // Refresh only the local status. Page visits and timers never ask the server to contact GitHub.
    if (!status || state.busy || (!status.expires && !status.automatic)) return
    const delay = status.expires ? Math.max(1000, status.expires - Date.now()) : 15 * 60 * 1000
    const timer = window.setTimeout(() => load(), delay)
    return () => window.clearTimeout(timer)
  }, [load, state, status])

  if (!scope) return null
  return {
    status,
    busy: state?.busy || !status,
    update: isNewerRelease(currentVersion, status?.latestVersion) ? { ...status, currentVersion } : null,
    check: () => load('POST'),
    configure: enabled => load('PUT', enabled)
  }
}
