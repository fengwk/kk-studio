import type { LocaleCatalog } from '@/shared/i18n/types'

/** Environment 技能与本地运行时面板。 */
export const environmentResourcesCatalog = {
  'ai.environment.skills.title': { 'en-US': 'Installed skills', 'zh-CN': '已安装技能' },
  'ai.environment.skills.loading': { 'en-US': 'Loading skills', 'zh-CN': '正在读取技能' },
  'ai.environment.skills.loadFailed': { 'en-US': 'Failed to load skills', 'zh-CN': '技能列表读取失败' },
  'ai.environment.skills.offline': { 'en-US': 'Environment is offline', 'zh-CN': '环境离线' },
  'ai.environment.skills.empty': { 'en-US': 'No installed skills', 'zh-CN': '暂无已安装技能' },
  'ai.environment.skills.sync': { 'en-US': 'Sync', 'zh-CN': '同步' },
  'ai.environment.skills.syncFailed': { 'en-US': 'Failed to sync skills', 'zh-CN': '技能同步失败' },
  'ai.environment.runtimes.title': { 'en-US': 'Local runtimes', 'zh-CN': '本地运行时' },
  'ai.environment.runtimes.listLabel': { 'en-US': 'Host runtimes', 'zh-CN': '主机运行时' },
  'ai.environment.runtimes.loading': {
    'en-US': 'Loading local runtimes',
    'zh-CN': '正在读取本地运行时',
  },
  'ai.environment.runtimes.loadFailed': {
    'en-US': 'Failed to load local runtimes',
    'zh-CN': '本地运行时读取失败',
  },
  'ai.environment.runtimes.offline': {
    'en-US': 'Environment is offline; local runtimes cannot be queried',
    'zh-CN': '环境离线，无法查询本地运行时',
  },
  'ai.environment.runtimes.empty': {
    'en-US': 'No local runtimes found',
    'zh-CN': '未发现本地运行时',
  },
  'ai.environment.runtimes.installed': { 'en-US': 'Installed', 'zh-CN': '已安装' },
  'ai.environment.runtimes.notInstalled': { 'en-US': 'Not installed', 'zh-CN': '未安装' },
  'ai.environment.runtimes.detectionFailed': { 'en-US': 'Detection failed', 'zh-CN': '检测失败' },
  'ai.environment.runtimes.supported': { 'en-US': 'Supported', 'zh-CN': '已支持' },
  'ai.environment.runtimes.unsupported': { 'en-US': 'Unsupported', 'zh-CN': '不支持' },
  'ai.environment.runtimes.nativeAgent': { 'en-US': 'Native agent', 'zh-CN': '原生 Agent' },
  'ai.environment.runtimes.details': { 'en-US': 'Details', 'zh-CN': '详情' },
  'ai.environment.runtimes.detailsLabel': {
    'en-US': 'Show details for {{runtime}}',
    'zh-CN': '查看 {{runtime}} 详情',
  },
  'ai.environment.runtimes.collapseLabel': {
    'en-US': 'Hide details for {{runtime}}',
    'zh-CN': '收起 {{runtime}} 详情',
  },
  'ai.environment.runtimes.cwd': { 'en-US': 'Working directory', 'zh-CN': '工作目录' },
  'ai.environment.runtimes.cwdPlaceholder': {
    'en-US': '/path/to/project',
    'zh-CN': '/path/to/project',
  },
  'ai.environment.runtimes.cwdInvalid': {
    'en-US': 'Enter an absolute working directory.',
    'zh-CN': '请输入绝对路径作为工作目录。',
  },
  'ai.environment.runtimes.kind': { 'en-US': 'Query type', 'zh-CN': '查询类型' },
  'ai.environment.runtimes.kind.skills': { 'en-US': 'Skills', 'zh-CN': '技能' },
  'ai.environment.runtimes.kind.commands': { 'en-US': 'Commands', 'zh-CN': '命令' },
  'ai.environment.runtimes.kind.tools': { 'en-US': 'Tools', 'zh-CN': '工具' },
  'ai.environment.runtimes.kind.mcpServers': {
    'en-US': 'MCP servers',
    'zh-CN': 'MCP 服务器',
  },
  'ai.environment.runtimes.kind.models': { 'en-US': 'Models', 'zh-CN': '模型' },
  'ai.environment.runtimes.query': { 'en-US': 'Query', 'zh-CN': '查询' },
  'ai.environment.runtimes.queryFailed': {
    'en-US': 'Failed to query runtime',
    'zh-CN': '运行时查询失败',
  },
  'ai.environment.runtimes.status.unsupported': {
    'en-US': 'This runtime does not support the selected query',
    'zh-CN': '当前运行时不支持该查询',
  },
  'ai.environment.runtimes.status.unavailable': {
    'en-US': 'Native query is unavailable',
    'zh-CN': '原生查询不可用',
  },
  'ai.environment.runtimes.partial': { 'en-US': 'Partial results', 'zh-CN': '部分结果' },
  'ai.environment.runtimes.emptyItems': {
    'en-US': 'No items returned',
    'zh-CN': '未返回项目',
  },
  'ai.environment.runtimes.itemsLabel': { 'en-US': 'Query results', 'zh-CN': '查询结果' },
} satisfies LocaleCatalog
