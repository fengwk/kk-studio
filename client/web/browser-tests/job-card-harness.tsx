import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { MessageList } from '@/features/thread/runtime/thread-panel/messages/MessageList'
import { JobViewsProvider } from '@/features/thread/runtime/thread-panel/messages/JobViewsProvider'
import { cancelJob } from '@/shared/api/job-service'
import type { DialogueMessage, ToolDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type { HarnessJobDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
setLocale('zh-CN')
const call: ToolDialogueMessage = { id: 'call', subjectEntryId: 'assistant', callIdentity: 'assistant:0', createdAt: Date.now() - 5000, role: 'tool', phase: 'call', toolCallId: 'tool', toolName: 'task', rendererKey: 'task', arguments: '{"prompt":"检查任务卡片"}', contents: [] }
const result: ToolDialogueMessage = { ...call, id: 'result', phase: 'result', details: { kind: 'job.started', jobId: 'local/a?b', jobKind: 'SUBAGENT', title: '检查布局和停止按钮的独立性'.repeat(5) } }
const jobs: HarnessJobDTO[] = [{ waitingJobs: null, jobId: 'local/a?b', kind: 'SUBAGENT', status: 'RUNNING', title: '检查布局和停止按钮的独立性'.repeat(5), toolCallId: 'tool', agent: 'Coder', childThreadId: null, startedAt: call.createdAt, deadlineAt: null, stoppable: true, activity: '读取组件', model: 'test-model', turns: 2, toolCalls: 3 }]
const messages: DialogueMessage[] = [call, result]
createRoot(document.getElementById('root')!).render(<main style={{ maxWidth: 900, padding: 16 }}><JobViewsProvider messages={messages} runtime={{ jobs, threadId: 'thread', controlId: 'turn', onCancelJob: (id) => cancelJob('thread', id, 'turn') }}><MessageList messages={messages} /></JobViewsProvider></main>)
