import type { HarnessLocalModelsDTO, ModelDTO } from '@/shared/api/generated/contracts'
import type { SelectOption } from '@/shared/lib/select-option'

/**
 * Composer 底栏设置菜单的输入契约。
 *
 * 单独成模块是因为 Controls、三个触发按钮与菜单生命周期 hook 都要读它；
 * 放在组件文件里会让「组件文件只导出组件」的约束被类型导出打破。
 */
export interface ThreadComposerModelSelection {
  /** 另选模型的 ID；展示当前生效模型但无显式覆盖时缺省。 */
  modelId?: string | null
  /** 账号内唯一的逻辑模型名（单 Model 或组）。 */
  modelName: string
  /** 单 Model 的可选 Variant；组为空。 */
  variant?: string | null
}

export interface ThreadComposerModelOption {
  id: string
  name: string
  type: ModelDTO['type']
  config?: {
    defaultVariant?: string | null
    variants?: ReadonlyArray<{ id: string }>
  } | null
}

/** Local 模型目录的读取状态，由拥有查询能力的上层提供。 */
export interface ThreadLocalModelCatalog {
  data: HarnessLocalModelsDTO | undefined
  isPending: boolean
  isFetching: boolean
  isError: boolean
  error: Error | null
  refetch: () => Promise<unknown>
}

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
    catalog: ThreadLocalModelCatalog
    /** 模型菜单展开期间才需要读取目录。 */
    onBrowseChange: (browsing: boolean) => void
    selection: { model?: string | null; effort?: string | null } | null
    onChange: (model: string, effort: string | null) => void
  }
  /** 当前草稿是否存在显式模型覆盖；false 时菜单中的 Agent 默认项为当前项。 */
  overrideActive?: boolean
  /** 清除显式覆盖，回到跟随 Agent 默认模型。 */
  onUseAgentDefault?: () => void
  showModel?: boolean
  showImageCountWarning?: boolean
  onModelChange: (model: ThreadComposerModelSelection) => void
}

export type ThreadComposerControlMenu = 'agent' | 'model' | 'variant' | null
