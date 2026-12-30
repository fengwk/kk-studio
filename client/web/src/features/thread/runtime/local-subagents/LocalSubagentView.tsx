import { useContext, useMemo, useRef, type ReactNode } from 'react'
import { Button } from '@/shared/ui/controls/Button'
import { useI18n } from '@/shared/i18n'
import type { LocalSubagentDTO } from '@/shared/api/generated/contracts'
import { ThreadPanel } from '../thread-panel'
import { LocalSubagentContext } from './local-subagent-context'
import { localSubagentMessages } from './local-subagent-messages'
import { useLocalSubagentContent } from './local-subagent-queries'
import '../panes/child-thread-view.css'
import './local-subagent-view.css'

/** 原生子 Agent 的只读过程：它不是 Thread，因此没有输入、停止或历史操作；controls 只处理待审批的请求。 */
export function LocalSubagentView({ threadId, subagent: opened, controls, onBack }: {
  threadId: string
  subagent: LocalSubagentDTO
  controls?: ReactNode
  onBack: () => void
}) {
  const { t } = useI18n()
  const bodyRef = useRef<HTMLDivElement>(null)
  const content = useLocalSubagentContent(threadId, opened)
  const parent = useContext(LocalSubagentContext)
  // 原生标识只在同一次执行内可靠，嵌套入口不匹配其他执行。
  const nested = useMemo(() => parent && { ...parent, items: parent.items.filter(item => item.runId === opened.runId) },
    [opened.runId, parent])
  const subagent = content.data?.subagent ?? opened
  const items = content.data?.items
  const messages = useMemo(() => localSubagentMessages(items ?? [], subagent.status === 'RUNNING'), [items, subagent.status])
  const notes = [
    subagent.incomplete ? t('ai.runtime.localSubagent.incomplete') : null,
    items != null && subagent.status !== 'RUNNING' && !items.some(item => item.kind === 'TEXT') ? t('ai.runtime.localSubagent.noText') : null,
  ].filter(Boolean)
  return <LocalSubagentContext.Provider value={nested}>
    <div className="bound-thread-view">
      <ThreadPanel
        heading={<>
          <header className="agent-pane-thread-heading">
            <Button variant="secondary" size="compact" onClick={onBack}>{t('ai.runtime.childThread.back')}</Button>
            <div className="agent-pane-thread-caption">
              {subagent.title ? <h2 className="agent-pane-thread-title" title={subagent.title}>{subagent.title}</h2> : null}
              <span className="local-subagent-status" role="status">{t(`ai.runtime.job.status.${subagent.status}`)}</span>
              <span className="thread-readonly-badge">{t('ai.runtime.childThread.readOnly')}</span>
            </div>
          </header>
          {notes.length > 0 ? <p className="local-subagent-notes" role="note">{notes.join(' ')}</p> : null}
        </>}
        transcript={{
          messages,
          queuedMessages: [],
          emptyText: t('ai.runtime.localSubagent.empty'),
          loading: content.isPending,
          error: content.isError && !content.data,
          errorText: t('ai.runtime.localSubagent.loadFailed'),
          onRetry: () => void content.refetch(),
          bodyRef,
          resetKey: `${opened.runId}:${opened.subagentId}`,
        }}
        activity={{ working: false }}
        controls={controls}
      />
    </div>
  </LocalSubagentContext.Provider>
}
