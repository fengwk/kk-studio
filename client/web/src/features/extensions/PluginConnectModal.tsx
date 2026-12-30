import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ComponentPropsWithRef } from 'react'
import { ExternalLink } from 'lucide-react'
import { Button } from '@/shared/ui/controls/Button'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { ApiError, request } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import type { PluginAuthStatus, PluginDTO } from '@/shared/api/generated/contracts'

interface PluginConnectModalProps {
  plugin: PluginDTO
  onClose: () => void
  onSuccess: () => void
}

export function PluginConnectModal(props: PluginConnectModalProps) {
  // 换插件即换实例，旧请求的生命周期不能进入新弹层。
  return <PluginConnection key={props.plugin.pluginId} {...props} />
}

function PluginConnection({
  plugin,
  onClose,
  onSuccess,
}: PluginConnectModalProps) {
  const { t } = useI18n()
  const auth = plugin.authKind?.type === 'INTERACTIVE' ? plugin.authKind : null
  const candidates = auth?.regionCandidates ?? []
  const automatic = auth?.automaticCallback === true

  const [selectedRegion, setSelectedRegion] = useState(
    plugin.region && candidates.includes(plugin.region)
      ? plugin.region
      : candidates[0] || '',
  )
  const [authAttemptId, setAuthAttemptId] = useState<string | null>(null)
  const [callbackUrl, setCallbackUrl] = useState('')
  const [awaitReceipt, setAwaitReceipt] = useState(false)
  const [prepareError, setPrepareError] = useState<string | null>(null)
  const [completeError, setCompleteError] = useState<string | null>(null)
  const [loginUrl, setLoginUrl] = useState<string | null>(null)
  const [preparePending, setPreparePending] = useState(false)
  const [completePending, setCompletePending] = useState(false)

  const inputRef = useRef<HTMLInputElement>(null)
  const inputRefProps: ComponentPropsWithRef<'input'> = { ref: inputRef }
  const mountedRef = useRef(false)
  const busyRef = useRef(false)
  const attemptRef = useRef<string | null>(null)
  const setAttempt = useCallback((attempt: string | null) => {
    attemptRef.current = attempt
    setAuthAttemptId(attempt)
    setLoginUrl(null)
    setAwaitReceipt(false)
  }, [])

  useLayoutEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      // 卸载时立即销毁所有临时敏感内存状态，绝不进入全局缓存
      attemptRef.current = null
    }
  }, [])

  const pending = preparePending || completePending
  const cannotStart = !auth || (candidates.length > 0 && !selectedRegion)

  const settle = useCallback((id: string, status: PluginAuthStatus) => {
    if (attemptRef.current !== id) return
    if (status === 'PENDING' || status === 'PROCESSING') return
    setAttempt(null)
    setCallbackUrl('')
    if (status === 'SUCCEEDED') {
      onSuccess()
    } else {
      setCompleteError(t(status === 'UNCERTAIN'
        ? 'plugins.connectDialog.outcomeUnknown'
        : 'plugins.connectDialog.attemptEnded'))
    }
  }, [onSuccess, setAttempt, t])

  useEffect(() => {
    if (!authAttemptId || (!automatic && !awaitReceipt) || pending) return
    const abort = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    async function poll(id: string) {
      try {
        const { status } = await request('POST /api/me/plugins/{pluginId}/auth/status', {
          path: { pluginId: plugin.pluginId }, body: { authAttemptId: id },
        }, { signal: abort.signal })
        if (!abort.signal.aborted && !busyRef.current) settle(id, status)
      } catch {
        // Only the read-only lookup may be retried, never the callback submission.
      }
      if (!abort.signal.aborted && attemptRef.current === id) {
        timer = setTimeout(() => void poll(id), 1500)
      }
    }
    timer = setTimeout(() => void poll(authAttemptId), 1500)
    return () => {
      abort.abort()
      clearTimeout(timer)
    }
  }, [authAttemptId, automatic, awaitReceipt, pending, plugin.pluginId, settle])

  async function handleOpenLogin() {
    if (pending || busyRef.current || cannotStart) {
      return
    }
    busyRef.current = true
    setPreparePending(true)
    setPrepareError(null)
    setCompleteError(null)
    setCallbackUrl('')
    // 开始新 prepare 时清空旧 nonce，绝不复活旧 attemptId
    setAttempt(null)

    try {
      const data = await request(
        'POST /api/me/plugins/{pluginId}/auth/prepare',
        {
          path: { pluginId: plugin.pluginId },
          body: selectedRegion ? { region: selectedRegion } : {},
        },
      )
      if (!mountedRef.current) return
      setAttempt(data.authAttemptId)
      if (data.loginUrl) {
        window.open(data.loginUrl, '_blank', 'noopener,noreferrer')
        setLoginUrl(data.loginUrl)
      }
    } catch (err) {
      if (!mountedRef.current) return
      setPrepareError(err instanceof Error ? err.message : String(err))
      setAttempt(null)
    } finally {
      if (mountedRef.current) {
        setPreparePending(false)
      }
      busyRef.current = false
    }
  }

  async function handleComplete(event: React.FormEvent) {
    event.preventDefault()
    if (pending || busyRef.current || awaitReceipt) return
    const trimmed = callbackUrl.trim()
    if (!trimmed) {
      return
    }
    if (!authAttemptId) {
      setCompleteError(t('plugins.connectDialog.beforeLoginHint'))
      return
    }

    const currentAttemptId = authAttemptId
    busyRef.current = true
    setCompletePending(true)
    setCompleteError(null)
    setCallbackUrl('')

    try {
      const { status } = await request('POST /api/me/plugins/{pluginId}/auth/complete', {
        path: { pluginId: plugin.pluginId },
        body: { authAttemptId: currentAttemptId, callbackUrl: trimmed },
      })
      if (!mountedRef.current) return
      if (status === 'PROCESSING') setAwaitReceipt(true)
      settle(currentAttemptId, status)
    } catch (err) {
      if (!mountedRef.current) return
      if (err instanceof ApiError && err.status === 400) {
        setCompleteError(t('plugins.connectDialog.callbackRejected'))
        inputRef.current?.focus()
      } else {
        setAwaitReceipt(true)
      }
    } finally {
      if (mountedRef.current) {
        setCompletePending(false)
      }
      busyRef.current = false
    }
  }

  return (
    <Dialog
      title={t('plugins.connectDialog.title', { name: plugin.name })}
      onClose={() => {
        if (!pending) {
          setAttempt(null)
          setCallbackUrl('')
          onClose()
        }
      }}
      pending={pending}
      className="resource-modal-card plugin-connect-modal modal-touch-target"
    >
      <form className="modal-card-form" onSubmit={handleComplete}>
        <div className="modal-body">
          {candidates.length > 1 ? (
            <div className="form-group">
              <FieldLabel>{t('plugins.region')}</FieldLabel>
              <Select
                value={selectedRegion}
                options={candidates.map((c) => ({ value: c, label: c }))}
                onChange={(next) => {
                  setSelectedRegion(next)
                  setAttempt(null)
                  setCompleteError(null)
                  setCallbackUrl('')
                }}
                disabled={pending}
                aria-label={t('plugins.region')}
              />
            </div>
          ) : null}

          <div className="form-group">
            <span>{t('plugins.connectDialog.step1')}</span>
            <Button
              type="button"
              variant="secondary"
              disabled={pending || cannotStart}
              onClick={handleOpenLogin}
              aria-label={
                preparePending
                  ? t('plugins.connectDialog.preparing')
                  : t('plugins.connectDialog.openLogin')
              }
            >
              <ExternalLink size={14} aria-hidden="true" style={{ marginRight: 6 }} />
              {preparePending
                ? t('plugins.connectDialog.preparing')
                : t('plugins.connectDialog.openLogin')}
            </Button>
            {loginUrl && !awaitReceipt ? (
              <Button
                type="button"
                variant="secondary"
                disabled={pending}
                onClick={() => window.open(loginUrl, '_blank', 'noopener,noreferrer')}
              >
                {t('plugins.connectDialog.reopenLogin')}
              </Button>
            ) : null}
            {prepareError ? (
              <span className="inline-hint danger" role="alert">
                {prepareError}
              </span>
            ) : null}
          </div>

          <div className="form-group">
            <FieldLabel required>{t('plugins.connectDialog.step2')}</FieldLabel>
            <TextInput
              {...inputRefProps}
              type="password"
              autoComplete="off"
              data-testid="plugin-callback-input"
              aria-label={t('plugins.connectDialog.step2')}
              placeholder={t('plugins.connectDialog.callbackPlaceholder')}
              value={callbackUrl}
              disabled={pending || awaitReceipt}
              onChange={(e) => {
                setCallbackUrl(e.target.value)
                setCompleteError(null)
              }}
            />
            <span className="inline-hint">
              {loginUrl
                ? t(automatic ? 'plugins.connectDialog.automaticHint' : 'plugins.connectDialog.afterLoginHint')
                : t('plugins.connectDialog.beforeLoginHint')}
            </span>
            {awaitReceipt ? (
              <span className="inline-hint" role="status">{t('plugins.connectDialog.awaitReceipt')}</span>
            ) : null}
            {completeError ? (
              <span className="inline-hint danger" role="alert">
                {completeError}
              </span>
            ) : null}
          </div>
        </div>
        <div className="modal-footer">
          <Button
            type="button"
            variant="secondary"
            disabled={pending}
            onClick={() => {
              setAttempt(null)
              setCallbackUrl('')
              onClose()
            }}
          >
            {t('plugins.connectDialog.cancel')}
          </Button>
          <Button
            type="submit"
            variant="primary"
            disabled={pending || awaitReceipt || !callbackUrl.trim() || !authAttemptId}
          >
            {completePending
              ? t('plugins.connectDialog.completing')
              : t('plugins.connectDialog.complete')}
          </Button>
        </div>
      </form>
    </Dialog>
  )
}
