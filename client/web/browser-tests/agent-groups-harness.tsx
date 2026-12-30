import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { SessionCreationDialog } from '@/features/chat-space/SessionCreationDialog'
import { ScheduleEditor } from '@/features/chat-space/ScheduleEditor'
import { useSpacePlacementOptions } from '@/features/chat-space/useSpacePlacementOptions'
import { CreateBranchDialog } from '@/features/thread/chat-space/CreateBranchDialog'
import { ThreadComposer } from '@/features/thread/runtime/thread-panel/ThreadComposer'
import { repeatTrigger } from '@/features/chat-space/schedule-trigger'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

const params = new URLSearchParams(location.search)
setLocale(params.get('locale') === 'zh-CN' ? 'zh-CN' : 'en-US')
const spaceId = params.get('spaceId') ?? 'room'
const userId = params.get('userId') ?? 'me'
export function Harness() {
  const choices = useSpacePlacementOptions(spaceId, userId)
  const [value, setValue] = useState('builtin')
  const [draft, setDraft] = useState<import('@/shared/api/generated/contracts').ChatSpaceScheduleDraftDTO>({ title: 'Check', message: 'Run', enabled: true, agentId: 'builtin', timeZone: 'UTC', target: { type: 'NEW_SESSION', environmentId: null }, trigger: repeatTrigger('DAILY', 0) })
  const flow = params.get('flow')
  if (flow === 'session') return <SessionCreationDialog spaceId={spaceId} userId={userId} onCreate={async () => {}} onCancel={() => {}} />
  if (flow === 'schedule') return <ScheduleEditor spaceId="room" draft={draft} edit loading={false} unavailable={false} busy={false} error="" agents={choices.agents} environments={choices.environments} groups={[]} threads={[]} onChange={patch => setDraft(current => ({ ...current, ...patch }))} onSave={() => {}} onCancel={() => {}} />
  if (flow === 'branch') return <CreateBranchDialog spaceId="room" sourceThreadId="source" cut={{ expectedHeadEntryId: 'head' }} title="Branch" agentOptions={choices.agents.options} agentId={value} onCreated={() => {}} onClose={() => {}} />
  return <div style={{ minHeight: '100dvh', display: 'flex', flexDirection: 'column', justifyContent: 'flex-end' }}><ThreadComposer parts={[]} pending={false} disabled={false} onPartsChange={() => {}} onSubmit={() => {}} onCommand={() => {}} settings={{ models: [{ id: "model-model", name: "model", type: "MODEL", config: { variants: [{ id: "default" }] } }], modelSelection: { modelId: "model-model", modelName: "model", variant: "default" }, onModelChange: () => {}, agent: { value, label: choices.agents.options.find(o => o.value === value)?.triggerLabel ?? 'Agent', options: choices.agents.options, disabled: false, onChange: setValue } }} /></div>
}
createRoot(document.getElementById('root')!).render(<QueryClientProvider client={new QueryClient()}><MemoryRouter><Harness /></MemoryRouter></QueryClientProvider>)
