import { Download, Upload } from 'lucide-react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useRef, useState, type ChangeEvent } from 'react'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { configSyncService } from '@/features/settings/config-sync-service'
import { configSyncErrorMessage } from '@/features/settings/sync/config-sync-utils'
import { SyncExportModal } from '@/features/settings/sync/SyncExportModal'
import { SyncImportModal } from '@/features/settings/sync/SyncImportModal'
import '../settings.css'
import { Button } from '@/shared/ui/controls/Button'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import type { ConfigSyncImportCheckDTO } from '@/shared/api/generated/contracts'

/**
 * 预检查通过后待确认的导入：YAML 保留到关闭，执行失败可原样重试；
 * 读取或预检查失败不会进入该状态，因此不会在页面上留存文件内容。
 */
interface PendingImport {
  fileName: string
  yaml: string
  preview: ConfigSyncImportCheckDTO
}

/** 设置同步页签：只提供导入、导出两个操作。 */
export function SyncTab() {
  const { t } = useI18n()
  const queryClient = useQueryClient()
  const inventoryQuery = useQuery({
    queryKey: queryKeys.configSync.inventory,
    queryFn: () => configSyncService.getInventory(),
  })

  const [exportOpen, setExportOpen] = useState(false)
  const [pendingImport, setPendingImport] = useState<PendingImport | null>(null)
  const [busy, setBusy] = useState(false)
  const [fileError, setFileError] = useState<string | null>(null)
  const [status, setStatus] = useState<string | null>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const busyRef = useRef(false)

  const items = inventoryQuery.data?.items ?? []
  const canExport = inventoryQuery.isSuccess && items.length > 0

  const openFilePicker = () => {
    setFileError(null)
    setStatus(null)
    fileInputRef.current?.click()
  }

  const handleFileChange = async (event: ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0] ?? null
    // 立即清空 input：再次选择同一文件也会触发 change。
    event.target.value = ''
    // 读取或检查未结束前忽略新选择，避免旧结果覆盖新文件。
    if (file == null || busyRef.current) {
      return
    }
    if (!isYamlFile(file.name)) {
      setFileError(t('settings.sync.import.invalidFile'))
      return
    }
    busyRef.current = true
    setBusy(true)
    setFileError(null)
    try {
      let yaml: string
      try {
        yaml = await file.text()
      } catch {
        setFileError(t('settings.sync.import.readFailed'))
        return
      }
      // 先预检查再决定是否打开确认弹窗；检查失败不进入可导入状态。
      const preview = await configSyncService.checkImport(yaml)
      setStatus(null)
      setPendingImport({ fileName: file.name, yaml, preview })
    } catch (error) {
      setFileError(configSyncErrorMessage(error, t('settings.sync.import.checkFailed')))
    } finally {
      busyRef.current = false
      setBusy(false)
    }
  }

  const closeImport = () => {
    // 关闭即释放文件内容，不把 YAML 留在页面状态里。
    setPendingImport(null)
  }

  const handleImported = () => {
    void Promise.all([
      queryClient.invalidateQueries({ queryKey: queryKeys.providers.all }),
      queryClient.invalidateQueries({ queryKey: queryKeys.models.all }),
      queryClient.invalidateQueries({ queryKey: queryKeys.agents.all }),
      queryClient.invalidateQueries({ queryKey: queryKeys.environments.all }),
      queryClient.invalidateQueries({ queryKey: queryKeys.mcpServers.list }),
      queryClient.invalidateQueries({ queryKey: queryKeys.skillPackages.list }),
      queryClient.invalidateQueries({ queryKey: queryKeys.plugins.all }),
      queryClient.invalidateQueries({ queryKey: queryKeys.configSync.inventory }),
    ])
  }

  const openExport = () => {
    setStatus(null)
    setExportOpen(true)
  }

  const handleExported = (filename: string) => {
    setExportOpen(false)
    setStatus(t('settings.sync.export.done', { filename }))
  }

  return (
    <div className="settings-card settings-sync">
      <p className="settings-hint">{t('settings.sync.scopeHint')}</p>
      {fileError ? (
        <div className="settings-error-banner" role="alert">
          {fileError}
        </div>
      ) : null}
      {status ? (
        <p className="settings-sync-status" role="status">
          {status}
        </p>
      ) : null}

      <div className="settings-sync-actions">
        <Button variant="secondary" onClick={openFilePicker} disabled={busy}>
          <Upload aria-hidden="true" size={16} />{t('settings.sync.import')}
        </Button>
        <Button
          variant="primary"
          onClick={openExport}
          disabled={!canExport || busy || pendingImport !== null}
        >
          <Download aria-hidden="true" size={16} />{t('settings.sync.export')}
        </Button>
        <input
          ref={fileInputRef}
          className="settings-sync-file-input"
          type="file"
          accept=".yaml,.yml"
          disabled={busy}
          onChange={(event) => {
            void handleFileChange(event)
          }}
        />
      </div>

      {inventoryQuery.isLoading ? (
        <LoadingIndicator label={t('settings.sync.loading')} />
      ) : null}
      {inventoryQuery.isError ? (
        <StateBlock
          title={t('settings.sync.loadFailed')}
          tone="danger"
          action={(
            <Button
              variant="secondary"
              onClick={() => {
                void inventoryQuery.refetch()
              }}
            >
              {t('settings.sync.retry')}
            </Button>
          )}
        />
      ) : null}

      {exportOpen ? (
        <SyncExportModal
          items={items}
          onClose={() => setExportOpen(false)}
          onExported={handleExported}
        />
      ) : null}
      {pendingImport ? (
        <SyncImportModal
          fileName={pendingImport.fileName}
          yaml={pendingImport.yaml}
          preview={pendingImport.preview}
          onClose={closeImport}
          onImported={handleImported}
        />
      ) : null}
    </div>
  )
}

function isYamlFile(fileName: string): boolean {
  const lower = fileName.toLowerCase()
  return lower.endsWith('.yaml') || lower.endsWith('.yml')
}
