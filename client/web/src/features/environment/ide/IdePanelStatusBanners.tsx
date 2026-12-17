import type { ReactNode } from 'react'
import { IDE_CAPABILITY_DISABLED } from './ide-failure'
import { Button } from '@/shared/ui/controls/Button'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import type { ApplicationEventConnectionState } from '@/platform/app-events/connection'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'
import type { IdeBrowserSessionStatus } from '@/features/environment/ide/ide-browser-session'

/** backoff 原因到文案的映射：结构化 reason 驱动，不解析消息文本。 */
function connectionBackoffMessageKey(
  cause: 'transport-lost' | 'handshake-timeout' | 'liveness-timeout' | 'server-restart',
): TranslationKey {
  switch (cause) {
    case 'handshake-timeout': {
      return 'ai.ide.backoffHandshake'
    }
    case 'liveness-timeout': {
      return 'ai.ide.backoffLiveness'
    }
    case 'server-restart': {
      return 'ai.ide.backoffServerRestart'
    }
    default: {
      return 'ai.ide.backoffReconnecting'
    }
  }
}

/** stopped 原因到文案的映射：protocol/policy 终止明确提示需要人工介入。 */
function connectionStopMessageKey(
  cause: 'manual' | 'protocol' | 'policy',
): TranslationKey {
  switch (cause) {
    case 'protocol': {
      return 'ai.ide.stoppedProtocol'
    }
    case 'policy': {
      return 'ai.ide.stoppedPolicy'
    }
    default: {
      return 'ai.ide.stoppedManual'
    }
  }
}

interface IdePanelStatusBannersProps {
  storageUnavailable: boolean
  recoveryError: boolean
  sessionStatus: IdeBrowserSessionStatus
  connectionState: ApplicationEventConnectionState
  selectedView: IdeViewState | null
  selectedEnvironmentId: string | null
  viewBusy: boolean
  claimError: string | undefined
  terminalError: string | undefined
  capabilityAction?: ReactNode
  onOpenNewView?: () => void
  onRetryClaim: (environmentId: string) => void
  onReprobeSession: (viewId: string) => void
  onDismissCloseError: (viewId: string) => void
  commandMessage: (code: string | undefined, fallback: TranslationKey) => string
}

/**
 * 面板顶部的状态横幅栈。
 *
 * <p>浏览器事件连接状态与 IDE 会话状态是两个事实，分别呈现；terminal 停止不显示持续重连。
 * 横幅只描述状态，不发命令——除需要用户介入的恢复入口（新视图、重试/重入、关闭错误）。
 */
