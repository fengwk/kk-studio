import { useQueryClient } from '@tanstack/react-query'
import { useCallback, useEffect, useRef, useState, type PropsWithChildren } from 'react'
import { ApiError, PageAccountAbortError, request } from '@/shared/api/client'
import { bindPageAccount, notifySessionExpired, pageIdentity, releasePageAccount, sessionExpiry } from '@/shared/api/session-expiry'
import type { StudioAccountDTO } from '@/shared/api/generated/contracts'
import { ApplicationEventProvider } from '@/platform/app-events'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import { daemonConnections } from '@/platform/mux/daemon-connections'
import { useI18n } from '@/shared/i18n'
import { bindDeployment, scopedStorageKey } from '@/shared/deployment-scope'
import { readDeployment } from '@/shared/api/deployment'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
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
  const channel = useRef<BroadcastChannel | null>(null)
  const lastSignedInUserIdRef = useRef<string | null>(null)
  const { t } = useI18n()
  const user = 'user' in session ? session.user : null
  const expired = session.kind === 'expired'

  const clearSession = useCallback(() => {
    bindPageAccount(null)
    daemonConnections.closeAll()
    cache.clear()
    onClearSession?.()
    setSession({ kind: 'signed-out' })
  }, [cache, onClearSession])

  const readAccount = useCallback(async (signal?: AbortSignal) => {
    const identity = pageIdentity
    const account = await request('GET /api/auth/me', {}, { signal })
    if (!isCanonicalPositiveSigned64(account.id)) throw new Error('Invalid account ID')
    const deployment = await readDeployment(signal)
    if (signal?.aborted || identity !== pageIdentity) throw new PageAccountAbortError('Page account changed', false)
    if (!bindDeployment(deployment)) {
      clearSession()
      window.location.reload()
      throw new PageAccountAbortError('Deployment changed', false)
    }
    return account
  }, [clearSession])

  useEffect(() => {
    function expire() {
      if (!pageIdentity?.accountId) return
      bindPageAccount(null)
      daemonConnections.closeAll()
      setSession((current) => current.kind === 'ready' ? { kind: 'expired', user: current.user } : current)
    }
    sessionExpiry.addEventListener('expired', expire)
    function recheck() {
      const identity = pageIdentity
      if (!identity?.accountId) return
      void readAccount().then((account) => {
        if (identity === pageIdentity && account.id !== identity.accountId) notifySessionExpired()
      }).catch((error: unknown) => {
        // 网络故障不代表登录失效（如设备刚唤醒）；写请求仍由服务端核对预期账号。
        if (identity === pageIdentity && notAuthenticated(error)) notifySessionExpired()
      })
    }
    function onVisibility() {
      if (document.visibilityState === 'visible') recheck()
    }
    if (user && typeof BroadcastChannel !== 'undefined') {
      channel.current = new BroadcastChannel(scopedStorageKey('studio-account'))
      channel.current.onmessage = recheck
    }
    window.addEventListener('pageshow', recheck)
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      document.removeEventListener('visibilitychange', onVisibility)
      window.removeEventListener('pageshow', recheck)
      channel.current?.close()
      channel.current = null
      sessionExpiry.removeEventListener('expired', expire)
    }
  }, [user, readAccount])

  useEffect(() => releasePageAccount, [])

  useEffect(() => {
    const controller = new AbortController()
    void readAccount(controller.signal).then((account) => {
      if (!controller.signal.aborted) {
        bindPageAccount(account.id)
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
  }, [attempt, readAccount])

  async function refresh() {
    try {
      const account = await readAccount()
      if (lastSignedInUserIdRef.current !== null && lastSignedInUserIdRef.current !== account.id) {
        daemonConnections.closeAll()
        window.location.reload()
        return
      }
      if (pageIdentity?.accountId !== account.id) bindPageAccount(account.id)
      lastSignedInUserIdRef.current = account.id
      setSession({ kind: 'ready', user: account })
    } catch (error) {
      if (error instanceof PageAccountAbortError) return
      if (!notAuthenticated(error)) throw error
      clearSession()
    }
  }

  async function signIn(username: string, password: string) {
    await request('POST /api/auth/login', { body: { username, password } })
    const account = await readAccount()
    if (typeof BroadcastChannel !== 'undefined') {
      const broadcast = new BroadcastChannel(scopedStorageKey('studio-account'))
      broadcast.postMessage('changed')
      broadcast.close()
    }
    if (lastSignedInUserIdRef.current !== null && lastSignedInUserIdRef.current !== account.id) {
      daemonConnections.closeAll()
      window.location.reload()
      return
    }
    bindPageAccount(account.id)
    lastSignedInUserIdRef.current = account.id
    setSession({ kind: 'ready', user: account })
    if (expired) void cache.invalidateQueries()
  }

  async function signOut() {
    await request('POST /api/auth/logout', {})
    channel.current?.postMessage('changed')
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
