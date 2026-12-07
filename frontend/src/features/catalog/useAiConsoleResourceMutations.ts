import { agentService } from '@/shared/api/agent-service'
import { queryKeys } from '@/shared/lib/query-keys'
import { useInvalidateMutation } from '@/shared/lib/useInvalidateMutation'
import type {
  AgentCreateDTO,
  AgentUpdateDTO,
  ModelCreateDTO,
  ModelUpdateDTO,
  ProviderCreateDTO,
  ProviderUpdateDTO,
} from '@/shared/api/generated/contracts'

export function useAiConsoleResourceMutations({
  onResourceSaved,
  onDeleteCompleted,
  onDeleteError,
}: {
  onResourceSaved: () => void
  onDeleteCompleted: () => void
  onDeleteError: (error: unknown) => void
}) {
  const createProviderMutation = useInvalidateMutation({
    mutationFn: (provider: ProviderCreateDTO) => agentService.createProvider(provider),
    invalidateQueryKeys: [queryKeys.providers.list],
    onSuccess: onResourceSaved,
  })
  const updateProviderMutation = useInvalidateMutation({
    mutationFn: ({ name, data }: { name: string; data: ProviderUpdateDTO }) =>
      agentService.updateProvider(name, data),
    invalidateQueryKeys: [queryKeys.providers.list, queryKeys.models.list, queryKeys.agents.list],
    onSuccess: onResourceSaved,
  })
  const deleteProviderMutation = useInvalidateMutation({
    mutationFn: ({ name, expectedVersion }: { name: string; expectedVersion: string }) =>
      agentService.deleteProvider(name, expectedVersion),
    invalidateQueryKeys: [queryKeys.providers.list, queryKeys.models.list, queryKeys.agents.list],
    onSuccess: onDeleteCompleted,
  })
  const createModelMutation = useInvalidateMutation({
    mutationFn: (model: ModelCreateDTO) => agentService.createModel(model),
    invalidateQueryKeys: [queryKeys.models.list],
    onSuccess: onResourceSaved,
  })
  const updateModelMutation = useInvalidateMutation({
    mutationFn: ({
      name,
      data,
    }: {
      name: string
      data: ModelUpdateDTO
    }) => agentService.updateModel(name, data),
    invalidateQueryKeys: [queryKeys.models.list, queryKeys.agents.list],
    onSuccess: onResourceSaved,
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
  const createAgentMutation = useInvalidateMutation({
    mutationFn: (agent: AgentCreateDTO) => agentService.createAgent(agent),
    invalidateQueryKeys: [queryKeys.agents.list],
    onSuccess: onResourceSaved,
  })
  const updateAgentMutation = useInvalidateMutation({
    mutationFn: ({ name, data }: { name: string; data: AgentUpdateDTO }) =>
      agentService.updateAgent(name, data),
    invalidateQueryKeys: [queryKeys.agents.list, queryKeys.threads.all],
    onSuccess: onResourceSaved,
  })
  const archiveAgentMutation = useInvalidateMutation({
    mutationFn: ({ name, expectedVersion }: { name: string; expectedVersion: string }) =>
      agentService.archiveAgent(name, expectedVersion),
    invalidateQueryKeys: [queryKeys.agents.list, queryKeys.threads.all, ['chat-space-agent-summaries']],
    onSuccess: onDeleteCompleted,
  })
  const deleteAgentMutation = useInvalidateMutation({
    mutationFn: ({ name, expectedVersion }: { name: string; expectedVersion: string }) =>
      agentService.deleteAgent(name, expectedVersion),
    invalidateQueryKeys: [queryKeys.agents.list],
    onSuccess: onDeleteCompleted,
  })

  return {
    resourceMutationError:
      createProviderMutation.error || updateProviderMutation.error ||
      createModelMutation.error || updateModelMutation.error ||
      createAgentMutation.error || updateAgentMutation.error,
    providerDeletePending: deleteProviderMutation.isPending,
    modelDeletePending: deleteModelMutation.isPending,
    agentDeletePending: archiveAgentMutation.isPending || deleteAgentMutation.isPending,
    resourceEditorPending:
      createProviderMutation.isPending || updateProviderMutation.isPending ||
      createModelMutation.isPending || updateModelMutation.isPending ||
      createAgentMutation.isPending || updateAgentMutation.isPending,
    deleteConfirmPending: deleteProviderMutation.isPending || deleteModelMutation.isPending || archiveAgentMutation.isPending || deleteAgentMutation.isPending,
    createProvider: (data: ProviderCreateDTO) => createProviderMutation.mutate(data),
    updateProvider: (name: string, data: ProviderUpdateDTO) =>
      updateProviderMutation.mutate({ name, data }),
    deleteProvider: (name: string, expectedVersion: string) =>
      deleteProviderMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
    createModel: (data: ModelCreateDTO) => createModelMutation.mutate(data),
    updateModel: (name: string, data: ModelUpdateDTO) =>
      updateModelMutation.mutate({ name, data }),
    deleteModel: (name: string, expectedVersion: string) =>
      deleteModelMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
    createAgent: (data: AgentCreateDTO) => createAgentMutation.mutate(data),
    updateAgent: (name: string, data: AgentUpdateDTO) =>
      updateAgentMutation.mutate({ name, data }),
    archiveAgent: (name: string, expectedVersion: string) =>
      archiveAgentMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
    deleteAgent: (name: string, expectedVersion: string) =>
      deleteAgentMutation.mutate({ name, expectedVersion }, { onError: onDeleteError }),
  }
}
