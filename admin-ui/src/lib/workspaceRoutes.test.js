import { languageOptions } from './i18n'
import { buildWorkspacePath, canonicalWorkspacePath, isRemotePath, resolveWorkspaceRoute, WORKSPACE_ROUTE_SEGMENTS } from './workspaceRoutes'

describe('workspaceRoutes', () => {
  it('resolves root, localized user slugs, and localized admin slugs', () => {
    expect(resolveWorkspaceRoute('/')).toEqual({ workspace: 'user', kind: 'root' })
    expect(resolveWorkspaceRoute('/utilizador')).toEqual({ workspace: 'user', kind: 'user' })
    expect(resolveWorkspaceRoute('/administracao')).toEqual({ workspace: 'admin', kind: 'admin' })
  })

  it('builds locale-aware paths while keeping root as the default user path', () => {
    expect(buildWorkspacePath('pt-PT', 'user')).toBe('/')
    expect(buildWorkspacePath('pt-PT', 'admin')).toBe('/administracao')
  })

  it('covers exactly the supported locales', () => {
    expect(Object.keys(WORKSPACE_ROUTE_SEGMENTS).sort()).toEqual([...languageOptions].sort())
  })

  it.each(languageOptions)('round trips both aliases and respects the session role for %s', (locale) => {
    const { user, admin, nativeUser, nativeAdmin } = WORKSPACE_ROUTE_SEGMENTS[locale]
    expect(user).toMatch(/^[a-z]+$/)
    expect(admin).toMatch(/^[a-z]+$/)
    const path = '/' + admin
    expect(buildWorkspacePath(locale, 'user')).toBe('/')
    expect(buildWorkspacePath(locale, 'admin')).toBe(path)
    expect(canonicalWorkspacePath('/admin', locale, true)).toBe(path)
    expect(canonicalWorkspacePath(path, locale, true)).toBe(path)
    expect(canonicalWorkspacePath(path, locale, false)).toBe('/')
    expect(canonicalWorkspacePath('/' + user, locale, true)).toBe('/')
    for (const [segment, kind] of [[user, 'user'], [admin, 'admin'], [nativeUser, 'user'], [nativeAdmin, 'admin']]) {
      if (!segment) continue
      expect(segment).toMatch(/^[\p{L}\p{M}]+$/u)
      expect(['api', 'remote', 'oauth', 'assets']).not.toContain(segment)
      expect(resolveWorkspaceRoute('/' + segment).kind).toBe(kind)
      expect(resolveWorkspaceRoute('/' + encodeURIComponent(segment.normalize('NFD')) + '/').kind).toBe(kind)
      expect(canonicalWorkspacePath('/' + segment, locale, true)).toBe(kind === 'admin' ? path : '/')
      expect(canonicalWorkspacePath('/' + segment, locale, false)).toBe('/')
    }
  })

  it.each([
    ['ja-JP', 'kanri'], ['zh-TW', 'guanli'], ['yue-HK', 'guanli'], ['el', 'diacheirisi'],
    ['uk', 'administruvannia'], ['pt_BR', 'administracao'], ['invalid', 'admin']
  ])('normalizes %s when following an old link', (locale, admin) => {
    expect(canonicalWorkspacePath('/Verwaltung/', locale, true)).toBe('/' + admin)
  })

  it.each([
    ['/správa', 'cs', '/sprava'], ['/sprava', 'sk', '/sprava'],
    ['/管理', 'ja', '/kanri'], ['/管理', 'zh', '/guanli'],
    ['/administración', 'es', '/administracion'], ['/administração', 'pt-PT', '/administracao']
  ])('accepts %s and uses an ASCII address for %s', (alias, locale, canonical) => {
    expect(canonicalWorkspacePath(encodeURI(alias), locale, true)).toBe(canonical)
  })

  it.each(['/admin/users', '//admin', '/admin//', '/%ZZ', '/%2Fadmin', '/admin%20', '/%2561dmin', '/oauth/google/callback', '/ádmin', '/ａｄｍｉｎ'])(
    'does not treat %s as a workspace alias',
    (path) => expect(resolveWorkspaceRoute(path).kind).toBe('unknown')
  )

  it('matches only InboxBridge Go entry points', () => {
    expect(['/remote', '/remote/'].every(isRemotePath)).toBe(true)
    expect(['/remote.webmanifest', '/remotely', '/remote/login', '/api/remote', '/remote-icon.svg'].some(isRemotePath)).toBe(false)
  })

  it('canonicalizes explicit routes per locale and collapses non-admin user routes to root', () => {
    expect(canonicalWorkspacePath('/user', 'pt-PT', true)).toBe('/')
    expect(canonicalWorkspacePath('/admin', 'pt-PT', true)).toBe('/administracao')
    expect(canonicalWorkspacePath('/utilizador', 'pt-PT', false)).toBe('/')
    expect(canonicalWorkspacePath('/', 'pt-PT', false)).toBeNull()
  })
})
