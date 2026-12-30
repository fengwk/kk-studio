import { request } from '@/shared/api/client'
import type {
  HarnessExecutionAbandonDTO,
  HarnessManualCompactionDTO,
  HarnessProviderRequestPreviewDTO,
  HarnessRequestSummaryDTO,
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
  HarnessModelOverrideDTO,
  HarnessUserMessageContentDTO,
} from '@/shared/api/generated/contracts'

export type HarnessThreadCompactRequest =
  | { expectedHeadEntryId: string; controlId?: never }
  | { controlId: string; expectedHeadEntryId?: never }

interface HarnessThreadStartRequest {
  controlId?: never
  expectedHeadEntryId: string
  agentId: string
  modelOverride?: HarnessModelOverrideDTO
  contents: HarnessUserMessageContentDTO[]
}

interface HarnessThreadAppendRequest {
  expectedHeadEntryId?: never
  agentId?: never
  modelOverride?: never
  controlId: string
  contents: HarnessUserMessageContentDTO[]
}

export type HarnessThreadTurnRequest = HarnessThreadStartRequest | HarnessThreadAppendRequest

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
  /** 既有执行根的按头启动（Start）与按 controlId 追加（Append）；HTTP 路径保持 /turns。 */
  sendThreadTurn: (
    threadId: string,
    data: HarnessThreadTurnRequest,
    idempotencyKey: string,
  ): Promise<HarnessTurnReceiptDTO> =>
    request('POST /api/harness/threads/{threadId}/turns', { path: { threadId }, body: data }, { idempotencyKey }),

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

  getRequestSummary: (threadId: string): Promise<HarnessRequestSummaryDTO> =>
    request('GET /api/harness/builtin/threads/{threadId}/request-summary', {
      path: { threadId },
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
    data: HarnessThreadYoloUpdateDTO,
  ): Promise<HarnessThreadDTO> =>
    request('PUT /api/harness/threads/{threadId}/yolo', { path: { threadId }, body: data }),

  stopThread: (
    threadId: string,
    data: HarnessThreadStopDTO,
  ): Promise<HarnessThreadStopResultDTO> =>
    request('POST /api/harness/threads/{threadId}/stop', { path: { threadId }, body: data }),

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
    data: HarnessToolApprovalDTO,
  ): Promise<ToolInvocationDTO> =>
    request('PUT /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/approval', {
      path: { threadId, toolInvocationId }, body: data,
    }),
}
