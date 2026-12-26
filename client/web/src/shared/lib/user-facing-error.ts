import { translate, type TranslationKey } from '@/shared/i18n'
import { ApiError, apiErrorDetail } from '@/shared/api/client'

/**
 * 从任意错误中取出可展示的失败详情：后端去敏 detail 优先，其次 Error/字符串文本。
 * 没有任何可展示文本时返回 null，由调用方决定兜底文案。
 */
export function errorDetailMessage(error: unknown): string | null {
  const detail = apiErrorDetail(error)
  if (detail != null) {
    return detail
  }
  if (error instanceof Error && error.message.trim().length > 0) {
    return error.message
  }
  if (typeof error === 'string' && error.trim().length > 0) {
    return error
  }
  return null
}

/**
 * HTTP 失败只看结构化 status/code：401/403、404、409 与 5xx 各有独立文案，
 * 其余 4xx（字段校验）返回 null，由去敏 detail 继续决定展示文本。
 * 传输层失败没有 status，client 用稳定 code 表达。
 */
export function apiErrorCategoryKey(error: unknown): TranslationKey | null {
  if (!(error instanceof ApiError)) {
    return null
  }
  if (error.status === 401 || error.status === 403) {
    return 'ai.catalog.validation.unauthorized'
  }
  if (error.status === 404) {
    return 'ai.catalog.validation.notFound'
  }
  if (error.status === 409) {
    switch (error.reason) {
      case 'LOCAL_SKILLS_UNSUPPORTED': return 'ai.catalog.form.skillsUnsupported'
      case 'LOCAL_ENVIRONMENT_MISMATCH': return 'ai.catalog.validation.environmentMismatch'
      case 'AGENT_ENVIRONMENT_UNAVAILABLE': return 'ai.catalog.validation.rebindEnvironment'
      case 'LOCAL_RUNTIME_UNSUPPORTED': return 'ai.catalog.validation.runtimeUnavailable'
    }
    return 'ai.catalog.validation.conflict'
  }
  if (error.status !== undefined) {
    return error.status >= 500 ? 'ai.catalog.validation.server' : null
  }
  return error.code === 'network_error' || error.code === 'timeout'
    ? 'ai.catalog.validation.network'
    : null
}

/**
 * 将失败转成用户可读文案：HTTP 分类优先，其次后端 detail，最后使用调用方提供的兜底文案。
 * 本地表单校验错误（DraftError）自带最终文案，由表单直接读取，不经此函数推断。
 */
export function toUserFacingErrorMessage(error: unknown, fallbackKey: TranslationKey): string {
  if (error instanceof ApiError) {
    // DomainException.duplicate 的 code 恒为 'duplicate'、reason 为空，资源种类只在 detail 中区分：
    // ModelService "model name already exists: ..."，ProviderService "provider name already exists: ..."，
    // AgentService "Agent name already exists"。
    if (error.code === 'duplicate') {
      const detail = apiErrorDetail(error) ?? ''
      if (/^model name already exists/i.test(detail)) {
        return translate('ai.catalog.validation.duplicateModel')
      }
      if (/^provider name already exists/i.test(detail)) {
        return translate('ai.catalog.validation.duplicateProvider')
      }
      if (/^Agent name already exists/.test(detail)) {
        return translate('ai.catalog.validation.duplicateAgent')
      }
    }
    // AgentConfigValidator 的工具重名 detail 固定且无 reason 码。
    if (error.code === 'validation' && apiErrorDetail(error)?.startsWith('agent config tools must not contain duplicates')) {
      return translate('ai.catalog.validation.toolsConflict')
    }
  }

  const categoryKey = apiErrorCategoryKey(error)
  if (categoryKey) {
    return translate(categoryKey)
  }
  const detail = apiErrorDetail(error)?.trim()
  return detail || translate(fallbackKey)
}
