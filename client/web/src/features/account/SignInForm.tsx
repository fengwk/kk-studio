import { useState, type FormEvent } from 'react'
import { ArrowRight } from 'lucide-react'
import { ApiError } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { AccountInput } from './AccountField'
import './SignInForm.css'

export function SignInForm({ signIn, reloginUsername }: {
  signIn: (username: string, password: string) => Promise<void>
  reloginUsername?: string
}) {
  const { t } = useI18n()
  const [pending, setPending] = useState(false)
  const [failure, setFailure] = useState<{ kind: 'credentials' } | { kind: 'other'; message: string } | null>(null)

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (pending) return
    const form = event.currentTarget
    const data = new FormData(form)
    setPending(true)
    setFailure(null)
    try {
      await signIn(String(data.get('username')), String(data.get('password')))
    } catch (error) {
      const password = form.elements.namedItem('password') as HTMLInputElement
      password.value = ''
      password.focus()
      setFailure(error instanceof ApiError && error.status === 401 && error.reason === 'INVALID_CREDENTIALS'
        ? { kind: 'credentials' }
        : { kind: 'other', message: error instanceof Error ? error.message : String(error) })
    } finally {
      setPending(false)
    }
  }

  const form = <form className="sign-in-form" aria-label={t('account.signIn')} onSubmit={submit}>
    <AccountInput className="sign-in-input" name="username" label={t('account.username')} autoComplete="username" autoCapitalize="none" spellCheck={false} defaultValue={reloginUsername ?? 'kkstudio'} required />
    <AccountInput className="sign-in-input" name="password" label={t('account.password')} type="password" autoComplete="current-password" required />
    {failure && <FieldError role="alert">{failure.kind === 'credentials' ? t('account.invalidCredentials') : failure.message}</FieldError>}
    <Button className="sign-in-submit" type="submit" loading={pending}>
      {t('account.signIn')}{!pending && <ArrowRight aria-hidden="true" size={17} />}
    </Button>
  </form>

  if (reloginUsername !== undefined) return form

  return <div className="sign-in-entry">
    <div className="sign-in-atlas">
      <span className="sign-in-brand">
        <img src={`${import.meta.env.BASE_URL}favicon.svg`} alt="" width={26} height={26} />
        {t('account.brand')}
      </span>
      <svg className="sign-in-conversation" viewBox="0 0 300 190" aria-hidden="true" focusable="false">
        <g transform="rotate(-5 120 78)">
          <path className="sign-in-message" d="M56 35h128a17 17 0 0 1 17 17v36a17 17 0 0 1-17 17H75l-29 18v-21a16 16 0 0 1-7-14V52a17 17 0 0 1 17-17Z" />
          <path className="sign-in-message-lines" d="M62 60h90m-90 15h58" />
        </g>
        <g transform="rotate(4 202 120)">
          <g className="sign-in-reply">
            <path d="M162 91h81a16 16 0 0 1 16 16v52l-22-12h-75a16 16 0 0 1-16-16v-24a16 16 0 0 1 16-16Z" />
            <g className="sign-in-reply-dots">
              <circle cx="185" cy="119" r="4" /><circle cx="202" cy="119" r="4" /><circle cx="219" cy="119" r="4" />
            </g>
          </g>
        </g>
      </svg>
    </div>
    <section className="sign-in-panel">
      <h1>{t('chatSpace.name')}</h1>
      {form}
    </section>
  </div>
}
