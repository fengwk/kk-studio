import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { AgentForm } from '@/features/catalog/AiAgentResourceForm'
import { AgentResourceCard } from '@/features/catalog/AiAgentResourceCard'
import { emptyAgentDraft } from '@/features/catalog/ai-agent-draft-codec'
import type { AgentDTO, EnvironmentDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

setLocale(new URLSearchParams(location.search).get('locale') === 'en-US' ? 'en-US' : 'zh-CN')
const environments = [{ id: 'a', name: 'archlinux', status: 'READY' }, { id: 'b', name: 'debian', status: 'READY' }] as EnvironmentDTO[]
const agents = [
  { id: 'builtin', name: 'builtin-worker', driver: 'builtin' },
  { id: 'parent', name: 'Parent', driver: 'local', environmentId: 'a', environmentName: 'archlinux' },
  { id: 'one', name: 'pi', driver: 'local', environmentId: 'a', environmentName: 'archlinux' },
  { id: 'two', name: 'ＰＩ', driver: 'local', environmentId: 'a', environmentName: 'archlinux' },
  { id: 'other', name: 'worker', driver: 'local', environmentId: 'b', environmentName: 'debian' },
].map(agent => ({ ...agent, environmentReady: true, tools: [], skillIds: [], useProjectSkills: false, allowDelegation: false, subagentIds: [], launchArgs: [], sharedSpaceCount: 0, version: '1', createdAt: 0, updatedAt: 0 })) as AgentDTO[]
export function AgentPolicyHarness() {
  const [draft, setDraft] = useState({ ...emptyAgentDraft(), name: 'Parent', driver: 'builtin', defaultModelId: 'model', subagentIds: ['one', 'gone'] })
  return <main>
    <AgentForm parentId="parent" draft={draft} mode="edit" models={[]} agents={agents} environments={environments} onChange={setDraft} />
    {['claude', 'pi', 'codex'].map(runtime => <AgentResourceCard key={runtime} agent={{ ...agents[1], id: runtime, name: runtime, runtime }} environments={environments} onEdit={() => {}} onDelete={() => {}} deletePending={false} />)}
  </main>
}
createRoot(document.getElementById('root')!).render(<QueryClientProvider client={new QueryClient()}><AgentPolicyHarness /></QueryClientProvider>)
