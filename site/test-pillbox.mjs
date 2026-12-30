import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'

// Reuse the frontend's declared DOM dependency without adding a site toolchain.
const require = createRequire(new URL('../admin-ui/package.json', import.meta.url))
const { JSDOM } = require('jsdom')
const siteHtml = readFileSync(new URL('./index.html', import.meta.url), 'utf8')

function mountSite(t) {
  const dom = new JSDOM(siteHtml, { url: 'https://example.test/' })
  // Browsers expose named form controls as properties; jsdom needs this shim.
  const form = dom.window.document.querySelector('[data-env-generator]')
  for (const control of form.elements) {
    for (const name of new Set([control.id, control.name].filter(Boolean))) {
      if (!(name in form)) Object.defineProperty(form, name, { value: control, configurable: true })
    }
  }
  const globals = {
    window: dom.window,
    document: dom.window.document,
    navigator: dom.window.navigator,
    Event: dom.window.Event,
    KeyboardEvent: dom.window.KeyboardEvent
  }
  const descriptors = new Map(Object.keys(globals).map((name) => [name, Object.getOwnPropertyDescriptor(globalThis, name)]))
  for (const [name, value] of Object.entries(globals)) {
    Object.defineProperty(globalThis, name, { value, configurable: true })
  }
  t.after(() => {
    dom.window.close()
    for (const [name, descriptor] of descriptors) {
      if (descriptor) Object.defineProperty(globalThis, name, descriptor)
      else delete globalThis[name]
    }
  })
  return dom.window.document
}

test('stored folder names remain literal in both public-site pillboxes', async (t) => {
  const document = mountSite(t)
  const folder = '<img src=x onerror="window.folderInjected=true">'
  const spamFolder = '<svg onload="window.folderInjected=true">'
  document.getElementById('sourceFolder').value = `INBOX,${folder}`
  document.getElementById('sourceSpamJunkSourceFolder').value = spamFolder

  await import('./app.js?pillbox-regression=stored')

  const values = document.querySelector('[data-pillbox-hidden-input="sourceFolder"] [data-pillbox-values]')
  const spamValues = document.querySelector('[data-pillbox-hidden-input="sourceSpamJunkSourceFolder"] [data-pillbox-values]')
  assert.equal(values.querySelector('img, svg, script'), null)
  assert.equal(spamValues.querySelector('img, svg, script'), null)
  assert.deepEqual([...values.querySelectorAll('.site-pillbox-pill > span')].map((node) => node.textContent), ['INBOX', folder])
  assert.equal(spamValues.querySelector('.site-pillbox-pill > span').textContent, spamFolder)
})

test('typed markup stays literal through rendering and removal', async (t) => {
  const document = mountSite(t)
  await import('./app.js?pillbox-regression=typed')
  const root = document.querySelector('[data-pillbox-hidden-input="sourceFolder"]')
  const input = root.querySelector('[data-pillbox-input]')
  const folder = '<img src=x onerror="window.folderInjected=true">'
  input.value = folder
  input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))

  const values = root.querySelector('[data-pillbox-values]')
  assert.equal(values.querySelector('img, svg, script'), null)
  const pill = [...values.querySelectorAll('.site-pillbox-pill')].find((node) => node.firstElementChild.textContent === folder)
  assert.ok(pill)
  assert.ok(document.getElementById('sourceFolder').value.includes(folder))
  pill.querySelector('button').click()
  assert.equal(document.getElementById('sourceFolder').value.includes(folder), false)
  assert.equal(values.querySelector('img, svg, script'), null)
})

