import type { ModelDTO } from '@/shared/api/generated/contracts'
import type { SelectOption } from '@/shared/ui/controls/select-option'

/**
 * Composer 底栏设置菜单的输入契约。
 *
 * 单独成模块是因为 Controls、三个触发按钮与菜单生命周期 hook 都要读它；
 * 放在组件文件里会让「组件文件只导出组件」的约束被类型导出打破。
 */
export interface ThreadComposerModelSelection {
  /** 全局唯一逻辑模型名（单 Model 或组）。 */
  modelName: string
  /** 单 Model 的可选 Variant；组为空。 */
  variant?: string | null
}

export interface ThreadComposerModelOption {
  name: string
  type: ModelDTO['type']
  config?: {
    defaultVariant?: string | null
    variants?: ReadonlyArray<{ id: string }>
  } | null
}

/**
 * 设置选择的状态：draft=本地草稿，将随下一条消息一起生效；pending=已提交，等待安全点生效；
 * null=无需要展示的差异（已生效或未编辑）。applied 不做常驻提示。
 */
type ThreadComposerSettingsStatus = 'draft' | 'pending' | null

export interface ThreadComposerSettingsInput {
  modelSelection: ThreadComposerModelSelection | null
  models: readonly ThreadComposerModelOption[]
  agent?: {
    label: string
    value: string
    options: SelectOption[]
    disabled: boolean
    onChange: (id: string) => void
  }
  /** Local execution uses effort terminology and may be read-only without localModel. */
  isLocal?: boolean
  /** Already-formatted combined model and effort/variant label. */
  modelLabel?: string
  /** Present only for an idle, owned Local Agent whose model settings can be edited. */
  localModel?: {
    threadId: string
    agentId: string
    selection: { model?: string | null; effort?: string | null } | null
    onChange: (model: string, effort: string | null) => void
  }
  showModel?: boolean
  showImageTiers?: boolean
  status?: ThreadComposerSettingsStatus
  onModelChange: (model: ThreadComposerModelSelection) => void
}

export type ThreadComposerControlMenu = 'agent' | 'model' | 'variant' | null
