import assert from 'node:assert/strict'
import fs from 'node:fs'
import { buildEnvConfig, generateEncryptionKey, generateEnvText } from './config-generator.mjs'
import { languageFlag, languageName, languageOptions, loadLocale, normalizeLocale, translate, translationCatalog } from './i18n.mjs'

const configuredInput = {
  publicHostname: 'inboxbridge.example.com',
  publicPort: '9443',
  encryptionKey: 'base64-demo-key',
  multiUserEnabled: false,
  sourceId: 'outlook-main',
  sourceProtocol: 'IMAP',
  sourceFetchMode: 'IDLE',
  sourceHost: 'outlook.office365.com',
  sourcePort: '993',
  sourceAuthMethod: 'OAUTH2',
  sourceOauthProvider: 'MICROSOFT',
  sourceUsername: 'owner@example.com',
  sourceOauthRefreshToken: 'refresh-token',
  sourceFolder: 'INBOX, Projects/2026',
  sourceFolderLabelMappings: 'INBOX=Imported/Inbox;Projects/2026=Imported/Projects',
  sourceSpamJunkStrategy: 'IMPORT_AND_ROUTE',
  sourceSpamJunkSourceFolder: 'Spam, Junk',
  sourceUnreadOnly: true
}

const config = buildEnvConfig(configuredInput)

assert.equal(config.hostname, 'inboxbridge.example.com')
assert.equal(config.publicHostname, 'inboxbridge.example.com')
assert.equal(config.publicPort, '9443')
assert.equal(config.publicBaseUrl, 'https://inboxbridge.example.com:9443')
assert.equal(config.sourceFetchMode, 'IDLE')
assert.equal(config.multiUserEnabled, false)

const envText = generateEnvText(configuredInput)
for (const starter of [envText, generateEnvText({})]) {
  assert.deepEqual(starter.split('\n').filter(line => line.startsWith('INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=')),
    ['INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto'])
}
assert.ok(generateEnvText({}).includes('PUBLIC_BIND_ADDRESS=127.0.0.1'))
assert.doesNotMatch(envText, /PUBLIC_BIND_ADDRESS=/)
const jdbcDefault = 'jdbc:postgresql://postgres:5432/inboxbridge?sslmode=verify-full&sslrootcert=/etc/inboxbridge/certs/ca.crt'
assert.equal(config.jdbcUrl, jdbcDefault)
assert.ok(envText.split('\n').includes(`JDBC_URL=${jdbcDefault}`))
assert.ok(fs.readFileSync(new URL('./index.html', import.meta.url), 'utf8')
  .includes(`name="jdbcUrl" value="${jdbcDefault.replaceAll('&', '&amp;')}"`))
const externalDatabase = 'jdbc:postgresql://db.example.com:5432/mail?sslmode=verify-full'
assert.equal(buildEnvConfig({ jdbcUrl: externalDatabase }).jdbcUrl, externalDatabase)
assert.match(envText, /PUBLIC_HOSTNAME=inboxbridge\.example\.com/)
assert.match(envText, /PUBLIC_PORT=9443/)
assert.doesNotMatch(envText, /PUBLIC_BASE_URL=/)
assert.match(envText, /SECURITY_PASSKEY_RP_ID=inboxbridge\.example\.com/)
assert.match(envText, /MULTI_USER_ENABLED=false/)
assert.match(envText, /MAIL_ACCOUNT_0__ID=outlook-main/)
assert.match(envText, /MAIL_ACCOUNT_0__AUTH_METHOD=OAUTH2/)
assert.match(envText, /MAIL_ACCOUNT_0__OAUTH_PROVIDER=MICROSOFT/)
assert.match(envText, /MAIL_ACCOUNT_0__FETCH_MODE=IDLE/)
assert.match(envText, /MAIL_ACCOUNT_0__FOLDER=INBOX, Projects\/2026/)
assert.match(envText, /MAIL_ACCOUNT_0__FOLDER_LABEL_MAPPINGS=INBOX=Imported\/Inbox;Projects\/2026=Imported\/Projects/)
assert.match(envText, /MAIL_ACCOUNT_0__SPAM_JUNK_STRATEGY=IMPORT_AND_ROUTE/)
assert.match(envText, /MAIL_ACCOUNT_0__SPAM_JUNK_SOURCE_FOLDERS=Spam, Junk/)
assert.doesNotMatch(envText, /MAIL_ACCOUNT_0__PASSWORD=/)

