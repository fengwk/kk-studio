import { useMutation, useQueryClient } from '@tanstack/react-query'
import { agentService } from '@/shared/api/agent-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { useInvalidateMutation } from '@/shared/lib/useInvalidateMutation'
import type { ResourceSubmitPlan } from '@/features/catalog/ai-resource-editor-plan-types'

async function saveResource(plan: ResourceSubmitPlan) {
  switch (plan.kind) {
    case 'provider':
      return plan.mode === 'edit' ? agentService.updateProvider(plan.name, plan.data) : agentService.createProvider(plan.data)
    case 'model':
      return plan.mode === 'edit' ? agentService.updateModel(plan.name, plan.data) : agentService.createModel(plan.data)
    case 'agent':
      return plan.mode === 'edit' ? agentService.updateAgent(plan.id, plan.data) : agentService.createAgent(plan.data)
  }
}

function savedResourceQueryKeys({ kind, mode }: ResourceSubmitPlan) {
  switch (kind) {
    case 'provider':
      return mode === 'edit' ? [queryKeys.providers.list, queryKeys.models.list, queryKeys.agents.list] : [queryKeys.providers.list]
    case 'model':
      return mode === 'edit' ? [queryKeys.models.list, queryKeys.agents.list] : [queryKeys.models.list]
    case 'agent':
      return mode === 'edit' ? [queryKeys.agents.list, queryKeys.threads.all] : [queryKeys.agents.list]
  }
}

export function useAiConsoleResourceMutations({
  onDeleteCompleted,
  onDeleteError,
}: {
  onDeleteCompleted: () => void
  onDeleteError: (error: unknown) => void
}) {
  const queryClient = useQueryClient()
  const saveMutation = useMutation({
    mutationFn: saveResource,
    // 即使编辑器已离开，已成功的写入仍需刷新目录。
    onSuccess: async (_data, plan) => {
      await Promise.all(savedResourceQueryKeys(plan).map((queryKey) => queryClient.invalidateQueries({ queryKey })))
    },
  })
  const deleteProviderMutation = useInvalidateMutation({
    mutationFn: ({ name, expectedVersion }: { name: string; expectedVersion: string }) =>
      agentService.deleteProvider(name, expectedVersion),
    invalidateQueryKeys: [queryKeys.providers.list, queryKeys.models.list, queryKeys.agents.list],
    onSuccess: onDeleteCompleted,
  })
  const deleteModelMutation = useInvalidateMutation({
    mutationFn: ({
      name,
      expectedVersion,
    }: {
      name: string
      expectedVersion: string
    }) => agentService.deleteModel(name, expectedVersion),
    invalidateQueryKeys: [queryKeys.models.list, queryKeys.agents.list],
    onSuccess: onDeleteCompleted,
  })
  const deleteAgentMutation = useInvalidateMutation({
    mutationFn: ({ id, expectedVersion }: { id: string; expectedVersion: string }) =>
      agentService.deleteAgent(id, expectedVersion),
    invalidateQueryKeys: [queryKeys.agents.list, queryKeys.threads.all],
    onSuccess: onDeleteCompleted,
  })

  return {
    providerDeletePending: deleteProviderMutation.isPending,
    modelDeletePending: deleteModelMutation.isPending,
    agentDeletePending: deleteAgentMutation.isPending,
    resourceEditorPending: saveMutation.isPending,
    deleteConfirmPending: deleteProviderMutation.isPending || deleteModelMutation.isPending || deleteAgentMutation.isPending,
    saveResource: saveMutation.mutate,
    // 切换编辑器只解除观察，不取消写入。旧写入不再触发本次调用的界面回调。
    detachResourceSave: saveMutation.reset,
    deleteProvider: (name: string, expectedVersion: string) =>
      deleteProviderMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
    deleteModel: (name: string, expectedVersion: string) =>
      deleteModelMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
    deleteAgent: (id: string, expectedVersion: string) =>
      deleteAgentMutation.mutate({ id, expectedVersion }, { onError: onDeleteError }),
  }
}
