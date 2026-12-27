import { useCallback, useSyncExternalStore } from 'react'
import { messageCatalog, type TranslationKey } from '@/shared/i18n/catalogs'
import type { InterpolationValues, LocaleMessages, AppLocale } from '@/shared/i18n/types'

export type { AppLocale, InterpolationValues } from '@/shared/i18n/types'
export type { TranslationKey } from '@/shared/i18n/catalogs'

/** 服务端等外部输入只有在 catalog 中存在时才能作为翻译 key 使用。 */
export function isTranslationKey(value: string): value is TranslationKey {
  return Object.hasOwn(messageCatalog, value)
}

/** 收窄外部提供的翻译 key；未知 key 立即失败，避免以缺失文案继续渲染。 */
export function requireTranslationKey(value: string): TranslationKey {
  if (!isTranslationKey(value)) {
    throw new Error(`Unknown i18n key: ${value}`)
  }
  return value
}

export const LOCALE_STORAGE_KEY = 'kk-studio.locale'

const DEFAULT_LOCALE: AppLocale = 'en-US'
const localeListeners = new Set<() => void>()

let currentLocale = readStoredLocale()

syncDocumentLanguage(currentLocale)

if (typeof window !== 'undefined') {
  window.addEventListener('storage', onStorage)
  import.meta.hot?.dispose(() => window.removeEventListener('storage', onStorage))
}

function onStorage(event: StorageEvent) {
  if (event.key !== null && event.key !== LOCALE_STORAGE_KEY) return
  // 多次写入的事件可能仍在排队，以存储中的最新值为准。
  applyLocale(readStoredLocale(currentLocale, event.storageArea))
}

export function getLocale(): AppLocale {
  return currentLocale
}

export function setLocale(locale: AppLocale): void {
  if (!isAppLocale(locale)) {
    return
  }

  persistLocale(locale)
  applyLocale(locale)
}

function applyLocale(locale: AppLocale): void {
  if (currentLocale === locale) return
  currentLocale = locale
  syncDocumentLanguage(locale)
  notifyLocaleListeners()
}

export function translate(key: TranslationKey, values?: InterpolationValues): string {
  return translateForLocale(getLocale(), key, values)
}

function translateForLocale(locale: AppLocale, key: TranslationKey, values?: InterpolationValues): string {
  const messages = (messageCatalog as Record<string, LocaleMessages | undefined>)[key]
  const message = messages?.[locale]
  if (typeof message !== 'string') {
    const fallback = `⟦missing:${key}⟧`
    if (isDevelopmentOrTest()) {
      console.error(`Missing i18n message: ${key}`)
    }
    return fallback
  }

  return message.replace(/\{\{\s*([\w.-]+)\s*\}\}/gu, (_match, name: string) => {
    const value = values?.[name]
    return value === undefined ? `⟦missing:${name}⟧` : String(value)
  })
}

export function useI18n() {
  const locale = useSyncExternalStore(localeListenersSubscribe, getLocale, getServerLocale)
  const t = useCallback(
    (key: TranslationKey, values?: InterpolationValues) => translateForLocale(locale, key, values),
    [locale],
  )

  return {
    locale,
    setLocale,
    t,
  }
}

function isAppLocale(value: unknown): value is AppLocale {
  return value === 'en-US' || value === 'zh-CN'
}

function readStoredLocale(fallback: AppLocale = DEFAULT_LOCALE, source?: Storage | null): AppLocale {
  try {
    const storage = globalThis.localStorage
    if (!storage || (source !== undefined && source !== storage)) {
      return fallback
    }
    const stored = storage.getItem(LOCALE_STORAGE_KEY)
    return isAppLocale(stored) ? stored : DEFAULT_LOCALE
  } catch {
    return fallback
  }
}

function persistLocale(locale: AppLocale): void {
  try {
    globalThis.localStorage?.setItem(LOCALE_STORAGE_KEY, locale)
  } catch {
    // 在隐私受限的浏览器上下文中，Storage 可能不可用。
  }
}

function syncDocumentLanguage(locale: AppLocale): void {
  if (typeof document !== 'undefined' && document.documentElement) {
    document.documentElement.lang = locale
  }
}

function notifyLocaleListeners(): void {
  localeListeners.forEach((listener) => listener())
}

function localeListenersSubscribe(listener: () => void): () => void {
  localeListeners.add(listener)
  return () => localeListeners.delete(listener)
}

function getServerLocale(): AppLocale {
  return DEFAULT_LOCALE
}

function isDevelopmentOrTest(): boolean {
  return import.meta.env.DEV || import.meta.env.MODE === 'test'
}
