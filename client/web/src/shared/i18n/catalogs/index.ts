import { accountCatalog } from '@/shared/i18n/catalogs/account'
import { buildCatalog } from '@/shared/i18n/catalogs/build'
import { chatCatalog } from '@/shared/i18n/catalogs/chat'
import { environmentCatalog } from '@/shared/i18n/catalogs/environment'
import { environmentCapabilityCatalog } from '@/shared/i18n/catalogs/environmentCapabilities'
import { environmentResourcesCatalog } from '@/shared/i18n/catalogs/environmentResources'
import { localModelsCatalog } from '@/shared/i18n/catalogs/localModels'
import { resourcesCatalog } from '@/shared/i18n/catalogs/resources'
import { relayCatalog } from '@/shared/i18n/catalogs/relay'
import { settingsCatalog } from '@/shared/i18n/catalogs/settings'
import { sharedCatalog } from '@/shared/i18n/catalogs/shared'
import { skillsCatalog } from '@/shared/i18n/catalogs/skills'
import { shortcutsCatalog } from '@/shared/i18n/catalogs/shortcuts'
import { syncCatalog } from '@/shared/i18n/catalogs/sync'
import { spaceCatalog } from '@/shared/i18n/catalogs/space'
import { spacePanesCatalog } from '@/shared/i18n/catalogs/spacePanes'

export const messageCatalog = {
  ...accountCatalog,
  ...buildCatalog,
  ...sharedCatalog,
  ...chatCatalog,
  ...localModelsCatalog,
  ...resourcesCatalog,
  ...relayCatalog,
  ...environmentCatalog,
  ...environmentCapabilityCatalog,
  ...environmentResourcesCatalog,
  ...settingsCatalog,
  ...skillsCatalog,
  ...shortcutsCatalog,
  ...syncCatalog,
  ...spaceCatalog,
  ...spacePanesCatalog,
} as const

export type TranslationKey = keyof typeof messageCatalog
