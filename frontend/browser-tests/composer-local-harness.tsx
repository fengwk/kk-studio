import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { createRoot } from 'react-dom/client'
import { MemoryRouter } from 'react-router'
import { AccountProvider } from '@/features/account/AccountProvider'
import { ThreadPaneRenderer } from '@/features/thread/chat-space/ThreadPaneRenderer'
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

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={queryClient}>
    <MemoryRouter>
      <AccountProvider>
        <ChatSpaceThread />
      </AccountProvider>
    </MemoryRouter>
  </QueryClientProvider>,
)
