import { JobCard } from './JobCard'
import { JobViewsContext } from './JobViewsContext'
import { jobCallKey } from '../../thread-timeline/job-views'
import { ToolWorkdirContext } from './ToolWorkdirContext'
import { ArrowUpRight, CircleX } from 'lucide-react'
import type { ComponentType, ReactNode } from 'react'
import { useContext, useId, useState } from 'react'
import { AskUserRecord } from '@/features/thread/runtime/thread-panel/messages/AskUserRecord'
import { ThreadDisclosure } from '@/features/thread/runtime/thread-panel/messages/ThreadDisclosure'
import { ToolCallPreview } from '@/features/thread/runtime/thread-panel/messages/ToolCallPreview'
import { ToolContentView } from '@/features/thread/runtime/thread-panel/messages/ToolContentView'
import { ToolOutputViewport } from '@/features/thread/runtime/thread-panel/messages/ToolOutputViewport'
import {
  discloseText,
  COLLAPSED_MAX_CHARS,
  ERROR_COLLAPSED_LINES,
  disclosureHint,
  toolPreviewLines,
} from '@/features/thread/runtime/thread-panel/messages/disclosure-policy'
import { formatToolCallSummary } from '@/features/thread/runtime/thread-panel/messages/tool-display'
import {
  shellOutput,
  joinTextContents,
  splitContents,
  toolBodyContents,
  windowMutationPreview,
  withoutExactError,
} from '@/features/thread/runtime/thread-panel/messages/tool-message-content'
import { buildToolMessageView } from '@/features/thread/runtime/thread-panel/messages/tool-message-view'
import { useApprovalReviewVisibleElsewhere } from '@/features/thread/runtime/interactions/approval-review-context'
import { parseJobStarted } from '../../thread-timeline/job-facts'
import { jobIdentityKey } from '@/shared/api/job-identity'
import { LocalSubagentButton } from '@/features/thread/runtime/local-subagents/LocalSubagentButton'
import { ThreadInspectionButton } from '@/features/thread/runtime/panes/ThreadInspectionButton'
import { ToolCapabilityUpgradeContext } from '@/features/thread/runtime/thread-panel/messages/ToolCapabilityUpgradeContext'
import type { ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type { ToolRendererProps } from '@/platform/extensions/types'
import { useI18n } from '@/shared/i18n'
import { formatBackendDateSeconds } from '@/shared/lib/date-format'
import { ResourceUriText } from '@/shared/ui/markdown/ResourceUriText'
import './tool-card.css'

function resolveAuthoritativeToolTimestamp(message: ToolDialogueMessage): number | null {
  // transient:tool-result:* 的 createdAt 映射自 invocation.updatedAt，不作为工具发生时间。
  if (message.id.startsWith('transient:tool-result:')) {
    return null
  }
  const value = message.createdAt
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) {
    return null
  }
  return Number.isFinite(new Date(value).getTime()) ? value : null
}

/**
 * 统一工具卡片适配器：把工具调用的状态、配额和内容投影到 ThreadDisclosure。
 *
 * shell/write/edit 的短窗口不随详情展开或执行阶段改变；完整记录单独展示。
 * shell 的错误只与最终可见的尾部窗口去重。
 */
export function ToolMessageBlock(props: { message: ToolDialogueMessage; result?: ToolDialogueMessage; renderer?: ComponentType<ToolRendererProps> }) {
  const views = useContext(JobViewsContext)
  const identity = jobCallKey(props.message)
  const job = views.byToolCall.get(identity)
  return job ? <JobCard key={jobIdentityKey(job)} job={job} call={props.message} identity={identity} /> : <ToolMessageBlockBody {...props} />
}

