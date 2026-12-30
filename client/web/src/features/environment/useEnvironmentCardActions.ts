import { useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { ApiError, isConflictError } from '@/shared/api/client'
import { presentConflict, type ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import { queryKeys } from '@/shared/lib/query-keys'
import type { EnvironmentDTO, EnvironmentUpdateCommandStatus } from '@/shared/api/generated/contracts'
import { environmentService } from '@/features/environment/environment-service'
import { isEnvironmentRuntimeUnavailableError } from '@/features/environment/environment-utils'
import type { InterpolationValues, TranslationKey } from '@/shared/i18n'

type Translate = (key: TranslationKey, values?: InterpolationValues) => string

interface UpdateReceipt {
  commandStatus: Exclude<EnvironmentUpdateCommandStatus, 'IN_PROGRESS'>
  revision: string
  daemonVersion: string
}

interface EnvironmentCardActionsOptions {
  t: Translate
}

/**
 * 环境卡片上会改动服务端的两条命令：更新、删除。
 *
 * <p>删除以 `expectedVersion` 做乐观并发控制，版本冲突统一交给冲突呈现器；在线拦截与其余失败保留
 * 在确认框内，用户可以在同一位置看到原因并处理。
 */
export function useEnvironmentCardActions({ t }: EnvironmentCardActionsOptions) {
  const queryClient = useQueryClient()

  const [deleteTarget, setDeleteTarget] = useState<EnvironmentDTO | null>(null)
  const [deleteError, setDeleteError] = useState<string | null>(null)
  const [updateTarget, setUpdateTarget] = useState<EnvironmentDTO | null>(null)
  const [updateError, setUpdateError] = useState<string | null>(null)
  const [updateReceipts, setUpdateReceipts] = useState<Record<string, UpdateReceipt | undefined>>({})
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)

  const invalidateEnvironments = () => {
    void queryClient.invalidateQueries({ queryKey: queryKeys.environments.all })
  }

  const updateMutation = useMutation({
    mutationFn: (id: string) => environmentService.startEnvironmentUpdate(id),
    onMutate: (id) => queryClient.getQueryData(queryKeys.environments.runtime(id)),
    onSuccess: (result, id, before) => {
      // 请求期间若已读到变化的快照，保留它并回读确认；不同连接的 revision 不可排序。
      const key = queryKeys.environments.runtime(id)
      const changed = queryClient.getQueryData(key) !== before
      const { commandStatus, runtimeStatus } = result
      if (!changed) queryClient.setQueryData(key, runtimeStatus)
      setUpdateReceipts((receipts) => ({
        ...receipts,
        [id]: changed || commandStatus === 'IN_PROGRESS' || runtimeStatus.status.update != null ? undefined : {
          commandStatus,
          revision: runtimeStatus.revision,
          daemonVersion: runtimeStatus.status.daemonVersion,
        },
      }))
      setUpdateTarget(null)
      setUpdateError(null)
      invalidateEnvironments()
    },
    onError: (err: unknown) => {
      if (isEnvironmentRuntimeUnavailableError(err)) {
        setUpdateError(t('ai.environment.runtime.unavailable'))
        return
      }
      if (isConflictError(err)) {
        setConflict(presentConflict(err))
        setUpdateTarget(null)
        setUpdateError(null)
        return
      }
      setUpdateError(err instanceof Error ? err.message : String(err))
    },
  })

  const deleteMutation = useMutation({
    mutationFn: ({ id, expectedVersion }: { id: string; expectedVersion: string }) =>
      environmentService.deleteEnvironment(id, expectedVersion),
    onSuccess: () => {
      setDeleteTarget(null)
      setDeleteError(null)
      invalidateEnvironments()
    },
    onError: (err: unknown) => {
      if (err instanceof ApiError && err.reason === 'ENVIRONMENT_ONLINE') {
        setDeleteError(t('ai.environment.deleteOnlineError'))
        return
      }
      if (isConflictError(err)) {
        setConflict(presentConflict(err))
        setDeleteTarget(null)
        setDeleteError(null)
        return
      }
      setDeleteError(err instanceof Error ? err.message : String(err))
    },
  })

  /** 冲突刷新：先丢弃过期目标与错误，再让调用方回读权威列表。 */
  function clearAllTargets() {
    setConflict(null)
    setUpdateTarget(null)
    setUpdateError(null)
    setDeleteTarget(null)
    setDeleteError(null)
  }

  return {
    deleteTarget,
    setDeleteTarget,
    deleteError,
    setDeleteError,
    updateTarget,
    setUpdateTarget,
    updateError,
    setUpdateError,
    conflict,
    setConflict,
    dismissConflict: () => setConflict(null),
    clearAllTargets,
    updateMutation,
    updateReceipts,
    deleteMutation,
  }
}
