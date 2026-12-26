import { subagentSelectionIssue, SUBAGENT_ISSUE_KEYS } from '@/features/catalog/subagent-selection'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import type {
  AgentDraft,
  ModelDraft,
  ModelGroupDraft,
  ProviderDraft,
  ResourceModal,
} from '@/features/catalog/ai-console-types'
import {
  toEditableAgent,
  toEditableAgentUpdate,
  toEditableModel,
  toEditableModelGroup,
  toEditableProvider,
  toEditableProviderUpdate,
} from '@/features/catalog/ai-resource-draft-codecs'
import { translate } from '@/shared/i18n'
import { DraftError, type ResourceFieldKey } from '@/features/catalog/draft-error'

export interface ResourceFormValidationResult {
  ok: boolean
  message: string
  fields: Partial<Record<ResourceFieldKey, string>>
}

function mapError(error: unknown): ResourceFormValidationResult {
  if (error instanceof DraftError) {
    return { ok: false, message: error.message, fields: { [error.field]: error.message } }
  }
  const message = toUserFacingErrorMessage(error, 'ai.catalog.validation.saveForm')
  return { ok: false, message, fields: { general: message } }
}

/** 提交前本地校验：按资源种类分派到各自的校验体；DraftError 落到对应字段，其余错误落到表单级提示。 */
export function validateResourceDraft(
  modal: ResourceModal,
  drafts: {
    providerDraft: ProviderDraft
    modelDraft: ModelDraft
    modelGroupDraft: ModelGroupDraft
    agentDraft: AgentDraft
  },
  agents: AgentDTO[] = [],
): ResourceFormValidationResult {
  try {
    if (modal.kind === 'provider') {
      return validateProviderDraft(modal, drafts.providerDraft)
    }
    if (modal.kind === 'model') {
      if (modal.resourceKind === 'GROUP') {
        return validateModelGroupDraft(drafts.modelGroupDraft)
      }
      return validateModelDraft(drafts.modelDraft)
    }
    return validateAgentDraft(modal, drafts.agentDraft, agents)
  } catch (error) {
    return mapError(error)
  }
}

/** 提供商：名称必填；转换器同时验证连接与凭据形状。 */
function validateProviderDraft(
  modal: ResourceModal,
  draft: ProviderDraft,
): ResourceFormValidationResult {
  if (!draft.name.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.providerName'),
      fields: { name: translate('ai.catalog.validation.name') },
    }
  }
  if (modal.mode === 'edit') {
    toEditableProviderUpdate(draft)
  } else {
    toEditableProvider(draft)
  }
  return { ok: true, message: '', fields: {} }
}

/** 模型组：名称必填且至少要有一个成员。 */
function validateModelGroupDraft(draft: ModelGroupDraft): ResourceFormValidationResult {
  if (!draft.name.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.modelName'),
      fields: { name: translate('ai.catalog.validation.name') },
    }
  }
  if (draft.members.length === 0) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.groupMembers'),
      fields: { group: translate('ai.catalog.validation.groupMembers') },
    }
  }
  toEditableModelGroup(draft)
  return { ok: true, message: '', fields: {} }
}

/**
 * 单个模型：先确认存在变体且默认变体属于其中之一，再校验名称、提供商与输入模态；
 * 顺序即用户修正顺序，不要合并。
 */
function validateModelDraft(draft: ModelDraft): ResourceFormValidationResult {
  const ids = draft.variants.map((variant) => variant.id.trim()).filter(Boolean)
  if (ids.length === 0) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.variantAddOne'),
      fields: { variants: translate('ai.catalog.validation.addVariant') },
    }
  }
  if (!ids.includes(draft.defaultVariant.trim())) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.defaultVariant'),
      fields: { defaultVariant: translate('ai.catalog.validation.defaultVariantField') },
    }
  }
  if (!draft.name.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.modelName'),
      fields: { name: translate('ai.catalog.validation.name') },
    }
  }
  if (!draft.providerName.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.provider'),
      fields: { providerName: translate('ai.catalog.validation.provider') },
    }
  }
  if (draft.inputModalities.length === 0) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.inputModality'),
      fields: { inputModalities: translate('ai.catalog.validation.inputModality') },
    }
  }
  toEditableModel(draft)
  return { ok: true, message: '', fields: {} }
}

/** Agent：名称必填；builtin driver 必须有默认模型。 */
function validateAgentDraft(
  modal: ResourceModal,
  draft: AgentDraft,
  agents: AgentDTO[],
): ResourceFormValidationResult {
  if (!draft.name.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.agentName'),
      fields: { name: translate('ai.catalog.validation.name') },
    }
  }
  if (draft.driver.trim() === 'builtin' && !draft.defaultModelId.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.agentModel'),
      fields: { defaultModelId: translate('ai.catalog.validation.agentModel') },
    }
  }
  if (draft.driver.trim() === 'local' && !draft.environmentId.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.environmentId'),
      fields: { environmentId: translate('ai.catalog.validation.environmentId') },
    }
  }
  if (draft.driver.trim() === 'local' && !draft.runtime.trim()) {
    return {
      ok: false,
      message: translate('ai.catalog.validation.localRuntime'),
      fields: { runtime: translate('ai.catalog.validation.localRuntime') },
    }
  }
  const selected = draft.driver === 'builtin' ? agents.filter(agent => draft.subagentIds.includes(agent.id)) : []
  for (const agent of selected) {
    const issue = subagentSelectionIssue(
      agent, selected, modal.kind === 'agent' && modal.mode === 'edit' ? modal.id : undefined,
    )
    if (issue) {
      const message = translate(SUBAGENT_ISSUE_KEYS[issue])
      return { ok: false, message, fields: { subagentIds: message } }
    }
  }
  if (modal.mode === 'edit') {
    toEditableAgentUpdate(draft)
  } else {
    toEditableAgent(draft)
  }
  return { ok: true, message: '', fields: {} }
}
