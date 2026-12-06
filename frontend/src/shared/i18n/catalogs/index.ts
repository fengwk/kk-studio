import { accountCatalog } from '@/shared/i18n/catalogs/account'
import { canvasCatalog } from '@/shared/i18n/catalogs/canvas'
import { chatCatalog } from '@/shared/i18n/catalogs/chat'
import { environmentCatalog } from '@/shared/i18n/catalogs/environment'
import { localHistoryCatalog } from '@/shared/i18n/catalogs/localHistory'
import { resourcesCatalog } from '@/shared/i18n/catalogs/resources'
import { settingsCatalog } from '@/shared/i18n/catalogs/settings'
import { sharedCatalog } from '@/shared/i18n/catalogs/shared'
import { shortcutsCatalog } from '@/shared/i18n/catalogs/shortcuts'
import { syncCatalog } from '@/shared/i18n/catalogs/sync'
import { chatSpaceCatalog } from '@/shared/i18n/catalogs/chatSpace'
import { chatSpacePanesCatalog } from '@/shared/i18n/catalogs/chatSpacePanes'

export const messageCatalog = {
  ...accountCatalog,
  ...sharedCatalog,
  ...chatCatalog,
  ...localHistoryCatalog,
  ...resourcesCatalog,
  ...environmentCatalog,
  ...canvasCatalog,
  ...settingsCatalog,
  ...shortcutsCatalog,
  ...syncCatalog,
  ...chatSpaceCatalog,
  ...chatSpacePanesCatalog,
} as const

export type TranslationKey = keyof typeof messageCatalog
