import { executeFetch, request, type RequestOptions } from '@/shared/api/client'
import type {
  ApiRoutes,
  EnvironmentIdeChangeDirectoryDTO,
  EnvironmentIdeCloseViewDTO,
  EnvironmentIdeViewBindingDTO,
  EnvironmentIdeViewDTO,
  EnvironmentIdeViewSnapshotDTO,
} from '@/shared/api/generated/contracts'

type ReadViewQuery = ApiRoutes[
  'GET /api/ide/environments/{environmentId}/views/{viewId}'
] extends { query: infer Query } ? Query : never

export type EnvironmentIdeOpenAction = 'create' | 'resume' | 'recover'

export type EnvironmentIdeOpenViewRequest =
  | {
      action: 'create'
      browserSessionId: string
      eventNodeId: string
      connectionId: string
      claimId: string
      intentRevision: string
      directory?: string | null
    }
  | {
      action: 'resume'
      browserSessionId: string
      eventNodeId: string
      connectionId: string
      claimId: string
      intentRevision: string
      expectedDaemonInstanceId: string
      expectedBindingEpoch: string
    }
  | {
      action: 'recover'
      browserSessionId: string
      eventNodeId: string
      connectionId: string
      claimId: string
      intentRevision: string
      originalClaimId: string
      originalEventNodeId: string
      originalConnectionId: string
      expectedDaemonInstanceId?: string
      expectedBindingEpoch?: string
    }

export type EnvironmentIdeOpenedViewDTO = EnvironmentIdeViewDTO & {
  requiresResume: boolean
  entryUrl: string | null
  entryExpiresAt: number | null
}

export interface IdeSessionTimeDTO {
  serverTime: number
  expiresAt: number
}

/** 打开或恢复 view：先完成单次 WS ACK 并持久化 intentRevision，再发一次 PUT。 */
export function openIdeView(
  environmentId: string,
  viewId: string,
  body: EnvironmentIdeOpenViewRequest,
): Promise<EnvironmentIdeOpenedViewDTO> {
  return executeFetch<EnvironmentIdeOpenedViewDTO>(
    `/api/ide/environments/${encodeURIComponent(environmentId)}/views/${encodeURIComponent(viewId)}`,
    { method: 'PUT', body },
  )
}

/** 探测指定 view 的会话 Cookie 有效期；只读不续期。 */
export function probeIdeViewSession(
  sessionUrl: string,
  options?: RequestOptions,
): Promise<IdeSessionTimeDTO> {
  return executeFetch<IdeSessionTimeDTO>(sessionUrl, {
    method: 'GET',
    signal: options?.signal,
    timeoutMs: options?.timeoutMs,
  })
}

/** 续期指定 view 的未失效会话 Cookie；不重新 bootstrap、不修改 epoch。 */
export function renewIdeViewSession(
  sessionUrl: string,
  options?: RequestOptions,
): Promise<IdeSessionTimeDTO> {
  return executeFetch<IdeSessionTimeDTO>(sessionUrl, {
    method: 'POST',
    signal: options?.signal,
    timeoutMs: options?.timeoutMs,
  })
}

/**
 * 纯读单个 view 的权威快照；不创建、不续租、不发票据。
 * 显式 query 参数全部来自当前已 ACK 的浏览器使用意图。
 */
export function readIdeView(
  environmentId: string,
  viewId: string,
  query: ReadViewQuery,
): Promise<EnvironmentIdeViewSnapshotDTO> {
  return request('GET /api/ide/environments/{environmentId}/views/{viewId}', {
    path: { environmentId, viewId },
    query,
  })
}

/** 切换单个 view 的目录；目录选择与最近目录列表已由 Native Open Folder 接管。 */
export function changeIdeViewDirectory(
  environmentId: string,
  viewId: string,
  body: EnvironmentIdeChangeDirectoryDTO,
): Promise<EnvironmentIdeViewDTO> {
  return request('PUT /api/ide/environments/{environmentId}/views/{viewId}/directory', {
    path: { environmentId, viewId },
    body,
  })
}

export function focusIdeTerminal(
  environmentId: string,
  viewId: string,
  body: EnvironmentIdeViewBindingDTO,
): Promise<void> {
  return request('POST /api/ide/environments/{environmentId}/views/{viewId}/focus-terminal', {
    path: { environmentId, viewId },
    body,
  })
}

export function applyIdeMobileLayout(
  environmentId: string,
  viewId: string,
  body: EnvironmentIdeViewBindingDTO,
): Promise<void> {
  return request('POST /api/ide/environments/{environmentId}/views/{viewId}/apply-mobile-layout', {
    path: { environmentId, viewId },
    body,
  })
}

/** Open a server-resolved, read-only attachment copy in an existing bound IDE view. */
export function openIdeAttachment(
  environmentId: string,
  viewId: string,
  sessionId: string,
  resourceId: string,
  body: EnvironmentIdeViewBindingDTO,
): Promise<void> {
  return request('POST /api/ide/environments/{environmentId}/views/{viewId}/attachments/{sessionId}/{resourceId}', {
    path: { environmentId, viewId, sessionId, resourceId },
    body,
  })
}

/** 普通关闭等待 IDE 内用户操作；仅在状态未知并经用户确认时强制关闭。 */
export function closeIdeView(
  environmentId: string,
  viewId: string,
  body: EnvironmentIdeCloseViewDTO,
): Promise<void> {
  return request(
    'POST /api/ide/environments/{environmentId}/views/{viewId}/close',
    { path: { environmentId, viewId }, body },
    body.discard ? undefined : { timeoutMs: 0 },
  )
}
