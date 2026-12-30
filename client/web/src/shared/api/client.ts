import { notifySessionExpired, pageIdentity } from './session-expiry'
import { API_RESPONSE_TYPES, type ApiRoutes } from './generated/contracts'
import { getLocale, translate } from '@/shared/i18n'

interface RequestOptions {
  signal?: AbortSignal
  timeoutMs?: number
  trashConfirmation?: string
  idempotencyKey?: string
}

interface FetchRequestConfig extends RequestOptions {
  method?: string
  body?: unknown
  responseType?: 'json' | 'text' | 'blob'
  readResponse?: (response: Response) => Promise<unknown>
}

/** 页面账号绑定代次变化或锁定时中止请求；unsent 表示请求尚未发出浏览器。 */
export class PageAccountAbortError extends Error {
  readonly unsent: boolean

  constructor(message: string, unsent: boolean) {
    super(message)
    this.name = 'AbortError'
    this.unsent = unsent
  }
}

export class ApiError extends Error {
  readonly status?: number
  readonly code?: string
  readonly errors?: Record<string, unknown>
  readonly reason?: string
  readonly detail?: string

  constructor(
    message: string,
    status?: number,
    code?: string,
    errors?: Record<string, unknown>,
    reason?: string,
    detail?: string,
  ) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.errors = errors
    this.reason = reason
    this.detail = detail
  }
}

/** version 过期或 Thread 未处于静默状态；调用方必须先刷新再重试。 */
export function isConflictError(error: unknown): error is ApiError {
  return error instanceof ApiError && error.status === 409
}

/** 仅匹配后端显式暴露的稳定冲突分类；通用 409 不能据此自动重试。 */
export function isConflictReason(error: unknown, reason: string): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.reason === reason
  )
}

/** 请求的资源已不存在；调用方可以丢弃过期的本地引用。 */
export function isNotFoundError(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404
}

/** 确定的 4xx 终态：401/408/429 保留原请求供恢复，其余 4xx 视为拒绝。 */
export function isTerminalClientError(error: unknown): boolean {
  return error instanceof ApiError
    && typeof error.status === 'number'
    && error.status >= 400
    && error.status < 500
    && error.status !== 401
    && error.status !== 408
    && error.status !== 429
}

/** 首次请求未发出可重新编辑；重试未发出不能证明之前的提交失败。 */
export function isDefiniteWriteFailure(error: unknown, retrying: boolean): boolean {
  return isTerminalClientError(error) || (!retrying && error instanceof PageAccountAbortError && error.unsent)
}

/** 后端回执中的去敏失败原因；没有可展示文本时返回 null。 */
export function apiErrorDetail(error: unknown): string | null {
  if (error instanceof ApiError) {
    if (typeof error.detail === 'string' && error.detail.length > 0) {
      return error.detail
    }
  }
  return null
}

function statusToFallbackCode(status: number): string {
  if (
    status === 400 ||
    status === 405 ||
    status === 406 ||
    status === 413 ||
    status === 415 ||
    status === 422
  ) {
    return 'validation'
  }
  if (status === 401) {
    return 'unauthorized'
  }
  if (status === 403) {
    return 'forbidden'
  }
  if (status === 404) {
    return 'not_found'
  }
  if (status === 409) {
    return 'conflict'
  }
  if (status === 502 || status === 504) {
    return 'upstream_failed'
  }
  if (status === 503) {
    return 'unavailable'
  }
  return 'internal'
}

/** 解析路径模板中的单段参数与尾段通配参数。 */
function resolvePath(
  pathTemplate: string,
  pathParams?: Record<string, unknown>,
): string {
  return pathTemplate.replace(/\{(\*?)([^}]+)\}/g, (_match, isWildcard, paramName) => {
    const rawVal = pathParams?.[paramName]
    if (rawVal === undefined || rawVal === null) {
      throw new Error(`Missing path parameter: ${paramName}`)
    }
    const str = String(rawVal)
    if (isWildcard) {
      return str
        .split('/')
        .map((seg) => encodeURIComponent(seg))
        .join('/')
    }
    return encodeURIComponent(str)
  })
}

