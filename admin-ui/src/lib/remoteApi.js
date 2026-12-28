import { observeApiTls } from '@/lib/tlsStatus'
import { apiErrorText } from '@/lib/api'

export class RemoteUnauthorizedError extends Error {
  constructor(message = 'Remote session expired') {
    super(message)
    this.name = 'RemoteUnauthorizedError'
  }
}

/**
 * Narrow request wrapper for the `/api/remote/...` surface.
 * It keeps the remote UI on cookie-based auth, injects the remote CSRF token
 * for unsafe methods, and normalizes expired-session behavior for callers.
 */
function csrfToken() {
  if (typeof document === 'undefined') return ''
  return document.cookie
    .split(';')
    .map((chunk) => chunk.trim())
    .find((chunk) => chunk.startsWith('inboxbridge_remote_csrf='))
    ?.slice('inboxbridge_remote_csrf='.length) || ''
}

async function request(url, options = {}) {
  const method = options.method || 'GET'
  const headers = {
    ...(options.headers || {})
  }
  if (method !== 'GET' && method !== 'HEAD') {
    headers['X-InboxBridge-CSRF'] = csrfToken()
  }
  const response = await fetch(url, {
    credentials: 'include',
    ...options,
    headers
  })
  observeApiTls(response)
  if (response.status === 401) {
    throw new RemoteUnauthorizedError(await apiErrorText(response, 'Remote session expired'))
  }
  if (!response.ok) {
    throw new Error(await apiErrorText(response, `Remote request failed (${response.status})`))
  }
  if (response.status === 204) return null
  return response.json()
}

export function remoteLogin(payload) {
  return request('/api/remote/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
}

export function remoteStartPasskey(payload) {
  return request('/api/remote/auth/passkey/options', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
}

export function remoteFinishPasskey(payload) {
  return request('/api/remote/auth/passkey/verify', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
}

export function remoteSession() {
  return request('/api/remote/auth/me')
}

export function remoteLogout() {
  return request('/api/remote/auth/logout', { method: 'POST' })
}

export function remoteControl() {
  return request('/api/remote/control')
}

export function remoteRunUserPoll() {
  return request('/api/remote/poll/run', { method: 'POST' })
}

export function remoteRunAllUsersPoll() {
  return request('/api/remote/poll/all-users/run', { method: 'POST' })
}

export function remoteRunSourcePoll(sourceId) {
  return request(`/api/remote/sources/${encodeURIComponent(sourceId)}/poll/run`, { method: 'POST' })
}

export function remoteLivePoll() {
  return request('/api/remote/poll/live')
}

export function remotePauseLivePoll() {
  return request('/api/remote/poll/live/pause', { method: 'POST' })
}

export function remoteResumeLivePoll() {
  return request('/api/remote/poll/live/resume', { method: 'POST' })
}

export function remoteStopLivePoll() {
  return request('/api/remote/poll/live/stop', { method: 'POST' })
}

export function remoteMoveSourceNext(sourceId) {
  return request(`/api/remote/poll/live/sources/${encodeURIComponent(sourceId)}/move-next`, { method: 'POST' })
}

export function remoteRetrySource(sourceId) {
  return request(`/api/remote/poll/live/sources/${encodeURIComponent(sourceId)}/retry`, { method: 'POST' })
}

export function recordRemoteDeviceLocation(payload) {
  return request('/api/remote/auth/session/device-location', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
}
