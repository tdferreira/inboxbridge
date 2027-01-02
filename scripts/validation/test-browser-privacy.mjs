// Run from a disposable Playwright installation in the frontend tools container.
// Use the deployed bundle and security headers, but intercept all API and external traffic.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import http from 'node:http'
import https from 'node:https'
import { createWorkspaceRouteHandler } from '../../admin-ui/src/test/appTestHelpers.js'

const { chromium, firefox, webkit } = createRequire(process.cwd() + '/package.json')('playwright')
const proxy = process.argv.includes('--proxy')
const origin = proxy ? 'https://inboxbridge.example.test' : 'https://localhost:3147'
const upstream = proxy
  ? { hostname: 'privacy-proxy', port: 8080 }
  : { hostname: 'inboxbridge-admin', port: 8443, servername: 'localhost', ca: readFileSync('/workspace/.dev-local/ca.crt') }

function asset(path) {
  return new Promise((resolve, reject) => {
    const headers = { host: new URL(origin).host }
    const client = proxy ? http : https
    client.get({ ...upstream, path, headers }, (response) => {
      const body = []
      const headers = { ...response.headers }
      delete headers.connection
      delete headers['transfer-encoding']
      response.on('data', chunk => body.push(chunk))
      response.on('error', reject)
      response.on('end', () => resolve({ status: response.statusCode, headers, body: Buffer.concat(body) }))
    }).on('error', reject)
  })
}

