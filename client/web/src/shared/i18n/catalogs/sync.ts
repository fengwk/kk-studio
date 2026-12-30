import type { LocaleCatalog } from '@/shared/i18n/types'

/** 设置同步（导入/导出）文案：只描述用户动作与结果，不暴露内部实现。 */
export const syncCatalog = {
  'settings.tabs.sync': {
    'en-US': 'Sync',
    'zh-CN': '同步',
  },
  'settings.sync.scopeHint': {
    'en-US': 'Transfer personal configuration as YAML. Credentials stay on this instance.',
    'zh-CN': '通过 YAML 迁移个人配置。凭据保留在当前实例，不随配置导出。',
  },
  'settings.sync.import': {
    'en-US': 'Import',
    'zh-CN': '导入',
  },
  'settings.sync.export': {
    'en-US': 'Export',
    'zh-CN': '导出',
  },
  'settings.sync.loading': {
    'en-US': 'Loading configuration…',
    'zh-CN': '正在加载配置…',
  },
  'settings.sync.loadFailed': {
    'en-US': 'Failed to load configuration.',
    'zh-CN': '配置加载失败。',
  },
  'settings.sync.retry': {
    'en-US': 'Retry',
    'zh-CN': '重试',
  },
  'settings.sync.group.agentsModels': {
    'en-US': 'Agents, Models & Providers',
    'zh-CN': 'Agent、模型与提供商',
  },
  'settings.sync.kind.agents': {
    'en-US': 'Agents',
    'zh-CN': 'Agent',
  },
  'settings.sync.kind.models': {
    'en-US': 'Models',
    'zh-CN': '模型',
  },
  'settings.sync.kind.providers': {
    'en-US': 'Providers',
    'zh-CN': '提供商',
  },
  'settings.sync.group.environments': {
    'en-US': 'Environments, MCP Servers & Skill Packages',
    'zh-CN': '环境、MCP 服务与技能包',
  },
  'settings.sync.kind.mcpServers': {
    'en-US': 'MCP Servers',
    'zh-CN': 'MCP 服务',
  },
  'settings.sync.kind.skillPackages': {
    'en-US': 'Skill Packages',
    'zh-CN': '技能包',
  },
  'settings.sync.kind.environments': {
    'en-US': 'Environments',
    'zh-CN': '环境',
  },
  'settings.sync.kind.plugins': {
    'en-US': 'Plugin configurations',
    'zh-CN': '插件配置',
  },
  'settings.sync.export.title': {
    'en-US': 'Export configuration',
    'zh-CN': '导出配置',
  },
  'settings.sync.export.dependency': {
    'en-US': 'Auto-added',
    'zh-CN': '自动加入',
  },
  'settings.sync.export.empty': {
    'en-US': 'Select at least one item to export.',
    'zh-CN': '请至少选择一项。',
  },
  'settings.sync.export.scopeSummary': {
    'en-US': '{{kinds}} categories · {{items}} items',
    'zh-CN': '{{kinds}} 类 · {{items}} 项',
  },
  'settings.sync.export.kindCount': {
    'en-US': '{{kind}} × {{count}}',
    'zh-CN': '{{kind}} × {{count}}',
  },
  'settings.sync.export.confirm': {
    'en-US': 'Export',
    'zh-CN': '导出',
  },
  'settings.sync.export.exporting': {
    'en-US': 'Exporting…',
    'zh-CN': '导出中…',
  },
  'settings.sync.export.done': {
    'en-US': 'Exported {{filename}}',
    'zh-CN': '已导出 {{filename}}',
  },
  'settings.sync.export.failed': {
    'en-US': 'Export failed.',
    'zh-CN': '导出失败。',
  },
  'settings.sync.import.title': {
    'en-US': 'Import configuration',
    'zh-CN': '导入配置',
  },
  'settings.sync.import.previewHint': {
    'en-US': 'Review the planned changes before importing. Only KK Studio personal configuration files are accepted.',
    'zh-CN': '导入前请确认以下变更计划。仅接受 KK Studio 个人配置文件。',
  },
  'settings.sync.import.fileName': {
    'en-US': 'File: {{name}}',
    'zh-CN': '文件：{{name}}',
  },
  'settings.sync.import.createdHeading': {
    'en-US': 'Will be added',
    'zh-CN': '将新增',
  },
  'settings.sync.import.conflictsHeading': {
    'en-US': 'Name conflicts',
    'zh-CN': '同名冲突',
  },
  'settings.sync.import.previewSkippedHeading': {
    'en-US': 'Will be skipped',
    'zh-CN': '将跳过',
  },
  'settings.sync.import.keepExisting': {
    'en-US': 'Keep existing items for these conflicts; dependent entries may resolve to the existing resource.',
    'zh-CN': '保留这些冲突项的现有配置；依赖项可能会解析到现有资源。',
  },
  'settings.sync.import.credentialsRequiredHeading': {
    'en-US': 'Credentials to configure',
    'zh-CN': '待配置凭据',
  },
  'settings.sync.import.nothingUsable': {
    'en-US': 'This file contains no configuration that can be imported.',
    'zh-CN': '此文件没有可导入的配置。',
  },
  'settings.sync.import.confirm': {
    'en-US': 'Confirm import',
    'zh-CN': '确认导入',
  },
  'settings.sync.import.confirmPartial': {
    'en-US': 'Import available only',
    'zh-CN': '仅导入可用配置',
  },
  'settings.sync.import.importing': {
    'en-US': 'Importing…',
    'zh-CN': '导入中…',
  },
  'settings.sync.import.invalidFile': {
    'en-US': 'Choose a .yaml or .yml file.',
    'zh-CN': '请选择 .yaml 或 .yml 文件。',
  },
  'settings.sync.import.readFailed': {
    'en-US': 'Failed to read the file.',
    'zh-CN': '文件读取失败。',
  },
  'settings.sync.import.checkFailed': {
    'en-US': 'Failed to check the configuration.',
    'zh-CN': '配置检查失败。',
  },
  'settings.sync.import.failed': {
    'en-US': 'Import failed.',
    'zh-CN': '导入失败。',
  },
  'settings.sync.import.importedHeading': {
    'en-US': 'Imported',
    'zh-CN': '已导入',
  },
  'settings.sync.import.skippedHeading': {
    'en-US': 'Skipped',
    'zh-CN': '已跳过',
  },
  'settings.sync.import.nothingImported': {
    'en-US': 'Nothing was imported.',
    'zh-CN': '没有可导入的配置。',
  },
} satisfies LocaleCatalog