const ignoredSpamJunkEnv = generateEnvText({
  ...configuredInput,
  sourceSpamJunkStrategy: 'IGNORE',
  sourceSpamJunkSourceFolder: 'Spam, Junk'
})
assert.doesNotMatch(ignoredSpamJunkEnv, /MAIL_ACCOUNT_0__SPAM_JUNK_STRATEGY=/)
assert.doesNotMatch(ignoredSpamJunkEnv, /MAIL_ACCOUNT_0__SPAM_JUNK_SOURCE_FOLDERS=/)

const popEnv = generateEnvText({
  publicHostname: 'localhost',
  publicPort: '3000',
  sourceId: 'legacy-pop',
  sourceProtocol: 'POP3',
  sourceHost: 'pop.example.com',
  sourcePort: '995',
  sourceAuthMethod: 'PASSWORD',
  sourceUsername: 'legacy@example.com',
  sourcePassword: 'app-pass'
})

assert.match(popEnv, /MAIL_ACCOUNT_0__PROTOCOL=POP3/)
assert.match(popEnv, /MAIL_ACCOUNT_0__PASSWORD=app-pass/)
assert.doesNotMatch(popEnv, /MAIL_ACCOUNT_0__FETCH_MODE=/)
assert.doesNotMatch(popEnv, /MAIL_ACCOUNT_0__FOLDER=/)

const explicitBaseUrlConfig = buildEnvConfig({
  publicBaseUrl: 'https://demo.example.com:7443'
})

assert.equal(explicitBaseUrlConfig.publicHostname, 'demo.example.com')
assert.equal(explicitBaseUrlConfig.publicPort, '7443')
assert.equal(explicitBaseUrlConfig.publicBaseUrl, 'https://demo.example.com:7443')

const explicitBaseUrlEnv = generateEnvText({
  publicBaseUrl: 'https://demo.example.com:7443'
})

assert.match(explicitBaseUrlEnv, /PUBLIC_BASE_URL=https:\/\/demo\.example\.com:7443/)
assert.match(explicitBaseUrlEnv, /SECURITY_PASSKEY_ORIGINS=https:\/\/demo\.example\.com:7443/)

const generatedKey = generateEncryptionKey(Uint8Array.from({ length: 32 }, (_, index) => index))
assert.equal(Buffer.from(generatedKey, 'base64').length, 32)

// Compare the standalone site with the shipped UI catalogs, without Vite.
const catalogs = new URL('../admin-ui/src/lib/i18n/locales/', import.meta.url)
const adminLocales = fs.readdirSync(catalogs).filter(file => file.endsWith('.js')).map(file => file.slice(0, -3))
const adminEnglish = (await import('../admin-ui/src/lib/i18n/locales/en.js')).default
assert.deepEqual([...languageOptions].sort(), adminLocales.sort())
assert.deepEqual(fs.readdirSync(new URL('./locales/', import.meta.url)).sort(),
  languageOptions.map(locale => `${locale}.mjs`).sort())
