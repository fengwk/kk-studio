import type { ModelGroupDraft, ModelGroupMemberDraft } from '@/features/catalog/ai-console-types'
import type { ModelDTO, ModelGroupCreateDTO } from '@/shared/api/generated/contracts'
import {
  MAX_INT32,
  MAX_VARIANT_ID_LENGTH,
  trimToNull,
} from '@/features/catalog/ai-resource-draft-primitives'
import { DraftError } from '@/features/catalog/draft-error'
import { translate } from '@/shared/i18n'

let memberDraftIdSeed = 0

export function newGroupMemberDraft(input?: Partial<Omit<ModelGroupMemberDraft, 'draftId'>>): ModelGroupMemberDraft {
  memberDraftIdSeed += 1
  return {
    draftId: `group-member-${memberDraftIdSeed}`,
    modelName: input?.modelName ?? '',
    variant: input?.variant ?? '',
  }
}

export function emptyModelGroupDraft(): ModelGroupDraft {
  return {
    name: '',
    description: '',
    members: [newGroupMemberDraft()],
    fallbackStatusCodes: [429],
    cooldownSeconds: '0',
  }
}

export function toModelGroupDraft(model: ModelDTO): ModelGroupDraft {
  if (model.type !== 'GROUP') {
    throw new Error(`${model.name} is not a model group`)
  }
  const group = model.group
  if (!group) {
    throw new Error(`GROUP ${model.name} is missing group config`)
  }
  return {
    name: model.name,
    description: model.description || '',
    members: group.members.map((member) => newGroupMemberDraft(member)),
    fallbackStatusCodes: [...group.fallbackStatusCodes],
    cooldownSeconds: String(group.cooldownSeconds),
  }
}

function cooldownToNumber(value: string): number {
  const normalized = value.trim()
  const parsed = Number(normalized)
  if (!/^(?:0|[1-9]\d*)$/.test(normalized) || parsed > MAX_INT32) {
    throw new DraftError('cooldownSeconds', translate('ai.catalog.validation.cooldownSeconds'))
  }
  return parsed
}

function statusCodes(value: (number | string)[]): number[] {
  const result: number[] = []
  for (const item of value) {
    if (typeof item !== 'number' || !Number.isInteger(item) || item < 400 || item > 599) {
      throw new DraftError('fallbackStatusCodes', translate('ai.catalog.validation.httpStatusCodes'))
    }
    result.push(item)
  }
  if (new Set(result).size !== result.length) {
    throw new DraftError('fallbackStatusCodes', translate('ai.catalog.validation.httpStatusCodes'))
  }
  return result
}

/** GROUP 的完整可编辑属性：创建与 PUT 都整体替换，不携带 Provider、ModelID 或单模型配置。 */
export function toEditableModelGroup(draft: ModelGroupDraft): ModelGroupCreateDTO {
  const members = draft.members.map((member) => ({
    modelName: member.modelName.trim(),
    variant: member.variant.trim(),
  }))
  if (members.length === 0) {
    throw new DraftError('group', translate('ai.catalog.validation.groupMembers'))
  }
  const seen = new Set<string>()
  for (const member of members) {
    if (!member.modelName || !member.variant) {
      throw new DraftError('group', translate('ai.catalog.validation.groupMemberInvalid'))
    }
    if (member.variant.length > MAX_VARIANT_ID_LENGTH) {
      throw new DraftError('group', translate('ai.catalog.validation.variantIdLength'))
    }
    const key = `${member.modelName}\u0000${member.variant}`
    if (seen.has(key)) {
      throw new DraftError('group', translate('ai.catalog.validation.groupMemberInvalid'))
    }
    seen.add(key)
  }
  return {
    name: (() => {
      const name = trimToNull(draft.name)
      if (!name) {
        throw new DraftError('name', translate('ai.catalog.validation.name'))
      }
      return name
    })(),
    type: 'GROUP',
    description: trimToNull(draft.description),
    group: {
      members,
      fallbackStatusCodes: statusCodes(draft.fallbackStatusCodes),
      cooldownSeconds: cooldownToNumber(draft.cooldownSeconds),
    },
  }
}
