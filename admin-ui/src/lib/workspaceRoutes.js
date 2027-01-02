import { normalizeLocale } from '@/lib/i18n'
import segments from './workspaceRouteSegments.json'

// Public paths are stable even if labels change. Accept only listed native spellings,
// never arbitrary transliterations. The ingress tests read the same catalog.
Object.values(segments).forEach(Object.freeze)
export const WORKSPACE_ROUTE_SEGMENTS = Object.freeze(segments)

const aliases = Object.values(WORKSPACE_ROUTE_SEGMENTS)
const userSegments = new Set(aliases.flatMap(({ user, nativeUser }) => nativeUser ? [user, nativeUser] : [user]))
const adminSegments = new Set(aliases.flatMap(({ admin, nativeAdmin }) => nativeAdmin ? [admin, nativeAdmin] : [admin]))

export function isRemotePath(pathname) {
  return pathname === '/remote' || pathname === '/remote/'
}

function workspaceSegment(pathname) {
  const match = /^\/([^/]+)\/?$/.exec(pathname)
  if (!match) return ''
  try {
    return decodeURIComponent(match[1]).toLowerCase().normalize('NFC')
  } catch {
    return ''
  }
}

export function resolveWorkspaceRoute(pathname) {
  if (!pathname || pathname === '/') {
    return { workspace: 'user', kind: 'root' }
  }

  const normalizedSegment = workspaceSegment(pathname)
  if (userSegments.has(normalizedSegment)) {
    return { workspace: 'user', kind: 'user' }
  }
  if (adminSegments.has(normalizedSegment)) {
    return { workspace: 'admin', kind: 'admin' }
  }

  return { workspace: 'user', kind: 'unknown' }
}

export function buildWorkspacePath(locale, workspace) {
  if (workspace !== 'admin') return '/'
  return `/${WORKSPACE_ROUTE_SEGMENTS[normalizeLocale(locale)].admin}`
}

export function canonicalWorkspacePath(pathname, locale, isAdmin) {
  const route = resolveWorkspaceRoute(pathname)

  if (route.kind === 'root') return null
  return isAdmin && route.kind === 'admin' ? buildWorkspacePath(locale, 'admin') : '/'
}
