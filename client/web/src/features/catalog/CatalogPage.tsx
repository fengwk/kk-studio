import type { PropsWithChildren } from 'react'
import { useI18n } from '@/shared/i18n'
import { ResourcePageLayout } from '@/shared/ui/cards/ResourcePageLayout'
import { AgentsPanel, ModelsPanel, ProvidersPanel } from './AiConsolePanels'
import { CatalogRuntimeContext } from './CatalogRuntimeContext'
import { useCatalogPageController, type CatalogPageController, type CatalogPageScope } from './useCatalogPageController'

function resourcePanel(scope: CatalogPageScope, controller: CatalogPageController) {
  switch (scope) {
    case 'agents': {
      const props = controller.agentPanelProps
      return { matched: props.agents.length, createLabel: 'ai.catalog.createAgent', onCreate: () => props.onCreate(), content: <AgentsPanel {...props} /> } as const
    }
    case 'models': {
      const props = controller.modelPanelProps
      return { matched: props.models.length, createLabel: 'ai.catalog.createModel', onCreate: props.onCreate, content: <ModelsPanel {...props} /> } as const
    }
    case 'providers': {
      const props = controller.providerPanelProps
      return { matched: props.providers.length, createLabel: 'ai.catalog.createProvider', onCreate: props.onCreate, content: <ProvidersPanel {...props} /> } as const
    }
  }
}

/** One catalog owns one controller. Its cards and any open editor see the same inventory. */
export function CatalogPage({ scope, children }: PropsWithChildren<{ scope: CatalogPageScope }>) {
  const { t } = useI18n()
  const controller = useCatalogPageController(scope)
  const panel = resourcePanel(scope, controller)
  return <CatalogRuntimeContext.Provider value={controller}>
    <ResourcePageLayout
      title={t(`settings.sections.${scope}`)}
      total={controller.total}
      matched={panel.matched}
      search={controller.search}
      onSearchChange={controller.setSearch}
      busy={controller.busy}
      showStaleList={controller.showStaleList}
      error={controller.error}
      mutationError={controller.mutationError}
      onRetry={controller.retry}
      create={{ label: t(panel.createLabel), onClick: panel.onCreate }}
      content={panel.content}
    >
      {children}
    </ResourcePageLayout>
  </CatalogRuntimeContext.Provider>
}
