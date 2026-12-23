import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { RefreshCw } from 'lucide-react'
import type { IdePaneLocation } from '@/features/chat-space/pane-target'
import type { EnvironmentIdeManagedWindowDTO } from '@/shared/api/generated/contracts'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { Select } from '@/shared/ui/controls/Select'
import type { SelectOption } from '@/shared/ui/controls/select-option'
import { Badge } from '@/shared/ui/data/Badge'
import { Mono } from '@/shared/ui/data/Mono'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import {
  ENVIRONMENT_STATUS_LABEL_KEY,
  environmentDisplayStatus,
} from '@/features/environment/environment-utils'
import { ideFailureReason, safeIdeError } from '@/features/environment/ide/ide-failure'
import { useIdeWorkspace } from '@/features/environment/ide/ide-workspace-context'
import {
  classifyInventoryView,
  listEnvironmentIdeViews,
} from '@/features/environment/ide/ide-views-inventory'
import './ide-views-dialog.css'

const CLOSE_ERROR_MESSAGES: Record<string, TranslationKey> = {
  'view-not-ready': 'ai.ide.viewNotReady',
  'binding-changed': 'ai.ide.bindingChanged',
  'close-result-unknown': 'ai.ide.commandResultUnknown',
  'close-control-unavailable': 'ai.ide.closeControlUnavailable',
  'close-failed': 'ai.environment.ide.inventory.closeFailed',
}

export interface IdeViewsDialogProps {
  paneLocation?: IdePaneLocation
  initialEnvironmentId?: string
  onResumeView: (environmentId: string, viewId: string, anchor: HTMLButtonElement) => void
  onClose: () => void
}

function defaultEnvironmentId(
  environments: ReturnType<typeof useIdeWorkspace>['environments'],
  preferred?: string,
): string {
  if (preferred && environments.some((env) => env.id === preferred)) {
    return preferred
  }
  const ready = environments.find((env) => environmentDisplayStatus(env) === 'READY')
  return ready?.id ?? environments[0]?.id ?? ''
}

