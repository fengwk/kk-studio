import { request } from '@/shared/api/client'
import { createBuiltinExecution } from '@/shared/api/contracts/ai-runtime'
import type {
  HarnessExecutionAbandonDTO,
  HarnessManualCompactionDTO,
  HarnessModelRequestDebugDTO,
  HarnessModelRequestDebugRequestDTO,
  HarnessProviderRequestPreviewDTO,
  HarnessTurnReceiptDTO,
  HarnessThreadCompactResultDTO,
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
  HarnessThreadStopDTO,
  HarnessThreadStopResultDTO,
  HarnessThreadTreeNodeDTO,
  HarnessThreadYoloUpdateDTO,
  HarnessToolApprovalDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

import type {
  HarnessModelSelectionDTO,
  HarnessUserMessageContentDTO,
} from '@/shared/api/generated/contracts'

export type HarnessThreadCompactRequest =
  | { expectedHeadEntryId: string; turnId?: never }
  | { turnId: string; expectedHeadEntryId?: never }

export type HarnessThreadTurnRequest =
  | {
      expectedHeadEntryId: string
      agentId: string
      modelOverride?: HarnessModelSelectionDTO
      contents: HarnessUserMessageContentDTO[]
    }
  | {
      turnId: string
      contents: HarnessUserMessageContentDTO[]
    }

interface GetThreadSnapshotOptions {
  afterEntryId?: string | null
  signal?: AbortSignal
}

interface GetThreadTreeOptions {
  signal?: AbortSignal
}

interface GetCompactionAvailabilityOptions {
  signal?: AbortSignal
}

/** Harness runtime 的 UI 调用入口；路由、参数与响应类型全部来自生成契约。 */
export const harnessService = {
  /** 既有执行根的开轮与追加；写授权来自认证账号和服务端的会话放置。 */
  sendThreadTurn: (
    threadId: string,
    data: HarnessThreadTurnRequest,
    idempotencyKey: string,
  ): Promise<HarnessTurnReceiptDTO> => {
    const body = 'turnId' in data ? data : {
      expectedHeadEntryId: data.expectedHeadEntryId,
      agentId: data.agentId,
      ...(data.modelOverride ? { modelOverride: createBuiltinExecution(data.modelOverride) } : {}),
      contents: data.contents,
    }
    return request('POST /api/harness/threads/{threadId}/turns', { path: { threadId }, body }, { idempotencyKey })
  },

  getThreadSnapshot: (
    threadId: string,
    options?: GetThreadSnapshotOptions,
  ): Promise<HarnessThreadSnapshotDTO> =>
    request(
      'GET /api/harness/threads/{threadId}',
      {
        path: { threadId },
        query: options?.afterEntryId ? { afterEntryId: options.afterEntryId } : {},
      },
      { signal: options?.signal },
    ),

  getThreadTree: (
    threadId: string,
    options?: GetThreadTreeOptions,
  ): Promise<HarnessThreadTreeNodeDTO[]> =>
    request(
      'GET /api/harness/threads/{threadId}/tree',
      { path: { threadId } },
      { signal: options?.signal },
    ),

  getCompactionAvailability: (
    threadId: string,
    options?: GetCompactionAvailabilityOptions,
  ): Promise<HarnessManualCompactionDTO> =>
    request(
      'GET /api/harness/threads/{threadId}/compaction-availability',
      { path: { threadId } },
      { signal: options?.signal },
    ),

  compactThread: (
    threadId: string,
    data: HarnessThreadCompactRequest,
  ): Promise<HarnessThreadCompactResultDTO> =>
    request('POST /api/harness/threads/{threadId}/compact', {
      path: { threadId },
      body: data,
    }),

  getModelRequestDebug: (
    threadId: string,
    data: HarnessModelRequestDebugRequestDTO,
  ): Promise<HarnessModelRequestDebugDTO> =>
    request('POST /api/harness/builtin/threads/{threadId}/model-request-debug', {
      path: { threadId },
      body: data,
    }),

  previewHistoricalRequest: (
    sessionId: string,
    entryId: string,
  ): Promise<HarnessProviderRequestPreviewDTO> =>
    request(
      'GET /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request',
      { path: { sessionId, entryId } },
    ),

  setThreadYolo: (
    threadId: string,
    data: HarnessThreadYoloUpdateDTO & { turnId: string },
  ): Promise<HarnessThreadDTO> =>
    (request as unknown as (route: string, args: { path: { threadId: string }; body: typeof data }) => Promise<HarnessThreadDTO>)(
      'PUT /api/harness/threads/{threadId}/yolo', { path: { threadId }, body: data },
    ),

  stopThread: (
    threadId: string,
    data: HarnessThreadStopDTO & { turnId: string },
  ): Promise<HarnessThreadStopResultDTO> =>
    (request as unknown as (route: string, args: { path: { threadId: string }; body: typeof data }) => Promise<HarnessThreadStopResultDTO>)(
      'POST /api/harness/threads/{threadId}/stop', { path: { threadId }, body: data },
    ),

  /**
   * 显式放弃等待一个未确认退出事实。服务端按 `(threadId, executionId, expectedVersion)`
   * CAS；重复放弃或已真实确认的执行安全 replay，返回当前完整快照。
   */
  abandonExecution: (
    threadId: string,
    executionId: string,
    data: HarnessExecutionAbandonDTO,
  ): Promise<HarnessThreadSnapshotDTO> =>
    request('POST /api/harness/threads/{threadId}/executions/{executionId}/abandon', {
      path: { threadId, executionId },
      body: data,
    }),

  decideApproval: (
    threadId: string,
    toolInvocationId: string,
    data: HarnessToolApprovalDTO & { turnId: string },
  ): Promise<ToolInvocationDTO> =>
    (request as unknown as (route: string, args: { path: { threadId: string; toolInvocationId: string }; body: typeof data }) => Promise<ToolInvocationDTO>)(
      'PUT /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/approval', {
        path: { threadId, toolInvocationId }, body: data,
      },
    ),
}
