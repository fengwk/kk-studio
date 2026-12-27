import type { CatalogVersion } from '@/shared/api/contracts/base'
import type {
  ModelDTO,
  ModelInputModality,
  ModelPricingDTO,
  PromptCacheRetention,
  ProviderType,
} from '@/shared/api/generated/contracts'
import type { ModelPricingDraft as PricingPlanDraft } from '@/features/catalog/model-pricing-draft'

export interface ProviderDraft {
  name: string
  description: string
  providerType: ProviderType
  baseUrl: string
  /** 新密钥原文；空串表示“不修改”，由 clearCredential 决定 KEEP 还是 CLEAR。 */
  credential: string
  /** 服务端是否已配置密钥；创建表单没有既有密钥，恒为 false。 */
  credentialConfigured: boolean
  /** 编辑时显式清除已配置的密钥；与 credential 互斥。 */
  clearCredential: boolean
  modelCallTimeoutMillis: string
  modelCallIdleTimeoutMillis: string
  modelHttpRetryStatusCodes: (number | string)[] | null
}

/**
 * 一个 Agent model 变体。表单输入使用字符串类型，以便空字段能干净地映射到 wire {@link ModelVariantDTO}
 * 上的 {@code null}/{@code undefined}。
 */
export interface VariantDraft {
  /** 仅客户端使用的 React key。 */
  draftId: string
  id: string
  /** 厂商定义的思考强度；off 表示显式关闭，空串表示协议默认。 */
  reasoningEffort: string
  /** 厂商原生协议请求选项（JSON 文本）。 */
  protocolOptionsJson: string
  /** 提示缓存策略。必填项，由所选 Variant 决定。 */
  promptCacheRetention: PromptCacheRetention | ''
}

/**
 * 单 Model 的完整价格草稿。所有十进制值保持字符串，提交时原样发送；
 * 覆盖/倍率规则与结构化条件也直接使用 wire 形状，确保完整原子替换。
 */
type ModelPricingDraft = PricingPlanDraft

/** 单 Model 的表单草稿。输入保持字符串类型以获得可预测的编辑体验。 */
export interface ModelDraft {
  /** 全局唯一逻辑名。 */
  name: string
  /** 发往上游 Provider 的真实模型标识；可编辑且必填。 */
  modelId: string
  description: string
  providerName: string
  contextWindow: string
  /** 可选的单独输入上限；空串表示未设置，提交时省略 wire 的 limit.input。 */
  inputLimit: string
  maxOutputTokens: string
  tools: boolean
  reasoning: boolean
  midConversationSystemMessages: boolean
  messageLevelEffort: boolean
  /**
   * 提交时非空。新建 model 默认始终包含 {@code TEXT}；切换时通过不可变数组新增/移除项（不进行原地变更）。
   */
  inputModalities: ModelInputModality[]
  defaultVariant: string
  variants: VariantDraft[]
  pricing: ModelPricingDraft
  /** Temporary catalog import explanation; never serialized to ModelConfigDTO. */
  pricingImportNotice?: {
    kind: 'unsupported' | 'excluded'
    supportIssues: string[]
    pricing: ModelPricingDTO | null
  } | null
}

/** 组的成员草稿；顺序即 Fill First 顺序。 */
export interface ModelGroupMemberDraft {
  draftId: string
  modelName: string
  variant: string
}

/** Model Group 表单草稿；不含 Provider、价格、Variant 或能力覆写字段。 */
export interface ModelGroupDraft {
  name: string
  description: string
  members: ModelGroupMemberDraft[]
  fallbackStatusCodes: (number | string)[]
  cooldownSeconds: string
}

export interface AgentDraft {
  name: string
  description: string
  driver: string
  systemPrompt: string
  /** Stable Model UUID; empty means no default Model. */
  defaultModelId: string
  variant: string
  tools: string[]
  /** Ordered skill library UUIDs. */
  skillIds: string[]
  /** Also load skills found in the working directory. */
  useProjectSkills: boolean
  /** Allow cross-session delegation when initiated by the owner. */
  allowDelegation: boolean
  /** Stable Agent UUIDs. */
  subagentIds: string[]
  /** Stable Environment UUID for Local Agents; empty for Builtin Agents. */
  environmentId: string
  runtime: string
  model: string
  effort: string
  nativeAgent: string
  launchArgs: string[]
}

export type ResourceModal =
  | { kind: 'provider'; mode: 'create' }
  | { kind: 'provider'; mode: 'edit'; name: string; expectedVersion: CatalogVersion }
  | { kind: 'model'; mode: 'create'; resourceKind: ModelDTO['type'] }
  | {
      kind: 'model'
      mode: 'edit'
      resourceKind: ModelDTO['type']
      name: string
      expectedVersion: CatalogVersion
    }
  | { kind: 'agent'; mode: 'create' }
  | {
      kind: 'agent'
      mode: 'edit'
      id: string
      name: string
      expectedVersion: CatalogVersion
    }