/** 将查询参数拼接到已有 URL 路径后。 */
function appendQueryParams(
  urlPath: string,
  queryParams?: Record<string, unknown>,
): string {
  if (!queryParams) {
    return urlPath
  }
  const searchParams = new URLSearchParams()
  for (const [key, val] of Object.entries(queryParams)) {
    if (val === undefined || val === null) {
      continue
    }
    if (Array.isArray(val)) {
      for (const item of val) {
        if (item !== undefined && item !== null) {
          searchParams.append(key, String(item))
        }
      }
    } else {
      searchParams.set(key, String(val))
    }
  }
  const queryString = searchParams.toString()
  if (!queryString) {
    return urlPath
  }
  const separator = urlPath.includes('?') ? '&' : '?'
  return `${urlPath}${separator}${queryString}`
}

/** 从形如 "METHOD /path" 的路由定义提取方法与模板。 */
function parseRoute(route: string): { method: string; pathTemplate: string } {
  const trimmed = route.trim()
  const spaceIdx = trimmed.indexOf(' ')
  if (spaceIdx === -1) {
    return { method: 'GET', pathTemplate: trimmed }
  }
  return {
    method: trimmed.slice(0, spaceIdx).toUpperCase(),
    pathTemplate: trimmed.slice(spaceIdx + 1).trim(),
  }
}

function isBinaryBody(body: unknown): boolean {
  if (typeof FormData !== 'undefined' && body instanceof FormData) {
    return true
  }
  if (typeof Blob !== 'undefined' && body instanceof Blob) {
    return true
  }
  if (typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer) {
    return true
  }
  if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) {
    return true
  }
  return false
}

/**
 * 集中底层 fetch 执行器，供 request() 与下载等非路由表流（如 session 文件下载）复用。
 */
export async function executeFetch<T = unknown>(
  inputUrl: string,
  config: FetchRequestConfig = {},
): Promise<T> {
  const method = (config.method ?? 'GET').toUpperCase()
  const headers: Record<string, string> = {
    'Accept-Language': getLocale(),
    Accept: 'application/json, text/plain, */*',
  }
  const identity = pageIdentity
  const login = inputUrl === '/api/auth/login'
  const bootstrap = inputUrl === '/api/auth/me' || inputUrl === '/api/auth/deployment'
  if (identity?.accountId === null && !login && !bootstrap) {
    throw new PageAccountAbortError('Page account locked', true)
  }
  if (identity?.accountId && !login) headers['X-Studio-Account'] = identity.accountId
  if (config.trashConfirmation !== undefined) headers['Trash-Confirmation'] = config.trashConfirmation
  if (config.idempotencyKey !== undefined) headers['Idempotency-Key'] = config.idempotencyKey

  let bodyPayload: BodyInit | undefined
  if (config.body !== undefined) {
    if (typeof config.body === 'string' || isBinaryBody(config.body)) {
      bodyPayload = config.body as BodyInit
    } else {
      bodyPayload = JSON.stringify(config.body)
      headers['Content-Type'] = 'application/json'
    }
  }

  const timeoutMs = config.timeoutMs !== undefined ? config.timeoutMs : 60000
  const controller = new AbortController()
  let isTimedOut = false
  let timer: ReturnType<typeof setTimeout> | undefined

  if (timeoutMs > 0) {
    timer = setTimeout(() => {
      isTimedOut = true
      controller.abort(new DOMException('Request timeout', 'TimeoutError'))
    }, timeoutMs)
  }

  const externalSignal = config.signal
  let abortListener: (() => void) | undefined
  if (externalSignal) {
    if (externalSignal.aborted) {
      if (timer !== undefined) {
        clearTimeout(timer)
      }
      throw externalSignal.reason ?? new DOMException('The operation was aborted', 'AbortError')
    }
    abortListener = () => {
      controller.abort(externalSignal.reason)
    }
    externalSignal.addEventListener('abort', abortListener, { once: true })
  }

  try {
    const response = await fetch(inputUrl, {
      ...(bootstrap && { cache: 'no-store' }),
      method,
      headers,
      body: bodyPayload,
      signal: controller.signal,
    })
    if (!response.ok) throw await problemError(response)
    if (identity !== pageIdentity) throw new PageAccountAbortError('Page account changed', false)
    const value = config.readResponse
      ? await config.readResponse(response) as T
      : await readSuccess<T>(response, config.responseType)
    if (identity !== pageIdentity) throw new PageAccountAbortError('Page account changed', false)
    return value
  } catch (error: unknown) {
    if (identity !== pageIdentity) throw new PageAccountAbortError('Page account changed', false)
    if (error instanceof ApiError && error.status === 401 && error.reason === 'NOT_AUTHENTICATED') notifySessionExpired()
    if (isTimedOut) {
      throw new ApiError('Request timeout', undefined, 'timeout')
    }
    if (externalSignal?.aborted) {
      throw error
    }
    if (error instanceof ApiError) {
      throw error
    }
    const message = error instanceof Error ? error.message : translate('shared.requestFailed')
    throw new ApiError(message, undefined, 'network_error')
  } finally {
    if (timer !== undefined) {
      clearTimeout(timer)
    }
    if (externalSignal && abortListener) {
      externalSignal.removeEventListener('abort', abortListener)
    }
  }
}

