import type {
  HarnessExecutionSelectionDTO,
  HarnessImageInputTier,
  HarnessModelSelectionDTO,
} from '@/shared/api/generated/contracts'

export type {
  EntryType,
  HarnessUserMessageContentDTO,
} from '@/shared/api/generated/contracts'

/** 图片输入档位；Wire 与 durable 均采用 720P / 1080P / ORIGINAL。 */
export type ImageInputTier = HarnessImageInputTier

const BUILTIN_DRIVER = 'builtin'

export function createBuiltinExecution(
  model: { modelName: string; variant?: string | null } | string,
  variant?: string | null,
): HarnessExecutionSelectionDTO {
  if (typeof model === 'string') {
    return {
      driver: BUILTIN_DRIVER,
      settings: {
        modelName: model,
        variant: variant ?? null,
      },
    }
  }
  return {
    driver: BUILTIN_DRIVER,
    settings: {
      modelName: model.modelName,
      variant: model.variant ?? null,
    },
  }
}

/** 复制 execution settings 的 JSON object；服务端已保证对象形状，非对象值按空对象处理。 */
export function copyExecutionSettings(settings: unknown): Record<string, unknown> {
  return settings !== null && typeof settings === 'object' && !Array.isArray(settings)
    ? { ...(settings as Record<string, unknown>) }
    : {}
}

export function getBuiltinModelSelection(
  execution: unknown,
): HarnessModelSelectionDTO | null {
  if (execution == null || typeof execution !== 'object' || Array.isArray(execution)) {
    return null
  }
  const candidate = execution as { driver?: unknown; settings?: unknown }
  if (candidate.driver !== BUILTIN_DRIVER) {
    return null
  }
  const settings = candidate.settings
  if (settings == null || typeof settings !== 'object' || Array.isArray(settings)) {
    return null
  }
  const s = settings as { modelName?: unknown; variant?: unknown }
  if (typeof s.modelName !== 'string' || !s.modelName.trim()) {
    return null
  }
  const modelVariant = typeof s.variant === 'string' ? s.variant : null
  return {
    modelName: s.modelName,
    variant: modelVariant,
  }
}

export function getLocalModelSelection(
  execution: unknown,
): { model: string | null; effort: string | null } | null {
  if (execution == null || typeof execution !== 'object' || Array.isArray(execution)) {
    return null
  }
  const { driver, settings } = execution as { driver?: unknown; settings?: unknown }
  if (driver !== 'local' || settings == null || typeof settings !== 'object') {
    return null
  }
  const prototype = Object.getPrototypeOf(settings)
  if (prototype !== Object.prototype && prototype !== null) {
    return null
  }
  const { model, effort } = settings as { model?: unknown; effort?: unknown }
  return {
    model: typeof model === 'string' ? model.trim() || null : null,
    effort: typeof effort === 'string' ? effort.trim() || null : null,
  }
}

export function isSameExecution(a: unknown, b: unknown): boolean {
  if (a === b) return true
  if (a == null || b == null || typeof a !== 'object' || typeof b !== 'object') return false
  const execA = a as { driver?: unknown; settings?: unknown }
  const execB = b as { driver?: unknown; settings?: unknown }
  if (execA.driver !== execB.driver) return false
  if (execA.driver === BUILTIN_DRIVER) {
    const modelA = getBuiltinModelSelection(a)
    const modelB = getBuiltinModelSelection(b)
    if (modelA == null || modelB == null) return false
    return modelA.modelName === modelB.modelName && (modelA.variant ?? null) === (modelB.variant ?? null)
  }
  // 服务端按键序规范化 settings，同一选择的 JSON 文本相同。
  return JSON.stringify(execA.settings) === JSON.stringify(execB.settings)
}
