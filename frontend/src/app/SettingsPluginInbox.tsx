import { QueryClient, QueryClientProvider, useQueryClient } from '@tanstack/react-query'
import { useLayoutEffect, useState } from 'react'
import { InteractionCardBody } from '@/features/thread/runtime/interactions/InteractionCardBody'
import { useInteractionsController } from '@/features/thread/runtime/interactions/useInteractionsController'
import { useI18n } from '@/shared/i18n'
import { interactionIdentity } from '@/shared/lib/interactions'
import { Button } from '@/shared/ui/controls/Button'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export function SettingsPluginInbox() {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  return <div>
    <Button variant="secondary" onClick={() => setOpen(true)}>{t('plugins.inbox')}</Button>
    {open && <PluginInboxScope onClose={() => setOpen(false)} />}
  </div>
}

function PluginInboxScope({ onClose }: { onClose: () => void }) {
  const parent = useQueryClient()
  // The global interaction page may contain privileged content. Never reuse it after closing.
  const [client] = useState(() => new QueryClient({ defaultOptions: parent.getDefaultOptions() }))
  useLayoutEffect(() => () => client.clear(), [client])
  return <QueryClientProvider client={client}><PluginInboxDialog onClose={onClose} /></QueryClientProvider>
}

function PluginInboxDialog({ onClose }: { onClose: () => void }) {
  const { t } = useI18n()
  const { items, isLoading, isError, hasMore, isFetchingMore, refresh, loadMore, removeItem } = useInteractionsController(null)
  const pluginItems = items.filter(item => item.source.kind === 'AGENT_TASK')
  const [refreshing, setRefreshing] = useState(false)
  async function refreshInbox() {
    setRefreshing(true)
    try {
      await refresh()
    } finally {
      setRefreshing(false)
    }
  }

  return <Dialog title={t('plugins.inbox')} className="resource-modal-card modal-touch-target" onClose={onClose}>
    <div className="modal-body">
      {isLoading && <StateBlock title={t('settings.loading')} />}
      {isError && <StateBlock tone="danger" title={t('ai.interaction.loadFailed')} />}
      {!isLoading && !isError && !hasMore && pluginItems.length === 0 && <StateBlock title={t('plugins.inboxEmpty')} />}
      {pluginItems.map(item => <article key={interactionIdentity(item)}>
        {item.source.title && <h3>{item.source.title}</h3>}
        <InteractionCardBody item={item} onSuccess={item.type === 'ENVIRONMENT_WAIT' ? undefined : () => removeItem(item.toolInvocationId)} />
      </article>)}
    </div>
    <div className="modal-footer">
      <Button variant="secondary" disabled={isLoading} loading={refreshing} onClick={() => void refreshInbox()}>{t('plugins.inboxRefresh')}</Button>
      {hasMore && <Button variant="secondary" disabled={refreshing} loading={isFetchingMore} onClick={() => void loadMore()}>{t('ai.interaction.loadMore')}</Button>}
    </div>
  </Dialog>
}
