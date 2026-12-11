import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import { AccountProvider } from '@/features/account/AccountProvider'
import { ThreadPaneRenderer } from '@/features/thread/chat-space/ThreadPaneRenderer'
import { ThreadStatusFooter } from '@/features/thread/runtime/thread-panel/ThreadStatusFooter'
import type { PaneRendererProps } from '@/features/chat-space/pane-target'
import { useChatSpaceRealtime } from '@/features/chat-space/useChatSpaceRealtime'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'
import { LOCAL_COMPOSER_SPACE, LOCAL_COMPOSER_THREAD_ID } from './composer-local-fixtures'

setLocale('en-US')

const props: PaneRendererProps<{ kind: 'thread'; threadId: string }> = {
  space: LOCAL_COMPOSER_SPACE,
  target: { kind: 'thread', threadId: LOCAL_COMPOSER_THREAD_ID },
  active: true,
  replace: () => undefined,
  open: () => undefined,
  openBeside: () => undefined,
  onUnsentChange: () => undefined,
}
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

export function ChatSpaceThread() {
  useChatSpaceRealtime(LOCAL_COMPOSER_SPACE.id)
  return <div style={{ height: '100dvh', display: 'flex', flexDirection: 'column' }}>
    <ThreadPaneRenderer {...props} />
  </div>
}

const isPermissionError = new URLSearchParams(window.location.search).has('permission-error')

function PermissionErrorFixture() {
  const [error, setError] = useState<string | null>('Permission could not be changed.')
  return (
    <div style={{ height: '100dvh', display: 'flex', flexDirection: 'column', justifyContent: 'flex-end' }}>
      <ThreadStatusFooter permission={{
        yoloEnabled: false,
        disabled: true,
        error,
        onDismissError: () => setError(null),
        onChange: () => undefined,
      }} />
    </div>
  )
}

createRoot(document.getElementById('root')!).render(isPermissionError ? <PermissionErrorFixture /> : (
  <QueryClientProvider client={queryClient}>
    <MemoryRouter>
      <AccountProvider><ChatSpaceThread /></AccountProvider>
    </MemoryRouter>
  </QueryClientProvider>
))
