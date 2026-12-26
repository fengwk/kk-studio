import { useQueryClient } from '@tanstack/react-query'
import { useEffect, useRef, useState, type PropsWithChildren } from 'react'
import { ApiError, request } from '@/shared/api/client'
import { sessionExpiry } from '@/shared/api/session-expiry'
import type { StudioAccountDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import { daemonConnections } from '@/platform/mux/daemon-connections'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { PageLoading } from '@/shared/ui/feedback/PageLoading'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { AccountContext } from './account-context'
import { SignInForm } from './SignInForm'
import './AccountProvider.css'

type Session = { kind: 'loading' | 'signed-out' } | { kind: 'ready' | 'expired'; user: StudioAccountDTO } | { kind: 'error'; message: string }

function notAuthenticated(error: unknown) {
  return error instanceof ApiError && error.status === 401 && error.reason === 'NOT_AUTHENTICATED'
}

function readAccount(signal?: AbortSignal) {
  return request('GET /api/auth/me', {}, { signal })
}

export function AccountProvider({
  children,
  channelFactory,
  onClearSession,
}: PropsWithChildren<{
  channelFactory?: ApplicationEventChannelFactory
  onClearSession?: () => void
}>) {
  const cache = useQueryClient()
  const [session, setSession] = useState<Session>({ kind: 'loading' })
  const [attempt, setAttempt] = useState(0)
  const lastSignedInUserIdRef = useRef<string | null>(null)
  const { t } = useI18n()
  const user = 'user' in session ? session.user : null
  const expired = session.kind === 'expired'

  useEffect(() => {
    function expire() {
      daemonConnections.closeAll()
      setSession((current) => current.kind === 'ready' ? { kind: 'expired', user: current.user } : current)
    }
    sessionExpiry.addEventListener('expired', expire)
    return () => sessionExpiry.removeEventListener('expired', expire)
  }, [])

  useEffect(() => {
    const controller = new AbortController()
    void readAccount(controller.signal).then((account) => {
      if (!controller.signal.aborted) {
        lastSignedInUserIdRef.current = account.id
        setSession({ kind: 'ready', user: account })
      }
    }).catch((error: unknown) => {
      if (controller.signal.aborted) return
      setSession(notAuthenticated(error) ? { kind: 'signed-out' } : {
        kind: 'error', message: error instanceof Error ? error.message : String(error),
      })
    })
    return () => controller.abort()
  }, [attempt])

  function clearSession() {
    daemonConnections.closeAll()
    cache.clear()
    onClearSession?.()
    setSession({ kind: 'signed-out' })
  }

  async function refresh() {
    try {
      const account = await readAccount()
      if (lastSignedInUserIdRef.current !== null && lastSignedInUserIdRef.current !== account.id) {
        daemonConnections.closeAll()
        window.location.reload()
        return
      }
      lastSignedInUserIdRef.current = account.id
      setSession({ kind: 'ready', user: account })
    } catch (error) {
      if (!notAuthenticated(error)) throw error
      clearSession()
    }
  }

  async function signIn(username: string, password: string) {
    await request('POST /api/auth/login', { body: { username, password } })
    const account = await readAccount()
    if (lastSignedInUserIdRef.current !== null && lastSignedInUserIdRef.current !== account.id) {
      daemonConnections.closeAll()
      window.location.reload()
      return
    }
    lastSignedInUserIdRef.current = account.id
    setSession({ kind: 'ready', user: account })
    if (expired) void cache.invalidateQueries()
  }

  async function signOut() {
    await request('POST /api/auth/logout', {})
    clearSession()
  }

  if (!user && session.kind === 'loading') return <PageLoading label={t('account.loading')} />
  if (!user) return <main className="account-gate">
    {session.kind === 'signed-out' && <SignInForm signIn={signIn} />}
    {session.kind === 'error' && <div role="alert">
      <p>{session.message}</p>
      <Button onClick={() => { setSession({ kind: 'loading' }); setAttempt(attempt + 1) }}>{t('shared.retry')}</Button>
    </div>}
  </main>

  return <AccountContext.Provider value={{ user, expired, refresh, signOut }}>
    <ApplicationEventProvider enabled={!expired} channelFactory={channelFactory}>
      <div className="account-content" inert={expired}>{children}</div>
      {expired && <Dialog pending onClose={() => undefined} ariaLabel={t('account.sessionExpired')} initialFocusSelector="[name=password]" className="account-relogin">
        <SignInForm reloginUsername={user.username} signIn={signIn} />
      </Dialog>}
    </ApplicationEventProvider>
  </AccountContext.Provider>
}
