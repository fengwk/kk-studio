import { request } from '@/shared/api/client'
import type {
  ConfigSyncExportDTO,
  ConfigSyncImportCheckDTO,
  ConfigSyncImportResultDTO,
  ConfigSyncInventoryDTO,
  ConfigSyncRef,
} from '@/shared/api/generated/contracts'

/**
 * 配置同步读写面：
 * - `/api/me/config-sync`：当前用户的配置库存、导出、预检查与导入；
 * - 导入预检查列出新增、冲突与跳过项；确认后仅添加新配置，并按需保留现有冲突项。
 *
 * 同步只读写服务端已保存的配置，不触碰客户端 Settings draft。
 */
export const configSyncService = {
  getInventory: (): Promise<ConfigSyncInventoryDTO> =>
    request('GET /api/me/config-sync', {}),

  exportConfig: (items: ConfigSyncRef[]): Promise<ConfigSyncExportDTO> =>
    request('POST /api/me/config-sync/export', { body: { items } }),

  checkImport: (yaml: string): Promise<ConfigSyncImportCheckDTO> =>
    request('POST /api/me/config-sync/check-import', { body: { yaml } }),

  importConfig: (
    yaml: string,
    allowPartial = false,
    keepExisting = false,
    confirmedConflicts: ConfigSyncRef[] = [],
  ): Promise<ConfigSyncImportResultDTO> =>
    request('POST /api/me/config-sync/import', {
      body: { yaml, allowPartial, keepExisting, confirmedConflicts },
    }),
}