function ToolMessageBlockBody({
  message,
  result,
  renderer: Renderer,
}: {
  message: ToolDialogueMessage
  result?: ToolDialogueMessage
  renderer?: ComponentType<ToolRendererProps>
}) {
  const { t, locale } = useI18n()
  const view = buildToolMessageView({
    message,
    result,
    hasCallRecordRenderer: message.toolName === 'ask_user' || Renderer != null,
  })
  const previewLines = toolPreviewLines(view.toolName)
  const [expanded, setExpanded] = useState(false)
  // 同一调用是否已有一张可见审批卡；只有该调用自己的卡片影响去重。
  const approvalCardVisible = useApprovalReviewVisibleElsewhere(message.invocationId)
  const cwd = useContext(ToolWorkdirContext)
  const summary = formatToolCallSummary(view.toolName, view.arguments, { expanded, locale, cwd })
  const native = result?.native ?? message.native
  const capabilityEnvironments = useContext(ToolCapabilityUpgradeContext)
  const capabilityEnvironment = message.environmentId == null
    ? undefined
    : capabilityEnvironments.find(environment => environment.environmentId === message.environmentId)
  const isCapabilityUnavailable = message.errorKind === 'CAPABILITY_UNAVAILABLE'
    || result?.errorKind === 'CAPABILITY_UNAVAILABLE'
  const canUpgradeDaemon = isCapabilityUnavailable && capabilityEnvironment?.isOwner === true && capabilityEnvironment.action != null

  const normalizedName = view.toolName.trim().toLowerCase()
  const isShell = normalizedName === 'shell'
  const isTask = normalizedName === 'task'
  const isAskUser = normalizedName === 'ask_user'
  const isMutation = normalizedName === 'write' || normalizedName === 'edit'
  const showTextPreview = isShell
  const taskReceipt = isTask && !view.hasError ? parseJobStarted(view.resultMessage?.details) : null
  const shell = isShell
    ? shellOutput(joinTextContents(splitContents(view.contents).text), view.resultMessage?.details, view.hasError)
    : null
  const stateLabel = shell?.timedOut
    ? t('ai.runtime.tool.timedOut')
    : view.executionState === 'environment'
    ? t('ai.runtime.tool.environment', { environment: message.requiredEnvironmentName ?? '' })
      : t(`ai.runtime.tool.${view.executionState}`)

  const errorText = shell?.note ?? (native?.exitCode != null && native.exitCode !== 0
    ? t('ai.runtime.tool.nativeExit', { code: native.exitCode })
    : view.errorText?.trim() ? view.errorText : undefined)
  const errorTrimmed = errorText?.trim() ?? ''
  const errorIsOutput = errorTrimmed !== ''
    && joinTextContents(view.contents.filter((content) => content.type === 'text')).trim() === errorTrimmed
  // 失败原文被错误块完整承载时，不在正文中重复同一段文本；shell 的失败说明
  // 通常在输出末尾，由尾部窗口直接显示，因此只在可见输出不含错误时补错误块。
  const contents = (errorTrimmed !== '' && !isShell
    ? view.contents.filter((content) =>
      !(content.type === 'text' && (errorIsOutput || content.text.trim() === errorTrimmed)))
    : view.contents)
    .filter((content) => content.type !== 'text' || content.text !== '')
  const split = splitContents(contents)
  const text = shell?.text ?? ''
  const shellWindow = isShell ? discloseText(text, previewLines, 'end') : null
  const showErrorBlock = errorText != null && !shellWindow?.text.includes(errorTrimmed)
  const errorWindow = showErrorBlock && errorText != null
    ? discloseText(errorText, ERROR_COLLAPSED_LINES)
    : null
  // 先用完整预算判断 shell 错误是否可见，只有独立错误槽位占用预算时才重算窗口。
  const previewMaxChars = COLLAPSED_MAX_CHARS - Array.from(errorWindow?.text ?? '').length
  const textWindow = isShell
    ? (showErrorBlock ? discloseText(text, previewLines, 'end', previewMaxChars) : shellWindow)
    : null
  // 同一调用已有可见审批卡时，冻结审查材料只在审批卡里出现一次：工具卡退化为
  // 名称 + 目标 + 等待审批。未加载的审批卡和只读视图不会让工具卡丢失 diff。
  const reviewShownInApprovalCard = isMutation
    && view.executionState === 'approval'
    && approvalCardVisible
  const summaryDetail = reviewShownInApprovalCard ? view.preview?.path : summary.detail
  const mutation = isMutation && !reviewShownInApprovalCard
    ? windowMutationPreview(view.preview, previewLines, previewMaxChars)
    : null
  const mutationHint = mutation?.window ? disclosureHint(mutation.window, 'end') : null
  const mutationDetails = mutationHint != null || mutation?.hasFullDetails === true
  const shellVisible = isShell && Boolean(textWindow?.text.trim())
  const shellDetails = shell != null && !shell.incomplete && text !== ''
    && (!shellVisible || textWindow?.hiddenLines !== 0 || textWindow.truncated)
  const taskPromptAvailable = isTask && Renderer != null && view.hasCallRecordBody
  const askRecordAvailable = isAskUser && view.hasCallRecordBody
  const bodyContents = toolBodyContents(contents, {
    isTask,
    taskReceipt,
    isAskUser,
    isMutation,
    isMutationSuccess: view.isMutationSuccess,
    showTextPreview,
  })
  const rendererResult =
    Renderer != null
    && view.resultMessage != null
    && taskReceipt == null
  const rendererResultMessage = rendererResult
    ? withoutExactError(view.resultMessage!, errorTrimmed, isShell)
    : undefined
  const hasRendererBody = !isAskUser && (rendererResultMessage?.contents.some((content) =>
    content.type !== 'text' || content.text !== '') ?? false)

  const mainPreview: ReactNode[] = []
  if (shellVisible && textWindow != null) {
    // 对仅有摘录的流不能把可计算的已接收行数说成总省略行数。
    const hint = disclosureHint(shell?.incomplete ? { ...textWindow, hiddenLines: 0 } : textWindow, 'end')
    mainPreview.push(
      <div key="shell-preview" className="thread-tool-text-preview thread-tool-short-preview">
        {shell?.incomplete ? <span className="thread-disclosure-hint">{t('ai.runtime.disclosure.outputOmitted')}</span> : null}
        {hint ? <span className="thread-disclosure-hint">{hint}</span> : null}
        <ToolOutputViewport bounded={false}><ResourceUriText text={textWindow.text} /></ToolOutputViewport>
      </div>,
    )
  }
  if (mutation != null && (mutation.preview != null || mutationHint != null)) {
    mainPreview.push(
      <div key="mutation-preview" className="thread-tool-short-preview">
        {mutationHint ? <span className="thread-disclosure-hint">{mutationHint}</span> : null}
        {mutation.preview != null ? (
          <ToolCallPreview
            preview={mutation.preview}
            streaming={view.argumentsStreaming}
            variant="transcript"
          />
        ) : null}
      </div>,
    )
  }
  const errorHidden = errorWindow != null && (errorWindow.hiddenLines > 0 || errorWindow.truncated)
  const error = errorWindow != null || isCapabilityUnavailable ? (
    <div className="thread-tool-error-stack">
      {errorWindow != null ? (
        <div className="thread-disclosure-error thread-tool-error">
          <CircleX className="thread-disclosure-error-icon" size={12} aria-hidden="true" />
          <p className="thread-disclosure-error-text">
            {errorWindow.text}{errorHidden ? '…' : null}
          </p>
        </div>
      ) : null}
      {isCapabilityUnavailable ? (
        <div className="thread-tool-capability-unavailable" role="note">
          <p>{t(capabilityEnvironment?.isOwner === false
            ? 'ai.runtime.tool.capabilityUnavailable.shared'
            : 'ai.runtime.tool.capabilityUnavailable')}</p>
          {canUpgradeDaemon ? capabilityEnvironment.action : null}
        </div>
      ) : null}
    </div>
  ) : undefined

  const shellBody = isShell ? (shellDetails
    ? shell?.note ? [{ type: 'text' as const, text }, ...split.resources] : contents
    : split.resources) : []
  const hasBody = (native?.fileChanges?.length ?? 0) > 0 || shellBody.length > 0 || shell?.storedPath != null || mutationDetails || errorHidden
    || bodyContents.length > 0 || hasRendererBody || taskPromptAvailable || askRecordAvailable
  const body = expanded && hasBody ? (
    <div
      className="thread-tool-details"
      role="region"
      tabIndex={0}
      aria-label={t('ai.runtime.disclosure.fullDetails')}
    >
      {errorHidden && !(shellDetails && errorIsOutput)
        ? <ToolOutputViewport bounded={false}>{errorText}</ToolOutputViewport> : null}
      {native?.fileChanges?.map((file, index) => <div key={index}>{file.status} {file.path}</div>)}
      {shellBody.length > 0 ? <ToolContentView contents={shellBody} /> : null}
      {shell?.storedPath ? (
        <ToolOutputViewport bounded={false}>
          {t('ai.runtime.disclosure.storedLogPath', { path: shell.storedPath })}
        </ToolOutputViewport>
      ) : null}
      {mutationDetails ? <ToolCallPreview preview={view.preview} streaming={false} variant="transcript" /> : null}
      {taskPromptAvailable && view.callMessage != null ? <Renderer message={view.callMessage} expanded /> : null}
      {askRecordAvailable ? <AskUserRecord arguments={view.arguments} contents={contents} /> : null}
      {Renderer != null && hasRendererBody && rendererResultMessage != null
        ? <Renderer message={rendererResultMessage} expanded />
        : bodyContents.length > 0 ? <ToolContentView contents={bodyContents} /> : null}
    </div>
  ) : undefined

  const taskThreadId = taskReceipt?.threadId
  const actions = taskThreadId != null
    ? (
      <ThreadInspectionButton
        className="thread-tool-thread-link"
        threadId={taskThreadId}
        title={t('ai.runtime.disclosure.viewSubagentExecution')}
        aria-label={t('ai.runtime.disclosure.viewSubagentExecution')}
      >
        <ArrowUpRight aria-hidden="true" />
        <span>{t('ai.runtime.notification.entry.viewSubagentExecution')}</span>
      </ThreadInspectionButton>
    )
    : message.rendererKey === 'native' ? <LocalSubagentButton toolCallId={message.toolCallId} /> : undefined

  const showState = shell?.timedOut || ['environment', 'approval', 'input', 'failed', 'cancelled', 'unknown']
    .includes(view.executionState)
  const timestampTooltipId = useId()
  const authoritativeTimestamp = resolveAuthoritativeToolTimestamp(message)
  const formattedTimestamp = authoritativeTimestamp != null ? formatBackendDateSeconds(authoritativeTimestamp) : null
  const visibleTimestamp = formattedTimestamp != null && formattedTimestamp !== '-' ? formattedTimestamp : null
  const isoTimestamp = visibleTimestamp != null && authoritativeTimestamp != null
    ? new Date(authoritativeTimestamp).toISOString()
    : null

  return (
    <div className="thread-turn thread-turn-tool">
      <ThreadDisclosure
        className="thread-block-tool"
        tabIndex={visibleTimestamp != null ? 0 : undefined}
        aria-describedby={visibleTimestamp != null ? timestampTooltipId : undefined}
        data-invocation-state={view.executionState}
        aria-busy={view.executionState === 'running'}
        tone="neutral"
        expanded={expanded}
        onExpandedChange={setExpanded}
        hasDetails={!reviewShownInApprovalCard && hasBody}
        error={reviewShownInApprovalCard ? undefined : error}
        preview={!reviewShownInApprovalCard && mainPreview.length > 0 ? <>{mainPreview}</> : undefined}
        body={reviewShownInApprovalCard ? undefined : body}
        label={`${summary.name === '$' ? t('ai.runtime.job.command') : summary.name}: ${stateLabel}`}
        header={(
          <span className="thread-tool-summary" title={summary.title ?? summary.text}>
            <span className="thread-tool-name">{summary.name}</span>
            {showState ? <span className="thread-tool-state-label"> · {stateLabel}</span> : null}
            {message.invocationStatus === 'READY' && message.queuedBehindToolCallUnfinished
              ? (
                <span className="thread-tool-state-label">
                  {' · '}{t('ai.runtime.tool.waitingForPreviousFileChange')}
                </span>
              ) : null}
            {summaryDetail ? (
              <>
                {' '}
                <span className="thread-tool-summary-detail" tabIndex={0}>
                  {summaryDetail}
                </span>
              </>
            ) : null}
          </span>
        )}
        actions={actions}
      />
      {visibleTimestamp != null && isoTimestamp != null ? (
        <div id={timestampTooltipId} role="tooltip" className="thread-tool-timestamp">
          <time dateTime={isoTimestamp}>{visibleTimestamp}</time>
        </div>
      ) : null}
    </div>
  )
}
