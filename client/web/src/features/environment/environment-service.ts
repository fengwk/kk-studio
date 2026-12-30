import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { request } from '@/shared/api/client'
import type {
  EnvironmentBindCodeDTO,
  EnvironmentCreateDTO,
  EnvironmentDTO,
  EnvironmentEventDTO,
  EnvironmentRuntimeStatusDTO,
  EnvironmentUpdateDTO,
  EnvironmentUpdateStartDTO,
} from '@/shared/api/generated/contracts'

function environmentPath(environmentId: string) {
  if (!isCanonicalPositiveSigned64(environmentId)) throw new Error('Invalid environmentId')
  return { environmentId }
}

export interface EnvironmentOption {
  id: string
  name: string
}

export const environmentService = {
  listMcpServers: (signal?: AbortSignal): Promise<EnvironmentOption[]> =>
    request('GET /api/platform/mcp-servers', {}, { signal }),

  listSkillPackages: (signal?: AbortSignal): Promise<EnvironmentOption[]> =>
    request('GET /api/platform/skill-packages', {}, { signal }),

  listEnvironments: (signal?: AbortSignal): Promise<EnvironmentDTO[]> =>
    request('GET /api/platform/environments', {}, { signal }),

  listEnvironmentEvents: (id: string): Promise<EnvironmentEventDTO[]> =>
    request('GET /api/platform/environments/{environmentId}/events', {
      path: environmentPath(id),
    }),

  getEnvironment: (id: string): Promise<EnvironmentDTO> =>
    request('GET /api/platform/environments/{environmentId}', { path: environmentPath(id) }),

  /**
   * 读取当前有效 owner 的运行快照。CONNECTING 但租约仍有效时也允许读取；
   * 没有有效 owner 时服务端返回 unavailable + ENVIRONMENT_UNAVAILABLE。
   */
  getEnvironmentRuntime: (id: string): Promise<EnvironmentRuntimeStatusDTO> =>
    request('GET /api/platform/environments/{environmentId}/runtime', {
      path: environmentPath(id),
    }),

  /**
   * 请求当前 READY owner 发起受管更新，返回命令接收状态和当前运行快照。
   * {@code SENT_UNCONFIRMED} 不代表 Daemon 已接受或更新已开始，后续进度仍以 runtime 快照为准。
   */
  startEnvironmentUpdate: (id: string): Promise<EnvironmentUpdateStartDTO> =>
    request('POST /api/platform/environments/{environmentId}/update-daemon', {
      path: environmentPath(id),
    }),

  /** 创建完整卡片：name、note 与 daemonConfig 一次提交。 */
  createEnvironment: (data: EnvironmentCreateDTO): Promise<EnvironmentDTO> =>
    request('POST /api/platform/environments', { body: data }),

  /** 整体替换可编辑属性，expectedVersion 参与 CAS。 */
  updateEnvironment: (id: string, data: EnvironmentUpdateDTO): Promise<EnvironmentDTO> =>
    request('PUT /api/platform/environments/{environmentId}', {
      path: environmentPath(id),
      body: data,
    }),

  /** 签发一次性绑定码。 */
  createBindCode: (id: string, expectedVersion: string): Promise<EnvironmentBindCodeDTO> =>
    request('POST /api/platform/environments/{environmentId}/bind-codes', {
      path: environmentPath(id),
      body: { expectedVersion },
    }),

  deleteEnvironment: (id: string, expectedVersion: string): Promise<void> =>
    request('DELETE /api/platform/environments/{environmentId}', {
      path: environmentPath(id),
      query: { expectedVersion },
    }),
}
