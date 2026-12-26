import type { LocaleCatalog } from '@/shared/i18n/types'

export const sharedCatalog = {
  'shared.jobStopUnsupported': { 'en-US': 'This runtime cannot stop this background task individually.', 'zh-CN': '当前运行程序不支持单独停止此后台任务。' },
  'controls.fieldHelp': { 'en-US': 'Field help', 'zh-CN': '字段说明' },
  'controls.name': { 'en-US': 'Name', 'zh-CN': '名称' },
  'controls.nameRequired': { 'en-US': 'Enter a name.', 'zh-CN': '请输入名称' },
  'controls.chooseDate': { 'en-US': 'Choose date', 'zh-CN': '选择日期' },
  'controls.chooseTime': { 'en-US': 'Choose time', 'zh-CN': '选择时间' },
  'controls.previousMonth': { 'en-US': 'Previous month', 'zh-CN': '上个月' },
  'controls.nextMonth': { 'en-US': 'Next month', 'zh-CN': '下个月' },
  'controls.today': { 'en-US': 'Today', 'zh-CN': '今天' },
  'controls.clear': { 'en-US': 'Clear', 'zh-CN': '清除' },
  'controls.hour': { 'en-US': 'Hour', 'zh-CN': '小时' },
  'controls.minute': { 'en-US': 'Minute', 'zh-CN': '分钟' },
  'shared.noSearchMatches': { 'en-US': 'No resources match your search.', 'zh-CN': '没有匹配的资源。' },
  'shared.clearSearch': { 'en-US': 'Clear search', 'zh-CN': '清除搜索' },
  'shared.searchResources': {
    'en-US': 'Search resources...',
    'zh-CN': '搜索资源...',
  },
  'shared.selectPlaceholder': {
    'en-US': 'Select an option',
    'zh-CN': '请选择',
  },
  'shared.numberInput.increment': {
    'en-US': 'Increase',
    'zh-CN': '增加',
  },
  'shared.numberInput.decrement': {
    'en-US': 'Decrease',
    'zh-CN': '减少',
  },
  'controls.tagInput.remove': {
    'en-US': 'Remove {{item}}',
    'zh-CN': '移除 {{item}}',
  },
  'controls.tagInput.moveUp': {
    'en-US': 'Move {{item}} up',
    'zh-CN': '上移 {{item}}',
  },
  'controls.tagInput.moveDown': {
    'en-US': 'Move {{item}} down',
    'zh-CN': '下移 {{item}}',
  },
  'controls.tagInput.emptyToken': {
    'en-US': 'Contains an empty token.',
    'zh-CN': '包含空项。',
  },
  'controls.tagInput.invalidToken': {
    'en-US': '"{{token}}" is not a valid integer.',
    'zh-CN': '“{{token}}”不是有效整数。',
  },
  'controls.tagInput.outOfRange': {
    'en-US': '"{{token}}" is outside the valid range ({{min}}–{{max}}).',
    'zh-CN': '“{{token}}”超出有效范围（{{min}}–{{max}}）。',
  },
  'controls.tagInput.duplicate': {
    'en-US': 'Duplicate token: "{{token}}".',
    'zh-CN': '重复项：“{{token}}”。',
  },
  'shared.cancel': {
    'en-US': 'Cancel',
    'zh-CN': '取消',
  },
  'shared.unsavedChanges.title': {
    'en-US': 'Discard unsaved changes?',
    'zh-CN': '放弃未保存的修改？',
  },
  'shared.unsavedChanges.description': {
    'en-US': 'If you close this editor, your unsaved changes will be lost.',
    'zh-CN': '关闭编辑器后，未保存的修改将丢失。',
  },
  'shared.unsavedChanges.keepEditing': {
    'en-US': 'Keep editing',
    'zh-CN': '继续编辑',
  },
  'shared.unsavedChanges.discard': {
    'en-US': 'Discard changes',
    'zh-CN': '放弃修改',
  },
  'shared.helpAbout': {
    'en-US': 'Help: {{topic}}',
    'zh-CN': '帮助：{{topic}}',
  },
  'shared.confirm': {
    'en-US': 'Confirm',
    'zh-CN': '确认',
  },
  'shared.close': {
    'en-US': 'Close',
    'zh-CN': '关闭',
  },
  'shared.copy': {
    'en-US': 'Copy',
    'zh-CN': '复制',
  },
  'shared.copyCode': {
    'en-US': 'Copy code',
    'zh-CN': '复制代码',
  },
  'shared.copyTable': {
    'en-US': 'Copy table',
    'zh-CN': '复制表格',
  },
  'shared.copied': {
    'en-US': 'Copied',
    'zh-CN': '已复制',
  },
  'shared.copyFailed': {
    'en-US': 'Copy failed',
    'zh-CN': '复制失败',
  },
  'shared.completed': {
    'en-US': 'Completed',
    'zh-CN': '已完成',
  },
  'shared.dismissNotification': {
    'en-US': 'Dismiss notification',
    'zh-CN': '关闭通知',
  },
  'shared.vizFigure': {
    'en-US': 'Figure',
    'zh-CN': '图表',
  },
  'shared.vizNote': {
    'en-US': 'Note: {{note}}',
    'zh-CN': '注：{{note}}',
  },
  'shared.vizRenderFailed': {
    'en-US': "Can't render this figure.",
    'zh-CN': '无法渲染此图。',
  },
  'shared.vizRenderFailedAt': {
    'en-US': "Can't render this figure. Line {{line}}: {{detail}}",
    'zh-CN': '无法渲染此图。第 {{line}} 行：{{detail}}',
  },
  'shared.vizRenderFailedWith': {
    'en-US': "Can't render this figure. {{detail}}",
    'zh-CN': '无法渲染此图。{{detail}}',
  },
  'shared.vizSource': {
    'en-US': 'Source: {{source}}',
    'zh-CN': '来源：{{source}}',
  },
  'shared.requestFailed': {
    'en-US': 'Request failed',
    'zh-CN': '请求失败',
  },
  'shared.conflict.title': {
    'en-US': 'The data has changed',
    'zh-CN': '数据已发生变化',
  },
  'shared.conflict.reason': {
    'en-US': 'Reason: {{reason}}',
    'zh-CN': '原因：{{reason}}',
  },
  'shared.conflict.refresh': {
    'en-US': 'Refresh',
    'zh-CN': '刷新',
  },
  'shared.conflict.retry': {
    'en-US': 'Retry',
    'zh-CN': '重试',
  },
  'shared.retry': {
    'en-US': 'Retry',
    'zh-CN': '重试',
  },
  'ai.common.loadingResources': {
    'en-US': 'Loading resources',
    'zh-CN': '正在加载资源',
  },
  'ai.common.resourceLoadFailed': {
    'en-US': 'Failed to load resources',
    'zh-CN': '资源加载失败',
  },
  'ai.common.operationFailed': {
    'en-US': 'Operation failed. Please try again.',
    'zh-CN': '操作失败，请稍后重试',
  },
  'ai.common.loadingResourceEditor': {
    'en-US': 'Loading resource editor',
    'zh-CN': '正在加载资源编辑器',
  },
} satisfies LocaleCatalog