test('every site locale updates the page, both Docker paths, hints and folder controls', async (t) => {
  const { languageFlag, languageName, languageOptions, loadLocale, translate } = await import('./i18n.mjs')
  const document = mountSite(t)
  assert.equal(document.querySelector('.start-local [download]').getAttribute('href'), './inboxbridge-quickstart.zip')
  assert.equal(document.querySelector('.start-local code').textContent, 'bash start.sh')
  assert.equal(document.querySelector('.start-manual .button').hash, '#env-generator')
  const release = document.querySelector('.start-manual a').href.match(/releases\/download\/(vX\.Y\.Z|v\d+\.\d+\.\d+)\/inboxbridge-\1\.zip$/)
  assert.ok(release)
  const commands = document.querySelector('.start-manual code').textContent
  for (const service of ['frontend', 'backend']) {
    assert.ok(commands.includes(`ghcr.io/tdferreira/inboxbridge-${service}:${release[1]}`))
  }
  assert.ok(commands.endsWith('docker compose -f docker-compose.yml -f docker-compose.images.yml up -d --no-build'))
  const options = [...document.querySelectorAll('[data-fallback-language]')]
  assert.deepEqual(options.map(option => option.dataset.fallbackLanguage), languageOptions)
  for (const option of options) {
    const locale = option.dataset.fallbackLanguage
    assert.equal(option.textContent, languageFlag(locale) + languageName(locale))
  }
  window.localStorage.setItem('inboxbridge.language', 'zh-Hant')
  document.querySelector('#sourceFolder').value = 'INBOX'
  document.querySelector('#sourceId').value = 'fixture'
  await import('./app.js?all-languages')
  assert.equal(document.documentElement.lang, 'zh')
  const picker = document.querySelector('[data-language-picker]')
  const toggle = picker.querySelector('.language-menu-button')
  const menu = picker.querySelector('[role="menu"]')
  // Independent examples catch a wrong catalog even if the page and translator agree.
  const quickTitles = {
    'pt-PT': 'Arranque rápido com Docker',
    'pt-BR': 'Início rápido com Docker',
    ja: 'Docker クイックスタート',
    zh: '使用 Docker 快速开始',
    uk: 'Швидкий старт із Docker',
    pl: 'Szybki start z Dockerem'
  }
  assert.equal(document.querySelector('#quick-title').textContent, quickTitles.zh)
  const generated = document.querySelector('[data-env-output]').value
  assert.ok(generated.includes('MAIL_ACCOUNT_0__ID=fixture'))
  assert.equal(menu.children.length, languageOptions.length)
  for (const locale of languageOptions) {
    await loadLocale(locale)
    toggle.click()
    assert.equal(menu.hidden, false)
    const option = [...menu.children].find(item => item.lang === locale)
    assert.equal(option.textContent, languageFlag(locale) + languageName(locale))
    option.click()
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(option.getAttribute('aria-checked'), 'true')
    assert.equal(menu.querySelectorAll('[aria-checked="true"]').length, 1)
    assert.equal(menu.hidden, true)
    assert.equal(document.documentElement.lang, locale)
    assert.equal(window.localStorage.getItem('inboxbridge.language'), locale)
    assert.equal(document.title, translate(locale, 'page.title'))
    if (quickTitles[locale]) assert.equal(document.querySelector('#quick-title').textContent, quickTitles[locale])
    for (const [selector, key] of [
      ['.hero h1', 'hero.title'],
      ['#quick-title', 'quick.title'],
      ['.start-local h3', 'quick.local'],
      ['.start-local [download]', 'quick.download'],
      ['.start-manual h3', 'quick.manual'],
      ['.start-backup', 'quick.backup'],
      ['#faq .faq-card summary', 'faq.security.q'],
      ['.architecture-detail-copy', 'arch.detail.copy'],
      ['[data-copy-env]', 'env.copy'],
      ['[for="sourcePassword"] .label-copy', 'env.field.sourcePassword'],
      ['[value="PASSWORD"]', 'env.option.password'],
      ['[value="IGNORE"]', 'env.option.sourceSpamJunkStrategy.ignore'],
      ['.site-footer a', 'footer.repo']
    ]) {
      assert.equal(document.querySelector(selector).textContent, translate(locale, key), locale + ' ' + selector)
    }
    const hint = document.querySelector('[for="publicHostname"] .info-hint')
    assert.equal(hint.dataset.hint, translate(locale, 'env.hint.publicHostname'))
    assert.equal(hint.getAttribute('aria-label'), hint.dataset.hint)
    assert.equal(document.querySelector('#sourceFolderPillbox').placeholder, translate(locale, 'env.placeholder.sourceFolderPillbox'))
    assert.equal(document.querySelector('.site-pillbox-pill-remove').getAttribute('aria-label'),
      translate(locale, 'env.removeFolder', { folder: 'INBOX' }))
    assert.equal(document.querySelector('[data-env-output]').value, generated)
  }
  toggle.click()
  menu.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home', bubbles: true }))
  assert.equal(document.activeElement, menu.firstElementChild)
  menu.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  assert.equal(menu.hidden, true)
  assert.equal(document.activeElement, toggle)
})
