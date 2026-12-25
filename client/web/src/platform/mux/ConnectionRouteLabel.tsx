import { useSyncExternalStore } from 'react'
import { daemonConnections, type ConnectionRoute } from '@/platform/mux/daemon-connections'
import { useI18n, type TranslationKey } from '@/shared/i18n'

const subscribeToRoutes = (listener: () => void) => daemonConnections.subscribe(listener)

const ROUTE_LABEL: Record<ConnectionRoute, TranslationKey> = {
  Idle: 'ai.environment.connectionIdle',
  Connecting: 'ai.environment.connectionConnecting',
  Relay: 'ai.environment.connectionRelay',
  P2P: 'ai.environment.connectionP2p',
}

/** 环境连接路径提示：订阅当前 route 并按界面语言显示对应标签。 */
export function ConnectionRouteLabel({ environmentId, className, testId }: {
  environmentId: string
  className: string
  testId: string
}) {
  const { t } = useI18n()
  const route = useSyncExternalStore(
    subscribeToRoutes,
    () => daemonConnections.getRoute(environmentId),
    (): ConnectionRoute => 'Idle',
  )
  return <span className={className} data-testid={testId} data-route={route}>
    {t(ROUTE_LABEL[route])}
  </span>
}
