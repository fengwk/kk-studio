import { useEffect, useState } from 'react'
import { ThinkingBlock } from '@/features/thread/runtime/thread-panel/messages/ThinkingBlock'
import { retryCountdownSeconds } from '@/features/thread/runtime/thread-panel/messages/retry-countdown'
import { LOCAL_STEP_ERROR_CODES, modelFailureKindKeys } from '@/features/thread/runtime/thread-timeline/model-failure-summary'
import type {
  ModelAttemptFailureDialogueMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { CopyButton } from '@/shared/ui/markdown/CodeBlock'
import { MarkdownRenderer } from '@/shared/ui/markdown/MarkdownRenderer'
import { useI18n } from '@/shared/i18n'
import './message-blocks.css'

/**
 * 模型请求失败卡以本地化失败类别为标题，未知类别显示通用标题和错误码。
 * 公开接口的 errorMessage 只有后端预设文案，不重复展示；已有正文与思考照常显示。
 */
export function ModelAttemptFailureMessageBlock({
  message,
}: {
  message: ModelAttemptFailureDialogueMessage
}) {
  const { t } = useI18n()
  const text = message.text
  const hasText = text.length > 0
  const terminal = message.nextAttempt == null
  const liveRetry = message.generationId != null
  const retry = useRetryCountdown(liveRetry ? message.retryAt : null)
  const errorCode = message.errorCode.trim()
  const kindKey = modelFailureKindKeys.get(errorCode)

  return (
    <div className="thread-turn thread-turn-model-attempt-failure">
      <section className="thread-block thread-block-model-attempt-failure-status">
        <div className="thread-block-body">
          <strong className="thread-attempt-failure-title">
            {t(kindKey ?? 'ai.runtime.message.modelRequestFailed')}
          </strong>
          <span className="thread-attempt-failure-number">
            {t('ai.runtime.message.attemptNumber', {
              attempt: message.attempt,
            })}
          </span>
          {!terminal ? (
            <span className="thread-attempt-failure-retry">
              {!liveRetry
                ? t('ai.runtime.message.retryScheduledHistory', {
                    nextAttempt: message.nextAttempt ?? message.attempt + 1,
                  })
                : retry.remainingSeconds > 0
                ? t('ai.runtime.message.retryScheduled', {
                    nextAttempt: message.nextAttempt ?? message.attempt + 1,
                    seconds: retry.remainingSeconds,
                  })
                : t('ai.runtime.message.retryingNow', {
                    nextAttempt: message.nextAttempt ?? message.attempt + 1,
                  })}
            </span>
          ) : null}
          {kindKey == null && errorCode ? <code>{errorCode}</code> : null}
        </div>
      </section>
      {LOCAL_STEP_ERROR_CODES.some(code => code === errorCode) ? <details className="thread-attempt-error-details"><summary>{t('ai.runtime.event.detail.errorCode')}</summary><pre>{errorCode}{'\n'}{message.errorMessage}</pre></details> : null}
      <ThinkingBlock thinking={message.thinking} />
      {hasText ? (
        <section className="thread-block thread-block-assistant thread-assistant-shell">
          <CopyButton
            source={text}
            className="thread-assistant-copy"
            label={t('ai.runtime.message.copyAll')}
          />
          <div className="thread-block-body thread-assistant-text">
            <MarkdownRenderer content={text} />
          </div>
        </section>
      ) : null}
    </div>
  )
}

function useRetryCountdown(retryAt: number | null): { remainingSeconds: number } {
  const [now, setNow] = useState(() => Date.now())
  const remainingSeconds = retryCountdownSeconds(retryAt, now)

  useEffect(() => {
    if (remainingSeconds === 0) {
      return undefined
    }
    const current = Date.now()
    setNow(current)
    const timer = window.setTimeout(() => {
      setNow(Date.now())
    }, Math.max(1, Math.min(1000, 1000 - (current % 1000))))
    return () => {
      window.clearTimeout(timer)
    }
  }, [remainingSeconds, retryAt])

  return { remainingSeconds }
}
