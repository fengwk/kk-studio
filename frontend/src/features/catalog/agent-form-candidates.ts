import type { AgentDraft } from '@/features/catalog/ai-console-types'
import {
  buildSubagentCandidates,
  buildToolCandidates,
  withSelectedOrphans,
  type CapabilityOption,
} from '@/features/catalog/agent-capability-candidates'
import type {
  AgentDTO,
  ModelDTO,
  ToolCatalogEntryDTO,
} from '@/shared/api/generated/contracts'

/** Tool 与 Subagent 的候选以及已选但暂不可用的条目。 */
export interface AgentCapabilityCandidates {
  tools: CapabilityOption[]
  selectedTools: string[]
  subagents: CapabilityOption[]
}

/**
 * 计算 Agent 表单的 tool 与 subagent 候选：
 * - tools 取运行时目录中的 Builtin 工具；
 * - subagents 取个人目录，排除当前 Agent 和归档项。
 */
export function agentCapabilityCandidates(input: {
  draft: AgentDraft
  mode: 'create' | 'edit'
  toolCatalog: ToolCatalogEntryDTO[]
  agents: AgentDTO[]
}): AgentCapabilityCandidates {
  const { draft, toolCatalog, agents } = input

  const builtinTools = toolCatalog.filter((tool) => tool.provider.kind === 'BUILTIN')
  const tools = withSelectedOrphans(buildToolCandidates(builtinTools), draft.tools)
  const visibleToolValues = new Set(tools.map((option) => option.value))
  const selectedTools = draft.tools.filter((id) => visibleToolValues.has(id.trim()))

  const subagentCatalog = buildSubagentCandidates(agents)
  const selfId = agents.find((agent) => agent.name === draft.name)?.id
  const subagents = withSelectedOrphans(
    subagentCatalog.filter((candidate) => candidate.value !== selfId),
    draft.subagentIds,
  )

  return { tools, selectedTools, subagents }
}

/** 默认模型是否已下线：编辑一个引用了已删模型的 Agent 时，字段要呈现为不可用。 */
export function isAgentModelUnavailable(
  draft: AgentDraft,
  models: ModelDTO[],
  mode: 'create' | 'edit',
): boolean {
  return mode === 'edit' && Boolean(draft.defaultModelId) && !models.some((model) => model.id === draft.defaultModelId)
}
