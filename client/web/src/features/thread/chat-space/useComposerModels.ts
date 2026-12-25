import { useQuery } from '@tanstack/react-query'
import { modelsQuery } from '@/shared/api/catalog-queries'
import type { ThreadComposerModelOption } from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

export function useComposerModels() {
  return useQuery({
    ...modelsQuery,
    select: (models): ThreadComposerModelOption[] => models.flatMap(({ id, name, type, config }) =>
      type === 'MODEL' || type === 'GROUP' ? [{ id, name, type, config: {
        defaultVariant: config?.defaultVariant ?? null,
        variants: (config?.variants ?? []).map((variant) => ({ id: variant.id })),
      } }] : []),
  })
}