async function verify(engine) {
  const browser = await engine.launch()
  try {
    const context = await browser.newContext({ locale: 'en-US', serviceWorkers: 'block' })
    context.setDefaultTimeout(7500)
    const external = []
    const blocked = []
    const captures = []
    const lookups = []
    const releaseRequests = []
    let authenticated = false
    const sample = { latitude: 1.23456, longitude: -2.55678, accuracyMeters: 10 }
    const session = { id: 21, currentSessionId: 1, username: 'sample', role: 'USER', approved: true, passwordConfigured: true }
    const current = { id: 1, current: true, sessionType: 'BROWSER', loginMethod: 'PASSWORD' }
    const recent = { id: 2, sessionType: 'REMOTE', deviceLatitude: 3.75, deviceLongitude: 4.5 }
    const activity = { activeSessions: [current], recentLogins: [recent, current], placeLookupConfigured: true, cachedPlaces: [] }
    const api = createWorkspaceRouteHandler({ session, sessionActivityResponses: [activity] })
    await context.exposeBinding('recordBlocked', (_, uri) => blocked.push(uri))
    await context.addInitScript((sample) => {
      localStorage.setItem('inboxbridge.releaseUpdate', JSON.stringify({
        latestVersion: '99.9.9', releaseUrl: 'https://example.test/unsafe', checkedAt: Date.now()
      }))
      document.addEventListener('securitypolicyviolation', event => window.recordBlocked(event.blockedURI))
      // Reproduce denied → reset to Ask → explicit retry without OS prompts or real coordinates.
      const permission = { state: 'denied' }
      window.resetPermission = () => {
        permission.state = 'prompt'
        permission.onchange()
      }
      Object.defineProperty(navigator, 'permissions', { value: { query: async () => permission } })
      Object.defineProperty(navigator, 'geolocation', { value: {
        getCurrentPosition(success, failure) {
          if (permission.state === 'denied') return failure({ code: 1 })
          success({ coords: { ...sample, accuracy: sample.accuracyMeters } })
        }
      } })
    }, sample)
    await context.route('**/*', async route => {
      const request = route.request()
      const url = new URL(request.url())
      if (url.origin !== origin) {
        external.push({ url: url.href, referrer: request.headers().referer || undefined })
        return route.fulfill({ contentType: 'text/html', body: 'Intercepted' })
      }
      const path = url.pathname
      if (!path.startsWith('/api/')) return route.fulfill(await asset(path))
      if (!authenticated && path.endsWith('/auth/me')) return route.fulfill({ status: 401, json: {} })
      if (path === '/api/auth/register/challenge') {
        return route.fulfill({ json: { enabled: true, provider: 'ALTCHA', altcha: {} } })
      }
      if (path === '/api/admin/secret-management') return route.fulfill({ json: { secureStorageConfigured: true } })
      if (path === '/api/admin/release-check') releaseRequests.push(request.method())
      if (path === '/api/auth/session/device-location') {
        captures.push(request.postDataJSON())
        session.deviceLocationCaptured = true
        Object.assign(current, { deviceLatitude: sample.latitude, deviceLongitude: sample.longitude,
          deviceLocationCapturedAt: '2026-03-30T12:03:00Z' })
        return route.fulfill({ status: 204 })
      }
      if (path === '/api/account/sessions/place') {
        const submitted = request.postDataJSON()
        lookups.push(submitted)
        const { latitudeTenths, longitudeTenths } = submitted
        activity.cachedPlaces.push({ latitudeTenths, longitudeTenths, place: 'Example' })
        return route.fulfill({ json: { place: 'Example' } })
      }
      if (path.includes('/poll/events')) return route.fulfill({ status: 204 })
      if (path.endsWith('/poll/live')) return route.fulfill({ json: { running: false } })
      const result = await api(path, { method: request.method(), body: request.postData() })
      return route.fulfill({ json: await result.json() })
    })
    const page = await context.newPage()
    page.on('pageerror', error => console.error(error.message))
    const button = name => page.getByRole('button', { name, exact: true })
    const dialog = page.getByRole('dialog', { name: /Resolve places|Open in Google Maps/ })
    const github = page.getByRole('link', { name: /GitHub Releases/ })
    for (const path of ['/', '/remote']) {
      await page.goto(origin + path)
      await github.waitFor()
      assert.equal(await github.getAttribute('href'), 'https://github.com/tdferreira/inboxbridge/releases')
      if (path === '/') {
        await button('Register for access').click()
        await page.getByText('Anti-robot check').waitFor()
      }
    }
    assert.deepEqual(releaseRequests, [])
    assert.deepEqual(blocked, [])
    assert.deepEqual(external, [])
    authenticated = true
    session.role = 'ADMIN'
    await page.goto(origin)
    await button('Preferences').click()
    await button('Check for updates').waitFor()
    assert.equal(await page.getByRole('checkbox', { name: /Check daily/ }).isChecked(), false)
    assert.deepEqual(releaseRequests, ['GET'])
    assert.equal(await page.locator('a[href*="example.test/unsafe"]').count(), 0)
    session.role = 'USER'
    const response = await page.goto(origin)
    assert.match(response.headers()['content-security-policy'], /connect-src 'self';/)
    assert.match(response.headers()['permissions-policy'], /geolocation=\(self\)/)
    await button('Security').click()
    await page.getByRole('tab', { name: 'Sessions' }).click()
    await button('Capture Now').click()
    await page.getByText(/Location permission was denied/).first().waitFor()
    await page.evaluate(() => window.resetPermission())
    await page.getByText(/Location permission was denied/).first().waitFor({ state: 'hidden' })
    assert.deepEqual(captures, [])
    await button('Capture Now').click()
    const maps = 'Open in Google Maps'
    await button(maps).nth(2).waitFor()
    assert.deepEqual(captures, [sample])
    for (const action of [maps, 'Resolve places']) {
      await button(action).first().click()
      await dialog.getByRole('button', { name: 'Cancel' }).click()
    }
    assert.deepEqual(lookups, [])
    assert.deepEqual(external, [])
    assert.deepEqual(blocked, [])
    assert.deepEqual(releaseRequests, ['GET'])
    await button('Resolve places').click()
    await dialog.getByText(/365 days/).waitFor()
    await dialog.getByRole('button', { name: 'Resolve places' }).click()
    await page.getByText('≈ Example').nth(2).waitFor()
    assert.deepEqual(lookups, [
      { consent: true, latitudeTenths: 12, longitudeTenths: -26 },
      { consent: true, latitudeTenths: 38, longitudeTenths: 45 }
    ])
    assert.deepEqual(external, [])
    await page.reload()
    await button('Security').click()
    await page.getByRole('tab', { name: 'Sessions' }).click()
    await page.getByText('≈ Example').nth(2).waitFor()
    assert.equal(await button('Resolve places').count(), 0)
    assert.equal(lookups.length, 2)
    assert.deepEqual(blocked, [])
    assert.deepEqual(external, [])
    await button(maps).first().click()
    const popup = context.waitForEvent('page')
    await dialog.getByRole('button', { name: maps }).click()
    const target = await popup
    await target.waitForLoadState()
    assert.equal(await target.evaluate(() => window.opener), null)
    assert.deepEqual(external, [{ url: 'https://www.google.com/maps/search/?api=1&query=1.23456%2C-2.55678', referrer: undefined }])
    console.log(engine.name(), proxy ? 'proxy' : 'direct', 'passed')
  } finally {
    await browser.close()
  }
}

for (const engine of [chromium, firefox, webkit]) await verify(engine)
