import type { ProviderDraft } from '@/features/catalog/ai-console-types'
import { trimToNull } from '@/features/catalog/ai-resource-draft-primitives'
import { DraftError } from '@/features/catalog/draft-error'
import { assembleHttpStatusCodeList, IntegerListValidationError } from '@/shared/lib/integer-list'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { translate } from '@/shared/i18n'
import type {
  ProviderCreateDTO,
  ProviderDTO,
  ProviderUpdateDTO,
} from '@/shared/api/generated/contracts'

function validateBaseUrl(value: string): string | null {
  const text = trimToNull(value)
  if (text === null) return null
  if (
    !/^https?:\/\//i.test(text) ||
    /\s/.test(text) ||
    text.includes('\\') ||
    text.includes('?') ||
    text.includes('#')
  ) {
    throw new DraftError('baseUrl', translate('ai.catalog.validation.providerBaseUrl'))
  }
  const authorityStart = text.indexOf('://') + 3
  const authorityEnd = text.indexOf('/', authorityStart)
  const authority = authorityEnd === -1 ? text.slice(authorityStart) : text.slice(authorityStart, authorityEnd)
  if (!authority || authority.includes('@')) {
    throw new DraftError('baseUrl', translate('ai.catalog.validation.providerBaseUrl'))
  }
  let parsed: URL
  try {
    parsed = new URL(text)
  } catch {
    throw new DraftError('baseUrl', translate('ai.catalog.validation.providerBaseUrl'))
  }
  if (
    (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') ||
    !parsed.hostname ||
    parsed.username !== '' ||
    parsed.password !== '' ||
    parsed.search !== '' ||
    parsed.hash !== ''
  ) {
    throw new DraftError('baseUrl', translate('ai.catalog.validation.providerBaseUrl'))
  }
  return text
}

function timeoutToNull(value: string): string | null {
  const text = trimToNull(value)
  if (text === null) return null
  if (!isCanonicalPositiveSigned64(text)) {
    throw new DraftError('general', translate('ai.catalog.validation.providerTimeout'))
  }
  return text
}

function retryStatusCodes(items: (number | string)[]): number[] {
  try {
    return assembleHttpStatusCodeList(items)
  } catch (error) {
    if (error instanceof IntegerListValidationError) {
      throw new DraftError('general', translate('ai.catalog.validation.httpStatusCodes'))
    }
    throw error
  }
}

export function emptyProviderDraft(): ProviderDraft {
  return {
    name: '',
    description: '',
    providerType: 'openai',
    baseUrl: '',
    credential: '',
    credentialConfigured: false,
    clearCredential: false,
    modelCallTimeoutMillis: '1800000',
    modelCallIdleTimeoutMillis: '120000',
    modelHttpRetryStatusCodes: null,
  }
}

export function toProviderDraft(provider: ProviderDTO): ProviderDraft {
  return {
    name: provider.name,
    description: provider.description || '',
    providerType: provider.providerType,
    baseUrl: provider.baseUrl || '',
    credential: '',
    credentialConfigured: provider.credential.configured,
    clearCredential: false,
    modelCallTimeoutMillis: String(provider.modelCallTimeoutMillis),
    modelCallIdleTimeoutMillis: String(provider.modelCallIdleTimeoutMillis),
    modelHttpRetryStatusCodes:
      provider.modelHttpRetryStatusCodes == null
        ? null
        : [...provider.modelHttpRetryStatusCodes],
  }
}

export function toEditableProvider(draft: ProviderDraft): ProviderCreateDTO {
  const credential = trimToNull(draft.credential)
  return {
    name: draft.name.trim(),
    description: trimToNull(draft.description),
    providerType: draft.providerType,
    baseUrl: validateBaseUrl(draft.baseUrl),
    // 创建只接受 SET：空凭据就是“不配置”，不存在需要保留或清除的既有值。
    credential: credential === null ? null : { operation: 'SET', value: credential },
    modelCallTimeoutMillis: timeoutToNull(draft.modelCallTimeoutMillis),
    modelCallIdleTimeoutMillis: timeoutToNull(draft.modelCallIdleTimeoutMillis),
    modelHttpRetryStatusCodes:
      draft.modelHttpRetryStatusCodes == null
        ? null
        : Array.isArray(draft.modelHttpRetryStatusCodes)
          ? retryStatusCodes(draft.modelHttpRetryStatusCodes)
          : null,
  }
}

export function toEditableProviderUpdate(
  draft: ProviderDraft,
): Omit<ProviderUpdateDTO, 'expectedVersion'> {
  const credential = trimToNull(draft.credential)
  const modelCallTimeoutMillis = timeoutToNull(draft.modelCallTimeoutMillis)
  const modelCallIdleTimeoutMillis = timeoutToNull(draft.modelCallIdleTimeoutMillis)
  // 更新契约的超时字段必填，非空值同样须为正整数毫秒。
  if (modelCallTimeoutMillis === null || modelCallIdleTimeoutMillis === null) {
    throw new DraftError('general', translate('ai.catalog.validation.providerTimeout'))
  }
  return {
    description: trimToNull(draft.description),
    baseUrl: validateBaseUrl(draft.baseUrl),
    // 更新契约必填 SecretUpdate：显式清除、设置新值，或保留既有密钥。
    credential: draft.clearCredential
      ? { operation: 'CLEAR' }
      : credential === null
        ? { operation: 'KEEP' }
        : { operation: 'SET', value: credential },
    modelCallTimeoutMillis,
    modelCallIdleTimeoutMillis,
    modelHttpRetryStatusCodes:
      draft.modelHttpRetryStatusCodes == null
        ? null
        : retryStatusCodes(draft.modelHttpRetryStatusCodes),
  }
}
