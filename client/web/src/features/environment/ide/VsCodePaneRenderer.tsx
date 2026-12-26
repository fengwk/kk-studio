import { useContext, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useAccount } from '@/features/account/account-context'
import { IDE_CAPABILITY_DISABLED } from './ide-failure'
import { DaemonUpgradeButton } from '@/features/environment/DaemonUpgradeButton'
import { environmentCapabilityState } from '@/features/environment/environment-capabilities'
import { create, toBinary } from '@bufbuild/protobuf'
import { daemonConnections, RegrantRequiredError } from '@/platform/mux/daemon-connections'
import { useApplicationEvents } from '@/platform/app-events'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { IdeDataOpenSchema } from '@/shared/api/generated/ide_pb'
import type { PaneRendererProps } from '@/features/chat-space/pane-target'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { useIdeWorkspace, type VsCodeTarget } from './ide-workspace-context'
import { IdePaneCloseContext } from './ide-pane-close'
import { IdePanelStatusBanners } from './IdePanelStatusBanners'
import { computeIdeWorkbenchStage, formatVsCodePaneTitle, isSameBinding, type IdeViewState } from './ide-view-state'
import { isIdeDirectory } from './ide-session-state'
import { startIdeDataBridge, type IdeDataBinding } from './ide-data-bridge'
import { hasExactKeys, isRecord } from '@/shared/lib/value'
import './vscode-pane.css'

const COMMAND_MESSAGES: Record<string, TranslationKey> = {
  'view-not-ready': 'ai.ide.viewNotReady',
  'directory-result-unknown': 'ai.ide.commandResultUnknown',
  'directory-failed': 'ai.ide.changeDirectoryFailed',
  'binding-changed': 'ai.ide.bindingChanged',
  'close-result-unknown': 'ai.ide.commandResultUnknown',
  'close-control-unavailable': 'ai.ide.closeControlUnavailable',
  'close-failed': 'ai.ide.error',
}

export function VsCodePaneRenderer(props: PaneRendererProps<VsCodeTarget>) {
  return <Workbench key={`${props.target.environmentId}:${props.target.viewId}`} {...props} />
}