assert.equal(normalizeLocale('pt'), 'pt-PT')
assert.equal(normalizeLocale('pt_BR'), 'pt-BR')
assert.equal(normalizeLocale('pt-BR'), 'pt-BR')
assert.equal(normalizeLocale('pt-PT'), 'pt-PT')
assert.equal(normalizeLocale('unknown'), 'en')
assert.equal(normalizeLocale('constructor'), 'en')
assert.equal(normalizeLocale(' JA_jp '), 'ja')
for (const tag of ['zh-CN', 'zh-Hant', 'zh-TW', 'zh_MO', 'zh-SG', 'yue-HK']) {
  assert.equal(normalizeLocale(tag), 'zh')
}
assert.deepEqual(Object.keys(translationCatalog), [])
await loadLocale('ja-JP')
assert.deepEqual(Object.keys(translationCatalog), ['ja'])
await Promise.all(languageOptions.map(loadLocale))
const tokens = value => value.match(/\{\w+\}/g)?.sort() || []
for (const locale of languageOptions) {
  const dictionary = translationCatalog[locale]
  assert.equal(normalizeLocale(locale), locale)
  assert.equal(languageName(locale), adminEnglish[`language.${locale}`])
  assert.notEqual(languageFlag(locale), '🌐')
  assert.deepEqual(Object.keys(dictionary), Object.keys(translationCatalog.en), locale)
  for (const [key, source] of Object.entries(translationCatalog.en)) {
    assert.ok(dictionary[key].trim(), `${locale} missing ${key}`)
    assert.deepEqual(tokens(dictionary[key]), tokens(source), `${locale} tokens in ${key}`)
    if (locale !== 'en' && source.length > 65) {
      assert.notEqual(dictionary[key], source, `${locale} English text in ${key}`)
    }
  }
  assert.ok(dictionary['quick.backup'].includes('private/token.key'))
  assert.ok(dictionary['quick.backup'].includes('certs/'))
  assert.ok(dictionary['env.summary.keyUnavailable'].includes('openssl rand -base64 32'))
  assert.ok(dictionary['faq.forwarded.a'].includes('$Forwarded'))
}
assert.equal(translate('pt-PT', 'nav.features'), 'Funcionalidades')
assert.equal(translate('fr', 'env.copy'), 'Copier')
assert.match(translate('en', 'arch.detail.copy'), /operational metadata/)
assert.match(translate('en', 'band.remember.three'), /encrypted mailbox and API connections/)
assert.notEqual(translate('fr', 'hero.body'), translate('en', 'hero.body'))
assert.notEqual(translate('de', 'arch.detail.copy'), translate('en', 'arch.detail.copy'))
assert.notEqual(translate('pt-PT', 'faq.security.a'), translate('en', 'faq.security.a'))
assert.notEqual(translate('pt-BR', 'env.body'), translate('en', 'env.body'))
assert.notEqual(translate('es', 'band.remember.three'), translate('en', 'band.remember.three'))
assert.equal(translate('en', 'env.option.sourceSpamJunkStrategy.ignore'), 'Leave spam/junk alone')
assert.equal(translate('en', 'env.option.sourceSpamJunkStrategy.importNormal'), 'Import as normal mail')
assert.equal(translate('en', 'env.option.sourceSpamJunkStrategy.importAndRoute'), 'Import and route to spam/junk')
assert.notEqual(translate('fr', 'env.option.sourceSpamJunkStrategy.ignore'), translate('en', 'env.option.sourceSpamJunkStrategy.ignore'))

