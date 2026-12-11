import { request } from '@/shared/api/client'
import type {
  SystemSettingsSchemaDTO,
} from '@/shared/api/generated/contracts'
import type {
  SystemSettingsDTOWithDaemonUdpPort,
  SystemSettingsUpdateDTOWithDaemonUdpPort,
} from '@/shared/api/contracts/system-settings'

/**
 * 全局 system settings 聚合的读写面：
 * - GET /api/platform/settings：返回七个 section + version/createdAt/updatedAt；
 * - PUT /api/platform/settings：以 expectedVersion CAS 完整替换聚合，返回更新后的 GET 形状。
 *
 * 前端不做默认值兜底：GET 返回的权威聚合是唯一事实源，draft 只从它派生。
 */
export const systemSettingsService = {
  get: (): Promise<SystemSettingsDTOWithDaemonUdpPort> =>
    request('GET /api/platform/settings', {}) as Promise<SystemSettingsDTOWithDaemonUdpPort>,
  getSchema: (): Promise<SystemSettingsSchemaDTO> =>
    request('GET /api/platform/settings/schema', {}),
  update: (update: SystemSettingsUpdateDTOWithDaemonUdpPort): Promise<SystemSettingsDTOWithDaemonUdpPort> =>
    request('PUT /api/platform/settings', { body: update }) as Promise<SystemSettingsDTOWithDaemonUdpPort>,
}
