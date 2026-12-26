export type ResourceFieldKey =
  | 'name'
  | 'modelId'
  | 'providerName'
  | 'baseUrl'
  | 'contextWindow'
  | 'inputLimit'
  | 'maxOutputTokens'
  | 'inputModalities'
  | 'variants'
  | 'defaultVariant'
  | 'pricing'
  | 'group'
  | 'fallbackStatusCodes'
  | 'cooldownSeconds'
  | 'model'
  | 'defaultModelId'
  | 'environmentId'
  | 'runtime'
  | 'variant'
  | 'tools'
  | 'skillIds'
  | 'subagentIds'
  | 'general'

/** 本地表单校验错误：直接携带目标字段与已翻译文案，调用方无需按文本反推字段或翻译。 */
export class DraftError extends Error {
  constructor(readonly field: ResourceFieldKey, message: string) {
    super(message)
    this.name = 'DraftError'
  }
}