const siteHtml = fs.readFileSync(new URL('./index.html', import.meta.url), 'utf8')
const siteCss = fs.readFileSync(new URL('./styles.css', import.meta.url), 'utf8')
const siteJs = fs.readFileSync(new URL('./app.js', import.meta.url), 'utf8')
assert.match(siteHtml, /data-language-picker/)
assert.match(siteHtml, /POP UIDL checkpoints/)
assert.match(siteHtml, /multi-folder IMAP/)
assert.match(siteHtml, /language-menu-picker language-menu-picker-fallback/)
assert.match(siteHtml, /id="architecture"/)
assert.match(siteHtml, /class="architecture-diagram"/)
assert.match(siteHtml, /class="architecture-detail-toggle"/)
assert.match(siteHtml, /See here a lower-level runtime view/)
assert.match(siteHtml, /A deeper view that shows which pieces handle encrypted transport, runtime coordination, and durable state\./)
assert.match(siteHtml, /class="architecture-detail-diagram"/)
assert.match(siteHtml, /class="architecture-detail-flow architecture-detail-flow-ui"/)
assert.match(siteHtml, /class="architecture-detail-flow architecture-detail-flow-providers"/)
assert.match(siteHtml, /class="architecture-detail-flow architecture-detail-flow-db"/)
assert.match(siteHtml, /IMAPS \/ POP3S \/ HTTPS/)
assert.match(siteHtml, /Encrypted secrets \+ metadata/)
assert.match(siteHtml, /Security highlights/)
assert.match(siteHtml, /Why the self-hosted runtime model matters/)
assert.match(siteHtml, /class="flow-pulse flow-pulse-one"/)
assert.match(siteHtml, /moving mail icons represent messages progressing/)
assert.match(siteHtml, /processes message content only long enough to import it/)
assert.match(siteHtml, /encrypted UI-managed secrets, IMAP checkpoints, dedupe identifiers/)
assert.match(siteHtml, /Raspberry Pi, virtual private server, or dedicated host/)
assert.match(siteHtml, /id="faq"/)
assert.match(siteHtml, /Why is the self-hosted model important for security\?/)
assert.match(siteHtml, /mailbox consolidation without handing credentials to a third-party\s+service/)
assert.match(siteHtml, /Are IMAP and POP3 secure enough for this\?/)
assert.match(siteHtml, /Why import mail instead of using forwarding rules\?/)
assert.match(siteHtml, /Can I still reply from another address\?/)
assert.match(siteHtml, /What providers does InboxBridge work with\?/)
assert.match(siteHtml, /Is IMAP IDLE real-time\?/)
assert.match(siteHtml, /Stronger secret management/)
assert.match(siteHtml, /Choose the custody model that fits your deployment\./)
assert.match(siteHtml, /OpenBao Transit or Vault Transit/)
assert.match(siteHtml, /split-key mode/)
assert.match(siteHtml, /Guided migration and re-encryption/)
assert.match(siteHtml, /cooldown-gated approvals/)
assert.match(siteHtml, /data-collapsible-card/)
assert.match(siteHtml, /class="feature-card collapsible-card"/)
assert.match(siteHtml, /class="how-card collapsible-card"/)
assert.match(siteHtml, /class="arch-card arch-card-sources collapsible-card"/)
assert.match(siteHtml, /class="architecture-detail-card architecture-detail-card-surface collapsible-card"/)
assert.match(siteHtml, /InboxBridge can try to add/)
assert.match(siteHtml, /\$Forwarded/)
assert.match(siteHtml, /mailbox-side hint|handled source message/)
assert.match(siteHtml, /best-effort IMAP keyword/)
assert.match(siteHtml, /remote-icon\.svg/)
assert.match(siteHtml, /Loading generator…/)
assert.match(siteHtml, /Preparing your starter configuration…/)
assert.match(siteHtml, /starting with the minimum `.env` needed to boot InboxBridge/)
assert.match(siteHtml, /avoid\s+leaving mailbox passwords in plain text inside `.env`/)
assert.match(siteHtml, /inside the application web interface/)
assert.match(siteHtml, /encrypted mailbox and API connections/)
assert.match(siteHtml, /shadow archive of message content/)
assert.match(siteHtml, /class="dual-input-row"/)
assert.match(siteHtml, /class="dual-input-row dual-input-row-key"/)
assert.match(siteHtml, /class="dual-input-row dual-input-row-imap"/)
assert.match(siteHtml, /class="input-with-action"/)
assert.match(siteHtml, /class="field-icon-button"/)
assert.match(siteHtml, /class="optional-block field full"/)
assert.match(siteHtml, /Optional shared OAuth apps/)
assert.match(siteHtml, /Optional env-managed source mailbox/)
assert.match(siteHtml, /id="encryptionKey"/)
assert.match(siteHtml, /id="generateKeyButton"/)
assert.match(siteHtml, /id="jdbcUsername"/)
assert.match(siteHtml, /id="jdbcPassword"/)
assert.match(siteHtml, /id="jdbcUrl"/)
assert.match(siteHtml, /id="publicHostname"/)
assert.match(siteHtml, /id="publicPort"/)
assert.match(siteHtml, /id="publicBaseUrl"/)
assert.match(siteHtml, /readonly/)
assert.match(siteHtml, /id="pollInterval"/)
assert.match(siteHtml, /id="fetchWindow"/)
assert.match(siteHtml, /id="microsoftClientId"/)
assert.match(siteHtml, /id="microsoftClientSecret"/)
assert.match(siteHtml, /data-oauth-only hidden/)
assert.match(siteHtml, /id="sourceOauthProvider"/)
assert.match(siteHtml, /id="sourceUsername"/)
assert.match(siteHtml, /id="sourcePassword"/)
assert.match(siteHtml, /id="sourceFolder"/)
assert.match(siteHtml, /id="sourceFolderPillbox"/)
assert.match(siteHtml, /data-pillbox-hidden-input="sourceFolder"/)
assert.match(siteHtml, /id="sourceFolderLabelMappings"/)
assert.match(siteHtml, /id="sourceSpamJunkStrategy"/)
assert.match(siteHtml, /<option value="IGNORE">Leave spam\/junk alone<\/option>/)
assert.match(siteHtml, /<option value="IMPORT_NORMAL">Import as normal mail<\/option>/)
assert.match(siteHtml, /<option value="IMPORT_AND_ROUTE">Import and route to spam\/junk<\/option>/)
assert.match(siteHtml, /id="sourceSpamJunkSourceFolder"/)
assert.match(siteHtml, /id="sourceSpamJunkSourceFolderPillbox"/)
assert.match(siteHtml, /data-pillbox-hidden-input="sourceSpamJunkSourceFolder"/)
assert.match(siteHtml, /data-spam-junk-source-field hidden/)
assert.match(siteHtml, /class="site-pillbox-input"/)
assert.match(siteHtml, /comma-separated IMAP folder list/)
assert.match(siteHtml, /id="sourceFetchMode"/)
assert.match(siteHtml, /data-password-only/)
assert.match(siteHtml, /syncStaticConditionalFields/)
assert.match(siteJs, /setSelectOptionText/)
assert.match(siteJs, /env\.option\.sourceSpamJunkStrategy\.importAndRoute/)
assert.match(siteJs, /importsSpamJunk/)
assert.match(siteJs, /data-spam-junk-source-field/)
assert.match(siteHtml, /class="info-hint"/)
assert.match(siteHtml, /Public hostname help/)
assert.match(siteHtml, /Public port help/)
assert.match(siteHtml, /Computed public base URL help/)
assert.match(siteHtml, /Fetch mode help/)
assert.match(siteCss, /\.optional-block\s*\{[^}]*overflow:\s*visible;/s)
assert.match(siteCss, /\.optional-block\s*\{[^}]*z-index:\s*1;/s)
assert.match(siteCss, /\.site-pillbox-shell\s*\{/)
assert.match(siteCss, /\.site-pillbox-values\s*\{/)
assert.match(siteCss, /\.collapsible-card summary::after/)
assert.match(siteCss, /\.collapsible-card\[open\] summary::after/)
assert.match(siteCss, /\.(field\s+)?\.?site-pillbox-input|\.field \.site-pillbox-input/s)
assert.match(siteCss, /\.field \.site-pillbox-input[^}]*width:\s*auto;/s)
assert.match(siteCss, /\.field \.site-pillbox-input[^}]*border:\s*0;/s)

console.log('site config generator ok')

// CI installs the frontend dev dependencies before checking the public site.
await import('./test-pillbox.mjs')
