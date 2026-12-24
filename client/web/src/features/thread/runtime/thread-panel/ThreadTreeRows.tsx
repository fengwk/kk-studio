import { formatAgentLabel } from '@/shared/lib/agent-label'
import { Clock3 } from 'lucide-react'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import '@/shared/ui/layout/list-row.css'
import { useI18n } from '@/shared/i18n'
import { formatBranchModelLabel } from '@/features/catalog'
import { useContext } from 'react'
import { ThreadInspectionButton } from '@/features/thread/runtime/panes/ThreadInspectionButton'
import { ThreadNavigationContext } from '@/features/thread/runtime/panes/thread-navigation-context'
import { formatThreadStatusLabel } from './thread-status-format'
import { threadTreeOutcome, type ActiveThreadTreeRow } from './active-thread-tree'
import './thread-tree.css'

/** 活跃树的只读行；所有身份、状态和计数均来自服务端执行树。 */
export function ThreadTreeRows({ rows, currentThreadId }: {
  rows: readonly ActiveThreadTreeRow[]
  currentThreadId?: string
}) {
  const { t } = useI18n()
  const canInspect = useContext(ThreadNavigationContext) != null
  return (
    <ol className="thread-tree-list">
      {rows.map((row) => {
        const { node } = row
        const outcome = threadTreeOutcome(node)
        const isStopped = node.executionControl === 'STOPPED'
        const statusClass = outcome
          ? `is-${outcome.toLowerCase()}`
          : `is-${node.status.toLowerCase()}`
        const content = (
            <>
              <span className="thread-tree-connectors" aria-hidden="true">
                {row.ancestorContinues.map((continues, index) => (
                  <span key={index} className={continues ? 'is-continuing' : ''} />
                ))}
                <span className={`is-branch${row.isLast ? ' is-last' : ''}`} />
              </span>
              <span className="thread-tree-content ui-list-row">
                <strong className="thread-tree-identity ui-list-row-label">{formatAgentLabel(node.agentName, node.agentEnvironmentName)}</strong>
                {node.name !== 'main'
                  ? <span className="thread-tree-detail">{node.name}</span> : null}
                {node.status === 'RUNNING' ? (
                  <span className={`thread-tree-status ${statusClass}`} title={formatThreadStatusLabel(node.status, t)} aria-label={formatThreadStatusLabel(node.status, t)}>
                    <LoadingSpinner size={12} decorative className="ui-list-row-running" />
                  </span>
                ) : node.status === 'WAITING' || node.status === 'EXIT_PENDING' ? (
                  <span className={`thread-tree-status ${statusClass}`} title={formatThreadStatusLabel(node.status, t)} aria-label={formatThreadStatusLabel(node.status, t)}>
                    <Clock3 aria-hidden="true" />
                  </span>
                ) : (
                  <span className={`thread-tree-status ${statusClass}`}>
                    {outcome ? t(`ai.runtime.agentTree.outcome.${outcome}`) : formatThreadStatusLabel(node.status, t)}
                  </span>
                )}
                {isStopped && outcome !== 'STOPPED' ? (
                  <span className="thread-tree-control is-stopped">
                    {t('ai.runtime.thread.executionControl.STOPPED')}
                  </span>
                ) : null}
                <span className="thread-tree-counts">
                  {t('ai.runtime.agentTree.counts', { turns: node.turnCount, tools: node.toolCallCount })}
                </span>
                {formatBranchModelLabel(node, t('ai.runtime.composer.agentDefault')) != null ? (
                  <span className="thread-tree-detail">
                    {formatBranchModelLabel(node, t('ai.runtime.composer.agentDefault'))}
                  </span>
                ) : null}
              </span>
            </>
        )
        return (
          <li key={node.threadId} className="thread-tree-row"
            data-depth={row.depth} data-thread-id={node.threadId}
            data-status={node.status}
            data-execution-control={node.executionControl}
            aria-current={node.threadId === currentThreadId ? 'true' : undefined}>
            {canInspect ? (
              <ThreadInspectionButton threadId={node.threadId} className="thread-tree-link" title={node.threadId}>
                {content}
              </ThreadInspectionButton>
            ) : <div className="thread-tree-link">{content}</div>}
          </li>
        )
      })}
    </ol>
  )
}