export async function problemError(response: Response): Promise<ApiError> {
  let problem: Record<string, unknown> = {}
  if (response.headers.get('content-type')?.toLowerCase().split(';')[0]?.trim() === 'application/problem+json') {
    const text = await response.text()
    try {
      const value: unknown = JSON.parse(text)
      if (value && typeof value === 'object' && !Array.isArray(value)) {
        problem = value as Record<string, unknown>
      }
    } catch {
      // 格式错误时使用稳定的 HTTP 回退。
    }
  }
  const errors = problem.errors
  return new ApiError(
    typeof problem.title === 'string' ? problem.title : translate('shared.requestFailed'),
    response.status,
    typeof problem.code === 'string' ? problem.code : statusToFallbackCode(response.status),
    errors && typeof errors === 'object' && !Array.isArray(errors) ? errors as Record<string, unknown> : undefined,
    typeof problem.reason === 'string' ? problem.reason : undefined,
    typeof problem.detail === 'string' ? problem.detail : undefined,
  )
}

async function readSuccess<T>(response: Response, responseType: FetchRequestConfig['responseType']): Promise<T> {
  if (response.status === 204 || response.status === 205) {
    return undefined as T
  }

  const contentType = response.headers.get('content-type')?.split(';')[0]?.trim().toLowerCase() ?? ''

  if (responseType === 'blob') {
    return await response.blob() as T
  }
  if (responseType === 'text') {
    return await response.text() as T
  }

  const isJson = contentType === 'application/json' || contentType.endsWith('+json')
  const unexpectedContentType = () => new ApiError(
    'Expected a JSON response', response.status, 'unexpected_content_type',
  )
  if (responseType === 'json' && contentType && !isJson) {
    throw unexpectedContentType()
  }
  if (isJson || !contentType) {
    const rawText = await response.text()
    // A bodyless success can omit Content-Type; a nonempty JSON response cannot.
    if (responseType === 'json' && !isJson && rawText.length > 0) {
      throw unexpectedContentType()
    }
    if (rawText.trim().length === 0) {
      return undefined as T
    }
    return JSON.parse(rawText) as T
  }

  if (contentType.startsWith('text/')) {
    return await response.text() as T
  }

  return (await response.blob()) as T
}

type QueryArgs<T> = T extends { query: infer Q }
  ? Record<never, never> extends Q ? { query?: Q } : { query: Q }
  : Record<never, never>
type RouteArgs<R extends keyof ApiRoutes> =
  Pick<ApiRoutes[R], Extract<keyof ApiRoutes[R], 'path' | 'body'>> & QueryArgs<ApiRoutes[R]>
const skillSave = 'POST /api/platform/skill-repositories'
type RouteResponse<R extends keyof ApiRoutes> = ApiRoutes[R]['response'] | (R extends typeof skillSave ? undefined : never)

