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
 * - tools 按运行时工具目录；
 * - subagents 按全局 Agent 目录，create 模式下隐藏与自身同名的候选（该行尚不存在），
 *   edit 模式下自身已存在所以正常展示。
 */
export function agentCapabilityCandidates(input: {
  draft: AgentDraft
  mode: 'create' | 'edit'
  toolCatalog: ToolCatalogEntryDTO[]
  agents: AgentDTO[]
}): AgentCapabilityCandidates {
  const { draft, mode, toolCatalog, agents } = input

  const tools = withSelectedOrphans(buildToolCandidates(toolCatalog), draft.tools)
  const visibleToolValues = new Set(tools.map((option) => option.value))
  const selectedTools = draft.tools.filter((id) => visibleToolValues.has(id.trim()))

  const subagentCatalog = buildSubagentCandidates(agents)
  const selfName = draft.name.trim()
  const subagents = withSelectedOrphans(
    mode === 'create' && selfName
      ? subagentCatalog.filter((candidate) => candidate.name !== selfName)
      : subagentCatalog,
    draft.subagents,
  )

  return { tools, selectedTools, subagents }
}

/** 默认模型是否已下线：编辑一个引用了已删模型的 Agent 时，字段要呈现为不可用。 */
export function isAgentModelUnavailable(
  draft: AgentDraft,
  models: ModelDTO[],
  mode: 'create' | 'edit',
): boolean {
  return mode === 'edit' && Boolean(draft.model) && !models.some((m) => m.name === draft.model)
}
