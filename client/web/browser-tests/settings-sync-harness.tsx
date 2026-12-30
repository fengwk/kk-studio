import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import '@/styles.css'
import { useI18n, setLocale } from '@/shared/i18n'
import { configSyncService } from '@/features/settings/config-sync-service'
import { SyncTab } from '@/features/settings/sync/SyncTab'
import { Button } from '@/shared/ui/controls/Button'
import type { ConfigSyncImportCheckDTO, ConfigSyncItem, ConfigSyncRef } from '@/shared/api/generated/contracts'

declare global {
  interface Window {
    __syncExportRequest?: unknown
    __syncImportYaml?: string
    __syncImportAllowPartial?: boolean
    __syncImportKeepExisting?: boolean
    __syncImportConflicts?: ConfigSyncRef[]
    __syncCheckYaml?: string
  }
}

setLocale('zh-CN')

/** 预检查形态覆盖当前 DTO 的新增、冲突、跳过与待配置凭据结果。 */
type PreviewMode = 'full' | 'partial' | 'credential' | 'empty' | 'fail'

let previewMode: PreviewMode = 'partial'

function buildPreview(): ConfigSyncImportCheckDTO {
  if (previewMode === 'full') {
    return {
      created: [{ kind: 'providers', name: 'openai' }],
      conflicts: [],
      skipped: [],
      credentialsRequired: [],
    }
  }
  if (previewMode === 'empty') {
    return {
      created: [],
      conflicts: [],
      skipped: [{ kind: 'agents', name: 'broken', reason: 'unsupported tool' }],
      credentialsRequired: [],
    }
  }
  const credentialsRequired: ConfigSyncRef[] = previewMode === 'credential'
    ? [
        { kind: 'plugins', name: 'offline-alpha' },
        { kind: 'plugins', name: 'offline-beta' },
        { kind: 'mcpServers', name: 'docs' },
        { kind: 'skillPackages', name: 'docs' },
      ]
    : [{ kind: 'providers', name: 'openai' }]
  return {
    created: credentialsRequired,
    conflicts: previewMode === 'partial' ? [{ kind: 'models', name: 'openai/gpt-4o' }] : [],
    skipped: [{ kind: 'agents', name: 'broken', reason: 'unsupported tool' }],
    credentialsRequired,
  }
}

// 固定库存：覆盖当前配置种类、依赖链与互相引用的 Agent，不触达真实后端。
const INVENTORY: ConfigSyncItem[] = [
  {
    kind: 'agents',
    name: 'reviewer',
    dependencies: [
      { kind: 'models', name: 'openai/gpt-4o' },
      { kind: 'providers', name: 'openai' },
    ],
  },
  {
    kind: 'agents',
    name: 'planner',
    dependencies: [
      { kind: 'agents', name: 'reviewer' },
      { kind: 'models', name: 'anthropic/claude' },
    ],
  },
  { kind: 'models', name: 'openai/gpt-4o', dependencies: [{ kind: 'providers', name: 'openai' }] },
  { kind: 'models', name: 'anthropic/claude', dependencies: [{ kind: 'providers', name: 'anthropic' }] },
  { kind: 'providers', name: 'openai', dependencies: [] },
  { kind: 'providers', name: 'anthropic', dependencies: [] },
  { kind: 'mcpServers', name: 'docs', dependencies: [] },
  { kind: 'skillPackages', name: 'docs', dependencies: [] },
  {
    kind: 'environments',
    name: 'dev-env',
    dependencies: [
      { kind: 'mcpServers', name: 'docs' },
      { kind: 'skillPackages', name: 'docs' },
    ],
  },
  { kind: 'plugins', name: 'offline-alpha', dependencies: [] },
]

let failNextInventory = new URLSearchParams(window.location.search).has('failInventory')
configSyncService.getInventory = async () => {
  if (failNextInventory) {
    failNextInventory = false
    throw new Error('test inventory is unavailable')
  }
  return { items: INVENTORY }
}
configSyncService.exportConfig = async (items) => {
  window.__syncExportRequest = items
  return { yaml: 'format: kk-studio-user-config-v1\nproviders: []\n' }
}
configSyncService.checkImport = async (yaml) => {
  window.__syncCheckYaml = yaml
  if (previewMode === 'fail') {
    throw new Error('unsupported file structure')
  }
  return buildPreview()
}
configSyncService.importConfig = async (yaml, allowPartial, keepExisting, confirmedConflicts) => {
  window.__syncImportYaml = yaml
  window.__syncImportAllowPartial = allowPartial
  window.__syncImportKeepExisting = keepExisting
  window.__syncImportConflicts = confirmedConflicts
  const preview = buildPreview()
  return {
    imported: preview.created,
    skipped: [
      ...preview.skipped,
      ...preview.conflicts.map((ref) => ({ ...ref, reason: 'existing configuration kept' })),
    ],
    credentialsRequired: preview.credentialsRequired,
  }
}

const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: false, gcTime: 0 } },
})

export function HarnessApp() {
  const { locale, setLocale: switchLocale } = useI18n()
  return (
    <QueryClientProvider client={queryClient}>
      <div style={{ padding: '24px', maxWidth: '760px', margin: '0 auto' }}>
        <div style={{ display: 'flex', gap: '12px', alignItems: 'center', marginBottom: '16px', flexWrap: 'wrap' }}>
          <Button
            id="toggle-locale-btn"
            variant="secondary"
            onClick={() => switchLocale(locale === 'zh-CN' ? 'en-US' : 'zh-CN')}
          >
            Locale: {locale}
          </Button>
          <select
            id="preview-mode"
            defaultValue={previewMode}
            onChange={(event) => {
              previewMode = event.target.value as PreviewMode
            }}
          >
            <option value="full">full</option>
            <option value="partial">partial</option>
            <option value="credential">credential</option>
            <option value="empty">empty</option>
            <option value="fail">fail</option>
          </select>
        </div>
        <SyncTab />
      </div>
    </QueryClientProvider>
  )
}

const rootEl = document.getElementById('root')
if (rootEl) {
  createRoot(rootEl).render(<HarnessApp />)
}