function Workbench({ target, open, replace, onTitleChange }: PaneRendererProps<VsCodeTarget>) {
  const { t } = useI18n()
  const ide = useIdeWorkspace()
  const { user } = useAccount()
  const events = useApplicationEvents()
  const closeHost = useContext(IdePaneCloseContext)
  const { viewId, environmentId } = target
  const view = ide.views[viewId]
  const environment = ide.environments.find(({ id }) => id === environmentId)
  const isOwner = environment != null && environment.ownerId === user?.id
  const ideCapability = environment == null ? 'unknown' : environmentCapabilityState(environment, 'ide')
  const capabilityDisabled = ideCapability === 'unavailable'
  const host = useRef<HTMLDivElement>(null)
  const frame = useRef<HTMLIFrameElement>(null)
  const regrantAttempt = useRef<string | undefined>(undefined)
  const resumeFrame = useRef<(() => void) | null>(null)
  const resumeBridge = useRef<(() => void) | null>(null)
  const activeBridge = useRef<{
    key: string
    iframeWindow: Window
    events: typeof events
    stop: () => void
  } | null>(null)
  const latest = useRef(ide)
  const latestOpen = useRef(open)
  const latestOnTitleChange = useRef(onTitleChange)
  const closeDecision = useRef<((discard: boolean) => void) | null>(null)
  const commandPending = useRef(false)
  const [force, setForce] = useState<{ view: IdeViewState; unavailable: boolean } | null>(null)
  const [directoryError, setDirectoryError] = useState<{ view: IdeViewState; message?: string } | null>(null)
  useLayoutEffect(() => {
    latest.current = ide
    latestOpen.current = open
    latestOnTitleChange.current = onTitleChange
  }, [ide, open, onTitleChange])
  const paneTitle = formatVsCodePaneTitle(environment?.name, view?.directory)
  useLayoutEffect(() => {
    latestOnTitleChange.current?.(paneTitle)
  }, [paneTitle])
  useLayoutEffect(() => () => {
    latestOnTitleChange.current?.(undefined)
  }, [])
  const bindingStatus = view?.status
  const bindingEntryUrl = view?.entryUrl
  const bindingEpoch = view?.bindingEpoch
  const bindingDaemonInstanceId = view?.daemonInstanceId
  const bindingDaemonPublicKey = view?.daemonPublicKey
  const bindingP2pKey = view?.p2p ? JSON.stringify(view.p2p.stunUrls) : null
  useEffect(() => {
    const element = host.current!
    resumeBridge.current?.()
    resumeBridge.current = null
    const stopBridge = () => {
      activeBridge.current?.stop()
      activeBridge.current = null
    }
    const iframe = frame.current
    const iframeWindow = iframe?.contentWindow ?? null
    let ideOrigin: string | undefined
    if (bindingEntryUrl != null) {
      try {
        const parsed = new URL(bindingEntryUrl)
        if (parsed.protocol === 'http:' || parsed.protocol === 'https:') ideOrigin = parsed.origin
      } catch { /* Ignore non-HTTP entry URLs such as about:blank. */ }
    }
    const hasReadyBinding = bindingStatus === 'ready' && bindingEntryUrl != null && ideOrigin != null
      && bindingEpoch != null && bindingDaemonInstanceId != null && bindingDaemonPublicKey != null
    const bridgeKey = iframeWindow == null || ideOrigin == null || bindingEntryUrl == null
      ? null
      : hasReadyBinding
        ? JSON.stringify(['ready', environmentId, viewId, bindingEntryUrl, bindingEpoch, bindingDaemonInstanceId, bindingDaemonPublicKey, bindingP2pKey])
        : JSON.stringify(['unavailable', environmentId, viewId, bindingEntryUrl])

    if (bridgeKey == null || iframe == null || iframeWindow == null || ideOrigin == null || bindingEntryUrl == null) {
      stopBridge()
      return
    }
    if (
      activeBridge.current == null
      || activeBridge.current.key !== bridgeKey
      || activeBridge.current.iframeWindow !== iframeWindow
      || activeBridge.current.events !== events
    ) {
      stopBridge()
      const boundIframe = iframe
      const boundOrigin = ideOrigin
      const isBoundFrame = (source: MessageEventSource | null, origin: string) =>
        boundIframe.isConnected && boundIframe.contentWindow === iframeWindow && source === iframeWindow && origin === boundOrigin
      if (hasReadyBinding) {
        const authorized: IdeDataBinding = {
          iframeWindow,
          ideOrigin: boundOrigin,
          environmentId,
          viewId,
          bindingEpoch,
          daemonTarget: {
            environmentId,
            daemonInstanceId: bindingDaemonInstanceId,
            daemonPublicKey: bindingDaemonPublicKey,
            p2p: bindingP2pKey == null ? null : { stunUrls: JSON.parse(bindingP2pKey) as string[] },
          },
        }
        const getBinding = () => {
          const current = latest.current.viewsRef?.current[viewId] ?? latest.current.views[viewId]
          // React 19 <Activity mode="hidden"> detaches refs while keeping the DOM iframe mounted;
          // check the captured iframe element's live DOM/contentWindow state instead of frame.current.
          if (!boundIframe.isConnected || boundIframe.contentWindow !== authorized.iframeWindow || current?.status !== 'ready'
            || current.entryUrl !== bindingEntryUrl || current.bindingEpoch !== authorized.bindingEpoch
            || current.daemonInstanceId !== bindingDaemonInstanceId) return undefined
          return authorized
        }
        const stop = startIdeDataBridge(window, getBinding, async (activeBinding, options, signal) => {
          if (activeBinding.daemonTarget == null) throw new Error('IDE connection target is unavailable')
          const params = toBinary(EndToEndOpenSchema, create(EndToEndOpenSchema, {
            reference: activeBinding.viewId,
            bindingEpoch: BigInt(activeBinding.bindingEpoch),
            params: toBinary(IdeDataOpenSchema, create(IdeDataOpenSchema, {
              reconnectionToken: options.reconnectionToken,
              reconnect: options.reconnect,
            })),
          }))
          const bindingId = `${viewId}:${bindingDaemonInstanceId}:${activeBinding.bindingEpoch}`
          try {
            const opened = await daemonConnections.openStream(activeBinding.daemonTarget, 'ide-data', params, 1, signal, events)
            void opened.stream.accepted.then(() => {
              if (!signal.aborted && regrantAttempt.current === bindingId) regrantAttempt.current = undefined
            }, () => {})
            return opened
          } catch (error) {
            if (!signal.aborted && error instanceof RegrantRequiredError && regrantAttempt.current !== bindingId && getBinding()) {
              regrantAttempt.current = bindingId
              latest.current.retryClaim(viewId)
            }
            throw error
          }
        }, daemonConnections, isBoundFrame)
        activeBridge.current = { key: bridgeKey, iframeWindow, events, stop }
      } else {
        // Keep a bound-frame rejector active while reconciling so VS Code reconnects fail fast
        // instead of hanging until the 15s StudioSocket timeout.
        const stop = startIdeDataBridge(
          window,
          () => undefined,
          () => Promise.reject(new Error('IDE binding is temporarily unavailable')),
          undefined,
          isBoundFrame,
        )
        activeBridge.current = { key: bridgeKey, iframeWindow, events, stop }
      }
    }
    return () => {
      if (!element.isConnected) {
        stopBridge()
        return
      }
      // A hidden Activity disconnects effects without unmounting the iframe. Keep live streams
      // intact across tab switches, and tear down immediately if the DOM is actually removed.
      const observer = new MutationObserver(() => {
        if (!element.isConnected) {
          observer.disconnect()
          resumeBridge.current = null
          stopBridge()
        }
      })
      observer.observe(element.ownerDocument, { subtree: true, childList: true })
      resumeBridge.current = () => observer.disconnect()
    }
  }, [environmentId, viewId, bindingStatus, bindingEntryUrl, bindingEpoch, bindingDaemonInstanceId, bindingDaemonPublicKey, bindingP2pKey, events])

  useEffect(() => {
    if (capabilityDisabled) return
    let mounted = true
    queueMicrotask(() => { if (mounted) latest.current.ensureTarget(target) })
    return () => { mounted = false }
  }, [target, ide.sessionStatus, capabilityDisabled])
  useEffect(() => {
    const element = host.current!
    resumeFrame.current?.()
    resumeFrame.current = null
    let hidden = false
    let deferredReady: (() => void) | undefined
    function onReady(event: MessageEvent) {
      const message: unknown = event.data
      if (!isRecord(message)
        || message.type !== 'kk-studio.ide.workbench-ready' || message.viewId !== viewId
        || typeof message.bindingEpoch !== 'string' || !hasExactKeys(message, ['type', 'viewId', 'bindingEpoch'])) return
      const iframe = element.querySelector('iframe')
      const url = iframe?.getAttribute('src')
      const binding = latest.current.viewsRef?.current[viewId] ?? latest.current.views[viewId]
      if (!iframe?.contentWindow || event.source !== iframe.contentWindow
        || url == null || binding?.entryUrl !== url || binding.bindingEpoch !== message.bindingEpoch) return
      let expectedOrigin: string
      try {
        const parsed = new URL(url)
        if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return
        expectedOrigin = parsed.origin
      } catch {
        return
      }
      if (event.origin !== expectedOrigin) return
      const epoch = message.bindingEpoch
      const ready = () => {
        const current = latest.current.viewsRef?.current[viewId] ?? latest.current.views[viewId]
        if (current?.status === 'ready' && current.environmentId === environmentId && !current.closeInFlight
          && current.entryUrl === url && current.bindingEpoch === epoch) {
          latest.current.handleWorkbenchReady(viewId, url, epoch)
        }
      }
      if (hidden) deferredReady = ready
      else ready()
    }
    window.addEventListener('message', onReady)
    const stopListening = () => window.removeEventListener('message', onReady)
    const release = () => {
      stopListening()
      latest.current.releaseFrame(viewId)
    }
    return () => {
      closeDecision.current?.(false)
      if (!element.isConnected) {
        release()
        return
      }
      // A hidden Activity disconnects effects, not DOM. Defer readiness until reveal
      // and watch for actual removal; React won't run this cleanup again on hidden deletion.
      hidden = true
      const observer = new MutationObserver(() => {
        if (!element.isConnected) {
          observer.disconnect()
          release()
        }
      })
      observer.observe(element.ownerDocument, { subtree: true, childList: true })
      resumeFrame.current = () => {
        observer.disconnect()
        stopListening()
        deferredReady?.()
      }
    }
  }, [environmentId, viewId])

  function commandMessage(code: string | undefined, fallback: TranslationKey) {
    return code == null ? t(fallback) : COMMAND_MESSAGES[code] ? t(COMMAND_MESSAGES[code]) : code
  }

  function completeDecision(discard: boolean) {
    closeDecision.current?.(discard)
    closeDecision.current = null
    setForce(null)
  }

  const forceStillValid = force != null && isSameBinding(view, force.view)
  useEffect(() => {
    if (force != null && !forceStillValid) completeDecision(false)
  }, [force, forceStillValid])

  useLayoutEffect(() => {
    const readView = () => latest.current.viewsRef?.current[viewId] ?? latest.current.views[viewId]
    async function close(): Promise<boolean> {
      const binding = readView()
      if (binding == null) return true
      if (commandPending.current) return false
      commandPending.current = true
      try {
        const result = await latest.current.closeEnvironment(viewId, false)
        if (result.ok || !result.requiresForceConfirmation || !isSameBinding(readView(), binding)) {
          return result.ok
        }
        const discard = await new Promise<boolean>((resolve) => {
          closeDecision.current = resolve
          setForce({ view: binding, unavailable: result.message === 'close-control-unavailable' })
        })
        if (!discard || !isSameBinding(readView(), binding)) return false
        return (await latest.current.closeEnvironment(viewId, true)).ok
      } finally {
        commandPending.current = false
      }
    }
    const unregister = closeHost?.register(viewId, close)
    function onMessage(event: MessageEvent) {
      const message: unknown = event.data
      if (commandPending.current || !isRecord(message) || message.type !== 'kk-studio.ide.native-action') return
      const binding = readView()
      if (
        binding?.status !== 'ready'
        || binding.environmentId !== environmentId
        || binding.closeInFlight
        || binding.entryUrl == null
        || typeof binding.bindingEpoch !== 'string'
        || frame.current?.getAttribute('src') !== binding.entryUrl
        || event.origin !== new URL(binding.entryUrl).origin
        || frame.current?.contentWindow == null
        || event.source !== frame.current.contentWindow
      ) {
        return
      }
      if (message.viewId !== viewId || message.bindingEpoch !== binding.bindingEpoch) return
      const keys = message.action === 'open-folder'
        ? ['type', 'viewId', 'bindingEpoch', 'action', 'directory'] : ['type', 'viewId', 'bindingEpoch', 'action']
      if (!hasExactKeys(message, keys)) return
      if (message.action === 'open-folder' && isIdeDirectory(message.directory)) {
        commandPending.current = true
        setDirectoryError(null)
        void latest.current.changeDirectory(viewId, message.directory).then((result) => {
          if (!result.ok && isSameBinding(readView(), binding)) {
            setDirectoryError({ view: binding, message: result.message })
          }
        }).finally(() => { commandPending.current = false })
      } else if (message.action === 'new-window') {
        const next = latest.current.resolveTarget(environmentId)
        if (next != null) {
          latestOpen.current(next)
        }
      } else if (message.action === 'close-workspace') {
        void close().then((ok) => { if (ok) closeHost?.remove(viewId) })
      }
    }
    window.addEventListener('message', onMessage)
    return () => { unregister?.(); window.removeEventListener('message', onMessage) }
  }, [closeHost, viewId, environmentId])

  const entryUrl = view?.entryUrl
  const busy = view?.status === 'reconciling' || view?.status === 'binding'
  const iframeLoaded = entryUrl != null && Boolean(view?.iframeLoaded)
  const workbenchReady = entryUrl != null && Boolean(view?.workbenchReady)
  const interactive = workbenchReady && view?.status === 'ready'
  useLayoutEffect(() => {
    const iframe = frame.current
    if (iframe == null) return
    // JSX starts the frame inert; only an active layout effect may enable input.
    iframe.toggleAttribute('inert', !interactive)
    return () => {
      // Activity disconnects layout effects before hiding the workspace. The frame and
      // its focused editor can outlive that transition, so block input before it is hidden.
      iframe.setAttribute('inert', '')
      if (iframe.ownerDocument.activeElement === iframe) iframe.blur()
    }
  }, [entryUrl, interactive])
  const stage = computeIdeWorkbenchStage(view)
  const overlayFailureKey: TranslationKey | null = entryUrl != null && !workbenchReady
    ? view?.cookieStatus === 'expired'
      ? 'ai.ide.cookieExpired'
      : view?.cookieStatus === 'unavailable'
        ? 'ai.ide.cookieUnavailable'
        : view?.cookieStatus === 'probe-error'
          ? 'ai.ide.cookieProbeError'
          : view?.workbenchError === 'workbench-timeout'
            ? 'ai.ide.workbenchTimeout'
            : view?.workbenchError === 'iframe-error'
              ? 'ai.ide.workbenchLoadFailed'
              : null
    : null
  const showLoading = (busy && entryUrl == null) || (entryUrl != null && !workbenchReady)
  return (
    <div className="vscode-pane" ref={host}>
      {window.isSecureContext === false && (
        <div className="ide-panel-warning-banner" role="note" data-testid="ide-insecure-context-hint">
          {t('ai.ide.insecureContextHint')}
        </div>
      )}
      <IdePanelStatusBanners
        storageUnavailable={ide.storageUnavailable}
        recoveryError={ide.recoveryError}
        sessionStatus={ide.sessionStatus}
        connectionState={ide.connectionState}
        selectedView={view ?? null}
        viewBusy={busy}
        claimError={capabilityDisabled ? IDE_CAPABILITY_DISABLED : view?.errorMessage}
        capabilityAction={capabilityDisabled && isOwner && environment ? <DaemonUpgradeButton environmentId={environmentId} name={environment.name} /> : undefined}
        onOpenNewView={environment?.status === 'READY' ? () => {
          const next = latest.current.resolveTarget(environmentId, view?.status === 'waiting-release' ? view.directory : undefined)
          if (next != null) {
            replace(next)
          }
        } : undefined}
        onRetryClaim={() => ide.retryClaim(viewId)}
        onReprobeSession={(id) => ide.reprobeSession(id)}
        onDismissCloseError={ide.dismissCloseError}
        commandMessage={commandMessage}
      />
      {directoryError != null && isSameBinding(view, directoryError.view) && (
        <div className="ide-panel-error-banner" role="alert">
          {commandMessage(directoryError.message, 'ai.ide.changeDirectoryFailed')}
          <Button variant="secondary" size="compact" onClick={() => setDirectoryError(null)}>{t('ai.ide.dismiss')}</Button>
        </div>
      )}
      <div className="vscode-workbench" data-ide-stage={stage}>
        {entryUrl != null && (
          <iframe
            ref={frame}
            data-testid="ide-iframe"
            data-ide-view={viewId}
            data-loaded={iframeLoaded ? 'true' : undefined}
            data-ready={interactive ? 'true' : undefined}
            inert
            title={paneTitle}
            src={entryUrl}
            sandbox="allow-scripts allow-same-origin allow-forms allow-popups allow-downloads allow-modals"
            allow="clipboard-read; clipboard-write"
            onLoad={() => {
              if (entryUrl === 'about:blank' || frame.current?.getAttribute('src') !== entryUrl) {
                return
              }
              ide.handleIframeLoaded(viewId, entryUrl)
            }}
            onError={() => ide.handleIframeError(viewId, entryUrl)}
          />
        )}
        {showLoading && (
          overlayFailureKey != null ? (
            <div className="vscode-loading vscode-loading-failed" role="alert" data-testid="ide-workbench-error">
              <span>{t(overlayFailureKey)}</span>
              <Button
                variant="secondary"
                size="compact"
                data-testid="ide-workbench-retry-btn"
                onClick={() => {
                  if (view?.cookieStatus === 'unavailable' || view?.cookieStatus === 'probe-error') {
                    ide.reprobeSession(viewId)
                  } else {
                    ide.retryClaim(viewId)
                  }
                }}
              >
                {t(view?.cookieStatus === 'expired' ? 'ai.ide.reenter' : 'ai.ide.retryClaim')}
              </Button>
            </div>
          ) : (
            <LoadingIndicator
              className="vscode-loading"
              label={t(iframeLoaded ? 'ai.ide.initializingWorkbench' : entryUrl != null ? 'ai.ide.loadingDocument' : 'ai.ide.loading')}
            />
          )
        )}
      </div>
      {forceStillValid && (
        <ConfirmActionModal
          modal={{
            title: t('ai.ide.forceCloseTitle'),
            description: t(force.unavailable ? 'ai.ide.forceCloseControlUnavailableMessage' : 'ai.ide.forceCloseUnknownMessage'),
            confirmLabel: t('ai.ide.discardAndClose'),
            tone: 'danger',
            onConfirm: () => completeDecision(true),
          }}
          pending={false}
          onClose={() => completeDecision(false)}
        />
      )}
    </div>
  )
}
