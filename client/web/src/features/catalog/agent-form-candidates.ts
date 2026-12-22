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
import { subagentSelectionIssue, SUBAGENT_ISSUE_KEYS } from '@/features/catalog/subagent-selection'
import { groupAgents } from '@/shared/lib/agent-groups'
import { translate } from '@/shared/i18n'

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
  parentId?: string
}): AgentCapabilityCandidates {
  const { draft, toolCatalog, agents } = input

  const builtinTools = toolCatalog.filter((tool) => tool.provider.kind === 'BUILTIN')
  const tools = withSelectedOrphans(buildToolCandidates(builtinTools), draft.tools)
  const visibleToolValues = new Set(tools.map((option) => option.value))
  const selectedTools = draft.tools.filter((id) => visibleToolValues.has(id.trim()))

  const selected = agents.filter(agent => draft.subagentIds.includes(agent.id))
  const subagentCatalog = groupAgents(agents, [], true).flatMap(group =>
    buildSubagentCandidates(group.agents).map(candidate => {
      const agent = agents.find(agent => agent.id === candidate.value)!
      const issue = subagentSelectionIssue(agent, selected, input.parentId)
      return {
        ...candidate,
        group: group.name || translate(group.id === 'builtin' ? 'ai.catalog.group.builtin' : 'ai.catalog.form.environmentUnavailable'),
        groupReady: group.ready,
        issue: issue ? translate(SUBAGENT_ISSUE_KEYS[issue]) : undefined,
      }
    }),
  )
  const subagents = withSelectedOrphans(subagentCatalog, draft.subagentIds)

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
