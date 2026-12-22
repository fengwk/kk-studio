import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { SystemContextProvider } from '@/features/thread/runtime/system-context-provider'
import { SystemContextBlock } from '@/features/thread/runtime/thread-panel/messages/SystemContextBlock'
import { MetaMessageBlock } from '@/features/thread/runtime/thread-panel/messages/MetaMessageBlock'
import { EntryCutContext } from '@/features/thread/runtime/thread-panel/entry-branch-context'
import { ThreadStatusFooter } from '@/features/thread/runtime/thread-panel/ThreadStatusFooter'
import { formatTurnUsageText } from '@/features/thread/runtime/thread-timeline/turn-usage-format'
import { setLocale } from '@/shared/i18n'
import type { TurnUsage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import '@/styles.css'
import '@/features/thread/runtime/thread-panel/thread-conversation.css'
import '@/features/thread/runtime/thread-panel/messages/message-blocks.css'
const params = new URLSearchParams(location.search)
setLocale(params.get('lang') === 'en' ? 'en-US' : 'zh-CN')
const usage: TurnUsage = { input: 1523, output: 350, cacheRead: 4000, cacheWrite: 0, reasoning: null, providerTotal: null, cost: { currency: 'USD', amount: '0.003', estimated: true }, contextInputTokens: 5523, contextWindow: 128000, decodeTokens: 350, decodeDurationMillis: 5000 }
createRoot(document.getElementById('root')!).render(<QueryClientProvider client={new QueryClient()}><SystemContextProvider><main style={{ maxWidth: 900, margin: '40px auto', padding: 16 }}><SystemContextBlock message={{ id: 'system', role: 'entry', kind: 'system', title: '', text: '', createdAt: 1, subjectEntryId: 'entry', systemContext: { sessionId: 'session', baseline: params.get('delta') !== '1', sections: ['1-role', '2-collaboration', '3-kk-cli', '4-skills', '5-subagents', '6-host-rules', 'platform'].map(name => ({ name, bytes: 100 })), removedSections: params.get('delta') === '1' ? ['6-host-rules'] : [], addedTools: 2, removedTools: 0 } }} /><p>请检查本次变更。</p><p>已完成检查，已知用量如下。</p><EntryCutContext.Provider value={{ branch: () => {}, fork: () => {} }}>{[usage, { ...usage, cost: null, input: null, contextInputTokens: 0 }, null].map((facts, index) => <MetaMessageBlock key={index} message={{ id: String(index), role: 'meta', kind: 'turn_usage', subjectEntryId: null, text: facts ? formatTurnUsageText(facts) : '', stepLabel: index === 1 ? '' : 'Coder · model-x · high', turnUsage: facts ?? undefined, endEntryId: 'end', createdAt: 1 }} />)}</EntryCutContext.Provider><ThreadStatusFooter environment={{ environmentId: 'local', environmentName: 'Local' }} environmentReady branchUsage={{ ...usage, missingSteps: 1, excludesJobs: true }} /></main></SystemContextProvider></QueryClientProvider>)
