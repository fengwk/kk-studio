import type { AppLocale } from '@/shared/i18n/types'

/** Bilingual capability labels shared by the Environment card and host diagnostics. */
export const environmentCapabilityCatalog = {
  'environment.capability.list': { 'en-US': 'Capabilities', 'zh-CN': '能力支持' },
  'environment.capability.ide': { 'en-US': 'IDE', 'zh-CN': 'IDE' },
  'environment.capability.file': { 'en-US': 'Attachments', 'zh-CN': '附件' },
  'environment.capability.exec': { 'en-US': 'Tools', 'zh-CN': '工具' },
  'environment.capability.localAgent': { 'en-US': 'Local Agent', 'zh-CN': '本地 Agent' },
  'environment.capability.available': { 'en-US': 'Available', 'zh-CN': '可用' },
  'environment.capability.unavailable': { 'en-US': 'Upgrade required', 'zh-CN': '需升级' },
  'environment.capability.unknown': { 'en-US': 'Unknown', 'zh-CN': '未知' },
  'environment.capability.upgradePrompt': {
    'en-US': 'Upgrade the Daemon to enable all capabilities.',
    'zh-CN': '升级 Daemon 以启用全部能力。',
  },
  'environment.configurationProblem.retained': {
    'en-US': 'The previous configuration remains active.',
    'zh-CN': '仍在使用之前的配置。',
  },
  'environment.configurationProblem.unknownField': {
    'en-US': 'configuration',
    'zh-CN': '配置',
  },
} as const

export type EnvironmentCapabilityLabel = keyof typeof environmentCapabilityCatalog

export function environmentCapabilityLabel(key: EnvironmentCapabilityLabel, locale: AppLocale): string {
  return environmentCapabilityCatalog[key][locale]
}

export function environmentCapabilityNameLabel(name: string, locale: AppLocale): string {
  switch (name) {
    case 'ide': case 'file': case 'exec':
      return environmentCapabilityCatalog[`environment.capability.${name}`][locale]
    case 'local-agent': return environmentCapabilityCatalog['environment.capability.localAgent'][locale]
    case 'mcp': case 'lsp': return name.toUpperCase()
    default: return name
  }
}

export function environmentCapabilityStateLabel(state: 'available' | 'unavailable' | 'unknown', locale: AppLocale): string {
  return environmentCapabilityCatalog[`environment.capability.${state}`][locale]
}
