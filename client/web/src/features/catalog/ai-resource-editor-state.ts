import { useMemo, useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { apiErrorDetail, isConflictError } from '@/shared/api/client'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import type { ConfirmModalState } from '@/shared/ui/overlays/confirm-modal'
import type { ResourceFieldKey } from '@/features/catalog/draft-error'
import type {
  AgentDraft,
  ModelDraft,
  ModelGroupDraft,
  ProviderDraft,
} from '@/features/catalog/ai-console-types'
import {
  createAgentEditorPlan,
  createModelEditorPlan,
  createProviderEditorPlan,
} from '@/features/catalog/ai-resource-editor-open-plans'
import type { ResourceEditorPlan } from '@/features/catalog/ai-resource-editor-plan-types'

/**
 * 编辑器草稿与校验状态：草稿按资源类型各存一份，打开计划时整体替换；
 * 编辑器开关与表单校验状态同生命周期（一起清空）。
 */
export function useResourceDrafts() {
  const [providerDraft, setProviderDraft] = useState<ProviderDraft>(
    () => createProviderEditorPlan().providerDraft,
  )
  const [modelDraft, setModelDraft] = useState<ModelDraft>(
    () => createModelEditorPlan().modelDraft,
  )
  const [modelGroupDraft, setModelGroupDraft] = useState<ModelGroupDraft>(
    () => createModelEditorPlan().modelGroupDraft,
  )
  const [agentDraft, setAgentDraft] = useState<AgentDraft>(
    () => createAgentEditorPlan().agentDraft,
  )

  function applyPlan(plan: ResourceEditorPlan) {
    if (plan.kind === 'provider') {
      setProviderDraft(plan.providerDraft)
      return
    }
    if (plan.kind === 'model') {
      setModelDraft(plan.modelDraft)
      setModelGroupDraft(plan.modelGroupDraft)
      return
    }
    setAgentDraft(plan.agentDraft)
  }

  return {
    providerDraft,
    modelDraft,
    modelGroupDraft,
    agentDraft,
    applyPlan,
    setProviderDraft,
    setModelDraft,
    setModelGroupDraft,
    setAgentDraft,
  }
}

type FormFeedback =
  | { message: string; fields: Partial<Record<ResourceFieldKey, string>> }
  | { error: unknown }

/** 表单反馈只属于当前编辑器，不从存留的 mutation 状态回填。 */
export function useResourceFormErrors() {
  const { locale } = useI18n()
  const [feedback, setFeedback] = useState<FormFeedback | null>(null)
  const { formError, fieldErrors } = useMemo(() => {
    void locale
    if (!feedback) {
      return { formError: '', fieldErrors: {} }
    }
    if ('error' in feedback) {
      const message = toUserFacingErrorMessage(feedback.error, 'ai.catalog.validation.saveForm')
      return { formError: message, fieldErrors: { general: message } }
    }
    return { formError: feedback.message, fieldErrors: feedback.fields }
  }, [feedback, locale])

  return {
    formError,
    fieldErrors,
    setFeedback,
    clear: () => setFeedback(null),
  }
}

/** 删除确认弹窗的文案、待确认动作与本次删除的失败。 */
export function useResourceDeleteConfirm() {
  const { t } = useI18n()
  const [deleteConfirm, setDeleteConfirm] = useState<ConfirmModalState | null>(null)

  function requestDelete(options: {
    titleKey:
      | 'ai.catalog.deleteProviderTitle'
      | 'ai.catalog.deleteModelTitle'
      | 'ai.catalog.deleteAgentTitle'
    descriptionKey:
      | 'ai.catalog.deleteProviderDescription'
      | 'ai.catalog.deleteModelDescription'
      | 'ai.catalog.deleteAgentDescription'
    confirmLabelKey: 'ai.catalog.action.confirmDelete'
    name: string
    onConfirm: () => void
  }) {
    setDeleteConfirm({
      title: t(options.titleKey, { name: options.name }),
      description: t(options.descriptionKey, { name: options.name }),
      confirmLabel: t(options.confirmLabelKey),
      tone: 'danger',
      onConfirm: () => {
        setDeleteConfirm((modal) => modal ? { ...modal, error: null } : null)
        options.onConfirm()
      },
    })
  }

  /** 失败只属于当前弹窗：重试或关闭后不再保留。 */
  function failDelete(error: unknown) {
    const message = (isConflictError(error) ? apiErrorDetail(error) : null) ?? toUserFacingErrorMessage(error, 'ai.common.operationFailed')
    setDeleteConfirm((modal) => modal ? { ...modal, error: message } : null)
  }

  return {
    deleteConfirm,
    requestDelete,
    failDelete,
    closeDeleteConfirm: () => setDeleteConfirm(null),
  }
}
