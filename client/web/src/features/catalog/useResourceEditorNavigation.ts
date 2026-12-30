import { useState } from 'react'
import {
  createAgentEditorPlan,
  createModelEditorPlan,
  createProviderEditorPlan,
  editAgentEditorPlan,
  editModelEditorPlan,
  editProviderEditorPlan,
} from '@/features/catalog/ai-resource-editor-open-plans'
import type { ResourceModal } from '@/features/catalog/ai-console-types'
import { useResourceDrafts } from '@/features/catalog/ai-resource-editor-state'
import type { ResourceEditorPlan } from '@/features/catalog/ai-resource-editor-plan-types'
import type { AgentDTO, ModelDTO, ProviderDTO } from '@/shared/api/generated/contracts'

/**
 * 资源编辑器的打开面：把「哪个资源、哪种模式」翻译成打开计划，
 * 计划里的弹窗与草稿一次性替换当前编辑器；目标已不存在时计划为 null，编辑器保持原状。
 */
export function useResourceEditorNavigation(onTransition: () => void) {
  const [resourceModal, setResourceModal] = useState<ResourceModal | null>(null)
  const drafts = useResourceDrafts()

  function transition(modal: ResourceModal | null) {
    onTransition()
    setResourceModal(modal)
  }

  function open(plan: ResourceEditorPlan | null) {
    if (plan) {
      transition(plan.modal)
      drafts.applyPlan(plan)
    }
  }

  return {
    resourceModal,
    drafts,
    closeResourceModal: () => transition(null),
    /** 仅创建态切换 Model/Group Tab：两份草稿都保留，只改弹窗的资源种类。 */
    selectModelCreateKind: (resourceKind: 'MODEL' | 'GROUP') => {
      if (resourceModal?.kind === 'model' && resourceModal.mode === 'create' && resourceModal.resourceKind !== resourceKind) {
        transition({ ...resourceModal, resourceKind })
      }
    },
    createProvider: () => open(createProviderEditorPlan()),
    editProvider: (providers: ProviderDTO[], providerName: string) =>
      open(editProviderEditorPlan(providers, providerName)),
    createModel: () => open(createModelEditorPlan()),
    editModel: (models: ModelDTO[], modelName: string) =>
      open(editModelEditorPlan(models, modelName)),
    createAgent: () => open(createAgentEditorPlan()),
    editAgent: (agents: AgentDTO[], agentName: string) =>
      open(editAgentEditorPlan(agents, agentName)),
  }
}