export function IdeViewsDialog({
  initialEnvironmentId,
  paneLocation,
  onResumeView,
  onClose,
}: IdeViewsDialogProps) {
  const { t } = useI18n()
  const ide = useIdeWorkspace()
  const { environments } = ide
  const localViews = useMemo(() => ide.views ?? {}, [ide.views])

  const [selectedEnvironmentId, setSelectedEnvironmentId] = useState<string>(() =>
    defaultEnvironmentId(environments, initialEnvironmentId),
  )
  const effectiveEnvironmentId = useMemo(
    () =>
      environments.some((env) => env.id === selectedEnvironmentId)
        ? selectedEnvironmentId
        : defaultEnvironmentId(environments, initialEnvironmentId),
    [environments, initialEnvironmentId, selectedEnvironmentId],
  )

  const [items, setItems] = useState<EnvironmentIdeManagedWindowDTO[] | null>(null)
  const [loading, setLoading] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [reloadToken, setReloadToken] = useState(0)
  const [closingViewId, setClosingViewId] = useState<string | null>(null)
  const [actionErrorByView, setActionErrorByView] = useState<Record<string, string>>({})

  const mountedRef = useRef(true)
  const requestSeqRef = useRef(0)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])

  const formatCloseError = useCallback(
    (code: string): string => {
      const key = CLOSE_ERROR_MESSAGES[code]
      return key ? t(key) : code
    },
    [t],
  )

  const formatLoadError = useCallback(
    (error: unknown): string => {
      if (ideFailureReason(error) === 'DAEMON_NOT_READY') {
        return t('ai.ide.waitingReady')
      }
      const message = safeIdeError(error)
      return message || t('ai.environment.ide.inventory.loadFailed')
    },
    [t],
  )

  useEffect(() => {
    if (!effectiveEnvironmentId) {
      return
    }
    const seq = ++requestSeqRef.current
    const controller = new AbortController()
    setLoading(true)
    setLoadError(null)

    void listEnvironmentIdeViews(effectiveEnvironmentId, controller.signal)
      .then((result) => {
        if (controller.signal.aborted || !mountedRef.current || requestSeqRef.current !== seq) {
          return
        }
        setItems(result)
        setLoading(false)
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted || !mountedRef.current || requestSeqRef.current !== seq) {
          return
        }
        setLoadError(formatLoadError(error))
        setLoading(false)
      })

    return () => {
      controller.abort()
    }
  }, [effectiveEnvironmentId, formatLoadError, reloadToken])

  const environmentOptions: SelectOption[] = useMemo(
    () =>
      environments.map((env) => {
        const status = environmentDisplayStatus(env)
        const label =
          status === 'READY'
            ? env.name
            : `${env.name} (${t(ENVIRONMENT_STATUS_LABEL_KEY[status])})`
        return { value: env.id, label }
      }),
    [environments, t],
  )

  const classifiedItems = useMemo(
    () =>
      (items ?? []).map((item) =>
        classifyInventoryView(item, effectiveEnvironmentId, localViews),
      ),
    [effectiveEnvironmentId, items, localViews],
  )

  function handleEnvironmentChange(nextEnvironmentId: string) {
    if (nextEnvironmentId === effectiveEnvironmentId) {
      return
    }
    setSelectedEnvironmentId(nextEnvironmentId)
    setItems(null)
    setLoadError(null)
    setActionErrorByView({})
  }

  function handleRefresh() {
    if (!effectiveEnvironmentId || loading) {
      return
    }
    setReloadToken((token) => token + 1)
  }

  function clearCloseFeedback(viewId: string) {
    setActionErrorByView((current) => {
      if (!(viewId in current)) {
        return current
      }
      const next = { ...current }
      delete next[viewId]
      return next
    })
    ide.dismissCloseError?.(viewId)
  }

  async function handleNormalClose(viewId: string) {
    if (!ide.closeEnvironment || closingViewId != null) {
      return
    }
    clearCloseFeedback(viewId)
    setClosingViewId(viewId)
    try {
      const result = await ide.closeEnvironment(viewId, false)
      if (!mountedRef.current) {
        return
      }
      if (result.ok) {
        setReloadToken((token) => token + 1)
      } else if (result.message) {
        const message = result.message
        setActionErrorByView((current) => ({ ...current, [viewId]: message }))
      }
    } catch (error: unknown) {
      if (mountedRef.current) {
        const message = safeIdeError(error) || 'close-failed'
        setActionErrorByView((current) => ({ ...current, [viewId]: message }))
      }
    } finally {
      if (mountedRef.current) {
        setClosingViewId(null)
      }
    }
  }

  return (
    <Dialog
      className="ide-views-dialog modal-touch-target"
      title={t('ai.environment.ide.inventory.title')}
      onClose={onClose}
    >
      <div className="modal-body ide-views-dialog__body">
        <div className="ide-views-dialog__toolbar">
          <Select
            className="ide-views-dialog__select"
            aria-label={t('ai.environment.ide.inventory.selectEnvironment')}
            value={effectiveEnvironmentId}
            options={environmentOptions}
            disabled={environments.length === 0}
            onChange={handleEnvironmentChange}
          />
          <Button
            className="ide-views-dialog__refresh"
            variant="secondary"
            size="compact"
            loading={loading && items != null}
            disabled={!effectiveEnvironmentId || loading}
            onClick={handleRefresh}
          >
            <RefreshCw size={14} aria-hidden="true" />
            <span>{t('ai.environment.ide.inventory.refresh')}</span>
          </Button>
        </div>

        {!effectiveEnvironmentId ? (
          <StateBlock title={t('ai.environment.ide.inventory.noEnvironment')} />
        ) : loading && items == null ? (
          <LoadingIndicator label={t('ai.environment.ide.inventory.loading')} />
        ) : loadError != null && items == null ? (
          <StateBlock
            tone="danger"
            title={loadError}
            action={(
              <Button variant="secondary" size="compact" onClick={handleRefresh}>
                {t('shared.retry')}
              </Button>
            )}
          />
        ) : (
          <>
            {loadError != null && (
              <div className="ide-views-item__error" role="alert">
                <span>{loadError}</span>
                <Button variant="secondary" size="compact" onClick={handleRefresh}>
                  {t('shared.retry')}
                </Button>
              </div>
            )}
            {classifiedItems.length === 0 ? (
              <StateBlock title={t('ai.environment.ide.inventory.empty')} />
            ) : (
              <ul
                className="ide-views-list"
                aria-label={t('ai.environment.ide.inventory.listLabel')}
              >
                {classifiedItems.map(({
                  item,
                  ownership,
                  localView,
                  canRetry,
                  canResume,
                  canNormalClose,
                }) => {
                  const pane = paneLocation?.(effectiveEnvironmentId, item.viewId)
                  const rowClosing =
                    Boolean(localView?.closeInFlight) || closingViewId === item.viewId
                  const closeFeedback = localView?.closeError ?? actionErrorByView[item.viewId]
                  const hasDirectory = item.directoryName != null

                  return (
                    <li
                      key={item.viewId}
                      className="ide-views-item"
                      data-view-id={item.viewId}
                    >
                      <div className="ide-views-item__header">
                        <span
                          className={`ide-views-item__dir${hasDirectory ? '' : ' is-empty'}`}
                          title={item.directoryName ?? undefined}
                        >
                          {hasDirectory
                            ? item.directoryName
                            : t('ai.environment.ide.inventory.noDirectory')}
                        </span>
                        <div className="ide-views-item__badges">
                          <Badge tone={item.state === 'OPEN' ? 'success' : 'warning'}>
                            {t(
                              item.state === 'OPEN'
                                ? 'ai.environment.ide.inventory.stateOpen'
                                : 'ai.environment.ide.inventory.stateClosing',
                            )}
                          </Badge>
                          <Badge tone={ownership === 'current-tab' ? 'accent' : 'neutral'}>
                            {t(
                              ownership === 'current-tab'
                                ? 'ai.environment.ide.inventory.currentTab'
                                : 'ai.environment.ide.inventory.otherTab',
                            )}
                          </Badge>
                        </div>
                      </div>

                      <div className="ide-views-item__meta">
                        <Mono className="ide-views-item__id">{item.viewId}</Mono>
                      </div>

                      {item.releaseDeferred && (
                        <div className="ide-views-item__deferred" role="status">
                          <Badge tone="warning">
                            {t('ai.environment.ide.inventory.releaseDeferredBadge')}
                          </Badge>
                          <span>
                            {t('ai.environment.ide.inventory.releaseDeferredReason')}
                          </span>
                        </div>
                      )}

                      {localView?.status === 'waiting-release' && (
                        <p className="ide-views-item__notice" role="status">{t('ai.ide.waitingRelease')}</p>
                      )}
                      {ownership === 'current-tab'
                        && localView?.status === 'error'
                        && localView.errorMessage && (
                        <div className="ide-views-item__error" role="alert">
                          <span>
                            {localView.errorMessage === 'IDE_CLOSING'
                              ? t('ai.ide.cleanupPending')
                              : localView.errorMessage === 'CHAT_SPACE_ACCESS_REVOKED'
                                  ? t('ai.ide.chatSpaceAccessRevoked')
                                  : localView.errorMessage}
                          </span>
                        </div>
                      )}

                      {ownership === 'current-tab' && closeFeedback != null && (
                        <div className="ide-views-item__error" role="alert">
                          <span>{formatCloseError(closeFeedback)}</span>
                          <Button
                            variant="secondary"
                            size="compact"
                            onClick={() => clearCloseFeedback(item.viewId)}
                          >
                            {t('ai.ide.dismiss')}
                          </Button>
                        </div>
                      )}

                      {ownership === 'other-tab' ? (
                        <p className="ide-views-item__notice">
                          {t('ai.environment.ide.inventory.otherTabNotice')}
                        </p>
                      ) : (
                        (canRetry || canResume || canNormalClose) && (
                          <div className="ide-views-item__actions">
                            {canRetry && (
                              <Button
                                variant="secondary"
                                size="compact"
                                disabled={rowClosing}
                                onClick={() => ide.retryClaim?.(item.viewId)}
                              >
                                {t('ai.ide.retryClaim')}
                              </Button>
                            )}
                            {canResume && pane !== 'current' && (
                              <Button
                                variant="secondary"
                                size="compact"
                                disabled={rowClosing}
                                onClick={(event) =>
                                  onResumeView(
                                    effectiveEnvironmentId,
                                    item.viewId,
                                    event.currentTarget,
                                  )
                                }
                              >
                                {t(pane === 'other' ? 'ai.environment.ide.inventory.locate' : 'ai.environment.ide.inventory.resume')}
                              </Button>
                            )}
                            {canNormalClose && (
                              <Button
                                variant="secondary"
                                danger
                                size="compact"
                                loading={rowClosing}
                                disabled={
                                  closingViewId != null && closingViewId !== item.viewId
                                }
                                onClick={() => void handleNormalClose(item.viewId)}
                              >
                                {t('ai.environment.ide.inventory.normalClose')}
                              </Button>
                            )}
                          </div>
                        )
                      )}
                    </li>
                  )
                })}
              </ul>
            )}
          </>
        )}
      </div>
    </Dialog>
  )
}
