import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import { ThreadPanel } from '@/features/thread/runtime/thread-panel/ThreadPanel'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'
const locale = new URLSearchParams(location.search).get('locale') === 'en-US' ? 'en-US' : 'zh-CN'
setLocale(locale)
const entries: HarnessSessionEntryDTO[] = []
const settings = { agentId: 'agent-pi', agentName: 'pi', execution: { driver: 'local', settings: { model: 'native-model' }, modelName: 'native-model' } }
function add(entryType: HarnessSessionEntryDTO['entryType'], payload: unknown) {
  entries.push({ entryId: `entry-${entries.length}`, sessionId: 'session', parentEntryId: entries.at(-1)?.entryId ?? null, createdAt: 0, entryType, payload, usageCost: null })
}
add('ROOT', { settings })
for (const [index, code] of ['LOCAL_INPUT_UNANSWERED', 'LOCAL_INPUT_HANDLED', 'HISTORY_GAP', 'LOCAL_PROTOCOL_ERROR', 'RUNTIME_EXITED', null].entries()) {
  add('TURN_START', { settings, controlId: index < 3 ? 'first' : 'second' })
  add('MESSAGE', { message: { role: 'ASSISTANT', contents: index === 5 ? [{ type: 'text', text: '  ' }] : [{ type: 'text', text: `Step ${index + 1}` }, { type: 'tool_call', toolName: 'read', toolCallId: `call-${index}`, argumentsJson: '{"path":"src/main.ts"}', rendererKey: 'native' }] }, assistantMetadata: { nativeStep: { model: 'native-model', gapBefore: index === 0, truncated: index === 0 } } })
  if (index < 5) {
    add('MESSAGE', { message: { role: 'TOOL', contents: [{ type: 'tool_result', toolName: 'read', rendererKey: 'native', toolCallId: `call-${index}`, contents: [{ type: 'text', text: 'export const ready = true' }] }] }, toolResultMetadata: { status: 'SUCCEEDED' } })
    add('ASSISTANT_ERROR', { error: { code, message: `Original runtime detail: ${code}` } })
  }
  add('TURN_END', {})
}
const timeline = buildThreadTimeline(entries, [], [])
createRoot(document.getElementById('root')!).render(<MemoryRouter><div style={{ height: '100dvh', maxWidth: 960, margin: 'auto', display: 'flex' }}><ThreadPanel transcript={{ messages: timeline.messages, queuedMessages: [], loading: false, error: null, onRetry: () => {}, bodyRef: { current: null }, initialScrollTop: 0 }} activity={{ working: false }} /></div></MemoryRouter>)
