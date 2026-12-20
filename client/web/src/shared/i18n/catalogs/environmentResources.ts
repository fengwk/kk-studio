import type { LocaleCatalog } from '@/shared/i18n/types'

/** Environment 技能与本地运行时面板。 */
export const environmentResourcesCatalog = {
  'ai.environment.skills.title': { 'en-US': 'Skills', 'zh-CN': '技能' },
  'ai.environment.skills.listLabel': { 'en-US': 'Environment skills', 'zh-CN': '环境技能' },
  'ai.environment.skills.searchLabel': { 'en-US': 'Search skills', 'zh-CN': '搜索技能' },
  'ai.environment.skills.searchPlaceholder': {
    'en-US': 'Search skills...',
    'zh-CN': '搜索技能...',
  },
  'ai.environment.skills.install': { 'en-US': 'Install', 'zh-CN': '安装' },
  'ai.environment.skills.loading': {
    'en-US': 'Loading skills',
    'zh-CN': '正在读取技能',
  },
  'ai.environment.skills.loadFailed': {
    'en-US': 'Failed to load skills',
    'zh-CN': '技能列表读取失败',
  },
  'ai.environment.skills.offline': {
    'en-US': 'Environment is offline; skills cannot be queried',
    'zh-CN': '环境离线，无法查询技能',
  },
  'ai.environment.skills.empty': {
    'en-US': 'No skills in this environment',
    'zh-CN': '当前环境没有技能',
  },
  'ai.environment.skills.noMatch': {
    'en-US': 'No matching skills',
    'zh-CN': '没有匹配的技能',
  },
  'ai.environment.skills.expand': {
    'en-US': 'Show details for {{name}}',
    'zh-CN': '展开 {{name}} 的详情',
  },
  'ai.environment.skills.collapse': {
    'en-US': 'Hide details for {{name}}',
    'zh-CN': '收起 {{name}} 的详情',
  },
  'ai.environment.skills.actions': {
    'en-US': 'Actions for {{name}}',
    'zh-CN': '{{name}} 的操作',
  },
  'ai.environment.skills.action.check': {
    'en-US': 'Check for updates',
    'zh-CN': '检查更新',
  },
  'ai.environment.skills.action.update': { 'en-US': 'Update', 'zh-CN': '更新' },
  'ai.environment.skills.action.remove': { 'en-US': 'Remove', 'zh-CN': '删除' },
  'ai.environment.skills.statusLabel': { 'en-US': 'Status', 'zh-CN': '本地状态' },
  'ai.environment.skills.status.available': { 'en-US': 'Available', 'zh-CN': '可安装' },
  'ai.environment.skills.status.installed': { 'en-US': 'Installed', 'zh-CN': '已安装' },
  'ai.environment.skills.status.local': { 'en-US': 'Local', 'zh-CN': '本地' },
  'ai.environment.skills.status.modified': {
    'en-US': 'Locally modified',
    'zh-CN': '本地已修改',
  },
  'ai.environment.skills.status.missing': { 'en-US': 'Files missing', 'zh-CN': '文件缺失' },
  'ai.environment.skills.status.invalid': { 'en-US': 'Invalid format', 'zh-CN': '格式无效' },
  'ai.environment.skills.status.current': { 'en-US': 'Up to date', 'zh-CN': '已是最新' },
  'ai.environment.skills.status.update': {
    'en-US': 'Update available',
    'zh-CN': '可更新',
  },
  'ai.environment.skills.status.removed': { 'en-US': 'Removed', 'zh-CN': '已删除' },
  'ai.environment.skills.detail.description': { 'en-US': 'Description', 'zh-CN': '描述' },
  'ai.environment.skills.detail.source': { 'en-US': 'Source', 'zh-CN': '来源' },
  'ai.environment.skills.detail.path': {
    'en-US': 'Repository path',
    'zh-CN': '仓库路径',
  },
  'ai.environment.skills.detail.ref': { 'en-US': 'Tracked ref', 'zh-CN': '跟踪引用' },
  'ai.environment.skills.detail.commit': {
    'en-US': 'Installed commit',
    'zh-CN': '已安装提交',
  },
  'ai.environment.skills.detail.targetCommit': {
    'en-US': 'Target commit',
    'zh-CN': '目标提交',
  },
  'ai.environment.skills.updated': { 'en-US': 'Updated {{name}}', 'zh-CN': '已更新 {{name}}' },
  'ai.environment.skills.removed': { 'en-US': 'Removed {{name}}', 'zh-CN': '已删除 {{name}}' },
  'ai.environment.skills.uncertain': {
    'en-US': 'The operation result is unverified; the skill list was reloaded.',
    'zh-CN': '操作结果待核对，已重新读取技能列表。',
  },
  'ai.environment.skills.update.title': {
    'en-US': 'Update {{name}}',
    'zh-CN': '更新 {{name}}',
  },
  'ai.environment.skills.update.description': {
    'en-US': 'Update {{name}} from commit {{currentCommit}} to {{targetCommit}}?',
    'zh-CN': '将 {{name}} 从提交 {{currentCommit}} 更新到 {{targetCommit}}？',
  },
  'ai.environment.skills.update.confirm': { 'en-US': 'Update', 'zh-CN': '更新' },
  'ai.environment.skills.remove.title': {
    'en-US': 'Remove {{name}}',
    'zh-CN': '删除 {{name}}',
  },
  'ai.environment.skills.remove.description': {
    'en-US': 'Remove skill {{name}} from environment {{environment}}? This cannot be undone.',
    'zh-CN': '将从环境「{{environment}}」删除技能「{{name}}」，此操作不可撤销。',
  },
  'ai.environment.skills.remove.confirm': { 'en-US': 'Remove', 'zh-CN': '删除' },
  'ai.environment.skills.install.title': {
    'en-US': 'Install skills to {{name}}',
    'zh-CN': '安装技能到 {{name}}',
  },
  'ai.environment.skills.install.repository': {
    'en-US': 'Repository',
    'zh-CN': '仓库地址',
  },
  'ai.environment.skills.install.repositoryPlaceholder': {
    'en-US': 'https://github.com/owner/repo.git',
    'zh-CN': 'https://github.com/owner/repo.git',
  },
  'ai.environment.skills.install.repositoryRequired': {
    'en-US': 'Enter a repository address.',
    'zh-CN': '请输入仓库地址。',
  },
  'ai.environment.skills.install.ref': {
    'en-US': 'Branch or tag (optional)',
    'zh-CN': '分支或 Tag（可选）',
  },
  'ai.environment.skills.install.refPlaceholder': {
    'en-US': 'main or v1.0.0',
    'zh-CN': '例如 main 或 v1.0.0',
  },
  'ai.environment.skills.install.preview': { 'en-US': 'Preview', 'zh-CN': '预览' },
  'ai.environment.skills.install.previewing': {
    'en-US': 'Previewing repository',
    'zh-CN': '正在预览仓库',
  },
  'ai.environment.skills.install.previewEmpty': {
    'en-US': 'No installable skills found',
    'zh-CN': '未发现可安装的技能',
  },
  'ai.environment.skills.install.target': {
    'en-US': 'Target environment',
    'zh-CN': '目标环境',
  },
  'ai.environment.skills.install.source': { 'en-US': 'Source', 'zh-CN': '来源' },
  'ai.environment.skills.install.refResolved': {
    'en-US': 'Resolved ref',
    'zh-CN': '解析引用',
  },
  'ai.environment.skills.install.commit': {
    'en-US': 'Resolved commit',
    'zh-CN': '固定提交',
  },
  'ai.environment.skills.install.commitMissing': {
    'en-US': 'The preview did not return a fixed commit; preview again before installing.',
    'zh-CN': '预览未返回固定提交，请重新预览后再安装。',
  },
  'ai.environment.skills.install.searchLabel': {
    'en-US': 'Search candidates',
    'zh-CN': '搜索候选技能',
  },
  'ai.environment.skills.install.searchPlaceholder': {
    'en-US': 'Search candidates...',
    'zh-CN': '搜索候选技能...',
  },
  'ai.environment.skills.install.selectAll': {
    'en-US': 'Select all installable',
    'zh-CN': '全选可安装项',
  },
  'ai.environment.skills.install.selectedCount': {
    'en-US': '{{count}} selected',
    'zh-CN': '已选择 {{count}} 项',
  },
  'ai.environment.skills.install.selectedNames': {
    'en-US': 'Will write: {{names}}',
    'zh-CN': '将写入：{{names}}',
  },
  'ai.environment.skills.install.conflict': {
    'en-US': 'Name conflict',
    'zh-CN': '同名冲突',
  },
  'ai.environment.skills.install.confirm': {
    'en-US': 'Install selected ({{count}})',
    'zh-CN': '安装所选（{{count}}）',
  },
  'ai.environment.skills.install.results': {
    'en-US': 'Install results',
    'zh-CN': '安装结果',
  },
  'ai.environment.skills.install.repreview': {
    'en-US': 'Preview again',
    'zh-CN': '重新预览',
  },
  'ai.environment.skills.install.done': { 'en-US': 'Done', 'zh-CN': '完成' },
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
