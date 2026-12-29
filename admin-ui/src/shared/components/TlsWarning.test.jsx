import { act, fireEvent, render, screen } from '@testing-library/react'
import { translate } from '@/lib/i18n'
import { observeApiTls } from '@/lib/tlsStatus'
import { remoteSession, RemoteUnauthorizedError } from '@/lib/remoteApi'
import { installSecureApiFetch } from '@/lib/api'
import TlsWarning from './TlsWarning'

const t = (key) => translate('en', key)
function response(exchange, overrides = {}) {
  const headers = new Headers()
  if (exchange) headers.set('X-InboxBridge-Key-Exchange', exchange)
  return { headers, url: window.location.origin + '/api/auth/options', ...overrides }
}

afterEach(() => {
  act(() => observeApiTls(response('hybrid')))
  vi.unstubAllGlobals()
})

it('ignores unknown, redirected, non-API and cross-origin responses', () => {
  render(<TlsWarning t={t} />)
  for (const result of [
    response(null), response('unknown'), response('hybrid'), response('classical', { redirected: true }),
    response('classical', { url: window.location.origin + '/remote' }),
    response('classical', { url: 'https://other.example.test/api/auth/options' })
  ]) act(() => observeApiTls(result))
  expect(screen.queryByRole('status')).toBeNull()
})

it('warns on a remote sign-in response even before authentication', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('classical', {
    status: 401, text: async () => '', url: window.location.origin + '/api/remote/auth/me'
  })))
  await expect(remoteSession()).rejects.toBeInstanceOf(RemoteUnauthorizedError)
  render(<TlsWarning t={t} />)
  expect(screen.getByRole('status')).toHaveTextContent(t('security.classicalTls'))
})

it('tracks app API responses, allows dismissal and warns again after a hybrid connection', async () => {
  const baseFetch = vi.fn()
  vi.stubGlobal('fetch', baseFetch)
  installSecureApiFetch()
  render(<TlsWarning t={t} />)
  async function request(exchange) {
    const result = response(exchange)
    baseFetch.mockResolvedValueOnce(result)
    await act(async () => { expect(await window.fetch('/api/auth/options')).toBe(result) })
  }
  await request('classical')
  expect(screen.getByRole('status')).toHaveTextContent(t('security.classicalTls'))
  fireEvent.click(screen.getByRole('button', { name: t('common.dismissNotification') }))
  await request('classical')
  expect(screen.queryByRole('status')).toBeNull()
  await request('hybrid')
  await request('classical')
  expect(screen.getByRole('status')).toBeInTheDocument()
  await request('hybrid')
  expect(screen.queryByRole('status')).toBeNull()
})
