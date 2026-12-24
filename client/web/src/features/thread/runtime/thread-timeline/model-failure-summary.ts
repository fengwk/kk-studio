import type { TranslationKey } from '@/shared/i18n'

export const modelFailureKindKeys: ReadonlyMap<string, TranslationKey> = new Map([
  ['LOCAL_INPUT_UNCERTAIN', 'ai.runtime.message.LOCAL_INPUT_UNCERTAIN'],
  ['LOCAL_INPUT_UNANSWERED', 'ai.runtime.message.LOCAL_INPUT_UNANSWERED'],
  ['LOCAL_INPUT_HANDLED', 'ai.runtime.message.LOCAL_INPUT_HANDLED'],
  ['HISTORY_GAP', 'ai.runtime.message.HISTORY_GAP'],
  ['LOCAL_PROTOCOL_ERROR', 'ai.runtime.message.LOCAL_PROTOCOL_ERROR'],
  ['RUNTIME_EXITED', 'ai.runtime.message.RUNTIME_EXITED'],
  ['SESSION_OPEN_FAILED', 'ai.runtime.message.SESSION_OPEN_FAILED'],
  ['LAUNCH_FAILED', 'ai.runtime.message.LAUNCH_FAILED'],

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

export const LOCAL_STEP_ERROR_CODES = ['LOCAL_INPUT_UNCERTAIN', 'LOCAL_INPUT_UNANSWERED', 'LOCAL_INPUT_HANDLED', 'HISTORY_GAP', 'LOCAL_PROTOCOL_ERROR', 'RUNTIME_EXITED', 'SESSION_OPEN_FAILED', 'LAUNCH_FAILED'] as const
