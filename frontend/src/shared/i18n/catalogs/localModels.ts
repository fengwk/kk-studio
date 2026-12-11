import type { LocaleCatalog } from '@/shared/i18n/types'

/** Local runtime model and effort picker. */
export const localModelsCatalog = {
  'ai.runtime.composer.localModelOptions': {
    'en-US': 'Local model and effort',
    'zh-CN': '本地模型与推理强度',
  },
  'ai.runtime.composer.localEffortOptions': {
    'en-US': 'Effort options',
    'zh-CN': '推理强度选项',
  },
  'ai.runtime.composer.localLoading': {
    'en-US': 'Loading local models…',
    'zh-CN': '正在加载本地模型…',
  },
  'ai.runtime.composer.localLoadError': {
    'en-US': 'Could not load local models.',
    'zh-CN': '无法加载本地模型。',
  },
  'ai.runtime.composer.localNoModels': {
    'en-US': 'No local models are available.',
    'zh-CN': '没有可用的本地模型。',
  },
  'ai.runtime.composer.localUnauthenticated': {
    'en-US': 'Sign in to the local runtime to choose a model.',
    'zh-CN': '请先登录本地运行时以选择模型。',
  },
  'ai.runtime.composer.localUnsupported': {
    'en-US': 'This local runtime does not support model selection.',
    'zh-CN': '此本地运行时不支持选择模型。',
  },
  'ai.runtime.composer.localDefaultEffort': {
    'en-US': 'Default effort',
    'zh-CN': '默认推理强度',
  },
  'ai.runtime.composer.localRuntimeDefault': {
    'en-US': 'Runtime default',
    'zh-CN': '运行时默认',
  },
  'ai.runtime.composer.localUngrouped': {
    'en-US': 'Other models',
    'zh-CN': '其他模型',
  },
} satisfies LocaleCatalog