export function IdePanelStatusBanners({
  storageUnavailable,
  recoveryError,
  sessionStatus,
  connectionState,
  selectedView,
  selectedEnvironmentId,
  viewBusy,
  claimError,
  terminalError,
  capabilityAction,
  onOpenNewView,
  onRetryClaim,
  onReprobeSession,
  onDismissCloseError,
  commandMessage,
}: IdePanelStatusBannersProps) {
  const { t } = useI18n()
  const capabilityDisabled = claimError === IDE_CAPABILITY_DISABLED

  return (
    <>
      {storageUnavailable ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-storage-unavailable">
          {t('ai.ide.storageUnavailable')}
        </div>
      ) : null}
      {recoveryError ? (
        <div className="ide-panel-error-banner" role="alert" data-testid="ide-recovery-error">
          {t('ai.ide.recoveryUnreadable')}
        </div>
      ) : null}
      {sessionStatus === 'cloned' && (
        <div className="ide-panel-warning-banner" role="status">{t('ai.ide.sessionCloned')}</div>
      )}
      {connectionState.reason?.kind === 'connecting' ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-connecting">
          {t('ai.ide.connecting')}
        </div>
      ) : connectionState.reason?.kind === 'backoff' ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-reconnecting">
          {t(connectionBackoffMessageKey(connectionState.reason.cause))}
        </div>
      ) : connectionState.reason?.kind === 'stopped' ? (
        <div className="ide-panel-error-banner" role="alert" data-testid="ide-connection-stopped">
          {t(connectionStopMessageKey(connectionState.reason.cause))}
        </div>
      ) : null}
      {selectedView?.status === 'waiting-ready' ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-waiting-ready">
          {t('ai.ide.waitingReady')}
        </div>
      ) : null}
      {selectedView?.status === 'reconciling' ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-reconciling">
          {t('ai.ide.reconciling')}
        </div>
      ) : null}
      {(selectedView?.status === 'waiting-release' || selectedView?.status === 'detached' || selectedView?.status === 'gone') && (
        <div className="ide-panel-recovery-banner" role={selectedView.status === 'gone' ? 'alert' : 'status'}
          data-testid={selectedView.status === 'waiting-release' ? 'ide-waiting-release' : `ide-view-${selectedView.status}`}>
          <span>{t(selectedView.status === 'waiting-release' ? 'ai.ide.waitingRelease'
            : selectedView.status === 'detached' ? 'ai.ide.viewOwnedByOther' : 'ai.ide.viewGone')}</span>
          <Button variant="secondary" size="compact" disabled={!onOpenNewView} onClick={onOpenNewView}
            data-testid="ide-open-new-view-btn">{t('ai.ide.openNewView')}</Button>
        </div>
      )}
      {selectedView != null
      && selectedView.entryUrl != null
      && viewBusy ? (
        <div className="ide-panel-warning-banner" role="status" data-testid="ide-rebinding">
          {t('ai.ide.reconciling')}
        </div>
      ) : null}
      {capabilityDisabled || selectedView?.status === 'error' ? (
        <div className="ide-panel-error-banner" role="alert" data-testid={capabilityDisabled ? 'ide-capability-disabled' : 'ide-error-banner'}>
          <span>
            {capabilityDisabled ? t(capabilityAction == null ? 'ai.ide.capabilityDisabledShared' : 'ai.ide.capabilityDisabled') : claimError === 'IDE_CLOSING'
              ? t('ai.ide.cleanupPending')
              : claimError === 'CHAT_SPACE_ACCESS_REVOKED'
                  ? t('ai.ide.chatSpaceAccessRevoked')
                  : claimError === 'IDE_ORIGIN_UNAVAILABLE'
                    ? t('ai.ide.originUnavailable')
                    : claimError || t('ai.ide.error')}
          </span>
          {capabilityDisabled ? capabilityAction : (
            <Button
              variant="secondary"
              size="compact"
              onClick={() => {
                if (selectedEnvironmentId != null) {
                  onRetryClaim(selectedEnvironmentId)
                }
              }}
              data-testid="ide-retry-claim-btn"
            >
              {t('ai.ide.retryClaim')}
            </Button>
          )}
        </div>
      ) : null}
      {selectedView != null && selectedView.status === 'ready' && selectedView.workbenchReady && selectedView.cookieStatus === 'expired' ? (
        <div className="ide-panel-error-banner" role="alert" data-testid="ide-cookie-expired">
          <span>{t('ai.ide.cookieExpired')}</span>
          <Button
            variant="secondary"
            size="compact"
            onClick={() => onRetryClaim(selectedView.viewId)}
            data-testid="ide-reenter-btn"
          >
            {t('ai.ide.reenter')}
          </Button>
        </div>
      ) : null}
      {selectedView?.status === 'ready' && selectedView.workbenchReady
        && (selectedView.cookieStatus === 'unavailable' || selectedView.cookieStatus === 'probe-error') ? (
        <div className="ide-panel-warning-banner" role="status" data-testid={`ide-cookie-${selectedView.cookieStatus}`}>
          <span>{t(selectedView.cookieStatus === 'unavailable' ? 'ai.ide.cookieUnavailable' : 'ai.ide.cookieProbeError')}</span>
          <Button
            variant="secondary"
            size="compact"
            onClick={() => onReprobeSession(selectedView.viewId)}
            data-testid="ide-reprobe-session-btn"
          >
            {t('ai.ide.retryClaim')}
          </Button>
        </div>
      ) : null}
      {selectedView?.closeError ? (
        <div className="ide-panel-error-banner" role="alert" data-testid="ide-close-error">
          <span>{commandMessage(selectedView.closeError, 'ai.ide.error')}</span>
          <Button
            variant="secondary"
            size="compact"
            onClick={() => onDismissCloseError(selectedView.viewId)}
          >
            {t('ai.ide.dismiss')}
          </Button>
        </div>
      ) : null}
      {terminalError ? (
        <div className="ide-panel-terminal-error" role="alert" data-testid="ide-terminal-error">
          {commandMessage(terminalError, 'ai.ide.terminalFailed')}
        </div>
      ) : null}
    </>
  )
}