// 生成契约只给出 text/blob 的运行时标记；由编译器检查无正文路由无遗漏、无多余。
const voidRoutes = {
  'DELETE /api/chat-spaces/{spaceId}/agents/{id}': true,
  'DELETE /api/chat-spaces/{spaceId}/environments/{id}': true,
  'DELETE /api/chat-spaces/{spaceId}/groups/{groupId}': true,
  'DELETE /api/chat-spaces/{spaceId}/members/{userId}': true,
  'DELETE /api/chat-spaces/{spaceId}/membership': true,
  'DELETE /api/chat-spaces/{spaceId}/schedules/{id}': true,
  'DELETE /api/chat-spaces/{spaceId}/sessions/{id}': true,
  'DELETE /api/chat-spaces/{spaceId}/trash/{id}': true,
  'DELETE /api/me/plugins/{pluginId}/auth': true,
  'DELETE /api/platform/agents/{id}': true,
  'DELETE /api/platform/environments/{environmentId}': true,
  'DELETE /api/platform/models/{*name}': true,
  'DELETE /api/platform/providers/{name}': true,
  'DELETE /api/platform/storage/uploads/{uploadId}': true,
  'PATCH /api/chat-spaces/{spaceId}/groups/{groupId}': true,
  'PATCH /api/chat-spaces/{spaceId}/sessions/{id}': true,
  'POST /api/auth/logout': true,
  'POST /api/chat-spaces/{spaceId}/trash/{id}/restore': true,
  'POST /api/harness/builtin/threads/{threadId}/stream-catchup': true,
  'POST /api/harness/threads/{threadId}/jobs/cancel': true,
  'POST /api/ide/environments/{environmentId}/views/{viewId}/apply-mobile-layout': true,
  'POST /api/ide/environments/{environmentId}/views/{viewId}/close': true,
  'PUT /api/auth/password': true,
  'PUT /api/chat-spaces/{spaceId}/agents/{id}': true,
  'PUT /api/chat-spaces/{spaceId}/environments/{id}': true,
  'PUT /api/chat-spaces/{spaceId}/groups/{groupId}/position': true,
  'PUT /api/chat-spaces/{spaceId}/members/{userId}': true,
  'PUT /api/chat-spaces/{spaceId}/sessions/{id}/position': true,
  'PUT /api/harness/threads/{threadId}/local-turns/{runId}/approvals/{approvalId}': true,
} satisfies { [R in keyof ApiRoutes as ApiRoutes[R]['response'] extends void ? R : never]: true }

/**
 * 构造类型化路由的完整相对 URL（包含路径参数替换与查询参数拼接）。
 */
export function url<R extends keyof ApiRoutes>(route: R, args: RouteArgs<R>): string {
  const { pathTemplate } = parseRoute(route)
  const params = args as { path?: Record<string, unknown>; query?: Record<string, unknown> }
  return appendQueryParams(resolvePath(pathTemplate, params.path), params.query)
}

/**
 * 前端核心类型化 fetch 请求。
 */
export function request<R extends keyof ApiRoutes>(
  route: R,
  args: RouteArgs<R>,
  options?: RequestOptions,
): Promise<RouteResponse<R>> {
  const { method } = parseRoute(route)
  const params = args as { body?: unknown }
  const removingSkillRepository = route === skillSave
    && (params.body as ApiRoutes[typeof skillSave]['body']).selectedPaths.length === 0
  return executeFetch<RouteResponse<R>>(url(route, args), {
    method,
    body: params.body,
    signal: options?.signal,
    timeoutMs: options?.timeoutMs,
    trashConfirmation: options?.trashConfirmation,
    idempotencyKey: options?.idempotencyKey,
    readResponse: async response => {
      const value = await readSuccess(response, API_RESPONSE_TYPES[route] ?? 'json')
      if (value == null && !(route in voidRoutes) && !(removingSkillRepository && response.status === 204)) {
        throw new ApiError('Expected a response body', response.status, 'empty_response')
      }
      return value
    },
  })
}
