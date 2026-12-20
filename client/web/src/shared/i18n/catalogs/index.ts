import { accountCatalog } from '@/shared/i18n/catalogs/account'
import { buildCatalog } from '@/shared/i18n/catalogs/build'
import { canvasCatalog } from '@/shared/i18n/catalogs/canvas'
import { chatCatalog } from '@/shared/i18n/catalogs/chat'
import { environmentCatalog } from '@/shared/i18n/catalogs/environment'
import { environmentCapabilityCatalog } from '@/shared/i18n/catalogs/environmentCapabilities'
import { environmentResourcesCatalog } from '@/shared/i18n/catalogs/environmentResources'
import { localHistoryCatalog } from '@/shared/i18n/catalogs/localHistory'
import { localModelsCatalog } from '@/shared/i18n/catalogs/localModels'
import { resourcesCatalog } from '@/shared/i18n/catalogs/resources'
import { relayCatalog } from '@/shared/i18n/catalogs/relay'
import { settingsCatalog } from '@/shared/i18n/catalogs/settings'
import { sharedCatalog } from '@/shared/i18n/catalogs/shared'
import { shortcutsCatalog } from '@/shared/i18n/catalogs/shortcuts'
import { syncCatalog } from '@/shared/i18n/catalogs/sync'
import { chatSpaceCatalog } from '@/shared/i18n/catalogs/chatSpace'
import { chatSpacePanesCatalog } from '@/shared/i18n/catalogs/chatSpacePanes'

export const messageCatalog = {
  ...accountCatalog,
  ...buildCatalog,
  ...sharedCatalog,
  ...chatCatalog,
  ...localHistoryCatalog,
  ...localModelsCatalog,
  ...resourcesCatalog,
  ...relayCatalog,
  ...environmentCatalog,
  ...environmentCapabilityCatalog,
  ...environmentResourcesCatalog,
  ...canvasCatalog,
  ...settingsCatalog,
  ...shortcutsCatalog,
  ...syncCatalog,
  ...chatSpaceCatalog,
  ...chatSpacePanesCatalog,
} as const

export type TranslationKey = keyof typeof messageCatalog
