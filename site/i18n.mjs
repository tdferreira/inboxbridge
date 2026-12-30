// Explicit imports keep locale input out of module paths. Browsers fetch only
// the selected language. CI loads and checks every standalone dictionary.
const languages = {
  'en': { name: 'English', flag: '🇬🇧', load: () => import('./locales/en.mjs') },
  'fr': { name: 'Français', flag: '🇫🇷', load: () => import('./locales/fr.mjs') },
  'de': { name: 'Deutsch', flag: '🇩🇪', load: () => import('./locales/de.mjs') },
  'pt-PT': { name: 'Português (Portugal)', flag: '🇵🇹', load: () => import('./locales/pt-PT.mjs') },
  'pt-BR': { name: 'Português (Brasil)', flag: '🇧🇷', load: () => import('./locales/pt-BR.mjs') },
  'es': { name: 'Español', flag: '🇪🇸', load: () => import('./locales/es.mjs') },
  'ja': { name: '日本語', flag: '🇯🇵', load: () => import('./locales/ja.mjs') },
  'zh': { name: '中文', flag: '🇨🇳', load: () => import('./locales/zh.mjs') },
  'pl': { name: 'Polski', flag: '🇵🇱', load: () => import('./locales/pl.mjs') },
  'uk': { name: 'Українська', flag: '🇺🇦', load: () => import('./locales/uk.mjs') },
  'fi': { name: 'Suomi', flag: '🇫🇮', load: () => import('./locales/fi.mjs') },
  'sv': { name: 'Svenska', flag: '🇸🇪', load: () => import('./locales/sv.mjs') },
  'it': { name: 'Italiano', flag: '🇮🇹', load: () => import('./locales/it.mjs') },
  'el': { name: 'Ελληνικά', flag: '🇬🇷', load: () => import('./locales/el.mjs') },
  'nl': { name: 'Nederlands', flag: '🇳🇱', load: () => import('./locales/nl.mjs') },
  'bg': { name: 'Български', flag: '🇧🇬', load: () => import('./locales/bg.mjs') },
  'hr': { name: 'Hrvatski', flag: '🇭🇷', load: () => import('./locales/hr.mjs') },
  'cs': { name: 'Čeština', flag: '🇨🇿', load: () => import('./locales/cs.mjs') },
  'da': { name: 'Dansk', flag: '🇩🇰', load: () => import('./locales/da.mjs') },
  'et': { name: 'Eesti', flag: '🇪🇪', load: () => import('./locales/et.mjs') },
  'hu': { name: 'Magyar', flag: '🇭🇺', load: () => import('./locales/hu.mjs') },
  'ga': { name: 'Gaeilge', flag: '🇮🇪', load: () => import('./locales/ga.mjs') },
  'lv': { name: 'Latviešu', flag: '🇱🇻', load: () => import('./locales/lv.mjs') },
  'lt': { name: 'Lietuvių', flag: '🇱🇹', load: () => import('./locales/lt.mjs') },
  'mt': { name: 'Malti', flag: '🇲🇹', load: () => import('./locales/mt.mjs') },
  'ro': { name: 'Română', flag: '🇷🇴', load: () => import('./locales/ro.mjs') },
  'sk': { name: 'Slovenčina', flag: '🇸🇰', load: () => import('./locales/sk.mjs') },
  'sl': { name: 'Slovenščina', flag: '🇸🇮', load: () => import('./locales/sl.mjs') }
}

export const languageOptions = Object.freeze(Object.keys(languages))
export const translationCatalog = Object.create(null)

export function normalizeLocale(value) {
  const [language, region] = String(value || '').trim().toLowerCase().replaceAll('_', '-').split('-')
  if (language === 'pt') return region === 'br' ? 'pt-BR' : 'pt-PT'
  if (language === 'yue') return 'zh'
  return languageOptions.includes(language) ? language : 'en'
}

export function languageFlag(locale) {
  return languages[normalizeLocale(locale)].flag
}

export function languageName(locale) {
  return languages[normalizeLocale(locale)].name
}

export async function loadLocale(value) {
  const locale = normalizeLocale(value)
  if (!translationCatalog[locale]) {
    const module = await languages[locale].load()
    translationCatalog[locale] = module.default
  }
  return locale
}

export function translate(locale, key, params = {}) {
  const template = translationCatalog[normalizeLocale(locale)]?.[key] ?? key
  return template.replace(/\{(\w+)\}/g, (_, name) => params[name] ?? `{${name}}`)
}
