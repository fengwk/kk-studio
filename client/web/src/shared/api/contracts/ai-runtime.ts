import type {
  HarnessExecutionSelectionDTO,
  HarnessImageInputTier,
  HarnessModelOverrideDTO,
} from '@/shared/api/generated/contracts'

export type {
  EntryType,
  HarnessUserMessageContentDTO,
} from '@/shared/api/generated/contracts'

/** 图片输入档位；Wire 与 durable 均采用 720P / 1080P / ORIGINAL。 */
export type ImageInputTier = HarnessImageInputTier

const BUILTIN_DRIVER = 'builtin'
const LOCAL_DRIVER = 'local'

export interface BuiltinModelSelection {
  modelId: string
  variant: string | null
}

export interface LocalModelSelection {
  model: string | null
  effort: string | null
}

export function createBuiltinExecution(
  modelId: string,
  variant?: string | null,
  modelName: string | null = null,
): HarnessExecutionSelectionDTO {
  const resolvedVariant = variant?.trim()
  return {
    driver: BUILTIN_DRIVER,
    settings: {
      modelId,
      variant: resolvedVariant ? resolvedVariant : null,
    },
    modelName,
  }
}

export function createLocalExecution(
  model: string | null | undefined,
  effort: string | null | undefined,
): HarnessExecutionSelectionDTO {
  const resolvedModel = model?.trim() || null
  const resolvedEffort = effort?.trim() || null
  return {
    driver: LOCAL_DRIVER,
    settings: {
      ...(resolvedModel ? { model: resolvedModel } : {}),
      ...(resolvedEffort ? { effort: resolvedEffort } : {}),
    },
    modelName: resolvedModel,
  }
}

/** 复制 execution selection；设置对象按 JSON 对象复制，不共享引用。 */
export function copyExecutionSelection(
  execution: HarnessExecutionSelectionDTO | null,
): HarnessExecutionSelectionDTO | null {
  if (execution == null) {
    return null
  }
  return {
    driver: execution.driver,
    settings: isPlainRecord(execution.settings) ? { ...execution.settings } : {},
    modelName: execution.modelName,
  }
}

export function getBuiltinModelSelection(
  execution: unknown,
): BuiltinModelSelection | null {
  if (!isPlainRecord(execution)) {
    return null
  }
  const candidate = execution as { driver?: unknown; settings?: unknown }
  if (candidate.driver !== BUILTIN_DRIVER || !isPlainRecord(candidate.settings)) {
    return null
  }
  const settings = candidate.settings as { modelId?: unknown; variant?: unknown }
  if (typeof settings.modelId !== 'string' || !settings.modelId.trim()) {
    return null
  }
  if (!(settings.variant === undefined || settings.variant === null || typeof settings.variant === 'string')) {
    return null
  }
  const variant = typeof settings.variant === 'string' ? settings.variant.trim() || null : null
  return {
    modelId: settings.modelId.trim(),
    variant,
  }
}

export function getLocalModelSelection(
  execution: unknown,
): LocalModelSelection | null {
  if (!isPlainRecord(execution)) {
    return null
  }
  const { driver, settings } = execution as { driver?: unknown; settings?: unknown }
  if (driver !== LOCAL_DRIVER || !isPlainRecord(settings)) {
    return null
  }
  const { model, effort } = settings as { model?: unknown; effort?: unknown }
  return {
    model: typeof model === 'string' ? model.trim() || null : null,
    effort: typeof effort === 'string' ? effort.trim() || null : null,
  }
}

/** Convert a stored execution selection into the request-only override union. */
export function modelOverrideOfExecution(
  execution: HarnessExecutionSelectionDTO | null,
): HarnessModelOverrideDTO | undefined {
  if (execution == null) {
    return undefined
  }
  if (execution.driver === BUILTIN_DRIVER) {
    const selection = getBuiltinModelSelection(execution)
    if (selection == null) {
      return undefined
    }
    return {
      type: 'BUILTIN',
      modelId: selection.modelId,
      ...(selection.variant ? { variant: selection.variant } : {}),
    }
  }
  if (execution.driver === LOCAL_DRIVER) {
    const selection = getLocalModelSelection(execution)
    if (selection == null || (!selection.model && !selection.effort)) {
      return undefined
    }
    return {
      type: 'LOCAL',
      ...(selection.model ? { model: selection.model } : {}),
      ...(selection.effort ? { effort: selection.effort } : {}),
    }
  }
  return undefined
}

export function isSameExecution(a: unknown, b: unknown): boolean {
  if (a === b) return true
  if (a == null || b == null || typeof a !== 'object' || typeof b !== 'object') return false
  const execA = a as { driver?: unknown; settings?: unknown }
  const execB = b as { driver?: unknown; settings?: unknown }
  if (typeof execA.driver !== 'string' || execA.driver !== execB.driver) return false
  if (execA.driver === BUILTIN_DRIVER) {
    const modelA = getBuiltinModelSelection(a)
    const modelB = getBuiltinModelSelection(b)
    if (modelA == null || modelB == null) return false
    return modelA.modelId === modelB.modelId && modelA.variant === modelB.variant
  }
  if (execA.driver === LOCAL_DRIVER) {
    const modelA = getLocalModelSelection(a)
    const modelB = getLocalModelSelection(b)
    if (modelA == null || modelB == null) return false
    return modelA.model === modelB.model && modelA.effort === modelB.effort
  }
  return stableStringify(execA.settings) === stableStringify(execB.settings)
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return false
  }
  const prototype = Object.getPrototypeOf(value)
  return prototype === Object.prototype || prototype === null
}

function stableStringify(value: unknown): string {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value) ?? 'undefined'
  }
  if (Array.isArray(value)) {
    return `[${value.map(stableStringify).join(',')}]`
  }
  const record = value as Record<string, unknown>
  return `{${Object.keys(record).sort().map((key) => `${JSON.stringify(key)}:${stableStringify(record[key])}`).join(',')}}`
}
