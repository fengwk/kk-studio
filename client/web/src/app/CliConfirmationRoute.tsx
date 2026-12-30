import { useEffect, useState } from 'react'
import { flushSync } from 'react-dom'
import { useParams } from 'react-router'
import { useAccount } from '@/features/account/account-context'
import { confirmCli, getCliConfirmation, operationLabels } from '@/shared/api/cli-confirmations'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { TextInput } from '@/shared/ui/controls/TextInput'
import './CliConfirmationRoute.css'

export default function CliConfirmationRoute() {
  const { requestId } = useParams()
  const { user, expired } = useAccount()
  if (!user || expired || !requestId) return null
  return <Review key={`${user.id}:${requestId}`} id={requestId} />
}

type Detail = Awaited<ReturnType<typeof getCliConfirmation>>

function Review({ id }: { id: string }) {
  const { t } = useI18n()
  const [request, setRequest] = useState<{ detail: Detail, signal: AbortSignal } | null | undefined>()
  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    let timer: number | undefined
    function close() {
      controller.abort()
      setRequest(null)
    }
    // Remove the entire approval UI before the browser freezes a history entry.
    const hide = () => flushSync(close)
    window.addEventListener('pagehide', hide)
    void getCliConfirmation(id, signal).then(detail => {
      if (signal.aborted) return
      setRequest({ detail, signal })
      timer = window.setTimeout(close, detail.expiresAt - Date.now())
    }, () => { if (!signal.aborted) close() })
    return () => {
      controller.abort()
      window.clearTimeout(timer)
      window.removeEventListener('pagehide', hide)
    }
  }, [id])

  return <main className="cli-review">
    <section>
      <h1>{t('cli.title')}</h1>
      {request === undefined ? <span role="status">{t('account.loading')}</span>
        : request === null ? <span role="alert">{t('cli.unavailable')}</span>
          : <Approval id={id} {...request} />}
    </section>
  </main>
}

function Approval({ id, detail, signal }: { id: string, detail: Detail, signal: AbortSignal }) {
  const { t, locale } = useI18n()
  const [name, setName] = useState('')
  const [pending, setPending] = useState(false)
  const [code, setCode] = useState<string | null>()
  const { operation, targetId, recipientId, lastBranch, expiresAt } = detail
  const consequence = operation === 'space.transfer' ? 'cli.transfer'
    : operation === 'user.environment.share' ? 'cli.share'
      : lastBranch === null ? 'cli.delete' : lastBranch ? 'cli.last' : 'cli.branch'

  async function approve() {
    if (pending || name !== detail.name || signal.aborted || Date.now() >= expiresAt) return
    setPending(true)
    try {
      const result = await confirmCli(id, name, signal)
      if (!signal.aborted) setCode(Date.now() < expiresAt ? result : null)
    } catch {
      if (!signal.aborted) setCode(null)
    }
  }

  return <>
    <strong>{t(operationLabels[operation])}</strong>
    <bdi>{detail.name}</bdi>
    <span>{t('cli.target', { id: targetId })}</span>
    {recipientId && <strong>{t('cli.recipient', { id: recipientId })}</strong>}
    <strong className="cli-consequence">{t(consequence)}</strong>
    <span>{t('cli.expires', { time: new Date(expiresAt).toLocaleTimeString(locale) })}</span>
    {code === null ? <span role="alert">{t('cli.unavailable')}</span> : <>
      <span>{t('cli.warning')}</span>
      {code ? <code role="status" tabIndex={0}>{code}</code> : <>
        <label htmlFor="cli-name">{t('cli.name')}</label>
        <TextInput id="cli-name" autoComplete="off" autoCapitalize="none" spellCheck={false}
          value={name} disabled={pending} onChange={event => setName(event.target.value)} />
        <Button danger loading={pending} disabled={name !== detail.name} onClick={approve}>{t('cli.confirm')}</Button>
      </>}
    </>}
  </>
}
