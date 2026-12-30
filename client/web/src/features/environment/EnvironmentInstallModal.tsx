import { useCallback, useEffect, useRef, useState } from 'react'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { CopyTextButton } from '@/shared/ui/controls/CopyTextButton'
import { Select } from '@/shared/ui/controls/Select'
import { Toast } from '@/shared/ui/feedback/Toast'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useI18n } from '@/shared/i18n'
import { copyTextToClipboard } from '@/shared/lib/clipboard'
import { isConflictError } from '@/shared/api/client'
import { presentConflict, type ConflictPresentation } from '@/shared/conflict/conflict-presenter'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { environmentService } from '@/features/environment/environment-service'
import {
  INSTALL_OPERATING_SYSTEMS,
  detectInstallOS,
  generateInstallCommand,
  generateUninstallCommand,
  type InstallOperatingSystem,
} from './install-command'
import './environment-install.css'
import { isTrustedDaemonOrigin, studioHostOrigin } from './environment-install-origin'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import { getDeploymentId } from '@/shared/deployment-scope'

/** 选择器的操作系统取值来自生成契约；名称只属于界面展示。 */
const OPERATING_SYSTEM_LABELS: Record<InstallOperatingSystem, string> = {
  linux: 'Linux',
  macos: 'macOS',
  windows: 'Windows',
}
const OPERATING_SYSTEM_OPTIONS = INSTALL_OPERATING_SYSTEMS.map((value) => ({
  value,
  label: OPERATING_SYSTEM_LABELS[value],
}))

export interface EnvironmentInstallModalProps {
  environment: EnvironmentDTO
  uninstall?: boolean
  onClose: () => void
}

