import type {
  SystemSettingsDTO,
  SystemSettingsUpdateDTO,
} from '@/shared/api/generated/contracts'

/** Local settings contract extension until the generated API contract includes Daemon UDP port. */
export type SystemSettingsMuxDTOWithDaemonUdpPort = SystemSettingsDTO['mux'] & {
  daemonUdpPort?: number
}

export type SystemSettingsDTOWithDaemonUdpPort = Omit<SystemSettingsDTO, 'mux'> & {
  mux: SystemSettingsMuxDTOWithDaemonUdpPort
}

export type SystemSettingsUpdateDTOWithDaemonUdpPort = Omit<SystemSettingsUpdateDTO, 'mux'> & {
  mux: SystemSettingsMuxDTOWithDaemonUdpPort
}

/**
 * GET/PUT 的公共 section 载体（tool / aiRuntime / environment / backendNetwork / mux / storageMedia / advanced）。
 *
 * <p>Java 的 `SystemSettingsSectionsDTO` 基类被生成器展平进聚合 DTO；这里只从生成类型去掉版本与时间戳，
 * 不重复声明 section 字段。
 */
export type SystemSettingsSectionsDTO = Omit<
  SystemSettingsDTOWithDaemonUdpPort,
  'version' | 'createdAt' | 'updatedAt'
>
