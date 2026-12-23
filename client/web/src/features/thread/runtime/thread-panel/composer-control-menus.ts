import type { SelectOption } from '@/shared/ui/controls/select-option'
import type {
  ThreadComposerControlMenu,
  ThreadComposerModelOption,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

/** 菜单行：id 用于回传选择，label 已本地化。 */
export interface SelectableItem {
  id: string
  label: string
  group?: SelectOption['group']
  detail?: string
  badge?: string
  disabled?: boolean
}

/**
 * 单 Model 的可选 Variant：组没有自己的 Variant 列表，去重后按配置顺序排列。
 * Variant 名称是模型事实，不做本地化或补默认值。
 */
export function variantIds(model: ThreadComposerModelOption): string[] {
  if (model.type !== 'MODEL') {
    return []
  }
  return Array.from(
    new Set((model.config?.variants ?? []).map((variant) => variant.id.trim()).filter(Boolean)),
  )
}

/**
 * 具备可选能力的模型：组恒可选，单 Model 至少有一个 Variant。
 * 既无 Variant 也不是组的模型不可选，不能出现在菜单里。
 */
export function usableModels(models: readonly ThreadComposerModelOption[]): ThreadComposerModelOption[] {
  return models.filter((model) => model.type === 'GROUP' || variantIds(model).length > 0)
}

/**
 * 当前菜单应显示的条目。
 *
 * - agent / model：按显示标签过滤（大小写不敏感）；
 * - variant：仅单 Model 的第二级列表。
 */
export function menuItems({
  menu,
  models,
  query,
  variantTarget,
  agents,
}: {
  menu: ThreadComposerControlMenu
  models: readonly ThreadComposerModelOption[]
  agents: readonly SelectOption[]
  query: string
  variantTarget: ThreadComposerModelOption | null
}): SelectableItem[] {
  const needle = query.trim().toLowerCase()
  if (menu === 'agent') {
    return agents
      .filter(({ label, group }) => !needle || `${label} ${group?.label ?? ''}`.toLowerCase().includes(needle))
      .map(({ value, label, group, disabled }) => ({ id: value, label, group, disabled }))
  }
  if (menu === 'model') {
    return models.flatMap((model) => {
      if (needle && !model.name.toLowerCase().includes(needle)) {
        return []
      }
      return [{ id: model.name, label: model.name }]
    })
  }
  if (menu === 'variant' && variantTarget != null && variantTarget.type === 'MODEL') {
    return variantIds(variantTarget).map((variant) => ({ id: variant, label: variant }))
  }
  return []
}