export function EnvironmentInstallModal({
  environment,
  uninstall = false,
  onClose,
}: EnvironmentInstallModalProps) {
  const { t } = useI18n()
  const [os, setOS] = useState<InstallOperatingSystem>(() => detectInstallOS(navigator.platform))
  const [deleteCardData, setDeleteCardData] = useState(false)
  const [versionRefresh, setVersionRefresh] = useState<{ from: string; to: string } | null>(null)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [feedback, setFeedback] = useState<string | null>(null)
  const [installCommand, setInstallCommand] = useState<{ text: string; expiresAt: number } | null>(null)
  const [conflict, setConflict] = useState<ConflictPresentation | null>(null)
  const active = useRef(true)
  const busy = useRef(false)
  // A manual refresh bridges the conflict until the live card's version changes.
  const expectedVersion = versionRefresh?.from === environment.version
    ? versionRefresh.to
    : environment.version
  const pageOrigin = window.location.origin
  const trustedOrigin = isTrustedDaemonOrigin(pageOrigin)
  const commandOrigin = trustedOrigin
    ? pageOrigin
    : studioHostOrigin(window.location.port)

  useEffect(() => {
    active.current = true
    return () => {
      active.current = false
    }
  }, [])

  const expireCommand = useCallback(() => {
    setInstallCommand(null)
    setFeedback(null)
    setError(t('ai.environment.install.expired'))
  }, [t])

  useEffect(() => {
    if (!installCommand) return
    const timer = window.setTimeout(expireCommand, installCommand.expiresAt - Date.now())
    return () => window.clearTimeout(timer)
  }, [installCommand, expireCommand])

  async function submit(event: React.FormEvent) {
    event.preventDefault()
    if (busy.current) return
    busy.current = true
    setPending(true)
    setError(null)
    setFeedback(null)
    try {
      let command: string
      let expiresAt = Infinity
      if (uninstall) {
        command = generateUninstallCommand(commandOrigin, getDeploymentId(), environment.id, os, deleteCardData)
      } else {
        const issued = await environmentService.createBindCode(environment.id, expectedVersion)
        if (!active.current) return
        expiresAt = issued.expiresAt
        if (Date.now() >= expiresAt) return expireCommand()
        setInstallCommand(null)
        setError(null)
        command = generateInstallCommand(commandOrigin, getDeploymentId(), environment.id, os, issued.code)
        setInstallCommand({ text: command, expiresAt })
      }
      const valid = () => active.current && Date.now() < expiresAt
      const copied = await copyTextToClipboard(command, { shouldFallback: valid })
      if (!valid()) return
      if (copied) {
        setFeedback(t(uninstall ? 'ai.environment.install.uninstallCopied' : 'ai.environment.install.installCopied'))
      } else {
        setError(t(uninstall ? 'ai.environment.install.clipboardFailed' : 'ai.environment.install.useInlineCopy'))
      }
    } catch (err) {
      if (!active.current) return
      if (!uninstall && isConflictError(err)) {
        setConflict(presentConflict(err))
        return
      }
      setError(err instanceof Error ? err.message : String(err))
    } finally {
      busy.current = false
      if (active.current) setPending(false)
    }
  }

  async function refreshVersion() {
    try {
      const fresh = await environmentService.getEnvironment(environment.id)
      if (!active.current) return
      setVersionRefresh({ from: environment.version, to: fresh.version })
      setConflict(null)
    } catch (err) {
      if (!active.current) return
      setConflict(null)
      setError(err instanceof Error ? err.message : String(err))
    }
  }

  const commandLabel = t('ai.environment.install.commandLabel')
  return (
    <Dialog
      className="environment-install-modal modal-touch-target"
      title={t(uninstall ? 'ai.environment.install.uninstallTitle' : 'ai.environment.installOverwrite')}
      pending={pending}
      onClose={onClose}
    >
      <form className="modal-card-form" onSubmit={(event) => void submit(event)}>
        <div className="modal-body">
          <p className="modal-body-text">
            {t(uninstall ? 'ai.environment.install.uninstallNotice' : 'ai.environment.install.notice')}
          </p>
          {!trustedOrigin && (
            <p className="field-help install-origin-warning" role="alert">
              {t(uninstall ? 'ai.environment.install.untrustedUninstallOrigin' : 'ai.environment.install.untrustedOrigin')}
            </p>
          )}
          <div className="form-group">
            <span>{t('ai.environment.install.os')}</span>
            <Select
              aria-label={t('ai.environment.install.os')}
              value={os}
              onChange={(value) => {
                setOS(value as InstallOperatingSystem)
                if (!uninstall) {
                  setInstallCommand(null)
                  setError(null)
                  setFeedback(null)
                }
              }}
              disabled={pending}
              options={OPERATING_SYSTEM_OPTIONS}
            />
          </div>
          {uninstall && (
            <div className="form-group">
              <Checkbox
                checked={deleteCardData}
                onChange={setDeleteCardData}
                disabled={pending}
                label={t('ai.environment.install.deleteCardData')}
              />
              {deleteCardData && (
                <p className="field-help install-origin-warning">
                  {t('ai.environment.install.deleteCardDataWarning')}
                </p>
              )}
            </div>
          )}
          {!uninstall && (
            <div className="install-connection">
              <p className="field-help" role="status">
                {t(environment.status === 'READY' ? 'ai.environment.install.connected' : 'ai.environment.install.waitingForConnection')}
              </p>
              {environment.status === 'READY' && (
                <p className="field-help">{t('ai.environment.install.reinstallWarning')}</p>
              )}
            </div>
          )}
          {installCommand && (
            <div className="install-command" role="group" aria-label={commandLabel}
              onClickCapture={event => {
                // 后台标签页的到期定时器可能被延迟。
                if (Date.now() >= installCommand.expiresAt) {
                  event.stopPropagation()
                  expireCommand()
                }
              }}>
              <textarea aria-label={commandLabel} readOnly rows={5} value={installCommand.text} />
              <CopyTextButton
                source={installCommand.text}
                shouldFallback={() => Date.now() < installCommand.expiresAt}
                label={t('ai.environment.install.copyCommand')}
                copiedLabel={t('shared.copied')}
                failedLabel={t('ai.environment.install.clipboardFailed')}
                disabled={pending}
              />
            </div>
          )}
          {error && <p className="field-error" role="alert">{error}</p>}
        </div>
        <div className="modal-footer">
          <Button variant="secondary" onClick={onClose} disabled={!uninstall && pending}>
            {t('ai.environment.close')}
          </Button>
          <Button type="submit" disabled={pending}>
            {t(uninstall
              ? (trustedOrigin ? 'ai.environment.install.copyUninstall' : 'ai.environment.install.copyStudioHostUninstall')
              : 'ai.environment.install.copyInstall')}
          </Button>
        </div>
      </form>
      {feedback && <Toast message={feedback} onDismiss={() => setFeedback(null)} />}
      <ConflictPresenter
        className="modal-touch-target"
        conflict={conflict}
        onClose={() => setConflict(null)}
        onRefresh={() => {
          void refreshVersion()
        }}
      />
    </Dialog>
  )
}
