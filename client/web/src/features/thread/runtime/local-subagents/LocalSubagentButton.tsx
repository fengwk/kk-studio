import { ArrowUpRight } from 'lucide-react'
import { useContext } from 'react'
import { useI18n } from '@/shared/i18n'
import { LocalSubagentContext, matchLocalSubagent } from './local-subagent-context'
import '../panes/thread-inspection-button.css'

/** 启动了原生子 Agent 的工具卡片或任务卡片上的查看入口；没有过程内容时不显示。 */
export function LocalSubagentButton({ toolCallId, jobId }: { toolCallId?: string | null; jobId?: string | null }) {
  const { t } = useI18n()
  const subagents = useContext(LocalSubagentContext)
  const subagent = subagents && matchLocalSubagent(subagents.items, { toolCallId, jobId })
  if (!subagent) return null
  return <button type="button" className="thread-inspection-button thread-tool-thread-link"
    title={t('ai.runtime.disclosure.viewSubagentExecution')} aria-label={t('ai.runtime.disclosure.viewSubagentExecution')}
    onClick={() => subagents.open(subagent)}>
    <ArrowUpRight aria-hidden="true" />
    <span>{t('ai.runtime.notification.entry.viewSubagentExecution')}</span>
  </button>
}
