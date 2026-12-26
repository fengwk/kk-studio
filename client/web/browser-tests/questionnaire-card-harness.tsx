import { QueryClient, QueryClientProvider, useQuery } from '@tanstack/react-query'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { ApplicationEventProvider } from '@/platform/app-events'
import { QuestionnaireCard } from '@/features/thread/runtime/interactions/QuestionnaireCard'
import { AskUserRecord } from '@/features/thread/runtime/thread-panel/messages/AskUserRecord'
import '@/features/thread/runtime/thread-panel/messages/tool-card.css'
import { setLocale, translate, type AppLocale } from '@/shared/i18n'
import type { InteractionDTO, InteractionPageDTO } from '@/shared/api/generated/contracts'
import { queryKeys } from '@/shared/lib/query-keys'
import { interactionDraftStore } from '@/features/thread/runtime/interactions/interaction-draft-store'

/**
 * 问卷卡真实浏览器基座：`?locale=zh-CN|en-US&state=single|multi|brief|answered|invalid` 直接渲染各状态。
 *
 * `brief` 复现窄屏审查证据里的短题干（`Which checks should run before release?`），
 * 用于锁定「题干占满整行」而不只是长题干换行；`&fenced=true` 提供 Reload 失败后恢复的围栏夹具。
 */
type QuestionnaireState = 'single' | 'multi' | 'brief' | 'answered' | 'invalid'

interface QuestionnaireFixture {
  argumentsJson: string
  result?: unknown
}

const params = new URLSearchParams(window.location.search)
const locale: AppLocale = params.get('locale') === 'en-US' ? 'en-US' : 'zh-CN'
const stateParam = params.get('state')
const state: QuestionnaireState =
  stateParam === 'multi' || stateParam === 'brief' || stateParam === 'answered' || stateParam === 'invalid'
    ? stateParam
    : 'single'
setLocale(locale)

const SINGLE_ZH = JSON.stringify({
  questions: [
    {
      question: '请选择本次发布窗口',
      options: [
        { label: '本周六 01:00', description: '保留两小时回滚窗口', recommended: true },
        { label: '本周日 01:00' },
        { label: '下个版本发布后' },
      ],
    },
  ],
})

const SINGLE_EN = JSON.stringify({
  questions: [
    {
      question: 'Choose the release window',
      options: [
        { label: 'Saturday 01:00', description: 'Keeps a two-hour rollback window', recommended: true },
        { label: 'Sunday 01:00' },
        { label: 'After the next release' },
      ],
    },
  ],
})

/** 无法解析的问卷参数：单行截断的 JSON，展开诊断时必须以换行完整呈现。 */
const INVALID_ZH =
  '{"questions":[{"question":"请选择本次发布窗口","options":[{"label":"本周六 01:00","description":"保留两小时回滚窗口","recommended":true},{"label":"本周日 01:00"}'
const INVALID_EN =
  '{"questions":[{"question":"Choose the release window","options":[{"label":"Saturday 01:00","description":"Keeps a two-hour rollback window","recommended":true},{"label":"Sunday 01:00"}'

const fixtures: Record<AppLocale, Record<QuestionnaireState, QuestionnaireFixture>> = {
  'zh-CN': {
    single: { argumentsJson: SINGLE_ZH },
    multi: {
      argumentsJson: JSON.stringify({
        questions: [
          {
            question: '请选择本次发布需要归档到长期存储并同步给值班同学的产物',
            multiple: true,
            options: [{ label: '构建日志' }, { label: '测试报告' }, { label: '界面截图' }],
          },
        ],
      }),
    },
    brief: {
      argumentsJson: JSON.stringify({
        questions: [
          {
            question: '发布前应运行哪些检查？',
            multiple: true,
            options: [{ label: '单元测试' }, { label: '浏览器测试' }, { label: '打包检查' }],
          },
        ],
      }),
    },
    answered: {
      argumentsJson: SINGLE_ZH,
      result: { declined: false, answers: [['本周日 01:00']] },
    },
    invalid: { argumentsJson: INVALID_ZH },
  },
  'en-US': {
    single: { argumentsJson: SINGLE_EN },
    multi: {
      argumentsJson: JSON.stringify({
        questions: [
          {
            question: 'Choose the build artifacts to archive in long-term storage and share with on-call',
            multiple: true,
            options: [{ label: 'Build log' }, { label: 'Test report' }, { label: 'UI screenshots' }],
          },
        ],
      }),
    },
    brief: {
      argumentsJson: JSON.stringify({
        questions: [
          {
            question: 'Which checks should run before release?',
            multiple: true,
            options: [{ label: 'Unit tests' }, { label: 'Browser tests' }, { label: 'Package checks' }],
          },
        ],
      }),
    },
    answered: {
      argumentsJson: SINGLE_EN,
      result: { declined: false, answers: [['Sunday 01:00']] },
    },
    invalid: { argumentsJson: INVALID_EN },
  },
}

