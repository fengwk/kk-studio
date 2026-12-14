import type { TranslationKey } from '@/shared/i18n'

export const modelFailureKindKeys: ReadonlyMap<string, TranslationKey> = new Map([
  ['TRANSIENT', 'ai.runtime.message.modelFailureTransient'],
  ['CONTEXT_LIMIT', 'ai.runtime.message.modelFailureContextLimit'],
  ['REQUEST_BODY_LIMIT', 'ai.runtime.message.modelFailureRequestBodyLimit'],
  ['MEDIA_LIMIT', 'ai.runtime.message.modelFailureMediaLimit'],
  ['AUTHENTICATION', 'ai.runtime.message.modelFailureAuthentication'],
  ['BILLING', 'ai.runtime.message.modelFailureBilling'],
  ['INVALID_REQUEST', 'ai.runtime.message.modelFailureInvalidRequest'],
  ['INVALID_RESPONSE', 'ai.runtime.message.modelFailureInvalidResponse'],
  ['CANCELLED', 'ai.runtime.message.modelFailureCancelled'],
  ['NO_AVAILABLE_MODEL', 'ai.runtime.message.modelFailureNoAvailableModel'],
  ['OUTBOUND_PROXY_CONFLICT', 'ai.runtime.message.modelFailureOutboundProxyConflict'],
])
