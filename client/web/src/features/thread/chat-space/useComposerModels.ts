import { useQuery } from '@tanstack/react-query'
import { agentService } from '@/shared/api/agent-service'
import { queryKeys } from '@/shared/lib/query-keys'
import type { ThreadComposerModelOption } from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

export function useComposerModels() {
  return useQuery({
    queryKey: queryKeys.models.list,
    queryFn: ({ signal }) => agentService.listModels(signal),
    select: (models): ThreadComposerModelOption[] => models.flatMap(({ id, name, type, config }) =>
      type === 'MODEL' || type === 'GROUP' ? [{ id, name, type, config: {
        defaultVariant: config?.defaultVariant ?? null,
        variants: (config?.variants ?? []).map((variant) => ({ id: variant.id })),
      } }] : []),
  })
}
