import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { ApplicationEventProvider } from '@/platform/app-events'
import { ApprovalCard } from '@/features/thread/runtime/interactions/ApprovalCard'
import { QuestionnaireCard } from '@/features/thread/runtime/interactions/QuestionnaireCard'
import { setLocale } from '@/shared/i18n'

setLocale('zh-CN')
const questions = JSON.stringify({ questions: [{ question: '选择环境', options: ['dev', 'test'] }] })
createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={new QueryClient()}>
    <ApplicationEventProvider>
      <div className="interaction-feed-item">
        <ApprovalCard threadId="11" invocationId="21" toolName="shell" argumentsJson='{"command":"pwd"}' />
        <QuestionnaireCard threadId="12" interactionId="22" argumentsJson={questions} />
        <QuestionnaireCard threadId="13" interactionId="23" argumentsJson="{}" />
      </div>
    </ApplicationEventProvider>
  </QueryClientProvider>,
)
