import type { LocaleCatalog } from '@/shared/i18n/types'

export const localHistoryCatalog = {
  'ai.runtime.localHistory.label': { 'en-US': 'Local activity summary', 'zh-CN': 'Local 活动摘要' },
  'ai.runtime.localHistory.injectedContext': { 'en-US': 'Injected context', 'zh-CN': '已注入上下文' },
  'ai.runtime.localHistory.tools': { 'en-US': 'Native tool activity', 'zh-CN': '原生工具活动' },
  'ai.runtime.localHistory.toolList': { 'en-US': 'Native tool calls', 'zh-CN': '原生工具调用' },
  'ai.runtime.localHistory.input': { 'en-US': 'Input', 'zh-CN': '输入' },
  'ai.runtime.localHistory.output': { 'en-US': 'Output', 'zh-CN': '输出' },
  'ai.runtime.localHistory.recorded': { 'en-US': 'Recorded', 'zh-CN': '已记录' },
  'ai.runtime.localHistory.empty': { 'en-US': 'Empty', 'zh-CN': '为空' },
  'ai.runtime.localHistory.notRecorded': { 'en-US': 'Not recorded', 'zh-CN': '未记录' },
  'ai.runtime.localHistory.exitCode': { 'en-US': 'Exit code', 'zh-CN': '退出码' },
  'ai.runtime.localHistory.fileChanges': { 'en-US': 'File changes', 'zh-CN': '文件变更' },
  'ai.runtime.localHistory.more': { 'en-US': 'And {{count}} more', 'zh-CN': '另有 {{count}} 次' },
  'ai.runtime.localHistory.status.running': { 'en-US': 'Running', 'zh-CN': '运行中' },
  'ai.runtime.localHistory.status.completed': { 'en-US': 'Completed', 'zh-CN': '已完成' },
  'ai.runtime.localHistory.status.failed': { 'en-US': 'Failed', 'zh-CN': '失败' },
  'ai.runtime.localHistory.status.cancelled': { 'en-US': 'Cancelled', 'zh-CN': '已取消' },
  'ai.runtime.localHistory.status.unknown': { 'en-US': 'Unknown', 'zh-CN': '未知' },
} satisfies LocaleCatalog
