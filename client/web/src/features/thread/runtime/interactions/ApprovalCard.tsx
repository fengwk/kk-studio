import { AlertCircle, Check, ShieldAlert, X } from 'lucide-react'
import { useMemo, useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { isRecord } from '@/shared/lib/value'
import type { InteractionLocalApproval } from '@/shared/api/generated/contracts'
import { Button } from '@/shared/ui/controls/Button'
import { extractApprovalEditReview } from '@/features/thread/runtime/state/mutation-review'
import { asRecord } from '@/features/thread/runtime/thread-timeline/payload-json'
import { parseToolArguments, previewForToolCall } from '@/features/thread/runtime/thread-panel/messages/tool-previews'
import { ToolCallPreview } from '@/features/thread/runtime/thread-panel/messages/ToolCallPreview'
import { approvalTarget, useApprovalDecision } from '@/features/thread/runtime/interactions/useApprovalDecision'
import { useRegisterApprovalReview } from '@/features/thread/runtime/interactions/approval-review-context'
import './interaction-cards.css'
import './interaction-card-content.css'

export interface ApprovalCardProps {
  threadId: string
  invocationId: string
  toolName: string
  approval?: unknown
  argumentsJson?: string
  queuedSameFileCount?: number
  /** 本机程序的权限请求：参数按原样展示，决定写回该次运行而不是 ToolInvocation。 */
  local?: InteractionLocalApproval
  onSuccess?: () => void
}

export function ApprovalCard(props: ApprovalCardProps) {
  const { threadId, invocationId, local } = props
  return <ApprovalCardForTarget key={approvalTarget(threadId, invocationId, local)} {...props} />
}

function ApprovalCardForTarget({
  threadId,
  invocationId,
  toolName,
  approval,
  argumentsJson,
  queuedSameFileCount = 0,
  local,
  onSuccess,
}: ApprovalCardProps) {
  const { t } = useI18n()
  useRegisterApprovalReview(invocationId)
  const [denyReason, setDenyReason] = useState('')
  const { busy, error, isNonRecoverable, decide } = useApprovalDecision({
    threadId,
    invocationId,
    local,
    onSuccess,
  })

  const approvalData = useMemo(() => asRecord(approval), [approval])

  const decided = approvalData.decision === 'ALLOWED' || approvalData.decision === 'DENIED'

  const normalizedTool = toolName.trim().toLowerCase()
  const isEdit = normalizedTool === 'edit'
  const isWrite = normalizedTool === 'write'
  // 本机程序没有冻结的修改审查，字段名也与内置工具不同。
  const isMutation = !local && (isWrite || isEdit)

  const editReview = useMemo(() => extractApprovalEditReview(approval), [approval])
  const isMutationMissingReview = isMutation && !editReview

  const mutationPreview = useMemo(() => {
    if (!isMutation) return null
    // 不把容错解析得到的流式前缀当作冻结的待写正文；有效 review 仍可独立展示。
    const frozenArguments = argumentsJson && parseToolArguments(argumentsJson).complete ? argumentsJson : ''
    return previewForToolCall(toolName, frozenArguments, {
      editReview,
      isWaitingReview: true,
    })
  }, [isMutation, toolName, argumentsJson, editReview])

  const handleDecision = (decision: 'ALLOW' | 'DENY') => {
    void decide({
      decision,
      denyReason,
      decided,
      mutationReviewMissing: isMutationMissingReview,
    })
  }

  if (decided) {
    const isAllowed = approvalData.decision === 'ALLOWED'
    return (
      <div className={`interaction-approval-card is-completed ${isAllowed ? 'is-allowed' : 'is-denied'}`}>
        <span className={`interaction-questionnaire-badge ${isAllowed ? 'completed' : 'declined'}`}>
          {isAllowed ? <Check size={14} /> : <X size={14} />}
          <span>{isAllowed ? t('ai.interaction.allow') : t('ai.interaction.deny')}</span>
        </span>
      </div>
    )
  }

  return (
    <div className="interaction-approval-card">
      <div className="interaction-approval-header">
        <div className="interaction-approval-title-row">
          <ShieldAlert size={16} className="interaction-approval-icon" />
          <span className="interaction-approval-tool-name">{toolName}</span>
          {local?.subagent ? <span>{t('ai.interaction.subagentSource')}</span> : null}
        </div>
      </div>

      {argumentsJson || editReview ? (
        <div className="interaction-approval-mutation-preview">
          <ToolCallPreview
            preview={mutationPreview}
            streaming={false}
            variant="approval"
            toolName={isRecord(local?.action) && local.action.kind === 'run_command' ? 'shell' : toolName}
            argumentsJson={argumentsJson}
          />
        </div>
      ) : null}

      {local?.truncated ? (
        <div className="interaction-approval-reason">{t('ai.interaction.argumentsTruncated')}</div>
      ) : null}
      {local?.reason ? <div className="interaction-approval-reason">{local.reason}</div> : null}

      {queuedSameFileCount > 0 ? (
        <div className="interaction-approval-reason">
          {queuedSameFileCount === 1
            ? t('ai.interaction.queuedSameFile.one')
            : t('ai.interaction.queuedSameFile.other', { count: queuedSameFileCount })}
        </div>
      ) : null}

      {isMutationMissingReview ? (
        <div className="interaction-error-banner">
          <AlertCircle size={16} aria-hidden="true" />
          <span>{t('ai.runtime.mutation.reviewMissing')}</span>
        </div>
      ) : null}

      {local?.errorCode && !error ? (
        <div className="interaction-error-banner">
          <AlertCircle size={16} aria-hidden="true" />
          <span>{t('ai.interaction.localDecisionRefused', { code: local.errorCode })}</span>
        </div>
      ) : null}

      {error ? (
        <div
          className={`interaction-error-banner ${isNonRecoverable ? 'is-non-recoverable' : ''}`}
        >
          <AlertCircle size={16} aria-hidden="true" />
          <span>{error}</span>
        </div>
      ) : null}

      <div className="interaction-approval-footer">
        <label className="interaction-approval-deny-reason">
          <input
            type="text"
            value={denyReason}
            aria-label={t('ai.interaction.denyReason')}
            placeholder={t('ai.interaction.denyReasonOptional')}
            disabled={busy || isNonRecoverable}
            onChange={(event) => setDenyReason(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                event.preventDefault()
                handleDecision('DENY')
              }
            }}
          />
        </label>

        <div className="interaction-actions-bar">
          <Button
            variant="secondary"
            danger
            size="compact"
            className="interaction-deny-btn"
            disabled={busy || isNonRecoverable}
            onClick={() => handleDecision('DENY')}
          >
            {t('ai.interaction.deny')}
          </Button>

          <Button
            variant="primary"
            size="compact"
            className="interaction-allow-btn"
            disabled={busy || isNonRecoverable || isMutationMissingReview}
            onClick={() => handleDecision('ALLOW')}
          >
            {t('ai.interaction.allow')}
          </Button>
        </div>
      </div>
    </div>
  )
}
