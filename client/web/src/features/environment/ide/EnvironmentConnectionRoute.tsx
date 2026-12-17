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

export function EnvironmentConnectionRoute({ environmentId, className }: { environmentId: string; className?: string }) {
  const { t } = useI18n()
  const route = useSyncExternalStore(
    subscribeToRoutes,
    () => daemonConnections.getRoute(environmentId),
    (): ConnectionRoute => 'Idle',
  )
  return <span className={className} data-testid="environment-connection-route" data-route={route}>
    {t(ROUTE_LABEL[route])}
  </span>
}
