import { useLayoutEffect, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Button } from '@/shared/ui/controls/Button'
import { ResourceCardSkeleton } from '@/shared/ui/cards/ResourceCardSkeleton'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ResourceGrid } from '@/shared/ui/cards/ResourceGrid'
import { isConflictError, request } from '@/shared/api/client'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import { queryKeys } from '@/shared/lib/query-keys'
import { useI18n } from '@/shared/i18n'
import { PluginCard } from '@/features/extensions/PluginCard'
import { PluginConnectModal } from '@/features/extensions/PluginConnectModal'
import { PluginConfigModal } from '@/features/extensions/PluginConfigModal'
import { PluginConnectionCheckModal } from '@/features/extensions/PluginConnectionCheckModal'
import {
  pluginConnectionCheckExpected,
  type PluginConnectionCheckRun,
} from '@/features/extensions/plugin-connection-check'
import type { PluginDTO } from '@/shared/api/generated/contracts'

export function PluginsTab() {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const [configureTargetId, setConfigureTargetId] = useState<string | null>(null)
  const [connectTargetId, setConnectTargetId] = useState<string | null>(null)
  const [disconnectTarget, setDisconnectTarget] = useState<PluginDTO | null>(null)
  const [disconnectError, setDisconnectError] = useState<string | null>(null)
  const [connectionCheck, setConnectionCheck] = useState<PluginConnectionCheckRun | null>(null)
  /**
   * 检查只由用户显式点击触发：`runRef` 递增标记“当前视图这一次运行”，迟到响应直接丢弃；
   * `pendingRef` 逐个记录仍在途的 Plugin（同一 Plugin 在途时不再放行），并同步为渲染状态，
   * 使切到别的 Plugin 后原 Plugin 的入口仍然禁用。没有任何队列或后台重试。
   */
  const checkRunRef = useRef(0)
  const pendingCheckRef = useRef(new Set<string>())
  const [pendingCheckIds, setPendingCheckIds] = useState<readonly string[]>([])

  const markCheckInFlight = (pluginId: string, inFlight: boolean) => {
    if (inFlight) {
      pendingCheckRef.current.add(pluginId)
    } else {
      pendingCheckRef.current.delete(pluginId)
    }
    setPendingCheckIds([...pendingCheckRef.current])
  }

  const pluginsQuery = useQuery({
    queryKey: queryKeys.plugins.list,
    queryFn: () => request('GET /api/me/plugins', {}),
  })

  const startConnectionCheck = (plugin: PluginDTO) => {
    const expected = pluginConnectionCheckExpected(plugin)
    // 未声明能力、尚未应用、本地 pending 或同一 Plugin 仍在途时根本不发请求，也绝不提交 null 坐标。
    if (expected === null || pendingCheckRef.current.has(plugin.pluginId)) {
      return
    }
    const runId = checkRunRef.current + 1
    checkRunRef.current = runId
    markCheckInFlight(plugin.pluginId, true)
    setConnectionCheck({
      pluginId: plugin.pluginId,
      ...expected,
      phase: 'pending',
      result: null,
      errorMessage: null,
    })

    const settle = () => {
      // 无论本次结果是否被更晚的运行取代，请求都已结束，该 Plugin 必须重新可检查。
      markCheckInFlight(plugin.pluginId, false)
    }

    request(
      'POST /api/me/plugins/{pluginId}/check-connection',
      {
        path: { pluginId: plugin.pluginId },
        body: expected,
      },
    )
      .then((result) => {
        settle()
        if (checkRunRef.current !== runId) {
          return
        }
        // 结果必须与本次请求的安装身份和坐标完全一致，跨 ID/跨坐标结果一律拒绝。
        const matches =
          result.pluginId === plugin.pluginId
          && result.appliedVersion === expected.expectedVersion
        setConnectionCheck({
          pluginId: plugin.pluginId,
          ...expected,
          phase: matches ? 'done' : 'mismatch',
          result: matches ? result : null,
          errorMessage: null,
        })
      })
      .catch((error: unknown) => {
        settle()
        if (checkRunRef.current !== runId) {
          return
        }
        if (isConflictError(error)) {
          setConnectionCheck({
            pluginId: plugin.pluginId,
            ...expected,
            phase: 'conflict',
            result: null,
            errorMessage: null,
          })
          // 冲突说明列表坐标已过期：刷新列表即可，绝不自动重发检查。
          void queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
          return
        }
        setConnectionCheck({
          pluginId: plugin.pluginId,
          ...expected,
          phase: 'failed',
          result: null,
          errorMessage: error instanceof Error && error.message ? error.message : null,
        })
      })
  }

  const disconnectMutation = useMutation({
    mutationFn: (pluginId: string) =>
      request('DELETE /api/me/plugins/{pluginId}/auth', { path: { pluginId } }),
    onSuccess: () => {
      setDisconnectTarget(null)
      setDisconnectError(null)
      void queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
    },
    onError: (err: unknown) => {
      setDisconnectError(err instanceof Error ? err.message : String(err))
    },
  })

  const checkMissing = pluginsQuery.isSuccess && connectionCheck !== null
    && !pluginsQuery.data.some((plugin) => plugin.pluginId === connectionCheck.pluginId)
  useLayoutEffect(() => {
    if (checkMissing) {
      checkRunRef.current += 1
      setConnectionCheck(null)
    }
  }, [checkMissing])

  if (pluginsQuery.isLoading) {
    return <ResourceCardSkeleton label={t('settings.loading')} />
  }

  if (pluginsQuery.isError) {
    return (
      <StateBlock
        title={toUserFacingErrorMessage(pluginsQuery.error, 'ai.common.resourceLoadFailed')}
        tone="danger"
        action={
          <Button
            size="compact"
            variant="secondary"
            disabled={pluginsQuery.isFetching}
            onClick={() => void pluginsQuery.refetch()}
          >
            {t('shared.retry')}
          </Button>
        }
      />
    )
  }

  const plugins = pluginsQuery.data ?? []
  // 弹层读取列表中的当前 Plugin（从列表消失即关闭）；连接检查据此判陈旧，配置保存版本在弹层内固定在打开时。
  const connectionCheckPlugin =
    connectionCheck === null
      ? null
      : plugins.find((plugin) => plugin.pluginId === connectionCheck.pluginId) ?? null
  const configurePlugin =
    configureTargetId === null
      ? null
      : plugins.find((plugin) => plugin.pluginId === configureTargetId) ?? null
  const connectPlugin =
    connectTargetId === null
      ? null
      : plugins.find((plugin) => plugin.pluginId === connectTargetId) ?? null
  // 插件消失时同步清掉目标 id，避免之后同名插件重新出现又自动弹出旧弹层。
  if (configureTargetId !== null && configurePlugin === null) {
    setConfigureTargetId(null)
  }
  if (connectTargetId !== null && connectPlugin === null) {
    setConnectTargetId(null)
  }

  return (
    <>
      {plugins.length === 0 ? (
        <StateBlock title={t('plugins.empty')} />
      ) : (
        <ResourceGrid>
          {plugins.map((plugin) => (
            <PluginCard
              key={plugin.pluginId}
              plugin={plugin}
              onConfigure={() => setConfigureTargetId(plugin.pluginId)}
              onConnect={() => setConnectTargetId(plugin.pluginId)}
              onDisconnect={() => {
                setDisconnectError(null)
                setDisconnectTarget(plugin)
              }}
              onCheckConnection={() => startConnectionCheck(plugin)}
              connectionCheckPending={pendingCheckIds.includes(plugin.pluginId)}
            />
          ))}
        </ResourceGrid>
      )}

      {connectionCheckPlugin && connectionCheck ? (
        <PluginConnectionCheckModal
          plugin={connectionCheckPlugin}
          run={connectionCheck}
          onClose={() => setConnectionCheck(null)}
        />
      ) : null}

      {configurePlugin && (
        <PluginConfigModal
          plugin={configurePlugin}
          onClose={() => setConfigureTargetId(null)}
          onSuccess={() => {
            setConfigureTargetId(null)
            void queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
          }}
        />
      )}

      {connectPlugin && (
        <PluginConnectModal
          plugin={connectPlugin}
          onClose={() => setConnectTargetId(null)}
          onSuccess={() => {
            setConnectTargetId(null)
            void queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all })
          }}
        />
      )}

      {disconnectTarget && (
        <ConfirmActionModal
          className="modal-touch-target"
          modal={{
            title: t('plugins.disconnect'),
            description: t('plugins.disconnectConfirm', { name: disconnectTarget.name }),
            confirmLabel: t('plugins.disconnect'),
            tone: 'danger',
            error: disconnectError,
            onConfirm: () => {
              disconnectMutation.mutate(disconnectTarget.pluginId)
            },
          }}
          pending={disconnectMutation.isPending}
          onClose={() => {
            setDisconnectTarget(null)
            setDisconnectError(null)
          }}
        />
      )}
    </>
  )
}