const fenced = params.get('fenced') === 'true'
const fencedInteractionId = 'int-questionnaire-fenced'
const fencedInput: InteractionDTO = {
  type: 'INPUT',
  toolInvocationId: fencedInteractionId,
  threadId: 'thread-questionnaire-harness',
  sessionId: 'session-questionnaire-harness',
  rootThreadId: 'thread-questionnaire-harness',
  spaceId: 'thread-questionnaire-harness',
  toolCallId: 'call-questionnaire-fenced',
  toolName: 'ask',
  argumentsJson: SINGLE_ZH,
  createdAt: 1,
}

let reconciliationReadCount = 0
export function FencedInteractionList() {
  const { isSuccess } = useQuery<InteractionPageDTO>({
    queryKey: queryKeys.interactions.list('thread-questionnaire-harness', null, 50),
    queryFn: async () => {
      reconciliationReadCount += 1
      // Initial list read succeeds; the first reconciliation is unavailable; the retry confirms pending.
      if (reconciliationReadCount === 2) {
        throw new Error('Interaction service unavailable')
      }
      return { items: [fencedInput], nextCursor: null, total: 1 }
    },
  })
  return (
    <span
      data-fenced-list-ready={isSuccess ? 'true' : 'false'}
      data-fenced-list-reads={reconciliationReadCount}
      hidden
    />
  )
}

if (fenced) {
  interactionDraftStore.updateQuestionDraft(fencedInteractionId, 0, () => ({
    selectedLabels: [locale === 'zh-CN' ? '本周日 01:00' : 'Sunday 01:00'],
    customText: '',
  }))
  const submission = interactionDraftStore.startSubmission(fencedInteractionId, {
    id: 'rejected-questionnaire-submission',
    answers: [[locale === 'zh-CN' ? '本周日 01:00' : 'Sunday 01:00']],
  })
  interactionDraftStore.finishSubmission(
    fencedInteractionId,
    submission,
    'readonly',
    translate('ai.interaction.questionnaireReloadRequired'),
  )
}

const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false } },
})

const fixture = fixtures[locale][state]
const longResult = { declined: false, answers: [[locale === 'zh-CN' ? '测试报告' : 'Test report']] }
const titleView = params.get('titleView')
const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(
    <QueryClientProvider client={queryClient}>
      <ApplicationEventProvider>
        {fenced ? <FencedInteractionList /> : null}
        <div className="questionnaire-harness" data-invalid-arguments={fixture.argumentsJson}>
          <div className="interaction-feed-item">
            {titleView === 'submitted' ? (
              <AskUserRecord arguments={fixture.argumentsJson} contents={[{ type: 'json', value: longResult }]} />
            ) : (
              <QuestionnaireCard
                interactionId={fenced ? fencedInteractionId : `int-questionnaire-${state}`}
                threadId="thread-questionnaire-harness"
                argumentsJson={fixture.argumentsJson}
                result={titleView === 'completed' ? longResult : fixture.result}
              />
            )}
          </div>
        </div>
      </ApplicationEventProvider>
    </QueryClientProvider>,
  )
}
